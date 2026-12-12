import org.openrndr.color.ColorRGBa
import org.openrndr.draw.*
import org.openrndr.internal.Driver
import org.openrndr.internal.ImageDriver
import org.openrndr.internal.gl3.ImageDriverStbImage
import org.openrndr.internal.vulkan.DriverVulkan
import org.openrndr.math.IntVector3
import org.openrndr.math.Vector3
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** mip levels of color buffers: writing and reading levels, making mipmaps, rendering to levels and saving */
class TestMipmapsVulkan {
    private lateinit var driver: DriverVulkan

    @BeforeTest
    fun setup() {
        driver = DriverVulkan()
        Driver.driver = driver
        ImageDriver.driver = ImageDriverStbImage()
    }

    @AfterTest
    fun teardown() {
        driver.close()
        Driver.driver = null
    }

    private fun bytes(count: Int) = ByteBuffer.allocateDirect(count).order(ByteOrder.nativeOrder())

    private fun readLevel(colorBuffer: ColorBuffer, level: Int): ByteBuffer {
        val w = colorBuffer.effectiveWidth shr level
        val h = colorBuffer.effectiveHeight shr level
        return bytes(w * h * 4).also { colorBuffer.read(it, ColorFormat.RGBa, ColorType.UINT8, level) }
    }

    @Test
    fun `levels are written and read on their own`() {
        val cb = colorBuffer(8, 8, levels = 4)
        for (level in 0 until 4) {
            val size = 8 shr level
            val data = bytes(size * size * 4)
            repeat(size * size) { data.put((level * 50).toByte()).put(1).put(2).put(3) }
            data.flip()
            cb.writeBuffer(data, level = level)
        }
        for (level in 0 until 4) {
            val read = readLevel(cb, level)
            assertEquals((level * 50).toByte(), read.get(0), "level $level")
        }
    }

    @Test
    fun `mipmaps average the level before`() {
        // 4x4 of 2x2 blocks of 0, 64, 128 and 192, level 1 is the blocks, level 2 their average. Linear colors,
        // sRGB colors are averaged as linear colors
        val cb = colorBuffer(4, 4, type = ColorType.UINT8, levels = 3)
        val data = bytes(4 * 4 * 4)
        for (y in 0 until 4) for (x in 0 until 4) {
            val v = ((y / 2) * 2 + x / 2) * 64
            data.put(v.toByte()).put(v.toByte()).put(v.toByte()).put(255.toByte())
        }
        data.flip()
        cb.writeBuffer(data)
        cb.generateMipmaps()
        val level1 = readLevel(cb, 1)
        for (i in 0 until 4) {
            assertTrue(abs((level1.get(i * 4).toInt() and 0xff) - i * 64) <= 1, "pixel $i of level 1 is ${level1.get(i * 4).toInt() and 0xff}")
        }
        val level2 = readLevel(cb, 2)
        assertTrue(abs((level2.get(0).toInt() and 0xff) - 96) <= 2, "level 2 is ${level2.get(0).toInt() and 0xff}")
    }

    @Test
    fun `render targets draw to levels and shaders sample them`() {
        val cb = colorBuffer(16, 16, levels = 2)
        cb.fill(ColorRGBa.RED, 0)
        val rt = renderTarget(8, 8, 1.0) { colorBuffer(cb, 1) }
        rt.clearColor(0, ColorRGBa.GREEN)
        val level1 = readLevel(cb, 1)
        assertEquals(255.toByte(), level1.get(1), "level 1 is green")
        assertEquals(255.toByte(), readLevel(cb, 0).get(0), "level 0 is still red")

        // sampled with mipmaps, a lod of 1 reads level 1
        cb.filter(MinifyingFilter.NEAREST_MIPMAP_NEAREST, MagnifyingFilter.NEAREST)
        val result = colorBuffer(4, 4)
        val target = renderTarget(4, 4, 1.0) { colorBuffer(result) }
        val draw = Shader.createFromCode(
            vsCode = "#version 450\nin vec3 a_position;\nvoid main() { gl_Position = vec4(a_position, 1.0); }",
            fsCode = "#version 450\nuniform sampler2D p_t;\nout vec4 o_color;\nvoid main() { o_color = textureLod(p_t, vec2(0.5), 1.0); }",
            name = "lod"
        )
        val quad = vertexBuffer(vertexFormat { position(3) }, 6)
        quad.put {
            write(Vector3(-1.0, -1.0, 0.0)); write(Vector3(1.0, -1.0, 0.0)); write(Vector3(1.0, 1.0, 0.0))
            write(Vector3(-1.0, -1.0, 0.0)); write(Vector3(1.0, 1.0, 0.0)); write(Vector3(-1.0, 1.0, 0.0))
        }
        draw.textureBindings[0] = cb
        target.bind()
        driver.setState(DrawStyle(blendMode = BlendMode.REPLACE))
        driver.drawVertexBuffer(draw, listOf(quad), DrawPrimitive.TRIANGLES, 0, 6)
        target.unbind()
        assertEquals(255.toByte(), readLevel(result, 0).get(1), "a lod of 1 samples the green level")
    }

    @Test
    fun `compute shaders write levels as images`() {
        val cb = colorBuffer(8, 8, type = ColorType.FLOAT32, levels = 2)
        cb.fill(ColorRGBa.BLACK, 0)
        cb.fill(ColorRGBa.BLACK, 1)
        val style = computeStyle {
            workGroupSize = IntVector3(4, 4, 1)
            computeTransform = "imageStore(p_image, ivec2(gl_GlobalInvocationID.xy), vec4(0.25, 0.5, 0.75, 1.0));"
            image("image", cb.imageBinding(1, ImageAccess.WRITE))
        }
        style.execute(1, 1, 1)
        val read = ByteBuffer.allocateDirect(4 * 4 * 16).order(ByteOrder.nativeOrder())
        cb.read(read, ColorFormat.RGBa, ColorType.FLOAT32, 1)
        assertEquals(0.5f, read.getFloat(4))
        val level0 = ByteBuffer.allocateDirect(8 * 8 * 16).order(ByteOrder.nativeOrder())
        cb.read(level0, ColorFormat.RGBa, ColorType.FLOAT32, 0)
        assertEquals(0.0f, level0.getFloat(4))
    }

    @Test
    fun `color buffers are saved and loaded`() {
        // linear colors are saved as they are, the shadow of an sRGB color buffer would convert them
        val cb = colorBuffer(4, 2, type = ColorType.UINT8)
        cb.shadow.apply {
            for (y in 0 until 2) for (x in 0 until 4) write(x, y, ColorRGBa(x / 3.0, y.toDouble(), 0.0, 1.0))
            upload()
        }
        val file = File.createTempFile("vulkan-save", ".png")
        try {
            cb.saveToFile(file)
            val loaded = loadImage(file)
            loaded.shadow.download()
            for (y in 0 until 2) for (x in 0 until 4) {
                val c = loaded.shadow[x, y]
                assertTrue(abs(c.r - x / 3.0) < 0.01 && abs(c.g - y) < 0.01, "($x, $y) is $c")
            }
        } finally {
            file.delete()
        }
        assertTrue(cb.toDataUrl(ImageFileFormat.PNG).startsWith("data:image/png;base64,"))
    }
}
