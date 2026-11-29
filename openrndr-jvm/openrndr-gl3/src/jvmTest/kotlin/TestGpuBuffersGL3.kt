import org.openrndr.color.ColorRGBa
import org.openrndr.draw.*
import org.openrndr.internal.Driver
import org.openrndr.internal.gl3.DriverVersionGL
import org.openrndr.internal.gl3.glVersion
import org.openrndr.math.Vector3
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Bulk reads and writes of shader storage buffers, copies between buffers on the GPU, vertex buffers bound to compute
 * styles, memory barriers and GPU timers
 */
class TestGpuBuffersGL3 : AbstractApplicationTestFixture() {
    private val compute get() = Driver.glVersion.isAtLeast(DriverVersionGL.GL_VERSION_4_3, DriverVersionGL.GLES_VERSION_3_1)

    private fun floats(count: Int) = shaderStorageBuffer(shaderStorageFormat {
        primitive("values", BufferPrimitiveType.FLOAT32, count)
    })

    @Test
    fun `shader storage buffers read and write float and int arrays`() {
        if (!compute) return
        val buffer = floats(8)
        buffer.write(FloatArray(8) { it * 0.5f })
        val floats = FloatArray(3)
        buffer.read(floats, byteOffset = 8)
        assertContentEquals(floatArrayOf(1.0f, 1.5f, 2.0f), floats)

        buffer.write(intArrayOf(7, 8), byteOffset = 4)
        val ints = IntArray(2)
        buffer.read(ints, byteOffset = 4)
        assertContentEquals(intArrayOf(7, 8), ints)

        assertFailsWith<IllegalArgumentException> { buffer.read(FloatArray(4), byteOffset = 24) }
        buffer.destroy()
    }

    @Test
    fun `shader storage buffers are cleared`() {
        if (!compute) return
        // larger than the chunks that are uploaded on GLES
        val count = 20_000
        val buffer = floats(count)
        buffer.write(FloatArray(count) { 1.0f })
        buffer.clear()
        val result = FloatArray(count)
        buffer.read(result)
        assertTrue(result.all { it == 0.0f })
        buffer.destroy()
    }

    @Test
    fun `shader storage buffers are copied on the GPU`() {
        if (!compute) return
        val source = floats(4)
        val target = floats(4)
        source.write(floatArrayOf(1.0f, 2.0f, 3.0f, 4.0f))
        target.write(FloatArray(4))
        source.copyTo(target, sourceOffset = 4, targetOffset = 8, sizeInBytes = 8)
        val result = FloatArray(4)
        target.read(result)
        assertContentEquals(floatArrayOf(0.0f, 0.0f, 2.0f, 3.0f), result)
        assertFailsWith<IllegalArgumentException> { source.copyTo(target, targetOffset = 4) }
        source.destroy()
        target.destroy()
    }

    @Test
    fun `vertex buffers are copied on the GPU`() {
        val format = vertexFormat { position(3) }
        val source = vertexBuffer(format, 2)
        val target = vertexBuffer(format, 3)
        source.put { write(Vector3(1.0, 2.0, 3.0)); write(Vector3(4.0, 5.0, 6.0)) }
        target.put { repeat(3) { write(Vector3.ZERO) } }
        source.copyTo(target, targetOffset = format.size)
        target.shadow.download()
        val reader = target.shadow.reader()
        reader.rewind()
        val vertices = List(3) { reader.readVector3() }
        assertEquals(listOf(Vector3.ZERO, Vector3(1.0, 2.0, 3.0), Vector3(4.0, 5.0, 6.0)), vertices)
        source.destroy()
        target.destroy()
    }

    @Test
    fun `compute styles write to vertex buffers and wait for the barriers they are given`() {
        if (!compute) return
        val format = vertexFormat(BufferAlignment.STD430) { position(3) }
        val vertices = vertexBuffer(format, 4)
        val counts = floats(4)
        counts.write(FloatArray(4))
        val write = computeStyle {
            workGroupSize = org.openrndr.math.IntVector3(4, 1, 1)
            computeTransform = """
                uint i = gl_GlobalInvocationID.x;
                b_counts.values[i] = float(i) + 1.0;
            """.trimIndent()
            buffer("counts", counts)
        }
        val scale = computeStyle {
            workGroupSize = org.openrndr.math.IntVector3(4, 1, 1)
            computeTransform = """
                uint i = gl_GlobalInvocationID.x;
                b_vertices.vertex[i].position = vec3(b_counts.values[i], 2.0 * b_counts.values[i], 0.0);
            """.trimIndent()
            buffer("counts", counts)
            buffer("vertices", vertices)
        }
        // the second dispatch reads what the first wrote, the read back waits for the second
        write.execute(1, 1, 1, setOf(MemoryBarrier.SHADER_STORAGE))
        scale.execute(1, 1, 1, MemoryBarrier.NONE)
        Driver.instance.memoryBarrier(setOf(MemoryBarrier.BUFFER_UPDATE))

        vertices.shadow.download()
        val reader = vertices.shadow.reader()
        reader.rewind()
        for (i in 0 until 4) {
            assertEquals(Vector3(i + 1.0, 2.0 * (i + 1.0), 0.0), reader.readVector3(), "vertex $i")
            // the padding of the std430 layout
            reader.readFloat()
        }
        vertices.destroy()
        counts.destroy()
    }

    @Test
    fun `gpu timers measure without nesting`() {
        val timer = gpuTimer()
        val other = gpuTimer()
        if (!timer.isSupported) return
        val target = renderTarget(256, 256, 1.0) { colorBuffer() }
        timer.time {
            program.drawer.isolatedWithTarget(target) {
                clear(ColorRGBa.BLACK)
                repeat(100) { circle(128.0, 128.0, 100.0) }
            }
            assertFailsWith<IllegalStateException> { other.begin() }
        }
        Driver.instance.finish()
        val elapsed = timer.elapsedNanoseconds
        assertNotNull(elapsed, "the measurement is available after finish")
        assertTrue(elapsed > 0, "elapsed was $elapsed")
        timer.destroy()
        other.destroy()
        target.destroy()
    }
}
