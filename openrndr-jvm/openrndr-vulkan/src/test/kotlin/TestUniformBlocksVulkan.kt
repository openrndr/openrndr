import org.openrndr.color.ColorRGBa
import org.openrndr.draw.*
import org.openrndr.internal.Driver
import org.openrndr.internal.vulkan.DriverVulkan
import org.openrndr.math.Matrix44
import org.openrndr.math.Vector2
import org.openrndr.math.Vector3
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** named uniform blocks: their layout, their values and blocks that change between draws */
class TestUniformBlocksVulkan {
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

    private val shader by lazy {
        Shader.createFromCode(
            vsCode = "#version 450\nin vec3 a_position;\nvoid main() { gl_Position = vec4(a_position, 1.0); }",
            fsCode = """
                #version 450
                uniform Params { vec4 color; float scale; vec2 offsets[2]; mat4 m; };
                out vec4 o_color;
                void main() { o_color = vec4(color.rgb * scale + vec3(offsets[1], 0.0) + (m * vec4(0.0, 0.0, 0.0, 1.0)).xyz, color.a); }
            """.trimIndent(),
            name = "blocks"
        )
    }

    private val quad by lazy {
        vertexBuffer(vertexFormat { position(3) }, 6).apply {
            put {
                write(Vector3(-1.0, -1.0, 0.0)); write(Vector3(1.0, -1.0, 0.0)); write(Vector3(1.0, 1.0, 0.0))
                write(Vector3(-1.0, -1.0, 0.0)); write(Vector3(1.0, 1.0, 0.0)); write(Vector3(-1.0, 1.0, 0.0))
            }
        }
    }

    private fun draw(target: RenderTarget, block: UniformBlock) {
        shader.begin()
        shader.block("Params", block)
        target.bind()
        driver.setState(DrawStyle(blendMode = BlendMode.REPLACE))
        driver.drawVertexBuffer(shader, listOf(quad), DrawPrimitive.TRIANGLES, 0, 6)
        target.unbind()
        shader.end()
    }

    private fun color(target: RenderTarget): List<Float> {
        val data = ByteBuffer.allocateDirect(16).order(ByteOrder.nativeOrder())
        target.colorBuffer(0).read(data, ColorFormat.RGBa, ColorType.FLOAT32)
        return (0 until 4).map { data.getFloat(it * 4) }
    }

    @Test
    fun `the layout of a block is the std140 layout of its members`() {
        val layout = shader.blockLayout("Params")!!
        assertEquals(UniformDescription("color", UniformType.VECTOR4_FLOAT32, 1, 0, 0), layout.entries["color"])
        assertEquals(UniformDescription("scale", UniformType.FLOAT32, 1, 16, 0), layout.entries["scale"])
        assertEquals(UniformDescription("offsets", UniformType.VECTOR2_FLOAT32, 2, 32, 16), layout.entries["offsets"])
        assertEquals(UniformType.MATRIX44_FLOAT32, layout.entries["m"]!!.type)
        assertEquals(128, layout.sizeInBytes)
    }

    @Test
    fun `draws read the values of the block bound to them`() {
        val a = shader.createBlock("Params")!!
        a.uniform("color", ColorRGBa(0.25, 0.0, 0.0, 1.0))
        a.uniform("scale", 2.0f)
        a.uniform("offsets", arrayOf(Vector2(9.0, 9.0), Vector2(0.0, 0.125)))
        a.uniform("m", org.openrndr.math.transforms.transform { translate(0.0, 0.0, 0.5) })
        val b = shader.createBlock("Params")!!
        b.uniform("color", ColorRGBa(0.0, 0.0, 0.0, 0.5))
        b.uniform("scale", 1.0f)
        b.uniform("offsets", arrayOf(Vector2.ZERO, Vector2.ZERO))
        b.uniform("m", Matrix44.IDENTITY)
        val targetA = renderTarget(1, 1, 1.0) { colorBuffer(type = ColorType.FLOAT32) }
        val targetB = renderTarget(1, 1, 1.0) { colorBuffer(type = ColorType.FLOAT32) }
        // in one submission, a block that changes between draws
        draw(targetA, a)
        draw(targetB, b)
        b.uniform("scale", 3.0f)
        assertEquals(listOf(0.5f, 0.125f, 0.5f, 1.0f), color(targetA))
        assertEquals(listOf(0.0f, 0.0f, 0.0f, 0.5f), color(targetB))
    }
}
