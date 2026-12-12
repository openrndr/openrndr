import org.openrndr.color.ColorRGBa
import org.openrndr.draw.*
import org.openrndr.internal.Driver
import org.openrndr.internal.vulkan.CommandVulkan
import org.openrndr.internal.vulkan.DriverVulkan
import org.openrndr.math.IntVector3
import org.openrndr.math.Vector3
import java.nio.ByteBuffer
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** draws of the commands of command buffers, written by the CPU or by compute shaders */
class TestCommandBuffersVulkan {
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

    /** two quads of two triangles: the left half and the right half of clip space */
    private val quads by lazy {
        vertexBuffer(vertexFormat { position(3) }, 12).apply {
            put {
                for (x0 in listOf(-1.0, 0.0)) {
                    val x1 = x0 + 1.0
                    write(Vector3(x0, -1.0, 0.0)); write(Vector3(x1, -1.0, 0.0)); write(Vector3(x1, 1.0, 0.0))
                    write(Vector3(x0, -1.0, 0.0)); write(Vector3(x1, 1.0, 0.0)); write(Vector3(x0, 1.0, 0.0))
                }
            }
        }
    }

    private val shader by lazy {
        Shader.createFromCode(
            vsCode = "#version 450\nin vec3 a_position;\nflat out int v_instance;\nvoid main() { gl_Position = vec4(a_position, 1.0); v_instance = gl_InstanceIndex; }",
            fsCode = "#version 450\nflat in int v_instance;\nout vec4 o_color;\nvoid main() { o_color = vec4(1.0, float(v_instance) / 4.0, 0.0, 1.0); }",
            name = "commands"
        )
    }

    /** the red and green bytes of the left and right pixel after [draw] */
    private fun pixels(draw: () -> Unit): List<Pair<Int, Int>> {
        val target = renderTarget(2, 1, 1.0) { colorBuffer(type = ColorType.UINT8) }
        target.clearColor(0, ColorRGBa.BLACK)
        target.bind()
        driver.setState(DrawStyle(blendMode = BlendMode.REPLACE))
        draw()
        target.unbind()
        val data = ByteBuffer.allocateDirect(2 * 4)
        target.colorBuffer(0).read(data, ColorFormat.RGBa, ColorType.UINT8)
        return (0 until 2).map { (data.get(it * 4).toInt() and 0xff) to (data.get(it * 4 + 1).toInt() and 0xff) }
    }

    @Test
    fun `commands draw vertices from their base vertex with their base instance`() {
        val commands = driver.createCommandBuffer(3u, null)
        // the right quad only, as instance 2
        commands.write(listOf(command(6u, 1u, 6, 2u), command(0u), command(0u)))
        assertEquals(CommandVulkan(6u, 1u, 6, 2u), commands.read()[0])
        val drawn = pixels { driver.drawCommandBuffer(shader, commands, listOf(quads), emptyList(), DrawPrimitive.TRIANGLES, 3) }
        assertEquals(0 to 0, drawn[0])
        assertEquals(255 to 128, drawn[1])
    }

    @Test
    fun `indexed commands draw indices from their first index`() {
        val indices = indexBuffer(12, IndexType.INT32)
        indices.write(ByteBuffer.allocateDirect(12 * 4).order(java.nio.ByteOrder.nativeOrder()).apply { repeat(12) { putInt(it) } }.flip())
        val commands = driver.createIndexedCommandBuffer(2u, null)
        // the left quad as indices 0 until 6 with a base vertex of 0, the second command draws nothing
        commands.write(listOf(indexedCommand(6u, 1u, 0, 0u, 1u), indexedCommand(0u, 1u, 0, 0u)))
        val drawn = pixels { driver.drawIndexedCommandBuffer(shader, indices, commands, listOf(quads), emptyList(), DrawPrimitive.TRIANGLES, 2) }
        assertEquals(255 to 64, drawn[0])
        assertEquals(0 to 0, drawn[1])
    }

    @Test
    fun `compute shaders write commands`() {
        val commands = driver.createCommandBuffer(1u, null) as org.openrndr.internal.vulkan.CommandBufferVulkan<*>
        val style = computeStyle {
            workGroupSize = IntVector3(1, 1, 1)
            computeTransform = "b_commands.commands[0] = 12u; b_commands.commands[1] = 1u; b_commands.commands[2] = 0u; b_commands.commands[3] = 3u;"
            buffer("commands", commands.storage)
        }
        style.execute(1, 1, 1)
        @Suppress("UNCHECKED_CAST")
        val drawn = pixels { driver.drawCommandBuffer(shader, commands as CommandBuffer<Command>, listOf(quads), emptyList(), DrawPrimitive.TRIANGLES, 1) }
        assertEquals(listOf(255 to 191, 255 to 191), drawn)
    }
}
