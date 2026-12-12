import org.openrndr.color.ColorRGBa
import org.openrndr.draw.*
import org.openrndr.internal.Driver
import org.openrndr.internal.vulkan.DriverVulkan
import org.openrndr.math.Vector3
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Clears of render targets that aren't rendered to wait for their rendering, whose load operations apply them. Work
 * that uses the attachments otherwise sees them cleared, as if they were cleared right away.
 */
class TestDeferredClearsVulkan {
    private lateinit var driver: DriverVulkan

    @BeforeTest
    fun setup() {
        driver = DriverVulkan()
        Driver.driver = driver
    }

    @AfterTest
    fun teardown() {
        driver.close()
        Driver.driver = null
    }

    private fun red(colorBuffer: ColorBuffer): Float {
        val data = ByteBuffer.allocateDirect(2 * 2 * 16).order(ByteOrder.nativeOrder())
        colorBuffer.read(data, ColorFormat.RGBa, ColorType.FLOAT32)
        return data.getFloat(0)
    }

    private fun target() = renderTarget(2, 2, 1.0) { colorBuffer(type = ColorType.FLOAT32); depthBuffer(DepthFormat.DEPTH32F) }

    @Test
    fun `clears without draws are applied when the attachments are read, filled or sampled`() {
        val rt = target()
        rt.clearColor(0, ColorRGBa(0.25, 0.0, 0.0, 1.0))
        assertEquals(0.25f, red(rt.colorBuffer(0)), "read")

        rt.clearColor(0, ColorRGBa(0.5, 0.0, 0.0, 1.0))
        rt.colorBuffer(0).fill(ColorRGBa(0.75, 0.0, 0.0, 1.0))
        assertEquals(0.75f, red(rt.colorBuffer(0)), "a fill after the clear wins")

        // a clear and a second clear before rendering, the last one counts; then sampled by another pass
        rt.clearColor(0, ColorRGBa(0.1, 0.0, 0.0, 1.0))
        rt.clearColor(0, ColorRGBa(0.2, 0.0, 0.0, 1.0))
        rt.clearDepth(0.375)
        val shader = Shader.createFromCode(
            vsCode = "#version 450\nin vec3 a_position;\nvoid main() { gl_Position = vec4(a_position, 1.0); }",
            fsCode = "#version 450\nuniform sampler2D p_c;\nuniform sampler2D p_d;\nout vec4 o_color;\nvoid main() { o_color = vec4(texelFetch(p_c, ivec2(0), 0).r, texelFetch(p_d, ivec2(0), 0).r, 0.0, 1.0); }",
            name = "sample-cleared"
        )
        shader.textureBindings[0] = rt.colorBuffer(0)
        shader.textureBindings[1] = rt.depthBuffer!!
        shader.uniform("p_c", 0)
        shader.uniform("p_d", 1)
        val quad = vertexBuffer(vertexFormat { position(3) }, 6)
        quad.put {
            write(Vector3(-1.0, -1.0, 0.0)); write(Vector3(1.0, -1.0, 0.0)); write(Vector3(1.0, 1.0, 0.0))
            write(Vector3(-1.0, -1.0, 0.0)); write(Vector3(1.0, 1.0, 0.0)); write(Vector3(-1.0, 1.0, 0.0))
        }
        val result = renderTarget(2, 2, 1.0) { colorBuffer(type = ColorType.FLOAT32) }
        result.clearColor(0, ColorRGBa.BLACK)
        result.bind()
        driver.setState(DrawStyle(blendMode = BlendMode.REPLACE))
        driver.drawVertexBuffer(shader, listOf(quad), DrawPrimitive.TRIANGLES, 0, 6)
        result.unbind()
        val data = ByteBuffer.allocateDirect(2 * 2 * 16).order(ByteOrder.nativeOrder())
        result.colorBuffer(0).read(data, ColorFormat.RGBa, ColorType.FLOAT32)
        assertEquals(0.2f, data.getFloat(0), 1E-6f, "the last clear of the color")
        assertEquals(0.375f, data.getFloat(4), 1E-6f, "the cleared depth")
    }

    @Test
    fun `clears of single attachments keep the others`() {
        val rt = renderTarget(2, 2, 1.0) { colorBuffer(type = ColorType.FLOAT32); colorBuffer(type = ColorType.FLOAT32) }
        rt.clearColor(0, ColorRGBa(0.25, 0.0, 0.0, 1.0))
        rt.clearColor(1, ColorRGBa(0.5, 0.0, 0.0, 1.0))
        assertEquals(0.25f, red(rt.colorBuffer(0)))
        rt.clearColor(1, ColorRGBa(0.75, 0.0, 0.0, 1.0))
        assertEquals(0.25f, red(rt.colorBuffer(0)), "the first attachment keeps its clear")
        assertEquals(0.75f, red(rt.colorBuffer(1)))
    }
}
