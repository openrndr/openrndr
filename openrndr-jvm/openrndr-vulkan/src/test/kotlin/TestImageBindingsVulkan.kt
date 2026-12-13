import org.openrndr.color.ColorRGBa
import org.openrndr.draw.*
import org.openrndr.draw.font.BufferAccess
import org.openrndr.draw.font.BufferFlag
import org.openrndr.internal.Driver
import org.openrndr.internal.vulkan.DriverVulkan
import org.openrndr.math.IntVector2
import org.openrndr.math.IntVector3
import org.openrndr.math.IntVector4
import org.openrndr.math.Vector2
import org.openrndr.math.Vector3
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Image bindings of compute styles on the Vulkan driver and the other cases of TestComputeStyleGL3: images read,
 * written and added to atomically, int vector parameters and structs in buffers
 */
class TestImageBindingsVulkan {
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

    private fun floats(colorBuffer: ColorBuffer): (Int, Int) -> ColorRGBa {
        val data = ByteBuffer.allocateDirect(colorBuffer.effectiveWidth * colorBuffer.effectiveHeight * 16).order(ByteOrder.nativeOrder())
        colorBuffer.read(data, ColorFormat.RGBa, ColorType.FLOAT32)
        return { x, y ->
            val i = (y * colorBuffer.effectiveWidth + x) * 16
            ColorRGBa(data.getFloat(i).toDouble(), data.getFloat(i + 4).toDouble(), data.getFloat(i + 8).toDouble(), data.getFloat(i + 12).toDouble())
        }
    }

    @Test
    fun `an image is bound for reading`() {
        val img = colorBuffer(256, 256, type = ColorType.UINT8)
        computeStyle {
            computeTransform = "p_img;"
            registerImageBinding("img", BufferAccess.READ, setOf(BufferFlag.COHERENT, BufferFlag.RESTRICT))
            image("img", img, 0)
        }.execute(1, 1, 1)
        driver.finish()
    }

    @Test
    fun `images are loaded and stored`() {
        val source = colorBuffer(64, 64, type = ColorType.FLOAT32)
        val target = colorBuffer(64, 64, type = ColorType.FLOAT32)
        source.fill(ColorRGBa.RED)
        target.fill(ColorRGBa.BLUE)
        computeStyle {
            computeTransform = """
                ivec2 p = ivec2(gl_GlobalInvocationID.xy);
                imageStore(p_target, p, imageLoad(p_source, p));
            """.trimIndent()
            image("source", source.imageBinding(0, ImageAccess.READ))
            image("target", target.imageBinding(0, ImageAccess.WRITE))
            workGroupSize = IntVector3(8, 8, 1)
        }.execute(8, 8, 1)
        val pixel = floats(target)
        for ((x, y) in listOf(0 to 0, 63 to 0, 0 to 63, 31 to 17)) {
            val c = pixel(x, y)
            assertEquals(listOf(1.0, 0.0, 0.0, 1.0), listOf(c.r, c.g, c.b, c.alpha), "$x $y")
        }
    }

    @Test
    fun `images written by compute styles are sampled by draws and written again`() {
        val image = colorBuffer(8, 8, type = ColorType.FLOAT32)
        val write = computeStyle {
            computeTransform = "imageStore(p_image, ivec2(gl_GlobalInvocationID.xy), vec4(p_value, 0.0, 0.0, 1.0));"
            image("image", image.imageBinding(0, ImageAccess.WRITE))
            parameter("value", 0.25)
            workGroupSize = IntVector3(8, 8, 1)
        }
        write.execute(1, 1, 1)
        // sampled by a filter, then written again and sampled again, all in one submission
        val first = colorBuffer(8, 8, type = ColorType.FLOAT32)
        val second = colorBuffer(8, 8, type = ColorType.FLOAT32)
        val copy = Filter(filterShaderFromCode("uniform sampler2D tex0;\nin vec2 v_texCoord0;\nout vec4 o_color;\nvoid main() { o_color = texture(tex0, v_texCoord0); }", "copy"))
        copy.apply(image, first)
        write.parameter("value", 0.75)
        write.execute(1, 1, 1)
        copy.apply(image, second)
        assertTrue(abs(floats(first)(4, 4).r - 0.25) < 1E-6, "first ${floats(first)(4, 4)}")
        assertTrue(abs(floats(second)(4, 4).r - 0.75) < 1E-6, "second ${floats(second)(4, 4)}")
    }

    /**
     * Color buffers get the usage images need when they are first bound as one, their image is replaced then: what
     * was drawn and written to them before is kept, in all levels, and the render targets they are attached to and
     * the shaders that sampled them go on with the new image
     */
    @Test
    fun `a color buffer that was drawn to and sampled keeps its contents when it is first bound as an image`() {
        val target = renderTarget(8, 8, 1.0) { colorBuffer(type = ColorType.FLOAT32) }
        val image = target.colorBuffer(0)
        val copy = Filter(filterShaderFromCode("uniform sampler2D tex0;\nin vec2 v_texCoord0;\nout vec4 o_color;\nvoid main() { o_color = texture(tex0, v_texCoord0); }", "copy"))
        val sampled = colorBuffer(8, 8, type = ColorType.FLOAT32)
        val drawer = Drawer(driver)
        // a clear that is deferred until the target is used
        drawer.isolatedWithTarget(target) { drawer.clear(ColorRGBa(0.25, 0.5, 0.0, 1.0)) }
        copy.apply(image, sampled)
        assertTrue(abs(floats(sampled)(4, 4).r - 0.25) < 1E-6)
        drawer.isolatedWithTarget(target) { drawer.clear(ColorRGBa(0.5, 0.5, 0.0, 1.0)) }

        // red is read and doubled into blue by a compute style, the first to bind the color buffer as an image
        computeStyle {
            computeTransform = """
                ivec2 at = ivec2(gl_GlobalInvocationID.xy);
                vec4 c = imageLoad(p_image, at);
                imageStore(p_image, at, vec4(c.rg, c.r * 2.0, 1.0));
            """.trimIndent()
            image("image", image.imageBinding(0, ImageAccess.READ_WRITE))
            workGroupSize = IntVector3(8, 8, 1)
        }.execute(1, 1, 1)
        assertEquals(ColorRGBa(0.5, 0.5, 1.0, 1.0), floats(image)(4, 4))
        // the filter samples the new image
        copy.apply(image, sampled)
        assertEquals(ColorRGBa(0.5, 0.5, 1.0, 1.0), floats(sampled)(4, 4))
        // the render target draws to the new image
        drawer.isolatedWithTarget(target) {
            drawer.ortho(target)
            drawer.fill = ColorRGBa(0.0, 0.0, 0.0, 1.0)
            drawer.stroke = null
            drawer.rectangle(0.0, 0.0, 4.0, 8.0)
        }
        assertEquals(ColorRGBa(0.0, 0.0, 0.0, 1.0), floats(image)(1, 4))
        assertEquals(ColorRGBa(0.5, 0.5, 1.0, 1.0), floats(image)(6, 4))
    }

    @Test
    fun `the levels of a color buffer are kept when it is first bound as an image`() {
        val image = colorBuffer(8, 8, type = ColorType.FLOAT32, levels = 3)
        image.fill(ColorRGBa(0.25, 0.0, 0.0, 1.0))
        image.generateMipmaps()
        // level 1 is read by a compute style and written to another color buffer
        val result = colorBuffer(4, 4, type = ColorType.FLOAT32)
        computeStyle {
            computeTransform = "imageStore(p_result, ivec2(gl_GlobalInvocationID.xy), imageLoad(p_image, ivec2(gl_GlobalInvocationID.xy)));"
            image("image", image.imageBinding(1, ImageAccess.READ))
            image("result", result.imageBinding(0, ImageAccess.WRITE))
            workGroupSize = IntVector3(4, 4, 1)
        }.execute(1, 1, 1)
        assertTrue(abs(floats(result)(2, 2).r - 0.25) < 1E-6, "level 1 ${floats(result)(2, 2)}")
    }

    @Test
    fun `images are added to atomically`() {
        val side = 1000
        val acc = colorBuffer(1, 1, format = ColorFormat.R, type = ColorType.UINT32_INT)
        val cs = computeStyle { computeTransform = "imageAtomicAdd(p_c, ivec2(0), 1);" }
        cs.image("c", acc.imageBinding(0, BufferAccess.READ_WRITE))
        cs.execute(side, side)
        val buffer = ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder())
        acc.read(buffer, ColorFormat.R, ColorType.UINT32_INT)
        assertEquals(side * side, buffer.int)
    }

    @Test
    fun `color buffers of formats that can't be written by shaders can't be images`() {
        // sRGB formats can't be written by shaders on most devices, MoltenVK on Apple silicon can
        if (driver.device.supportsStorageImage(org.lwjgl.vulkan.VK10.VK_FORMAT_R8G8B8A8_SRGB)) return
        val srgb = colorBuffer(4, 4, type = ColorType.UINT8_SRGB)
        val shader = ComputeShader.fromCode(
            "#version 450\nlayout(local_size_x = 1) in;\nlayout(rgba8) uniform image2D p_img;\nvoid main() { imageStore(p_img, ivec2(0), vec4(1.0)); }",
            "srgb"
        )
        assertFailsWith<IllegalArgumentException> { shader.image("p_img", 0, srgb.imageBinding(0, ImageAccess.WRITE)) }
    }

    @Test
    fun `int vector parameters are set`() {
        computeStyle {
            computeTransform = "p_ivec2; p_ivec3; p_ivec4;"
            parameter("ivec2", IntVector2.ZERO)
            parameter("ivec3", IntVector3.ZERO)
            parameter("ivec4", IntVector4.ZERO)
        }.execute(1, 1, 1)
        driver.finish()
    }

    @Test
    fun `buffers of structs are copied`() {
        val fmt = shaderStorageFormat {
            primitive("time", BufferPrimitiveType.FLOAT32)
            primitive("vertex", BufferPrimitiveType.VECTOR2_FLOAT32, 3)
            struct("Particle", "particles", 5) {
                primitive("age", BufferPrimitiveType.FLOAT32)
                primitive("pos", BufferPrimitiveType.VECTOR3_FLOAT32)
            }
        }
        val source = shaderStorageBuffer(fmt)
        val target = shaderStorageBuffer(fmt)
        source.put {
            write(3.0f)
            repeat(3) { write(Vector2(1.1, 1.2)) }
            repeat(5) {
                write(1.0f)
                write(Vector3(2.1, 2.2, 2.3))
            }
        }
        computeStyle {
            computeTransform = """
                b_output.time = b_input.time;
                b_output.vertex = b_input.vertex;
                b_output.particles = b_input.particles;
            """.trimIndent()
            buffer("input", source)
            buffer("output", target)
        }.execute(1, 1, 1)
        val eps = 1E-6
        target.shadow.download()
        target.shadow.reader().apply {
            rewind()
            assertTrue(readFloat() in 3.0 - eps..3.0 + eps)
            repeat(3) {
                val x = readVector2()
                assertTrue(x.x in 1.1 - eps..1.1 + eps && x.y in 1.2 - eps..1.2 + eps)
            }
            repeat(5) {
                assertTrue(readFloat() in 1.0 - eps..1.0 + eps)
                val v3 = readVector3()
                assertTrue(v3.x in 2.1 - eps..2.1 + eps && v3.y in 2.2 - eps..2.2 + eps && v3.z in 2.3 - eps..2.3 + eps)
            }
        }
    }
}
