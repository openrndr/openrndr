import org.openrndr.color.ColorRGBa
import org.openrndr.draw.*
import org.openrndr.draw.font.internal.CachingFontDriver
import org.openrndr.draw.font.internal.CachingTextShapingDriver
import org.openrndr.draw.font.internal.FontDriver
import org.openrndr.draw.font.internal.TextShapingDriver
import org.openrndr.filter.color.Linearize
import org.openrndr.fontdriver.freetype.FontDriverFreetype
import org.openrndr.internal.Driver
import org.openrndr.internal.vulkan.DriverVulkan
import org.openrndr.textshapingdriver.harfbuzz.TextShapingDriverHarfBuzz
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.pow
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Filters and text on the Vulkan driver: the filter shaders of openrndr-draw and openrndr-filter, and font image maps
 * drawn by the Drawer
 */
class TestFiltersAndTextVulkan {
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

    private fun floats(colorBuffer: ColorBuffer): (Int, Int) -> ColorRGBa {
        val w = colorBuffer.effectiveWidth
        val data = ByteBuffer.allocateDirect(w * colorBuffer.effectiveHeight * 16).order(ByteOrder.nativeOrder())
        colorBuffer.read(data, ColorFormat.RGBa, ColorType.FLOAT32)
        return { x, y ->
            val i = (y * w + x) * 16
            ColorRGBa(data.getFloat(i).toDouble(), data.getFloat(i + 4).toDouble(), data.getFloat(i + 8).toDouble(), data.getFloat(i + 12).toDouble())
        }
    }

    @Test
    fun `filters sample their source upright`() {
        // red in the bottom half, green in the top half
        val source = colorBuffer(size, size, type = ColorType.FLOAT32)
        val data = ByteBuffer.allocateDirect(size * size * 16).order(ByteOrder.nativeOrder())
        for (y in 0 until size) for (x in 0 until size) {
            val c = if (y < size / 2) ColorRGBa.RED else ColorRGBa.GREEN
            data.putFloat(c.r.toFloat()).putFloat(c.g.toFloat()).putFloat(c.b.toFloat()).putFloat(1f)
        }
        data.flip()
        source.writeBuffer(data)
        val target = colorBuffer(size, size, type = ColorType.FLOAT32)
        val swap = Filter(
            filterShaderFromCode(
                """
                uniform sampler2D tex0;
                in vec2 v_texCoord0;
                out vec4 o_color;
                void main() { o_color = texture(tex0, v_texCoord0).grba; }
                """.trimIndent(), "swap"
            )
        )
        swap.apply(source, target)
        val pixel = floats(target)
        // red becomes green and green red, the rows stay where they were
        assertEquals(ColorRGBa(0.0, 1.0, 0.0, 1.0), pixel(16, 4), "bottom")
        assertEquals(ColorRGBa(1.0, 0.0, 0.0, 1.0), pixel(16, 28), "top")
    }

    @Test
    fun `filters of openrndr-filter run`() {
        val source = colorBuffer(size, size, type = ColorType.FLOAT32).apply { fill(ColorRGBa(0.5, 0.5, 0.5, 1.0)) }
        val target = colorBuffer(size, size, type = ColorType.FLOAT32)
        Linearize().apply(source, target)
        val linear = floats(target)(16, 16)
        val expected = ((0.5 + 0.055) / 1.055).pow(2.4)
        assertTrue(abs(linear.r - expected) < 1E-3, "linearized 0.5 is $expected, got ${linear.r}")
    }

    @Test
    fun `text is drawn upright`() {
        FontDriver.driver = CachingFontDriver(FontDriverFreetype())
        TextShapingDriver.driver = CachingTextShapingDriver(TextShapingDriverHarfBuzz())
        val drawer = Drawer(driver)
        val font = loadFontImageMap("../../data/fonts/Platypi-Regular.ttf", 48.0)
        val target = renderTarget(64, 64, 1.0) { colorBuffer(type = ColorType.FLOAT32) }
        drawer.isolatedWithTarget(target) {
            ortho(target)
            clear(ColorRGBa.BLACK)
            fontMap = font
            fill = ColorRGBa.WHITE
            text("T", 16.0, 52.0)
        }
        val pixel = floats(target.colorBuffer(0))
        // rows from the top in drawer coordinates, row 0 of the color buffer is its bottom row
        val lit = List(64) { y -> (0 until 64).count { x -> pixel(x, 63 - y).r > 0.5 } }
        val glyphRows = lit.indices.filter { lit[it] > 0 }
        assertTrue(glyphRows.isNotEmpty(), "nothing was drawn")
        // the bar of a T is at its top: the widest row is its first
        val widest = glyphRows.maxBy { lit[it] }
        assertTrue(widest - glyphRows.first() < (glyphRows.last() - glyphRows.first()) / 3, "rows ${glyphRows.first()}..${glyphRows.last()}, widest $widest")
        assertTrue(glyphRows.last() <= 53, "the baseline is at 52, rows go to ${glyphRows.last()}")
    }
}
