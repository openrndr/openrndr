import org.openrndr.color.ColorRGBa
import org.openrndr.draw.*
import org.openrndr.internal.Driver
import org.openrndr.internal.vulkan.DriverVulkan
import org.openrndr.math.Vector3
import org.openrndr.shape.Rectangle
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Drawing through openrndr's own API on the Vulkan driver: render targets, vertex buffers, shaders, draw styles and
 * reading color buffers back
 */
class TestDriverVulkan {
    private lateinit var driver: DriverVulkan
    private val size = 32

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

    private val vertexShader = """
        #version 450
        in vec3 a_position;
        uniform vec3 u_offset;
        void main() { gl_Position = vec4(a_position + u_offset, 1.0); }
    """.trimIndent()

    private val fragmentShader = """
        #version 450
        uniform vec4 p_color;
        out vec4 o_color;
        void main() { o_color = p_color; }
    """.trimIndent()

    private fun shader() = Shader.createFromCode(vsCode = vertexShader, fsCode = fragmentShader, name = "test")

    private val format = vertexFormat { position(3) }

    private fun quad(x0: Double, y0: Double, x1: Double, y1: Double, z: Double = 0.0) = vertexBuffer(format, 6).apply {
        put {
            write(Vector3(x0, y0, z)); write(Vector3(x1, y0, z)); write(Vector3(x1, y1, z))
            write(Vector3(x0, y0, z)); write(Vector3(x1, y1, z)); write(Vector3(x0, y1, z))
        }
    }

    private fun target(depth: Boolean = false) = renderTarget(size, size, 1.0) {
        colorBuffer(type = ColorType.FLOAT32)
        if (depth) depthBuffer(DepthFormat.DEPTH32F)
    }

    /** the color of pixel ([x], [y]) of the first color buffer of [target], the bottom row is row 0 */
    private fun pixels(target: RenderTarget): (Int, Int) -> ColorRGBa {
        val data = ByteBuffer.allocateDirect(size * size * 16).order(ByteOrder.nativeOrder())
        target.colorBuffer(0).read(data, ColorFormat.RGBa, ColorType.FLOAT32)
        return { x, y ->
            val i = (y * size + x) * 16
            ColorRGBa(data.getFloat(i).toDouble(), data.getFloat(i + 4).toDouble(), data.getFloat(i + 8).toDouble(), data.getFloat(i + 12).toDouble())
        }
    }

    private fun assertColor(expected: ColorRGBa, actual: ColorRGBa, what: String) {
        assertTrue(
            abs(expected.r - actual.r) < 1E-3 && abs(expected.g - actual.g) < 1E-3 &&
                    abs(expected.b - actual.b) < 1E-3 && abs(expected.alpha - actual.alpha) < 1E-3,
            "$what: expected $expected, got $actual"
        )
    }

    private fun draw(target: RenderTarget, shader: Shader, buffer: VertexBuffer, style: DrawStyle = DrawStyle()) {
        target.bind()
        driver.setState(style)
        driver.drawVertexBuffer(shader, listOf(buffer), DrawPrimitive.TRIANGLES, 0, buffer.vertexCount)
        target.unbind()
    }

    @Test
    fun `a quad is drawn with the uniforms of the shader`() {
        val target = target()
        val shader = shader()
        target.bind(); driver.clear(ColorRGBa.BLACK); target.unbind()
        // a quad over the top half, moved there by a uniform
        shader.uniform("u_offset", Vector3(0.0, 1.0, 0.0))
        shader.uniform("p_color", ColorRGBa(1.0, 0.5, 0.25, 1.0))
        draw(target, shader, quad(-1.0, -1.0, 1.0, 0.0))

        val pixel = pixels(target)
        assertColor(ColorRGBa(1.0, 0.5, 0.25, 1.0), pixel(size / 2, size * 3 / 4), "top")
        assertColor(ColorRGBa.BLACK, pixel(size / 2, size / 4), "bottom")
    }

    @Test
    fun `draws keep the uniforms and vertices they were given`() {
        val target = target()
        val shader = shader()
        val buffer = quad(-1.0, -1.0, 0.0, 1.0)
        target.bind(); driver.clear(ColorRGBa.BLACK); target.unbind()
        shader.uniform("u_offset", Vector3.ZERO)
        shader.uniform("p_color", ColorRGBa.RED)
        draw(target, shader, buffer)
        // changes after the first draw don't reach it
        shader.uniform("p_color", ColorRGBa.GREEN)
        buffer.put {
            write(Vector3(0.0, -1.0, 0.0)); write(Vector3(1.0, -1.0, 0.0)); write(Vector3(1.0, 1.0, 0.0))
            write(Vector3(0.0, -1.0, 0.0)); write(Vector3(1.0, 1.0, 0.0)); write(Vector3(0.0, 1.0, 0.0))
        }
        draw(target, shader, buffer)

        val pixel = pixels(target)
        assertColor(ColorRGBa.RED, pixel(size / 4, size / 2), "left")
        assertColor(ColorRGBa.GREEN, pixel(size * 3 / 4, size / 2), "right")
    }

    @Test
    fun `blend modes, clips and depth tests follow the draw style`() {
        val target = target(depth = true)
        val shader = shader()
        shader.uniform("u_offset", Vector3.ZERO)
        target.bind(); driver.clear(ColorRGBa.BLUE); target.unbind()

        // the left half is clipped away, the right half blends half of red over blue
        shader.uniform("p_color", ColorRGBa(1.0, 0.0, 0.0, 0.5))
        draw(target, shader, quad(-1.0, -1.0, 1.0, 1.0), DrawStyle(blendMode = BlendMode.BLEND, clip = Rectangle(16.0, 0.0, 16.0, 32.0)))
        val blended = pixels(target)
        assertColor(ColorRGBa.BLUE, blended(size / 4, size / 2), "clipped")
        assertColor(ColorRGBa(0.5, 0.0, 0.5, 0.75), blended(size * 3 / 4, size / 2), "blended")

        // a far quad drawn after a near one stays behind it
        target.bind(); driver.clear(ColorRGBa.BLACK); target.unbind()
        val depthStyle = DrawStyle(depthTestPass = DepthTestPass.LESS, depthWrite = true, blendMode = BlendMode.REPLACE)
        shader.uniform("p_color", ColorRGBa.RED)
        draw(target, shader, quad(-1.0, -1.0, 0.5, 1.0, z = 0.25), depthStyle)
        shader.uniform("p_color", ColorRGBa.GREEN)
        draw(target, shader, quad(-0.5, -1.0, 1.0, 1.0, z = 0.75), depthStyle)
        val depth = pixels(target)
        assertColor(ColorRGBa.RED, depth(size / 2, size / 2), "near in front")
        assertColor(ColorRGBa.GREEN, depth(size * 15 / 16, size / 2), "far where nothing is near")
    }

    @Test
    fun `color buffers are filled, written and read`() {
        val colorBuffer = colorBuffer(4, 4, type = ColorType.UINT8)
        colorBuffer.fill(ColorRGBa.RED)
        val data = ByteBuffer.allocateDirect(4 * 4 * 4)
        colorBuffer.read(data, ColorFormat.RGBa, ColorType.UINT8)
        assertEquals(listOf(255, 0, 0, 255), List(4) { data.get(it).toInt() and 0xff })

        val source = ByteBuffer.allocateDirect(4 * 4 * 4)
        for (i in 0 until 16) source.put(i.toByte()).put(0).put((255 - i).toByte()).put(255.toByte())
        source.flip()
        colorBuffer.writeBuffer(source, ColorFormat.RGBa, ColorType.UINT8, 0, 0, 0, 4, 4)
        data.clear()
        colorBuffer.read(data, ColorFormat.RGBa, ColorType.UINT8)
        assertEquals(listOf(5, 0, 250, 255), List(4) { data.get(5 * 4 + it).toInt() and 0xff })
    }
}
