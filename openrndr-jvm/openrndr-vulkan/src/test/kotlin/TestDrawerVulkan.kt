import org.openrndr.color.ColorRGBa
import org.openrndr.draw.*
import org.openrndr.internal.Driver
import org.openrndr.internal.vulkan.DriverVulkan
import org.openrndr.math.Vector2
import org.openrndr.shape.Circle
import org.openrndr.shape.Rectangle
import java.nio.ByteBuffer
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * openrndr's Drawer on the Vulkan driver, with the shaders the OpenGL driver generates. Drawer coordinates have y
 * down, row 0 of a color buffer is its bottom row, as in OpenGL
 */
class TestDrawerVulkan {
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

    private fun target() = renderTarget(size, size, 1.0) { colorBuffer(type = ColorType.UINT8) }

    /** the color at ([x], [y]) in drawer coordinates, y down, as bytes */
    private fun pixels(target: RenderTarget): (Int, Int) -> List<Int> {
        val data = ByteBuffer.allocateDirect(size * size * 4)
        target.colorBuffer(0).read(data, ColorFormat.RGBa, ColorType.UINT8)
        return { x, y -> List(4) { data.get(((size - 1 - y) * size + x) * 4 + it).toInt() and 0xff } }
    }

    private fun draw(target: RenderTarget, block: Drawer.() -> Unit) {
        drawer.isolatedWithTarget(target) {
            ortho(target)
            clear(ColorRGBa.BLACK)
            block()
        }
    }

    @Test
    fun `rectangles are drawn`() {
        val target = target()
        draw(target) {
            fill = ColorRGBa.RED
            stroke = null
            rectangle(0.0, 0.0, 32.0, 16.0)
        }
        val pixel = pixels(target)
        assertEquals(listOf(255, 0, 0, 255), pixel(16, 8), "top")
        assertEquals(listOf(0, 0, 0, 255), pixel(16, 24), "bottom")
    }

    @Test
    fun `circles are drawn`() {
        val target = target()
        draw(target) {
            fill = ColorRGBa.GREEN
            stroke = null
            circle(Circle(Vector2(16.0, 16.0), 8.0))
        }
        val pixel = pixels(target)
        assertEquals(listOf(0, 255, 0, 255), pixel(16, 16), "center")
        assertEquals(listOf(0, 0, 0, 255), pixel(2, 2), "corner")
    }

    @Test
    fun `images are drawn upright`() {
        val image = renderTarget(size, size, 1.0) { colorBuffer(type = ColorType.UINT8) }
        draw(image) {
            fill = ColorRGBa.BLUE
            stroke = null
            rectangle(0.0, 0.0, 32.0, 16.0)
        }
        val target = target()
        draw(target) { image(image.colorBuffer(0)) }
        val pixel = pixels(target)
        assertEquals(listOf(0, 0, 255, 255), pixel(16, 8), "top")
        assertEquals(listOf(0, 0, 0, 255), pixel(16, 24), "bottom")
    }

    @Test
    fun `shade styles change the fill`() {
        val target = target()
        draw(target) {
            fill = ColorRGBa.RED
            stroke = null
            shadeStyle = shadeStyle {
                fragmentTransform = "x_fill.rgb = p_color;"
                parameter("color", org.openrndr.math.Vector3(0.0, 1.0, 1.0))
            }
            rectangle(Rectangle(0.0, 0.0, 32.0, 32.0))
        }
        assertEquals(listOf(0, 255, 255, 255), pixels(target)(16, 16))
    }

    @Test
    fun `line segments are drawn`() {
        val target = target()
        draw(target) {
            stroke = ColorRGBa.WHITE
            strokeWeight = 4.0
            lineSegment(0.0, 16.0, 32.0, 16.0)
        }
        val pixel = pixels(target)
        assertEquals(255, pixel(16, 16)[0], "on the line")
        assertEquals(0, pixel(16, 4)[0], "off the line")
    }

    @Test
    fun `contours are drawn`() {
        // contours are filled with the stencil buffer
        val target = renderTarget(size, size, 1.0) {
            colorBuffer(type = ColorType.UINT8)
            depthBuffer(DepthFormat.DEPTH24_STENCIL8)
        }
        draw(target) {
            fill = ColorRGBa.RED
            stroke = null
            contour(Circle(Vector2(16.0, 16.0), 10.0).contour)
        }
        val pixel = pixels(target)
        assertEquals(listOf(255, 0, 0, 255), pixel(16, 16), "inside")
        assertEquals(listOf(0, 0, 0, 255), pixel(1, 1), "outside")
    }

    @Test
    fun `many draws stay in one rendering, with the uniforms of each`() {
        val target = target()
        val renderings = driver.counts.renderings
        val submissions = driver.recorder.submission
        draw(target) {
            stroke = null
            // more uniforms than one buffer of uniform memory of a submission holds
            for (i in 0 until 6000) {
                fill = if (i % 2 == 0) ColorRGBa.RED else ColorRGBa.BLUE
                rectangle(0.0, 0.0, 8.0, 8.0)
            }
            fill = ColorRGBa.GREEN
            rectangle(8.0, 0.0, 8.0, 8.0)
        }
        assertEquals(1, driver.counts.renderings - renderings)
        assertEquals(submissions, driver.recorder.submission)
        val pixel = pixels(target)
        assertEquals(listOf(0, 0, 255, 255), pixel(4, 4))
        assertEquals(listOf(0, 255, 0, 255), pixel(12, 4))
        assertEquals(listOf(0, 0, 0, 255), pixel(20, 4))
    }
}
