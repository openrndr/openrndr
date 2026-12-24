import org.openrndr.color.ColorRGBa
import org.openrndr.draw.*
import org.openrndr.internal.Driver
import org.openrndr.internal.vulkan.DriverVulkan
import java.nio.ByteBuffer
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The extensions a shade style lists are enabled on the Vulkan driver as on the OpenGL driver: the same shade style
 * draws on both, also when Vulkan GLSL has what the extension adds without it or doesn't know the extension
 */
class TestShadeStyleExtensionsVulkan {
    private lateinit var driver: DriverVulkan
    private lateinit var drawer: Drawer
    private val size = 32

    @BeforeTest
    fun setup() {
        driver = DriverVulkan()
        Driver.driver = driver
        drawer = Drawer(driver)
    }

    @AfterTest
    fun teardown() {
        driver.close()
        Driver.driver = null
    }

    private fun centre(style: ShadeStyle): List<Int> {
        val target = renderTarget(size, size, 1.0) {
            colorBuffer(type = ColorType.UINT8)
            depthBuffer()
        }
        drawer.isolatedWithTarget(target) {
            ortho(target)
            clear(ColorRGBa.BLACK)
            shadeStyle = style
            stroke = null
            rectangle(0.0, 0.0, size.toDouble(), size.toDouble())
        }
        val data = ByteBuffer.allocateDirect(size * size * 4)
        target.colorBuffer(0).read(data, ColorFormat.RGBa, ColorType.UINT8)
        return List(4) { data.get((size / 2 * size + size / 2) * 4 + it).toInt() and 0xff }
    }

    @Test
    fun `a shade style that lists the extensions of conservative depth draws`() {
        val style = shadeStyle {
            extensions = listOf("GL_EXT_conservative_depth", "GL_ARB_conservative_depth")
            fragmentPreamble = "layout(depth_less) out highp float gl_FragDepth;"
            fragmentTransform = "x_fill = vec4(0.0, 1.0, 0.0, 1.0); gl_FragDepth = gl_FragCoord.z - 0.001;"
        }
        assertEquals(listOf(0, 255, 0, 255), centre(style))
    }

    @Test
    fun `an extension the compiler does not know is not an error`() {
        val style = shadeStyle {
            extensions = listOf("GL_OPENRNDR_no_such_extension")
            fragmentTransform = "x_fill = vec4(0.0, 0.0, 1.0, 1.0);"
        }
        assertEquals(listOf(0, 0, 255, 255), centre(style))
    }
}
