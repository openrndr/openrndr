import org.openrndr.color.ColorRGBa
import org.openrndr.draw.*
import org.openrndr.internal.Driver
import org.openrndr.internal.vulkan.DriverVulkan
import org.openrndr.math.Matrix55
import org.openrndr.math.Vector3
import org.openrndr.math.Vector4
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Uniforms keep the value that was set last, however it was set: vectors, matrices and colors that are set again
 * are not written again, and the uniform that was asked for last is not looked up again
 */
class TestUniformValuesVulkan {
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
                uniform vec4 u_color;
                uniform vec3 u_add;
                uniform float u_matrix[25];
                out vec4 o_color;
                void main() { o_color = vec4(u_color.rgb + u_add, u_matrix[6]); }
            """.trimIndent(),
            name = "uniform-values"
        )
    }

    private val triangle by lazy {
        vertexBuffer(vertexFormat { position(3) }, 3).apply {
            put { write(Vector3(-1.0, -1.0, 0.0)); write(Vector3(3.0, -1.0, 0.0)); write(Vector3(-1.0, 3.0, 0.0)) }
        }
    }

    /** the color the shader draws with the uniforms it has */
    private fun drawn(): List<Float> {
        val target = renderTarget(4, 4, 1.0) { colorBuffer(type = ColorType.FLOAT32) }
        target.bind()
        driver.setState(DrawStyle().apply { blendMode = BlendMode.REPLACE })
        driver.drawVertexBuffer(shader, listOf(triangle), DrawPrimitive.TRIANGLES, 0, 3)
        target.unbind()
        val data = ByteBuffer.allocateDirect(4 * 4 * 16).order(ByteOrder.nativeOrder())
        target.colorBuffer(0).read(data, ColorFormat.RGBa, ColorType.FLOAT32)
        target.destroy()
        return List(4) { data.getFloat(it * 4) }
    }

    private fun matrix(value: Double) = Matrix55.IDENTITY.copy(c1r1 = value)

    @Test
    fun `a value that is set again after the uniform was set otherwise is written`() {
        val a = Vector4(0.25, 0.5, 0.75, 1.0)
        shader.uniform("u_add", Vector3.ZERO)
        shader.uniform("u_matrix", matrix(1.0))
        shader.uniform("u_color", a)
        assertEquals(listOf(0.25f, 0.5f, 0.75f, 1f), drawn())
        // set again, it is not written again
        shader.uniform("u_color", a)
        assertEquals(listOf(0.25f, 0.5f, 0.75f, 1f), drawn())
        // set by its components, and then to the vector that was set before
        shader.uniform("u_color", 0.125f, 0.125f, 0.125f, 1f)
        assertEquals(listOf(0.125f, 0.125f, 0.125f, 1f), drawn())
        shader.uniform("u_color", a)
        assertEquals(listOf(0.25f, 0.5f, 0.75f, 1f), drawn())
        // a color is written as a linear color
        shader.uniform("u_color", ColorRGBa(1.0, 0.0, 1.0, 1.0))
        assertEquals(listOf(1f, 0f, 1f, 1f), drawn())
        shader.uniform("u_color", a)
        assertEquals(listOf(0.25f, 0.5f, 0.75f, 1f), drawn())
    }

    @Test
    fun `matrices of 5 by 5 that are set again are written when another was set in between`() {
        val one = matrix(1.0)
        val half = matrix(0.5)
        shader.uniform("u_color", Vector4.ZERO)
        shader.uniform("u_add", Vector3.ZERO)
        shader.uniform("u_matrix", one)
        assertEquals(1f, drawn()[3])
        shader.uniform("u_matrix", half)
        assertEquals(0.5f, drawn()[3])
        shader.uniform("u_matrix", half)
        assertEquals(0.5f, drawn()[3])
        shader.uniform("u_matrix", one)
        assertEquals(1f, drawn()[3])
    }

    @Test
    fun `the uniform that is asked for is the one that is set`() {
        shader.uniform("u_matrix", matrix(1.0))
        shader.uniform("u_color", Vector4.ZERO)
        // asking for one uniform and setting another, as the Drawer asks for uniforms that shaders may not have
        assertTrue(shader.hasUniform("u_color"))
        shader.uniform("u_add", Vector3(0.5, 0.25, 0.0))
        assertFalse(shader.hasUniform("u_missing"))
        shader.uniform("u_missing", Vector3(1.0, 1.0, 1.0))
        assertTrue(shader.hasUniform("u_add"))
        assertEquals(listOf(0.5f, 0.25f, 0f, 1f), drawn())
        if (shader.hasUniform("u_color")) shader.uniform("u_color", Vector4(0.25, 0.25, 0.25, 0.0))
        assertEquals(listOf(0.75f, 0.5f, 0.25f, 1f), drawn())
    }
}
