import org.openrndr.color.ColorRGBa
import org.openrndr.draw.*
import org.openrndr.internal.Driver
import org.openrndr.internal.vulkan.DriverVulkan
import org.openrndr.internal.vulkan.VulkanDevice
import org.openrndr.math.Vector3
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Clip space depth goes from -1 to 1 as in OpenGL, or from 0 to 1 with [DepthRange.ZERO_TO_ONE], with
 * VK_EXT_depth_clip_control and with the vertex shaders that convert depth on devices without it
 */
class TestDepthRangeVulkan {
    private val size = 16

    /** draws a quad at clip space depth [z] with [range] and returns the depth written in the middle, null when none */
    private fun depthAt(driver: DriverVulkan, z: Double, range: DepthRange): Double? {
        val target = renderTarget(size, size, 1.0) {
            colorBuffer(type = ColorType.FLOAT32)
            depthBuffer(DepthFormat.DEPTH32F)
        }
        target.bind()
        target.clearDepth(1.0)
        target.clearColor(0, ColorRGBa.BLACK)
        val quad = vertexBuffer(vertexFormat { position(3) }, 6).apply {
            put {
                write(Vector3(-1.0, -1.0, z)); write(Vector3(1.0, -1.0, z)); write(Vector3(1.0, 1.0, z))
                write(Vector3(-1.0, -1.0, z)); write(Vector3(1.0, 1.0, z)); write(Vector3(-1.0, 1.0, z))
            }
        }
        val shader = Shader.createFromCode(
            vsCode = "#version 450\nin vec3 a_position;\nvoid main() { gl_Position = vec4(a_position, 1.0); }",
            fsCode = "#version 450\nout vec4 o_color;\nvoid main() { o_color = vec4(1.0); }",
            name = "depth-range"
        )
        driver.setState(DrawStyle(depthWrite = true, depthTestPass = DepthTestPass.ALWAYS, depthRange = range))
        driver.drawVertexBuffer(shader, listOf(quad), DrawPrimitive.TRIANGLES, 0, 6)
        target.unbind()

        // the depth buffer is sampled to read it
        val result = renderTarget(size, size, 1.0) { colorBuffer(type = ColorType.FLOAT32) }
        val sampler = Shader.createFromCode(
            vsCode = "#version 450\nin vec3 a_position;\nvoid main() { gl_Position = vec4(a_position.xy, 0.0, 1.0); }",
            fsCode = """
                #version 450
                uniform sampler2D p_depth;
                uniform sampler2D p_color;
                out vec4 o_color;
                void main() {
                    ivec2 p = ivec2(gl_FragCoord.xy);
                    o_color = vec4(texelFetch(p_depth, p, 0).r, texelFetch(p_color, p, 0).r, 0.0, 1.0);
                }
            """.trimIndent(),
            name = "read-depth"
        )
        sampler.textureBindings[0] = target.depthBuffer!!
        sampler.textureBindings[1] = target.colorBuffer(0)
        sampler.uniform("p_color", 1)
        result.bind()
        driver.setState(DrawStyle(blendMode = BlendMode.REPLACE))
        driver.drawVertexBuffer(sampler, listOf(quad), DrawPrimitive.TRIANGLES, 0, 6)
        result.unbind()

        val data = ByteBuffer.allocateDirect(size * size * 16).order(ByteOrder.nativeOrder())
        result.colorBuffer(0).read(data, ColorFormat.RGBa, ColorType.FLOAT32)
        val i = (size / 2 * size + size / 2) * 16
        val drawn = data.getFloat(i + 4) > 0.5f
        return if (drawn) data.getFloat(i).toDouble() else null
    }

    private fun withDriver(depthClipControl: Boolean, block: (DriverVulkan) -> Unit) {
        val driver = DriverVulkan(VulkanDevice(useDepthClipControl = depthClipControl))
        Driver.driver = driver
        try {
            block(driver)
        } finally {
            driver.close()
            Driver.driver = null
        }
    }

    private fun assertDepth(expected: Double?, actual: Double?, what: String) {
        val ok = if (expected == null) actual == null else actual != null && abs(expected - actual) < 1E-4
        assertTrue(ok, "$what: expected ${expected ?: "nothing drawn"}, got ${actual ?: "nothing drawn"}")
    }

    @Test
    fun `depth ranges with and without depth clip control`() {
        for (depthClipControl in listOf(true, false)) {
            withDriver(depthClipControl) { driver ->
                val how = if (driver.device.hasDepthClipControl) "with depth clip control" else "converted in the vertex shader"
                // -0.5 in -1..1 is a depth of 0.25, in 0..1 it is clipped
                assertDepth(0.25, depthAt(driver, -0.5, DepthRange.MINUS_ONE_TO_ONE), "-1..1 at -0.5, $how")
                assertDepth(null, depthAt(driver, -0.5, DepthRange.ZERO_TO_ONE), "0..1 at -0.5, $how")
                assertDepth(0.75, depthAt(driver, 0.5, DepthRange.MINUS_ONE_TO_ONE), "-1..1 at 0.5, $how")
                assertDepth(0.5, depthAt(driver, 0.5, DepthRange.ZERO_TO_ONE), "0..1 at 0.5, $how")
            }
        }
    }
}
