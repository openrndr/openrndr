import org.openrndr.color.ColorRGBa
import org.openrndr.draw.*
import org.openrndr.internal.Driver
import org.openrndr.internal.vulkan.DriverVulkan
import org.openrndr.math.Vector3
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Color buffers of three components, which are stored with four, pixels of other formats and types, which are
 * converted as OpenGL converts them, and compressed color buffers
 */
class TestColorFormatsVulkan {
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

    private fun bytes(vararg values: Int): ByteBuffer =
        ByteBuffer.allocateDirect(values.size).order(ByteOrder.nativeOrder()).apply { values.forEach { put(it.toByte()) } }.flip()

    private fun floats(count: Int) = ByteBuffer.allocateDirect(count * 4).order(ByteOrder.nativeOrder())

    @Test
    fun `color buffers of three components keep their three components`() {
        val rgb = colorBuffer(2, 1, format = ColorFormat.RGB, type = ColorType.UINT8)
        rgb.writeBuffer(bytes(10, 20, 30, 40, 50, 60), ColorFormat.RGB, ColorType.UINT8)
        val read = ByteBuffer.allocateDirect(6)
        rgb.read(read, ColorFormat.RGB, ColorType.UINT8)
        assertEquals(listOf(10, 20, 30, 40, 50, 60), (0 until 6).map { read.get(it).toInt() and 0xff })
        // the stored alpha is 1
        val rgba = ByteBuffer.allocateDirect(8)
        rgb.read(rgba, ColorFormat.RGBa, ColorType.UINT8)
        assertEquals(255, rgba.get(3).toInt() and 0xff)

        val bgr = colorBuffer(1, 1, format = ColorFormat.BGR, type = ColorType.UINT8)
        bgr.writeBuffer(bytes(1, 2, 3), ColorFormat.BGR, ColorType.UINT8)
        val asRgb = ByteBuffer.allocateDirect(3)
        bgr.read(asRgb, ColorFormat.RGB, ColorType.UINT8)
        assertEquals(listOf(3, 2, 1), (0 until 3).map { asRgb.get(it).toInt() })

        val rgbFloat = colorBuffer(1, 1, format = ColorFormat.RGB, type = ColorType.FLOAT32)
        rgbFloat.shadow.apply { write(0, 0, ColorRGBa(0.25, 0.5, 0.75, 1.0)); upload() }
        rgbFloat.shadow.download()
        val c = rgbFloat.shadow[0, 0]
        assertTrue(abs(c.r - 0.25) < 1E-6 && abs(c.b - 0.75) < 1E-6, "got $c")
    }

    @Test
    fun `pixels of other formats and types are converted`() {
        val cb = colorBuffer(1, 1, format = ColorFormat.RGBa, type = ColorType.FLOAT32)
        cb.writeBuffer(bytes(255, 0, 51), ColorFormat.RGB, ColorType.UINT8)
        val read = floats(4)
        cb.read(read, ColorFormat.RGBa, ColorType.FLOAT32)
        assertEquals(listOf(1.0f, 0.0f, 0.2f, 1.0f), (0 until 4).map { read.getFloat(it * 4) })

        val half = colorBuffer(1, 1, format = ColorFormat.RG, type = ColorType.FLOAT16)
        val two = floats(2).apply { putFloat(0.5f).putFloat(2.0f).flip() }
        half.writeBuffer(two, ColorFormat.RG, ColorType.FLOAT32)
        val asBytes = ByteBuffer.allocateDirect(4)
        half.read(asBytes, ColorFormat.RGBa, ColorType.UINT8)
        // 0.5 and 2.0 clamped to 1.0, no blue, alpha 1
        assertEquals(listOf(128, 255, 0, 255), (0 until 4).map { asBytes.get(it).toInt() and 0xff })

        val red = colorBuffer(1, 1, format = ColorFormat.R, type = ColorType.UINT8)
        red.writeBuffer(bytes(9, 8, 7, 6), ColorFormat.RGBa, ColorType.UINT8)
        val one = ByteBuffer.allocateDirect(1)
        red.read(one, ColorFormat.R, ColorType.UINT8)
        assertEquals(9, one.get(0).toInt())
    }

    @Test
    fun `compressed color buffers are written and sampled`() {
        if (!driver.device.hasCompressionBC) return
        val cb = colorBuffer(4, 4, format = ColorFormat.RGBa, type = ColorType.DXT1)
        cb.filter(MinifyingFilter.NEAREST, MagnifyingFilter.NEAREST)
        // one block: color 0 is red in 5:6:5, color 1 black, all pixels color 0
        cb.writeBuffer(bytes(0x00, 0xf8, 0x00, 0x00, 0, 0, 0, 0), ColorFormat.RGBa, ColorType.DXT1)
        val shader = Shader.createFromCode(
            vsCode = "#version 450\nin vec3 a_position;\nvoid main() { gl_Position = vec4(a_position, 1.0); }",
            fsCode = "#version 450\nuniform sampler2D p_t;\nout vec4 o_color;\nvoid main() { o_color = texture(p_t, vec2(0.5)); }",
            name = "compressed"
        )
        shader.textureBindings[0] = cb
        shader.uniform("p_t", 0)
        val quad = vertexBuffer(vertexFormat { position(3) }, 6)
        quad.put {
            write(Vector3(-1.0, -1.0, 0.0)); write(Vector3(1.0, -1.0, 0.0)); write(Vector3(1.0, 1.0, 0.0))
            write(Vector3(-1.0, -1.0, 0.0)); write(Vector3(1.0, 1.0, 0.0)); write(Vector3(-1.0, 1.0, 0.0))
        }
        val target = renderTarget(1, 1, 1.0) { colorBuffer(type = ColorType.FLOAT32) }
        target.bind()
        driver.setState(DrawStyle(blendMode = BlendMode.REPLACE))
        driver.drawVertexBuffer(shader, listOf(quad), DrawPrimitive.TRIANGLES, 0, 6)
        target.unbind()
        val read = floats(4)
        target.colorBuffer(0).read(read, ColorFormat.RGBa, ColorType.FLOAT32)
        assertEquals(listOf(1.0f, 0.0f, 0.0f, 1.0f), (0 until 4).map { read.getFloat(it * 4) })
    }
}
