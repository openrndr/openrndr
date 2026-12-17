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
 * 3D lines drawn with [DrawQuality.QUALITY], their segments are the instances of a draw; the cases of caps, joins and
 * anti-aliasing run in TestMeshLinesGL3
 */
class TestMeshLinesVulkan {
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

    /** the colors of the pixels in the columns [xs] of row [y] of what [draw] draws */
    private fun drawn(xs: List<Int>, y: Int, draw: Drawer.() -> Unit): List<List<Float>> {
        val target = renderTarget(size, size, 1.0) { colorBuffer(type = ColorType.FLOAT32) }
        val drawer = Drawer(driver)
        drawer.isolatedWithTarget(target) {
            ortho(target)
            clear(ColorRGBa.TRANSPARENT)
            drawStyle.quality = DrawQuality.QUALITY
            stroke = ColorRGBa.WHITE
            strokeWeight = 4.0
            lineCap = LineCap.BUTT
            draw()
        }
        val data = ByteBuffer.allocateDirect(size * size * 16).order(ByteOrder.nativeOrder())
        target.colorBuffer(0).read(data, ColorFormat.RGBa, ColorType.FLOAT32)
        return xs.map { x -> List(4) { c -> data.getFloat((y * size + x) * 16 + c * 4) } }
    }

    @Test
    fun `segments are drawn with their weights and colors`() {
        val pixels = drawn(listOf(8, 24), 13) {
            lineSegments(
                listOf(Vector3(4.0, 16.0, 0.0), Vector3(12.0, 16.0, 0.0), Vector3(20.0, 16.0, 0.0), Vector3(28.0, 16.0, 0.0)),
                listOf(8.0, 1.0), listOf(ColorRGBa.RED, ColorRGBa.GREEN)
            )
        }
        // row 13 is within the first segment of weight 8, not within the second of weight 1
        assertEquals(listOf(listOf(1f, 0f, 0f, 1f), listOf(0f, 0f, 0f, 0f)), pixels)
    }

    @Test
    fun `shade styles read the position along the strip, the element and the color of a segment`() {
        val pixels = drawn(listOf(2, 16, 29), 16) {
            shadeStyle = shadeStyle {
                fragmentTransform = "x_stroke = vec4(va_texCoord0.y, float(c_element), va_position.x / 32.0, va_color.a);"
            }
            // the second strip, of two segments, covers the row
            lineStrips(
                listOf(
                    listOf(Vector3(4.0, 4.0, 0.0), Vector3(8.0, 4.0, 0.0)),
                    listOf(Vector3(0.0, 16.0, 0.0), Vector3(16.0, 16.0, 0.0), Vector3(32.0, 16.0, 0.0))
                )
            )
        }
        for ((pixel, x) in pixels zip listOf(2.5f, 16.5f, 29.5f)) {
            assertEquals(x / 32f, pixel[0], 1e-3f)
            assertEquals(1f, pixel[1])
            assertEquals(x / 32f, pixel[2], 1e-3f)
            assertEquals(1f, pixel[3])
        }
    }
}
