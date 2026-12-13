import org.openrndr.color.ColorRGBa
import org.openrndr.draw.*
import org.openrndr.internal.Driver
import org.openrndr.internal.gl3.DriverGL3
import org.openrndr.internal.gl3.DriverTypeGL
import org.openrndr.internal.gl3.DriverVersionGL
import org.openrndr.internal.gl3.glType
import org.openrndr.internal.gl3.glVersion
import org.openrndr.math.IntVector3
import org.openrndr.math.Vector3
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * draws of command buffers through the drawer and draw pipelines, with commands written by compute styles that bind
 * the buffers by name; the same cases run in TestIndirectDrawsVulkan. They need glMultiDraw*Indirect: OpenGL 4.3, or
 * OpenGL ES 3.1 with GL_EXT_multi_draw_indirect.
 */
class TestIndirectDrawsGL3 : AbstractApplicationTestFixture() {
    private val driver get() = Driver.instance as DriverGL3

    private val supported: Boolean
        get() {
            val supported = when (Driver.glType) {
                DriverTypeGL.GL -> Driver.glVersion >= DriverVersionGL.GL_VERSION_4_3
                DriverTypeGL.GLES -> Driver.glVersion >= DriverVersionGL.GLES_VERSION_3_1 && "GL_EXT_multi_draw_indirect" in driver.extensions
            }
            if (!supported) println("indirect draws are not tested on ${Driver.glType} ${Driver.glVersion}")
            return supported
        }

    /** 4 quads over the 4 pixels of a target of 4 by 1, quad i from vertex 6 i */
    private val quads by lazy {
        vertexBuffer(vertexFormat { position(3) }, 24).apply {
            put {
                for (i in 0 until 4) {
                    val x0 = i.toDouble(); val x1 = x0 + 1.0
                    write(Vector3(x0, 0.0, 0.0)); write(Vector3(x1, 0.0, 0.0)); write(Vector3(x1, 1.0, 0.0))
                    write(Vector3(x0, 0.0, 0.0)); write(Vector3(x1, 1.0, 0.0)); write(Vector3(x0, 1.0, 0.0))
                }
            }
        }
    }

    private val indices by lazy {
        indexBuffer(24, IndexType.INT32).apply {
            write(ByteBuffer.allocateDirect(24 * 4).order(ByteOrder.nativeOrder()).apply { repeat(24) { putInt(it) } }.flip())
        }
    }

    /** the red of instance i is 0.25 (i + 1): a command finds its value through its base instance */
    private val values by lazy {
        vertexBuffer(vertexFormat { attribute("value", VertexElementType.FLOAT32) }, 4).apply {
            put { repeat(4) { write((it + 1) * 0.25f) } }
        }
    }

    private val style = shadeStyle { fragmentTransform = "x_fill = vec4(vi_value, 0.0, 0.0, 1.0);" }

    private val pixels = org.openrndr.math.transforms.ortho(0.0, 4.0, 0.0, 1.0, -1.0, 1.0)

    private fun target() = renderTarget(4, 1, 1.0) { colorBuffer(type = ColorType.FLOAT32) }

    private fun reds(target: RenderTarget): List<Float> {
        val data = ByteBuffer.allocateDirect(4 * 16).order(ByteOrder.nativeOrder())
        target.colorBuffer(0).read(data, ColorFormat.RGBa, ColorType.FLOAT32)
        return (0 until 4).map { data.getFloat(it * 16) }
    }

    private fun drawn(block: (Drawer) -> Unit): List<Float> {
        val target = target()
        val drawer = Drawer(driver)
        drawer.isolatedWithTarget(target) {
            drawer.clear(ColorRGBa.BLACK)
            drawer.view = org.openrndr.math.Matrix44.IDENTITY
            drawer.projection = pixels
            drawer.shadeStyle = style
            block(drawer)
        }
        return reds(target)
    }

    /** writes command i: quad i as instance i, drawn when [drawn] says so */
    private fun cull(commands: CommandBuffer<Command>, drawn: String) {
        computeStyle {
            workGroupSize = IntVector3(4, 1, 1)
            computeTransform = """
                uint i = gl_GlobalInvocationID.x;
                b_commands.commands[i].vertexCount = 6u;
                b_commands.commands[i].instanceCount = ($drawn) ? 1u : 0u;
                b_commands.commands[i].baseVertex = int(i) * 6;
                b_commands.commands[i].baseInstance = i;
            """.trimIndent()
            buffer("commands", commands)
        }.execute(1, 1, 1)
        driver.memoryBarrier(setOf(MemoryBarrier.COMMAND))
    }

    @Test
    fun `compute styles write the commands of command buffers they bind by name`() {
        if (!supported) return
        val commands = commandBuffer(4u)
        cull(commands, "i % 2u == 0u")
        assertEquals(listOf(0.25f, 0f, 0.75f, 0f), drawn { it.vertexBufferCommands(listOf(quads), listOf(values), DrawPrimitive.TRIANGLES, commands, 4) })
        // command buffers of other sizes share the style's shader, their commands are declared without a size
        val more = commandBuffer(8u)
        cull(more, "i != 1u")
        assertEquals(listOf(0.25f, 0f, 0.75f, 1f), drawn { it.vertexBufferCommands(listOf(quads), listOf(values), DrawPrimitive.TRIANGLES, more, 4) })
    }

    @Test
    fun `compute styles bind command buffers next to buffers of structs`() {
        if (!supported) return
        // 1 for the quads to draw: read by the compute style through the view of a vertex buffer, a buffer of structs
        val kept = vertexBuffer(vertexFormat(BufferAlignment.STD430) { attribute("kept", VertexElementType.FLOAT32) }, 4)
        val view = kept.shaderStorageBufferView()
        kept.shadow.writer().apply { rewind(); for (value in listOf(0f, 1f, 1f, 0f)) write(value) }
        kept.shadow.upload()
        val commands = commandBuffer(4u)
        computeStyle {
            workGroupSize = IntVector3(4, 1, 1)
            computeTransform = """
                uint i = gl_GlobalInvocationID.x;
                b_commands.commands[i].vertexCount = 6u;
                b_commands.commands[i].instanceCount = uint(b_kept.vertex[i].kept);
                b_commands.commands[i].baseVertex = int(i) * 6;
                b_commands.commands[i].baseInstance = i;
            """.trimIndent()
            buffer("commands", commands)
            buffer("kept", view)
        }.execute(1, 1, 1)
        driver.memoryBarrier(setOf(MemoryBarrier.COMMAND))
        assertEquals(listOf(0f, 0.5f, 0.75f, 0f), drawn { it.vertexBufferCommands(listOf(quads), listOf(values), DrawPrimitive.TRIANGLES, commands, 4) })
    }

    @Test
    fun `the drawer draws commands from their offset, and indexed commands`() {
        if (!supported) return
        val commands = commandBuffer(4u)
        commands.write(List(4) { command(6u, 1u, it * 6, it.toUInt()) })
        assertEquals(listOf(0f, 0.5f, 0.75f, 0f), drawn { it.vertexBufferCommands(listOf(quads), listOf(values), DrawPrimitive.TRIANGLES, commands, 2, 1) })

        val indexed = indexedCommandBuffer(4u)
        indexed.write(List(4) { indexedCommand(6u, 1u, 0, (it * 6).toUInt(), it.toUInt()) })
        assertEquals(listOf(0f, 0f, 0.75f, 1f), drawn { it.vertexBufferCommands(indices, listOf(quads), listOf(values), DrawPrimitive.TRIANGLES, indexed, 2, 2) })
    }

    @Test
    fun `draw pipelines draw commands written by compute styles`() {
        if (!supported) return
        val commands = commandBuffer(4u)
        val indexed = indexedCommandBuffer(4u)
        indexed.write(List(4) { indexedCommand(6u, if (it == 3) 1u else 0u, 0, (it * 6).toUInt(), it.toUInt()) })
        val target = target()
        val pipeline = drawPipeline {
            pass(target) {
                clear(color = ColorRGBa.BLACK)
                each { view = org.openrndr.math.Matrix44.IDENTITY; projection = pixels }
                drawCommands(listOf(quads), DrawPrimitive.TRIANGLES, commands, commandCount = 3, style = style, instanceAttributes = listOf(values))
                drawCommands(listOf(quads), DrawPrimitive.TRIANGLES, indices, indexed, style = style, instanceAttributes = listOf(values))
            }
        }
        cull(commands, "i == 0u || i == 3u")
        pipeline.execute()
        // the fourth command of the first draw is left out by its count, the indexed draw draws the fourth quad
        assertEquals(listOf(0.25f, 0f, 0f, 1f), reds(target))
        cull(commands, "i == 1u")
        pipeline.execute()
        assertEquals(listOf(0f, 0.5f, 0f, 1f), reds(target))
    }

    @Test
    fun `command draws of pipelines sample the textures of their own groups`() {
        if (!supported) return
        val textured = shadeStyle {
            fragmentTransform = "x_fill = vec4(texture(p_image, vec2(0.5)).r, 0.0, 0.0, 1.0);"
            parameter("image", colorBuffer(1, 1, 1.0))
        }
        fun image(red: Double) = colorBuffer(1, 1, 1.0, type = ColorType.FLOAT32).apply { fill(ColorRGBa(red, 0.0, 0.0, 1.0)) }
        val first = parameterGroup { parameter("image", image(0.25)) }
        val second = parameterGroup { parameter("image", image(0.75)) }
        val commands = indexedCommandBuffer(1u)
        commands.write(listOf(indexedCommand(6u, 1u, 0, 6u)))
        val target = target()
        val pipeline = drawPipeline {
            pass(target) {
                clear(color = ColorRGBa.BLACK)
                each { view = org.openrndr.math.Matrix44.IDENTITY; projection = pixels }
                // an ordinary draw of the first quad binds the first group's texture
                draw(quads, DrawPrimitive.TRIANGLES, style = textured, group = first, count = 6)
                // the command draw of the second quad samples the second group's
                drawCommands(listOf(quads), DrawPrimitive.TRIANGLES, indices, commands, style = textured, group = second)
            }
        }
        pipeline.execute()
        assertEquals(listOf(0.25f, 0.75f, 0f, 0f), reds(target))
    }
}
