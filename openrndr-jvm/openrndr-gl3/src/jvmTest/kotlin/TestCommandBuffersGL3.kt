import org.openrndr.draw.*
import org.openrndr.internal.Driver
import org.openrndr.internal.gl3.DriverTypeGL
import org.openrndr.internal.gl3.DriverVersionGL
import org.openrndr.internal.gl3.glType
import org.openrndr.internal.gl3.glVersion
import org.openrndr.math.Vector3
import org.openrndr.color.ColorRGBa
import java.nio.ByteBuffer
import kotlin.test.Test
import kotlin.test.assertEquals

/** command buffers have the size asked for, indexed commands have a first index, commands are read back */
class TestCommandBuffersGL3 : AbstractApplicationTestFixture() {
    /** command buffers are shader storage buffers */
    private val storage get() = Driver.glVersion.isAtLeast(DriverVersionGL.GL_VERSION_4_3, DriverVersionGL.GLES_VERSION_3_1)

    /** commands are drawn with glMultiDraw*Indirect, which OpenGL ES doesn't have */
    private val multiDraw get() = Driver.glType == DriverTypeGL.GL && Driver.glVersion >= DriverVersionGL.GL_VERSION_4_3

    @Test
    fun `command buffers have the size asked for and are read back`() {
        if (!storage) return
        val commands = commandBuffer(3u)
        assertEquals(3u, commands.size)
        commands.write(listOf(command(6u, 2u, 3, 1u), command(1u), command(2u, 1u, 4)))
        assertEquals(listOf(6u, 1u, 2u), commands.read().map { it.vertexCount })
        assertEquals(3, commands.read()[0].baseVertex)

        val indexed = indexedCommandBuffer(2u)
        assertEquals(2u, indexed.size)
        indexed.write(listOf(indexedCommand(6u, 1u, 2, 3u, 4u), indexedCommand(3u, 1u, 0, 7u)))
        val read = indexed.read()
        assertEquals(listOf(3u, 7u), read.map { it.firstIndex })
        assertEquals(2, read[0].baseVertex)
        assertEquals(4u, read[0].baseInstance)
    }

    @Test
    fun `indexed commands draw from their first index`() {
        if (!multiDraw) return
        val quads = vertexBuffer(vertexFormat { position(3) }, 12)
        quads.put {
            for (x0 in listOf(-1.0, 0.0)) {
                val x1 = x0 + 1.0
                write(Vector3(x0, -1.0, 0.0)); write(Vector3(x1, -1.0, 0.0)); write(Vector3(x1, 1.0, 0.0))
                write(Vector3(x0, -1.0, 0.0)); write(Vector3(x1, 1.0, 0.0)); write(Vector3(x0, 1.0, 0.0))
            }
        }
        val indices = indexBuffer(12, IndexType.INT32)
        indices.write(ByteBuffer.allocateDirect(12 * 4).order(java.nio.ByteOrder.nativeOrder()).apply { repeat(12) { putInt(it) } }.flip())
        val commands = indexedCommandBuffer(1u)
        // the right quad: indices 6 until 12
        commands.write(listOf(indexedCommand(6u, 1u, 0, 6u)))
        val shader = Shader.createFromCode(
            vsCode = Driver.instance.shaderConfiguration(ShaderType.VERTEX) + "\nin vec3 a_position;\nvoid main() { gl_Position = vec4(a_position, 1.0); }",
            fsCode = Driver.instance.shaderConfiguration(ShaderType.FRAGMENT) + "\nout vec4 o_color;\nvoid main() { o_color = vec4(1.0); }",
            name = "indexed-commands"
        )
        val target = renderTarget(2, 1, 1.0) { colorBuffer(type = ColorType.UINT8) }
        target.clearColor(0, ColorRGBa.BLACK)
        shader.begin()
        target.bind()
        Driver.instance.setState(DrawStyle(blendMode = BlendMode.REPLACE))
        Driver.instance.drawIndexedCommandBuffer(shader, indices, commands, listOf(quads), emptyList(), DrawPrimitive.TRIANGLES, 1)
        target.unbind()
        shader.end()
        val data = ByteBuffer.allocateDirect(2 * 4)
        target.colorBuffer(0).read(data, ColorFormat.RGBa, ColorType.UINT8)
        assertEquals(listOf(0, 255), listOf(data.get(0).toInt() and 0xff, data.get(4).toInt() and 0xff))
    }
}
