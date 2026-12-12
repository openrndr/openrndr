import org.openrndr.color.ColorRGBa
import org.openrndr.draw.*
import org.openrndr.internal.Driver
import org.openrndr.internal.vulkan.DriverVulkan
import org.openrndr.math.Vector3
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Triangle fans and line loops, which the driver draws as triangle lists and line strips of indices it makes
 */
class TestPrimitivesVulkan {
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
            name = "primitives"
        )
    }

    private fun vertices(vararg points: Vector3) = vertexBuffer(vertexFormat { position(3) }, points.size).apply {
        put { points.forEach { write(it) } }
    }

    /** the corners of the left and the right half of clip space, each in fan order */
    private val halves by lazy {
        vertices(
            Vector3(-1.0, -1.0, 0.0), Vector3(0.0, -1.0, 0.0), Vector3(0.0, 1.0, 0.0), Vector3(-1.0, 1.0, 0.0),
            Vector3(0.0, -1.0, 0.0), Vector3(1.0, -1.0, 0.0), Vector3(1.0, 1.0, 0.0), Vector3(0.0, 1.0, 0.0)
        )
    }

    private fun target() = renderTarget(size, size, 1.0) { colorBuffer() }.also {
        it.bind(); driver.clear(ColorRGBa.BLACK); it.unbind()
    }

    private fun draw(target: RenderTarget, block: () -> Unit) {
        target.bind()
        driver.setState(DrawStyle())
        block()
        target.unbind()
    }

    /** the red of every pixel of the first color buffer of [target], 0 or 255, the bottom row first */
    private fun red(target: RenderTarget): (Int, Int) -> Int {
        val data = ByteBuffer.allocateDirect(size * size * 4)
        target.colorBuffer(0).read(data, ColorFormat.RGBa, ColorType.UINT8)
        return { x, y -> data.get((y * size + x) * 4).toInt() and 0xff }
    }

    @Test
    fun `triangle fans are drawn from the first vertex`() {
        val target = target()
        draw(target) { driver.drawVertexBuffer(shader, listOf(halves), DrawPrimitive.TRIANGLE_FAN, 4, 4) }
        val red = red(target)
        assertEquals(0, red(8, 16), "left")
        assertEquals(255, red(24, 16), "right")
    }

    @Test
    fun `indexed triangle fans start at the index offset`() {
        val target = target()
        val indices = indexBuffer(8, IndexType.INT16).apply {
            val data = ByteBuffer.allocateDirect(16).order(ByteOrder.nativeOrder())
            (0 until 8).forEach { data.putShort(it.toShort()) }
            data.flip()
            write(data)
        }
        draw(target) { driver.drawIndexedVertexBuffer(shader, indices, listOf(halves), DrawPrimitive.TRIANGLE_FAN, 0, 4) }
        val red = red(target)
        assertEquals(255, red(8, 16), "left")
        assertEquals(0, red(24, 16), "right")
    }

    @Test
    fun `instanced triangle fans draw every instance`() {
        val target = target()
        val offsets = vertexBuffer(vertexFormat { attribute("offset", VertexElementType.VECTOR3_FLOAT32) }, 2).apply {
            put { write(Vector3.ZERO); write(Vector3(1.0, 0.0, 0.0)) }
        }
        val instancedShader = Shader.createFromCode(
            vsCode = "#version 450\nin vec3 a_position;\nin vec3 i_offset;\nvoid main() { gl_Position = vec4(a_position + i_offset, 1.0); }",
            fsCode = "#version 450\nout vec4 o_color;\nvoid main() { o_color = vec4(1.0, 0.0, 0.0, 1.0); }",
            name = "instanced"
        )
        draw(target) {
            driver.drawInstances(instancedShader, listOf(halves), listOf(offsets), DrawPrimitive.TRIANGLE_FAN, 0, 4, 0, 2)
        }
        val red = red(target)
        assertEquals(255, red(8, 16), "left")
        assertEquals(255, red(24, 16), "right")
    }

    @Test
    fun `line loops close and line strips don't`() {
        // the corners of a square through the centers of pixels 8 and 23
        val c = (8.5 / size) * 2.0 - 1.0
        val square = vertices(Vector3(c, c, 0.0), Vector3(-c, c, 0.0), Vector3(-c, -c, 0.0), Vector3(c, -c, 0.0))
        val loop = target()
        draw(loop) { driver.drawVertexBuffer(shader, listOf(square), DrawPrimitive.LINE_LOOP, 0, 4) }
        val strip = target()
        draw(strip) { driver.drawVertexBuffer(shader, listOf(square), DrawPrimitive.LINE_STRIP, 0, 4) }
        // the closing line is the left edge, from the last corner back to the first
        assertEquals(255, red(loop)(8, 16), "loop")
        assertEquals(0, red(strip)(8, 16), "strip")
        assertEquals(255, red(strip)(16, 8), "strip bottom edge")
    }

    @Test
    fun `fans with more indices than fit in the index memory are drawn`() {
        val count = 400_000
        val corners = listOf(Vector3(-1.0, -1.0, 0.0), Vector3(1.0, -1.0, 0.0), Vector3(1.0, 1.0, 0.0), Vector3(-1.0, 1.0, 0.0))
        // the last corner repeated, the triangles past the second are empty
        val many = vertices(*Array(count) { corners[minOf(it, 3)] })
        val target = target()
        draw(target) { driver.drawVertexBuffer(shader, listOf(many), DrawPrimitive.TRIANGLE_FAN, 0, count) }
        val red = red(target)
        assertEquals(255, red(4, 4), "bottom left")
        assertEquals(255, red(28, 28), "top right")
    }
}
