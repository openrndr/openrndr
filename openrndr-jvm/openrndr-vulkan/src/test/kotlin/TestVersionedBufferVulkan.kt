import org.openrndr.color.ColorRGBa
import org.openrndr.draw.*
import org.openrndr.internal.Driver
import org.openrndr.internal.vulkan.ByteRanges
import org.openrndr.internal.vulkan.DriverVulkan
import org.openrndr.internal.vulkan.VertexBufferVulkan
import org.openrndr.math.Vector3
import java.nio.ByteBuffer
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Writing a buffer that recorded draws use moves it to fresh memory instead of waiting for the GPU, the draws keep
 * what they were given and the fresh memory is filled from the copy on the CPU where draws read it
 */
class TestVersionedBufferVulkan {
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

    private val shader by lazy {
        Shader.createFromCode(
            vsCode = "#version 450\nin vec3 a_position;\nvoid main() { gl_Position = vec4(a_position, 1.0); }",
            fsCode = "#version 450\nout vec4 o_color;\nvoid main() { o_color = vec4(1.0, 0.0, 0.0, 1.0); }",
            name = "versioned"
        )
    }

    private fun target() = renderTarget(size, size, 1.0) { colorBuffer(type = ColorType.UINT8) }.also {
        it.bind(); driver.clear(ColorRGBa.BLACK); it.unbind()
    }

    /** a quad over the columns of pixels from [x0] until [x1] */
    private fun BufferWriter.quad(x0: Int, x1: Int) {
        val a = x0 * 2.0 / size - 1.0
        val b = x1 * 2.0 / size - 1.0
        write(Vector3(a, -1.0, 0.0)); write(Vector3(b, -1.0, 0.0)); write(Vector3(b, 1.0, 0.0))
        write(Vector3(a, -1.0, 0.0)); write(Vector3(b, 1.0, 0.0)); write(Vector3(a, 1.0, 0.0))
    }

    /** the vertices of [quad] as bytes */
    private fun quadBytes(x0: Int, x1: Int): ByteBuffer {
        val a = (x0 * 2.0 / size - 1.0).toFloat()
        val b = (x1 * 2.0 / size - 1.0).toFloat()
        val bytes = ByteBuffer.allocateDirect(6 * 12).order(java.nio.ByteOrder.nativeOrder())
        for ((x, y) in listOf(a to -1f, b to -1f, b to 1f, a to -1f, b to 1f, a to 1f)) bytes.putFloat(x).putFloat(y).putFloat(0f)
        return bytes.flip()
    }

    private fun drawn(target: RenderTarget): List<Boolean> {
        val data = ByteBuffer.allocateDirect(size * size * 4)
        target.colorBuffer(0).read(data, ColorFormat.RGBa, ColorType.UINT8)
        return List(size) { x -> (data.get((size / 2 * size + x) * 4).toInt() and 0xff) == 255 }
    }

    @Test
    fun `draws of a buffer that is rewritten for each draw don't wait for the GPU`() {
        val target = target()
        val buffer = vertexBuffer(vertexFormat { position(3) }, 6)
        val submission = driver.recorder.submission
        target.bind()
        driver.setState(DrawStyle())
        // a column per draw, all from the same buffer
        for (column in 0 until size step 2) {
            buffer.put { quad(column, column + 1) }
            driver.drawVertexBuffer(shader, listOf(buffer), DrawPrimitive.TRIANGLES, 0, 6)
        }
        target.unbind()
        assertEquals(submission, driver.recorder.submission, "no flushes while drawing")
        assertEquals(size / 2 - 1, (buffer as VertexBufferVulkan).memory.moves)
        assertEquals(List(size) { it % 2 == 0 }, drawn(target))
    }

    @Test
    fun `fresh memory is filled from the copy on the CPU where draws read it`() {
        val target = target()
        val buffer = vertexBuffer(vertexFormat { position(3) }, 12)
        buffer.put { quad(0, 8); quad(24, 32) }
        target.bind()
        driver.setState(DrawStyle())
        driver.drawVertexBuffer(shader, listOf(buffer), DrawPrimitive.TRIANGLES, 0, 6)
        // only the second quad is rewritten, the draw of both reads the first from the copy on the CPU
        val second = ByteBuffer.allocateDirect(6 * 12).order(java.nio.ByteOrder.nativeOrder())
        for (v in listOf(12.0 to -1.0, 20.0 to -1.0, 20.0 to 1.0, 12.0 to -1.0, 20.0 to 1.0, 12.0 to 1.0)) {
            second.putFloat((v.first * 2.0 / size - 1.0).toFloat()).putFloat(v.second.toFloat()).putFloat(0f)
        }
        second.flip()
        buffer.write(second, 6 * 12)
        driver.drawVertexBuffer(shader, listOf(buffer), DrawPrimitive.TRIANGLES, 0, 12)
        target.unbind()
        assertEquals(1, (buffer as VertexBufferVulkan).memory.moves)
        assertEquals(List(size) { it < 8 || it in 12 until 20 }, drawn(target))
    }

    @Test
    fun `moving more memory than the budget flushes`() {
        val target = target()
        // 6 million vertices of 12 bytes, 72 MB, the budget of 256 MB holds three moves
        val buffer = vertexBuffer(vertexFormat { position(3) }, 6_000_000)
        val submission = driver.recorder.submission
        target.bind()
        driver.setState(DrawStyle())
        // written and drawn at its end: the head of a buffer that is written at its start takes stream memory
        val last = buffer.vertexCount - 6
        for (column in 0 until 8) {
            buffer.write(quadBytes(column * 4, column * 4 + 2), last * 12)
            driver.drawVertexBuffer(shader, listOf(buffer), DrawPrimitive.TRIANGLES, last, 6)
        }
        target.unbind()
        assertTrue(driver.recorder.submission > submission, "flushed")
        assertEquals(List(size) { it % 4 < 2 }, drawn(target))
    }

    @Test
    fun `large buffers that are rewritten from their start for each draw take stream memory for what is written`() {
        val target = target()
        // as the buffer for large shapes of the Drawer: 72 MB of which each draw writes and reads the first vertices
        val buffer = vertexBuffer(vertexFormat { position(3) }, 6_000_000)
        val submission = driver.recorder.submission
        target.bind()
        driver.setState(DrawStyle())
        for (column in 0 until size step 2) {
            buffer.put { quad(column, column + 1) }
            driver.drawVertexBuffer(shader, listOf(buffer), DrawPrimitive.TRIANGLES, 0, 6)
        }
        target.unbind()
        assertEquals(submission, driver.recorder.submission, "no flushes while drawing")
        val memory = (buffer as VertexBufferVulkan).memory
        assertEquals(size / 2 - 1, memory.moves)
        assertEquals(0, memory.ownMoves, "no new memory of its own")
        assertEquals(List(size) { it % 2 == 0 }, drawn(target))
    }

    @Test
    fun `a draw that reads beyond the head that was written reads the rest from the copy on the CPU`() {
        val target = target()
        val buffer = vertexBuffer(vertexFormat { position(3) }, 6_000_000)
        buffer.put { quad(0, 8); quad(24, 32) }
        target.bind()
        driver.setState(DrawStyle())
        driver.drawVertexBuffer(shader, listOf(buffer), DrawPrimitive.TRIANGLES, 6, 6)
        // only the first quad is rewritten, to stream memory for the first quad, the draw of both needs more of it
        buffer.write(quadBytes(12, 20), 0)
        driver.drawVertexBuffer(shader, listOf(buffer), DrawPrimitive.TRIANGLES, 0, 12)
        target.unbind()
        assertEquals(0, (buffer as VertexBufferVulkan).memory.ownMoves, "no new memory of its own")
        assertEquals(List(size) { it in 12 until 20 || it >= 24 }, drawn(target))
    }

    @Test
    fun `large buffers that draws read as a whole move within the budget`() {
        val target = target()
        val buffer = vertexBuffer(vertexFormat { position(3) }, 6_000_000)
        val indices = indexBuffer(6, IndexType.INT16)
        indices.write(ByteBuffer.allocateDirect(12).order(java.nio.ByteOrder.nativeOrder()).apply { repeat(6) { putShort(it.toShort()) } }.flip())
        // the buffer was written up to its end, indexed draws may read all of it
        buffer.write(quadBytes(0, 0), (buffer.vertexCount - 6) * 12)
        val submission = driver.recorder.submission
        target.bind()
        driver.setState(DrawStyle())
        // indexed draws read all of the buffer, the head that the second write streamed doesn't serve them: after
        // that the buffer moves as a whole when it is written, and flushes beyond the budget
        for (column in 0 until 8) {
            buffer.put { quad(column * 4, column * 4 + 2) }
            driver.drawIndexedVertexBuffer(shader, indices, listOf(buffer), DrawPrimitive.TRIANGLES, 0, 6)
        }
        target.unbind()
        assertTrue(driver.recorder.submission > submission, "flushed")
        assertEquals(List(size) { it % 4 < 2 }, drawn(target))
    }

    @Test
    fun `indexed draws of a large buffer that was only written at its start read what was written`() {
        val target = target()
        val buffer = vertexBuffer(vertexFormat { position(3) }, 6_000_000)
        val indices = indexBuffer(6, IndexType.INT16)
        indices.write(ByteBuffer.allocateDirect(12).order(java.nio.ByteOrder.nativeOrder()).apply { repeat(6) { putShort(it.toShort()) } }.flip())
        val submission = driver.recorder.submission
        target.bind()
        driver.setState(DrawStyle())
        // nothing was written beyond the quad, the draws don't need the rest of the buffer: it stays in stream memory
        for (column in 0 until size step 2) {
            buffer.put { quad(column, column + 1) }
            driver.drawIndexedVertexBuffer(shader, indices, listOf(buffer), DrawPrimitive.TRIANGLES, 0, 6)
        }
        target.unbind()
        assertEquals(submission, driver.recorder.submission, "no flushes while drawing")
        assertEquals(0, (buffer as VertexBufferVulkan).memory.ownMoves, "no new memory of its own")
        assertEquals(List(size) { it % 2 == 0 }, drawn(target))
    }

    @Test
    fun `byte ranges merge and report what is missing`() {
        val ranges = ByteRanges()
        ranges.add(10, 20)
        ranges.add(30, 40)
        assertEquals(listOf(0L to 10L, 20L to 30L, 40L to 50L), ranges.missing(0, 50))
        ranges.add(15, 35)
        assertEquals(listOf(0L to 10L, 40L to 50L), ranges.missing(0, 50))
        assertEquals(emptyList(), ranges.missing(12, 38))
        ranges.add(40, 45)
        assertEquals(listOf(45L to 50L), ranges.missing(20, 50))
        ranges.clear()
        assertEquals(listOf(5L to 6L), ranges.missing(5, 6))
    }
}
