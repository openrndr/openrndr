import org.openrndr.draw.*
import org.openrndr.internal.Driver
import org.openrndr.internal.gl3.DriverVersionGL
import org.openrndr.internal.gl3.glVersion
import kotlin.test.Test
import kotlin.test.assertContentEquals

/**
 * Buffers that are bound already are not bound again, the bindings must still follow the buffers of the styles
 */
class TestBufferBindingsGL3 : AbstractApplicationTestFixture() {
    private val compute get() = Driver.glVersion.isAtLeast(DriverVersionGL.GL_VERSION_4_3, DriverVersionGL.GLES_VERSION_3_1)

    private fun ints(count: Int) = shaderStorageBuffer(shaderStorageFormat {
        primitive("values", BufferPrimitiveType.INT32, count)
    })

    private fun read(buffer: ShaderStorageBuffer, count: Int) = IntArray(count).also { buffer.read(it) }

    @Test
    fun `buffers swapped between runs are bound`() {
        if (!compute) return
        val a = ints(4)
        val b = ints(4)
        a.write(intArrayOf(1, 2, 3, 4))
        b.write(IntArray(4))
        val style = computeStyle {
            computeTransform = "uint i = gl_GlobalInvocationID.x; b_target.values[i] = b_source.values[i] + 1;"
            buffer("source", a)
            buffer("target", b)
        }
        style.execute(4, 1, 1, setOf(MemoryBarrier.SHADER_STORAGE, MemoryBarrier.BUFFER_UPDATE))
        assertContentEquals(intArrayOf(2, 3, 4, 5), read(b, 4))

        style.buffer("source", b)
        style.buffer("target", a)
        style.execute(4, 1, 1, setOf(MemoryBarrier.SHADER_STORAGE, MemoryBarrier.BUFFER_UPDATE))
        assertContentEquals(intArrayOf(3, 4, 5, 6), read(a, 4))
        a.destroy()
        b.destroy()
    }

    @Test
    fun `a buffer that replaces a destroyed buffer is bound`() {
        if (!compute) return
        val source = ints(4)
        source.write(intArrayOf(5, 6, 7, 8))
        var target = ints(4)
        val style = computeStyle {
            computeTransform = "uint i = gl_GlobalInvocationID.x; b_target.values[i] = b_source.values[i];"
            buffer("source", source)
            buffer("target", target)
        }
        style.execute(4, 1, 1, setOf(MemoryBarrier.SHADER_STORAGE, MemoryBarrier.BUFFER_UPDATE))
        // the new buffer may get the name of the destroyed one
        repeat(3) {
            target.destroy()
            target = ints(4)
            target.write(IntArray(4))
            style.buffer("target", target)
            style.execute(4, 1, 1, setOf(MemoryBarrier.SHADER_STORAGE, MemoryBarrier.BUFFER_UPDATE))
            assertContentEquals(intArrayOf(5, 6, 7, 8), read(target, 4))
        }
        source.destroy()
        target.destroy()
    }

    @Test
    fun `styles that share binding points bind their own buffers`() {
        if (!compute) return
        val a = ints(4)
        val b = ints(4)
        val increment = { buffer: ShaderStorageBuffer ->
            computeStyle {
                computeTransform = "uint i = gl_GlobalInvocationID.x; b_values.values[i] += 1;"
                buffer("values", buffer)
            }
        }
        a.write(IntArray(4))
        b.write(IntArray(4))
        val sa = increment(a)
        val sb = increment(b)
        repeat(3) {
            sa.execute(4, 1, 1, setOf(MemoryBarrier.SHADER_STORAGE))
            sb.execute(4, 1, 1, setOf(MemoryBarrier.SHADER_STORAGE))
            sb.execute(4, 1, 1, setOf(MemoryBarrier.SHADER_STORAGE, MemoryBarrier.BUFFER_UPDATE))
        }
        assertContentEquals(intArrayOf(3, 3, 3, 3), read(a, 4))
        assertContentEquals(intArrayOf(6, 6, 6, 6), read(b, 4))
        a.destroy()
        b.destroy()
    }
}
