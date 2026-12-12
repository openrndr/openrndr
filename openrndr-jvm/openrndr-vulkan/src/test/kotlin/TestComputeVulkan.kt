import org.openrndr.color.ColorRGBa
import org.openrndr.draw.*
import org.openrndr.internal.Driver
import org.openrndr.internal.vulkan.DriverVulkan
import org.openrndr.math.Vector3
import java.nio.ByteBuffer
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/**
 * Compute shaders and compute styles on the Vulkan driver: storage buffers bound by name, uniforms and textures,
 * dispatches ordered after the work before them and before the work after them, the cases of TestBufferBindingsGL3
 */
class TestComputeVulkan {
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

    private fun ints(count: Int) = shaderStorageBuffer(shaderStorageFormat {
        primitive("values", BufferPrimitiveType.INT32, count)
    })

    private fun read(buffer: ShaderStorageBuffer, count: Int) = IntArray(count).also { buffer.read(it) }

    @Test
    fun `a compute shader from code writes a buffer with a uniform`() {
        val shader = ComputeShader.fromCode(
            """
            #version 450
            layout(local_size_x = 4) in;
            layout(std430) buffer B_values { int values[]; } b_values;
            uniform int p_add;
            void main() { b_values.values[gl_GlobalInvocationID.x] += p_add + int(gl_GlobalInvocationID.x); }
            """.trimIndent(), "add"
        )
        val buffer = ints(8)
        buffer.write(IntArray(8) { 10 })
        shader.buffer("B_values", buffer)
        shader.uniform("p_add", 5)
        shader.execute(2, 1, 1)
        assertContentEquals(IntArray(8) { 15 + it }, read(buffer, 8))
    }

    @Test
    fun `an empty compute style runs`() {
        computeStyle { computeTransform = "" }.execute(1, 1, 1)
        driver.finish()
    }

    @Test
    fun `dispatches see what the dispatches before them wrote`() {
        val buffer = ints(64)
        buffer.write(IntArray(64))
        val increment = computeStyle {
            computeTransform = "uint i = gl_GlobalInvocationID.x; b_values.values[i] = b_values.values[i] * 2 + 1;"
            buffer("values", buffer)
        }
        // nothing waits in between, each dispatch reads what the one before wrote
        repeat(5) { increment.execute(64, 1, 1) }
        assertContentEquals(IntArray(64) { 31 }, read(buffer, 64))
    }

    @Test
    fun `buffers swapped between runs are bound`() {
        val a = ints(4)
        val b = ints(4)
        a.write(intArrayOf(1, 2, 3, 4))
        b.write(IntArray(4))
        val style = computeStyle {
            computeTransform = "uint i = gl_GlobalInvocationID.x; b_target.values[i] = b_source.values[i] + 1;"
            buffer("source", a)
            buffer("target", b)
        }
        style.execute(4, 1, 1)
        assertContentEquals(intArrayOf(2, 3, 4, 5), read(b, 4))

        style.buffer("source", b)
        style.buffer("target", a)
        style.execute(4, 1, 1)
        assertContentEquals(intArrayOf(3, 4, 5, 6), read(a, 4))
    }

    @Test
    fun `a buffer that replaces a destroyed buffer is bound`() {
        val source = ints(4)
        source.write(intArrayOf(5, 6, 7, 8))
        var target = ints(4)
        val style = computeStyle {
            computeTransform = "uint i = gl_GlobalInvocationID.x; b_target.values[i] = b_source.values[i];"
            buffer("source", source)
            buffer("target", target)
        }
        style.execute(4, 1, 1)
        repeat(3) {
            target.destroy()
            target = ints(4)
            target.write(IntArray(4))
            style.buffer("target", target)
            style.execute(4, 1, 1)
            assertContentEquals(intArrayOf(5, 6, 7, 8), read(target, 4))
        }
    }

    @Test
    fun `styles that share a program bind their own buffers`() {
        val a = ints(4)
        val b = ints(4)
        a.write(IntArray(4))
        b.write(IntArray(4))
        val increment = { buffer: ShaderStorageBuffer ->
            computeStyle {
                computeTransform = "uint i = gl_GlobalInvocationID.x; b_values.values[i] += 1;"
                buffer("values", buffer)
            }
        }
        val sa = increment(a)
        val sb = increment(b)
        repeat(3) {
            sa.execute(4, 1, 1)
            sb.execute(4, 1, 1)
            sb.execute(4, 1, 1)
        }
        assertContentEquals(intArrayOf(3, 3, 3, 3), read(a, 4))
        assertContentEquals(intArrayOf(6, 6, 6, 6), read(b, 4))
    }

    @Test
    fun `compute styles read parameters and textures`() {
        val texture = colorBuffer(4, 4, type = ColorType.FLOAT32).apply { fill(ColorRGBa(0.25, 0.5, 0.75, 1.0)) }
        val result = shaderStorageBuffer(shaderStorageFormat { primitive("values", BufferPrimitiveType.FLOAT32, 4) })
        computeStyle {
            computeTransform = """
                vec4 c = texelFetch(p_texture, ivec2(1, 2), 0);
                b_result.values[0] = c.r; b_result.values[1] = c.g; b_result.values[2] = c.b; b_result.values[3] = p_scale;
            """.trimIndent()
            parameter("texture", texture)
            parameter("scale", 3.0)
            buffer("result", result)
        }.execute(1, 1, 1)
        val values = FloatArray(4).also { result.read(it) }
        assertContentEquals(floatArrayOf(0.25f, 0.5f, 0.75f, 3.0f), values)
    }

    @Test
    fun `draws read what compute styles wrote`() {
        // a compute style writes the color a fragment shader reads from the buffer, a single vec4 is not an array
        val colors = shaderStorageBuffer(shaderStorageFormat { primitive("color", BufferPrimitiveType.VECTOR4_FLOAT32, 1) })
        computeStyle {
            computeTransform = "b_colors.color = vec4(0.0, 1.0, 0.0, 1.0);"
            buffer("colors", colors)
        }.execute(1, 1, 1)

        val shader = Shader.createFromCode(
            vsCode = "#version 450\nin vec3 a_position;\nvoid main() { gl_Position = vec4(a_position, 1.0); }",
            fsCode = "#version 450\nlayout(std430) buffer B_colors { vec4 color; } b_colors;\nout vec4 o_color;\nvoid main() { o_color = b_colors.color; }",
            name = "storage-color"
        )
        shader.buffer("B_colors", colors)
        val quad = vertexBuffer(vertexFormat { position(3) }, 3).apply {
            put { write(Vector3(-1.0, -1.0, 0.0)); write(Vector3(3.0, -1.0, 0.0)); write(Vector3(-1.0, 3.0, 0.0)) }
        }
        val target = renderTarget(8, 8, 1.0) { colorBuffer(type = ColorType.UINT8) }
        target.bind()
        driver.setState(DrawStyle(blendMode = BlendMode.REPLACE))
        driver.drawVertexBuffer(shader, listOf(quad), DrawPrimitive.TRIANGLES, 0, 3)
        target.unbind()
        val data = ByteBuffer.allocateDirect(8 * 8 * 4)
        target.colorBuffer(0).read(data, ColorFormat.RGBa, ColorType.UINT8)
        assertEquals(listOf(0, 255, 0, 255), List(4) { data.get(it).toInt() and 0xff })
    }
}
