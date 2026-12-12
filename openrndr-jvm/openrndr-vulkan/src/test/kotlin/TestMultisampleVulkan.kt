import org.openrndr.color.ColorRGBa
import org.openrndr.draw.*
import org.openrndr.internal.Driver
import org.openrndr.internal.vulkan.DriverVulkan
import org.openrndr.math.Vector2
import org.openrndr.math.Vector3
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** multisampled render targets: edges cover samples, color and depth are resolved, alpha to coverage */
class TestMultisampleVulkan {
    private lateinit var driver: DriverVulkan
    private lateinit var drawer: Drawer
    private val size = 16

    @BeforeTest
    fun setup() {
        driver = DriverVulkan()
        Driver.driver = driver
        drawer = Drawer(driver)
    }

    @AfterTest
    fun teardown() {
        driver.close()
        Driver.driver = null
    }

    /** the red channel of [colorBuffer] at ([x], [y]), row 0 at the bottom */
    private fun red(colorBuffer: ColorBuffer): (Int, Int) -> Int {
        val data = ByteBuffer.allocateDirect(size * size * 4)
        colorBuffer.read(data, ColorFormat.RGBa, ColorType.UINT8)
        return { x, y -> data.get((y * size + x) * 4).toInt() and 0xff }
    }

    /** the number of distinct red values of [colorBuffer] */
    private fun levels(colorBuffer: ColorBuffer): Set<Int> {
        val r = red(colorBuffer)
        return (0 until size).flatMap { y -> (0 until size).map { x -> r(x, y) } }.toSet()
    }

    /** a triangle over half of the target, its long edge diagonal */
    private fun drawTriangle(target: RenderTarget, style: DrawStyle = DrawStyle(blendMode = BlendMode.REPLACE)) {
        val shader = Shader.createFromCode(
            vsCode = "#version 450\nin vec3 a_position;\nvoid main() { gl_Position = vec4(a_position, 1.0); }",
            fsCode = "#version 450\nuniform float p_alpha;\nout vec4 o_color;\nvoid main() { o_color = vec4(1.0, 0.0, 0.0, p_alpha); }",
            name = "triangle"
        )
        shader.begin()
        shader.uniform("p_alpha", 1.0f)
        val triangle = vertexBuffer(vertexFormat { position(3) }, 3)
        triangle.put { write(Vector3(-1.0, -1.0, 0.0)); write(Vector3(1.0, -1.0, 0.0)); write(Vector3(-1.0, 1.0, 0.0)) }
        target.bind()
        target.clearColor(0, ColorRGBa.BLACK)
        driver.setState(style)
        driver.drawVertexBuffer(shader, listOf(triangle), DrawPrimitive.TRIANGLES, 0, 3)
        target.unbind()
        shader.end()
    }

    @Test
    fun `edges of multisampled targets are resolved to partial coverage`() {
        val single = renderTarget(size, size, 1.0) { colorBuffer(type = ColorType.UINT8) }
        drawTriangle(single)
        assertEquals(setOf(0, 255), levels(single.colorBuffer(0)), "one sample covers or doesn't")

        val msaa = renderTarget(size, size, 1.0, BufferMultisample.SampleCount(4)) { colorBuffer(type = ColorType.UINT8) }
        drawTriangle(msaa)
        val resolved = colorBuffer(size, size, type = ColorType.UINT8)
        msaa.colorBuffer(0).copyTo(resolved)
        val values = levels(resolved)
        assertTrue(values.size > 2, "the edge has partly covered pixels, the values are $values")
        // reading a multisampled color buffer reads its resolved samples
        assertEquals(values, levels(msaa.colorBuffer(0)))
    }

    @Test
    fun `alpha to coverage covers samples by alpha`() {
        val msaa = renderTarget(size, size, 1.0, BufferMultisample.SampleCount(4)) { colorBuffer(type = ColorType.UINT8) }
        val shader = Shader.createFromCode(
            vsCode = "#version 450\nin vec3 a_position;\nvoid main() { gl_Position = vec4(a_position, 1.0); }",
            fsCode = "#version 450\nout vec4 o_color;\nvoid main() { o_color = vec4(1.0, 0.0, 0.0, 0.5); }",
            name = "half"
        )
        val quad = vertexBuffer(vertexFormat { position(3) }, 6)
        quad.put {
            write(Vector3(-1.0, -1.0, 0.0)); write(Vector3(1.0, -1.0, 0.0)); write(Vector3(1.0, 1.0, 0.0))
            write(Vector3(-1.0, -1.0, 0.0)); write(Vector3(1.0, 1.0, 0.0)); write(Vector3(-1.0, 1.0, 0.0))
        }
        msaa.bind()
        msaa.clearColor(0, ColorRGBa.BLACK)
        driver.setState(DrawStyle(alphaToCoverage = true))
        driver.drawVertexBuffer(shader, listOf(quad), DrawPrimitive.TRIANGLES, 0, 6)
        msaa.unbind()
        // about half of the samples are red, without blending
        val r = red(msaa.colorBuffer(0))(8, 8)
        assertTrue(r in 64..192, "red is $r")
    }

    @Test
    fun `multisampled depth is resolved and copied`() {
        val msaa = renderTarget(size, size, 1.0, BufferMultisample.SampleCount(4)) {
            colorBuffer(type = ColorType.UINT8)
            depthBuffer(DepthFormat.DEPTH32F)
        }
        msaa.clearDepth(0.25)
        val resolved = depthBuffer(size, size, DepthFormat.DEPTH32F, BufferMultisample.Disabled)
        msaa.depthBuffer!!.resolveTo(resolved)
        val copy = depthBuffer(size, size, DepthFormat.DEPTH32F, BufferMultisample.SampleCount(4))
        msaa.depthBuffer!!.copyTo(copy)

        // the resolved depth is sampled by a shader
        val result = renderTarget(size, size, 1.0) { colorBuffer(type = ColorType.FLOAT32) }
        val shader = Shader.createFromCode(
            vsCode = "#version 450\nin vec3 a_position;\nvoid main() { gl_Position = vec4(a_position, 1.0); }",
            fsCode = "#version 450\nuniform sampler2D p_depth;\nout vec4 o_color;\nvoid main() { o_color = vec4(texelFetch(p_depth, ivec2(gl_FragCoord.xy), 0).r); }",
            name = "depth"
        )
        shader.textureBindings[0] = resolved
        shader.begin()
        shader.uniform("p_depth", 0)
        val quad = vertexBuffer(vertexFormat { position(3) }, 6)
        quad.put {
            write(Vector3(-1.0, -1.0, 0.0)); write(Vector3(1.0, -1.0, 0.0)); write(Vector3(1.0, 1.0, 0.0))
            write(Vector3(-1.0, -1.0, 0.0)); write(Vector3(1.0, 1.0, 0.0)); write(Vector3(-1.0, 1.0, 0.0))
        }
        result.bind()
        driver.setState(DrawStyle(blendMode = BlendMode.REPLACE))
        driver.drawVertexBuffer(shader, listOf(quad), DrawPrimitive.TRIANGLES, 0, 6)
        result.unbind()
        shader.end()
        val data = ByteBuffer.allocateDirect(size * size * 16).order(ByteOrder.nativeOrder())
        result.colorBuffer(0).read(data, ColorFormat.RGBa, ColorType.FLOAT32)
        assertEquals(0.25f, data.getFloat(0), 1E-6f)
    }

    @Test
    fun `the drawer draws to multisampled targets`() {
        val msaa = renderTarget(size, size, 1.0, BufferMultisample.SampleCount(4)) {
            colorBuffer(type = ColorType.UINT8)
            depthBuffer()
        }
        drawer.isolatedWithTarget(msaa) {
            ortho(msaa)
            clear(ColorRGBa.BLACK)
            fill = ColorRGBa.RED
            stroke = null
            circle(Vector2(8.0, 8.0), 5.0)
        }
        val r = red(msaa.colorBuffer(0))
        assertEquals(255, r(8, 8))
        assertEquals(0, r(0, 0))
    }
}
