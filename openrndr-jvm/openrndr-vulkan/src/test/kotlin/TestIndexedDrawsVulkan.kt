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
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Indexed and instanced indexed draws, with 16 and 32 bit indices and offsets in bytes as in the OpenGL driver
 */
class TestIndexedDrawsVulkan {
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
            vsCode = """
                #version 450
                in vec3 a_position;
                in vec3 i_offset;
                void main() { gl_Position = vec4(a_position + i_offset, 1.0); }
            """.trimIndent(),
            fsCode = """
                #version 450
                out vec4 o_color;
                void main() { o_color = vec4(1.0, 0.0, 0.0, 1.0); }
            """.trimIndent(),
            name = "indexed"
        )
    }

    /** the corners of the left and the right half of clip space */
    private val corners by lazy {
        vertexBuffer(vertexFormat { position(3) }, 8).apply {
            put {
                for (x in listOf(-1.0, 0.0)) {
                    write(Vector3(x, -1.0, 0.0)); write(Vector3(x + 1.0, -1.0, 0.0))
                    write(Vector3(x + 1.0, 1.0, 0.0)); write(Vector3(x, 1.0, 0.0))
                }
            }
        }
    }

    private fun offsets(vararg offsets: Vector3) =
        vertexBuffer(vertexFormat { attribute("offset", VertexElementType.VECTOR3_FLOAT32) }, offsets.size).apply {
            put { offsets.forEach { write(it) } }
        }

    private val noOffset by lazy { offsets(Vector3.ZERO) }

    /** the indices of the quads of the left and the right half, 6 each */
    private val quadIndices = intArrayOf(0, 1, 2, 0, 2, 3, 4, 5, 6, 4, 6, 7)

    private fun indices(type: IndexType, values: IntArray = quadIndices) = indexBuffer(values.size, type).apply {
        val data = ByteBuffer.allocateDirect(values.size * type.sizeInBytes).order(ByteOrder.nativeOrder())
        values.forEach { if (type == IndexType.INT16) data.putShort(it.toShort()) else data.putInt(it) }
        data.flip()
        write(data)
    }

    private fun target() = renderTarget(size, size, 1.0) { colorBuffer(type = ColorType.FLOAT32) }.also {
        it.bind(); driver.clear(ColorRGBa.BLACK); it.unbind()
    }

    private fun drawIndexed(target: RenderTarget, indexBuffer: IndexBuffer, offsetInBytes: Int, count: Int) {
        target.bind()
        driver.setState(DrawStyle())
        driver.drawIndexedInstances(shader, indexBuffer, listOf(corners), listOf(noOffset), DrawPrimitive.TRIANGLES, offsetInBytes, count, 0, 1)
        target.unbind()
    }

    /** is the pixel at the middle of the left and of the right half red? */
    private fun halves(target: RenderTarget): Pair<Boolean, Boolean> {
        val data = ByteBuffer.allocateDirect(size * size * 16).order(ByteOrder.nativeOrder())
        target.colorBuffer(0).read(data, ColorFormat.RGBa, ColorType.FLOAT32)
        fun red(x: Int) = abs(data.getFloat((size / 2 * size + x) * 16) - 1.0f) < 1E-3
        return red(size / 4) to red(size * 3 / 4)
    }

    @Test
    fun `16 and 32 bit indices draw`() {
        for (type in IndexType.entries) {
            val target = target()
            drawIndexed(target, indices(type), 0, 12)
            assertTrue(halves(target) == (true to true), "$type: ${halves(target)}")
        }
    }

    @Test
    fun `index offsets are in bytes`() {
        for (type in IndexType.entries) {
            val target = target()
            drawIndexed(target, indices(type), 6 * type.sizeInBytes, 6)
            assertTrue(halves(target) == (false to true), "$type: ${halves(target)}")
        }
    }

    @Test
    fun `instances of an indexed draw are drawn from the instance offset`() {
        val left = indices(IndexType.INT16, quadIndices.copyOf(6))
        val instances = offsets(Vector3.ZERO, Vector3(1.0, 0.0, 0.0))
        val both = target()
        both.bind()
        driver.setState(DrawStyle())
        driver.drawIndexedInstances(shader, left, listOf(corners), listOf(instances), DrawPrimitive.TRIANGLES, 0, 6, 0, 2)
        both.unbind()
        assertTrue(halves(both) == (true to true), "two instances: ${halves(both)}")

        val second = target()
        second.bind()
        driver.drawIndexedInstances(shader, left, listOf(corners), listOf(instances), DrawPrimitive.TRIANGLES, 0, 6, 1, 1)
        second.unbind()
        assertTrue(halves(second) == (false to true), "the second instance: ${halves(second)}")
    }

    @Test
    fun `draws keep the indices they were given`() {
        val target = target()
        val indexBuffer = indices(IndexType.INT32, quadIndices.copyOf(6))
        drawIndexed(target, indexBuffer, 0, 6)
        val data = ByteBuffer.allocateDirect(6 * 4).order(ByteOrder.nativeOrder())
        quadIndices.copyOfRange(6, 12).forEach { data.putInt(it) }
        data.flip()
        indexBuffer.write(data)
        drawIndexed(target, indexBuffer, 0, 6)
        assertTrue(halves(target) == (true to true), "${halves(target)}")
    }

    @Test
    fun `offsets that are not a multiple of the index size fail`() {
        val target = target()
        assertFailsWith<IllegalArgumentException> { drawIndexed(target, indices(IndexType.INT32), 2, 6) }
        target.unbind()
    }
}
