import org.openrndr.color.ColorRGBa
import org.openrndr.draw.*
import org.openrndr.internal.Driver
import org.openrndr.internal.vulkan.DriverVulkan
import org.openrndr.internal.vulkan.VertexBufferVulkan
import org.openrndr.math.IntVector3
import org.openrndr.math.Vector3
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Vertex and index buffers as storage buffers on the Vulkan driver: compute styles write them and draws use what they
 * wrote, the cases of TestVertexBufferToSSBO and TestGpuBuffersGL3
 */
class TestVertexBufferStorageVulkan {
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

    private val std430 = vertexFormat(BufferAlignment.STD430) { position(3); normal(3) }

    @Test
    fun `vertex buffers are copied in compute styles through their views`() {
        val vb0 = vertexBuffer(std430, 10)
        val vb1 = vertexBuffer(std430, 10)
        val ssbo = vb0.shaderStorageBufferView()
        // written after the view was made, the GPU owns the buffer then
        val shadow0 = vb0.shadow
        val w = shadow0.writer()
        w.rewind()
        w.write(Vector3(1.0, 2.0, 3.0))
        w.write(Vector3(4.0, 5.0, 6.0))
        shadow0.upload()

        computeStyle {
            computeTransform = "b_output_vertices.vertex[0] = b_input_vertices.vertex[0];"
            buffer("input_vertices", ssbo)
            buffer("output_vertices", vb1.shaderStorageBufferView())
        }.execute(1, 1, 1)
        vb1.shadow.download()
        val r = vb1.shadow.reader()
        r.rewind()
        assertEquals(Vector3(1.0, 2.0, 3.0), r.readVector3())
        assertEquals(Vector3(4.0, 5.0, 6.0), r.readVector3())
    }

    @Test
    fun `vertex buffers are copied`() {
        // a std430 format, its storage buffer view makes the GPU own the source
        val format = vertexFormat(BufferAlignment.STD430) { position(3) }
        // a buffer the CPU owns is copied through its copy on the CPU, one the GPU owns on the GPU
        for (gpu in listOf(false, true)) {
            val source = vertexBuffer(format, 2)
            val target = vertexBuffer(format, 3)
            source.put { write(Vector3(1.0, 2.0, 3.0)); write(Vector3(4.0, 5.0, 6.0)) }
            target.put { repeat(3) { write(Vector3.ZERO) } }
            if (gpu) source.shaderStorageBufferView()
            source.copyTo(target, targetOffset = format.size)
            target.shadow.download()
            val reader = target.shadow.reader()
            reader.rewind()
            val vertices = List(3) { reader.readVector3() }
            assertEquals(listOf(Vector3.ZERO, Vector3(1.0, 2.0, 3.0), Vector3(4.0, 5.0, 6.0)), vertices, "gpu $gpu")
            assertEquals(gpu, (target as VertexBufferVulkan).memory.gpuOwned)
        }
    }

    @Test
    fun `compute styles write vertex buffers that are read back`() {
        val format = vertexFormat(BufferAlignment.STD430) { position(3) }
        val vertices = vertexBuffer(format, 4)
        val counts = shaderStorageBuffer(shaderStorageFormat { primitive("values", BufferPrimitiveType.FLOAT32, 4) })
        counts.write(FloatArray(4))
        val write = computeStyle {
            workGroupSize = IntVector3(4, 1, 1)
            computeTransform = "uint i = gl_GlobalInvocationID.x; b_counts.values[i] = float(i) + 1.0;"
            buffer("counts", counts)
        }
        val scale = computeStyle {
            workGroupSize = IntVector3(4, 1, 1)
            computeTransform = """
                uint i = gl_GlobalInvocationID.x;
                b_vertices.vertex[i].position = vec3(b_counts.values[i], 2.0 * b_counts.values[i], 0.0);
            """.trimIndent()
            buffer("counts", counts)
            buffer("vertices", vertices)
        }
        write.execute(1, 1, 1)
        scale.execute(1, 1, 1)
        vertices.shadow.download()
        val reader = vertices.shadow.reader()
        reader.rewind()
        for (i in 0 until 4) {
            assertEquals(Vector3(i + 1.0, 2.0 * (i + 1.0), 0.0), reader.readVector3(), "vertex $i")
            reader.readFloat()
        }
    }

    @Test
    fun `draws use the vertices compute styles wrote`() {
        val format = vertexFormat(BufferAlignment.STD430) { position(3) }
        val vertices = vertexBuffer(format, 3)
        // a triangle over all of clip space, written by a compute style and not by the CPU
        computeStyle {
            computeTransform = """
                b_vertices.vertex[0].position = vec3(-1.0, -1.0, 0.0);
                b_vertices.vertex[1].position = vec3(3.0, -1.0, 0.0);
                b_vertices.vertex[2].position = vec3(-1.0, 3.0, 0.0);
            """.trimIndent()
            buffer("vertices", vertices)
        }.execute(1, 1, 1)

        val shader = Shader.createFromCode(
            vsCode = "#version 450\nin vec3 a_position;\nvoid main() { gl_Position = vec4(a_position, 1.0); }",
            fsCode = "#version 450\nout vec4 o_color;\nvoid main() { o_color = vec4(1.0, 0.0, 1.0, 1.0); }",
            name = "computed-vertices"
        )
        val target = renderTarget(8, 8, 1.0) { colorBuffer(type = ColorType.UINT8) }
        target.bind()
        driver.clear(ColorRGBa.BLACK)
        driver.setState(DrawStyle(blendMode = BlendMode.REPLACE))
        driver.drawVertexBuffer(shader, listOf(vertices), DrawPrimitive.TRIANGLES, 0, 3)
        target.unbind()
        val data = ByteBuffer.allocateDirect(8 * 8 * 4)
        target.colorBuffer(0).read(data, ColorFormat.RGBa, ColorType.UINT8)
        assertEquals(listOf(255, 0, 255, 255), List(4) { data.get((4 * 8 + 4) * 4 + it).toInt() and 0xff })
    }

    @Test
    fun `fans of indices compute styles wrote are drawn`() {
        val indices = indexBuffer(4, IndexType.INT32)
        computeStyle {
            computeTransform = "for (int i = 0; i < 4; i++) b_indices.indices[i] = i;"
            buffer("indices", indices)
        }.execute(1, 1, 1)
        val corners = vertexBuffer(vertexFormat { position(3) }, 4).apply {
            put {
                write(Vector3(-1.0, -1.0, 0.0)); write(Vector3(1.0, -1.0, 0.0))
                write(Vector3(1.0, 1.0, 0.0)); write(Vector3(-1.0, 1.0, 0.0))
            }
        }
        val shader = Shader.createFromCode(
            vsCode = "#version 450\nin vec3 a_position;\nvoid main() { gl_Position = vec4(a_position, 1.0); }",
            fsCode = "#version 450\nout vec4 o_color;\nvoid main() { o_color = vec4(0.0, 1.0, 0.0, 1.0); }",
            name = "computed-indices"
        )
        val target = renderTarget(8, 8, 1.0) { colorBuffer(type = ColorType.UINT8) }
        target.bind()
        driver.clear(ColorRGBa.BLACK)
        driver.setState(DrawStyle(blendMode = BlendMode.REPLACE))
        driver.drawIndexedVertexBuffer(shader, indices, listOf(corners), DrawPrimitive.TRIANGLE_FAN, 0, 4)
        target.unbind()
        val data = ByteBuffer.allocateDirect(8 * 8 * 4).order(ByteOrder.nativeOrder())
        target.colorBuffer(0).read(data, ColorFormat.RGBa, ColorType.UINT8)
        assertEquals(listOf(0, 255, 0, 255), List(4) { data.get((1 * 8 + 6) * 4 + it).toInt() and 0xff })
    }

    @Test
    fun `buffers bound to blocks the program doesn't use stay owned by the CPU`() {
        val vertices = vertexBuffer(vertexFormat(BufferAlignment.STD430) { position(3) }, 4)
        val shader = ComputeShader.fromCode(
            "#version 450\nlayout(local_size_x = 1) in;\nvoid main() { }", "unused"
        )
        shader.buffer("B_vertices", vertices)
        assertFalse((vertices as VertexBufferVulkan).memory.gpuOwned)
        vertices.shaderStorageBufferView()
        assertTrue(vertices.memory.gpuOwned)
    }
}
