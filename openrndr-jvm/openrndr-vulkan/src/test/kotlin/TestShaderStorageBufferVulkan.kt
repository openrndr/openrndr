import org.openrndr.draw.BufferPrimitiveType
import org.openrndr.draw.computeStyle
import org.openrndr.draw.execute
import org.openrndr.draw.shaderStorageBuffer
import org.openrndr.draw.shaderStorageFormat
import org.openrndr.internal.Driver
import org.openrndr.internal.vulkan.DriverVulkan
import org.openrndr.math.Vector4
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Shader storage buffers on the Vulkan driver: written, read, cleared and copied in the order the work is recorded,
 * the cases of TestGpuBuffersGL3 and TestShaderStorageBufferGL43
 */
class TestShaderStorageBufferVulkan {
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

    private fun floats(count: Int) = shaderStorageBuffer(shaderStorageFormat {
        primitive("values", BufferPrimitiveType.FLOAT32, count)
    })

    @Test
    fun `float and int arrays are written and read`() {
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
        assertFailsWith<IllegalArgumentException> { buffer.write(FloatArray(4), byteOffset = 24) }
        buffer.destroy()
    }

    @Test
    fun `buffers are cleared`() {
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
    fun `buffers are copied on the GPU`() {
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
    fun `writes and copies happen in the order they were made`() {
        val source = floats(2)
        val target = floats(2)
        // nothing is waited for between these, the copy sees the first write and not the second
        source.write(floatArrayOf(1.0f, 2.0f))
        source.copyTo(target)
        source.write(floatArrayOf(3.0f, 4.0f))
        val copied = FloatArray(2)
        target.read(copied)
        val written = FloatArray(2)
        source.read(written)
        assertContentEquals(floatArrayOf(1.0f, 2.0f), copied)
        assertContentEquals(floatArrayOf(3.0f, 4.0f), written)
    }

    @Test
    fun `writes larger than the stream memory are staged in memory of their own`() {
        val count = 2_000_000
        val buffer = floats(count)
        buffer.write(FloatArray(count) { it.toFloat() })
        val tail = FloatArray(4)
        buffer.read(tail, byteOffset = (count - 4) * 4)
        assertContentEquals(FloatArray(4) { (count - 4 + it).toFloat() }, tail)
    }

    @Test
    fun `put writes the std430 layout of the format and the shadow reads it back`() {
        val format = shaderStorageFormat {
            primitive("radius", BufferPrimitiveType.FLOAT32, 3)
            primitive("centers", BufferPrimitiveType.VECTOR4_FLOAT32, 3)
        }
        val buffer = shaderStorageBuffer(format)
        buffer.put {
            for (i in 0 until 3) write(i + 0.5f)
            for (i in 0 until 3) write(Vector4(i.toDouble(), 1.0, 2.0, 3.0))
        }
        // std430: the floats take 12 bytes, the vectors start at 16
        val raw = FloatArray(format.size / 4)
        buffer.read(raw)
        assertEquals(0.5f, raw[0])
        assertEquals(2.5f, raw[2])
        assertContentEquals(floatArrayOf(2.0f, 1.0f, 2.0f, 3.0f), raw.copyOfRange(4 + 8, 4 + 12))

        buffer.shadow.download()
        val reader = buffer.shadow.reader()
        reader.rewind()
        assertEquals(0.5f, reader.readFloat())
        buffer.destroy()
    }

    /**
     * An array size of 1 declares an array of one element, so the shader of a buffer with a size known at run time
     * indexes it whatever the size; elements without an array size are not arrays.
     */
    @Test
    fun `an array size of 1 declares an array of one element`() {
        val buffer = shaderStorageBuffer(shaderStorageFormat {
            primitive("seen", BufferPrimitiveType.FLOAT32, 1)
            struct("Item", "items", 1) { primitive("value", BufferPrimitiveType.FLOAT32) }
            primitive("last", BufferPrimitiveType.FLOAT32)
        })
        computeStyle {
            computeTransform = """
                b_data.seen[0] = 7.0;
                b_data.items[0].value = 2.5;
                b_data.last = 3.0;
            """.trimIndent()
            buffer("data", buffer)
        }.execute(1, 1, 1)
        buffer.shadow.download()
        buffer.shadow.reader().apply {
            rewind()
            assertEquals(listOf(7.0f, 2.5f, 3.0f), List(3) { readFloat() })
        }
    }
}
