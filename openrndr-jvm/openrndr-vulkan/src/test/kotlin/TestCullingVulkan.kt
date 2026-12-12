import org.openrndr.color.ColorRGBa
import org.openrndr.draw.*
import org.openrndr.internal.Driver
import org.openrndr.internal.vulkan.DriverVulkan
import org.openrndr.math.Vector3
import java.nio.ByteBuffer
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** which faces are front faces and which are culled, the cases of TestCullingGL3 on the Vulkan driver */
class TestCullingVulkan {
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

    /** a triangle that is counter-clockwise in clip space, as OpenGL's front faces are, over the bottom left half */
    private val triangle by lazy {
        vertexBuffer(vertexFormat { position(3) }, 3).apply {
            put { write(Vector3(-1.0, -1.0, 0.0)); write(Vector3(1.0, -1.0, 0.0)); write(Vector3(-1.0, 1.0, 0.0)) }
        }
    }

    /** the red and green of the left pixel after drawing [triangle] with [cull], red is gl_FrontFacing */
    private fun draw(cull: CullTestPass): Pair<Int, Int> {
        val shader = Shader.createFromCode(
            vsCode = Driver.instance.shaderConfiguration(ShaderType.VERTEX) + "\nin vec3 a_position;\nvoid main() { gl_Position = vec4(a_position, 1.0); }",
            fsCode = Driver.instance.shaderConfiguration(ShaderType.FRAGMENT) + "\nout vec4 o_color;\nvoid main() { o_color = vec4(gl_FrontFacing ? 1.0 : 0.0, 1.0, 0.0, 1.0); }",
            name = "culling"
        )
        val target = renderTarget(2, 1, 1.0) { colorBuffer(type = ColorType.UINT8) }
        target.clearColor(0, ColorRGBa.BLACK)
        shader.begin()
        target.bind()
        Driver.instance.setState(DrawStyle(blendMode = BlendMode.REPLACE, cullTestPass = cull))
        Driver.instance.drawVertexBuffer(shader, listOf(triangle), DrawPrimitive.TRIANGLES, 0, 3)
        target.unbind()
        shader.end()
        val data = ByteBuffer.allocateDirect(2 * 4)
        target.colorBuffer(0).read(data, ColorFormat.RGBa, ColorType.UINT8)
        return (data.get(0).toInt() and 0xff) to (data.get(1).toInt() and 0xff)
    }

    @Test
    fun `counter-clockwise triangles are front faces`() {
        assertEquals(255 to 255, draw(CullTestPass.ALWAYS), "drawn and front facing")
        // the cull test passes the faces it names
        assertEquals(255 to 255, draw(CullTestPass.FRONT), "front faces pass, the triangle is drawn")
        assertEquals(0 to 0, draw(CullTestPass.BACK), "only back faces pass, the triangle is culled")
    }
}
