import org.openrndr.color.ColorRGBa
import org.openrndr.draw.*
import org.openrndr.internal.Driver
import org.openrndr.internal.vulkan.DriverVulkan
import org.openrndr.math.Polar
import org.openrndr.math.Vector2
import org.openrndr.shape.Circle
import org.openrndr.shape.Shape
import org.openrndr.shape.ShapeContour
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Lists of contours and shapes are drawn with fewer draw calls than the contours take one by one, and draw the same
 */
class TestContourBatchesVulkan {
    private lateinit var driver: DriverVulkan
    private val size = 128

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

    private fun ngon(center: Vector2, n: Int, outer: Double, inner: Double = outer) = ShapeContour.fromPoints(
        List(n) { i -> center + Polar(i * 360.0 / n, if (i % 2 == 0) outer else inner).cartesian }, closed = true
    )

    /** the centers of a grid of 4 by 4 */
    private val centers = List(16) { Vector2(16.0 + (it % 4) * 32.0, 16.0 + (it / 4) * 32.0) }

    /** hexagons, stars, circles and open contours, [radius] 10 keeps them apart */
    private fun mixed(radius: Double) = centers.mapIndexed { i, c ->
        when (i % 4) {
            0 -> ngon(c, 6, radius)
            1 -> ngon(c, 10, radius, radius * 0.4)
            2 -> Circle(c, radius).contour
            else -> ShapeContour.fromPoints(listOf(c - Vector2(radius, 0.0), c + Vector2(0.0, radius * 0.5), c + Vector2(radius, 0.0)), closed = false)
        }
    }

    /** the pixels and the number of draw calls of [draw] */
    private fun drawn(style: Drawer.() -> Unit, draw: Drawer.() -> Unit): Pair<List<Float>, Long> {
        val target = renderTarget(size, size, 1.0) { colorBuffer(type = ColorType.FLOAT32); depthBuffer() }
        val drawer = Drawer(driver)
        var draws = 0L
        drawer.isolatedWithTarget(target) {
            ortho(target)
            clear(ColorRGBa.TRANSPARENT)
            fill = ColorRGBa.PINK.opacify(0.5)
            stroke = ColorRGBa.WHITE.opacify(0.5)
            strokeWeight = 2.0
            style()
            val before = this@TestContourBatchesVulkan.driver.counts.draws
            draw()
            draws = this@TestContourBatchesVulkan.driver.counts.draws - before
        }
        val data = ByteBuffer.allocateDirect(size * size * 16).order(ByteOrder.nativeOrder())
        target.colorBuffer(0).read(data, ColorFormat.RGBa, ColorType.FLOAT32)
        target.destroy()
        return List(size * size * 4) { data.getFloat(it * 4) } to draws
    }

    /**
     * Asserts that the list of [contours] draws what the contours draw one by one, returns the draw calls of both.
     * With [strokesMerged] a few pixels on the edges of strokes may differ a little: the strokes of several loops in
     * one draw call are not rasterized exactly as those of one loop, as with `lineLoops`.
     */
    private fun assertSame(contours: List<ShapeContour>, strokesMerged: Boolean = false, style: Drawer.() -> Unit): Pair<Long, Long> {
        fun assertSame(expected: List<Float>, actual: List<Float>) {
            if (!strokesMerged) {
                assertEquals(expected, actual)
            } else {
                val differences = expected.indices.map { abs(expected[it] - actual[it]) }.filter { it > 0f }
                assertTrue(differences.size <= contours.size * 4 && differences.all { it < 0.1f }, "${differences.size} values differ, at most by ${differences.maxOrNull()}")
            }
        }
        val (single, singleDraws) = drawn(style) { for (contour in contours) contour(contour) }
        val (list, listDraws) = drawn(style) { contours(contours) }
        assertTrue(single.any { it > 0f }, "something is drawn")
        assertSame(single, list)
        val (shapes, _) = drawn(style) { shapes(contours.map { Shape(listOf(it)) }) }
        assertSame(single, shapes)
        return singleDraws to listDraws
    }

    @Test
    fun `convex fills that follow each other are drawn with a single draw call, in their order`() {
        // without strokes the contours may overlap: radius 24 makes neighbours overlap
        val (single, list) = assertSame(mixed(24.0)) { stroke = null }
        assertTrue(list < single, "$list draw calls instead of $single")
        // hexagons only: a single draw call
        val hexagons = centers.map { ngon(it, 6, 24.0) }
        assertEquals(16L to 1L, assertSame(hexagons) { stroke = null })
    }

    @Test
    fun `contours that are apart are filled and stroked with the draw calls of a fill and a stroke`() {
        val hexagons = centers.map { ngon(it, 6, 10.0) }
        val (single, list) = assertSame(hexagons, strokesMerged = true) { }
        assertEquals(4L, list, "a fill and the three passes of a stroke")
        assertEquals(64L, single)
        assertSame(mixed(10.0), strokesMerged = true) { }
        assertSame(mixed(10.0), strokesMerged = true) { drawStyle.paintOrder = PaintOrder.STROKE_FILL }
        assertSame(mixed(4.0), strokesMerged = true) { drawStyle.strokeAlignment = StrokeAlignment.OUTSIDE }
    }

    @Test
    fun `fills of contours that are apart share the draw calls of a convex fill and of a stenciled fill`() {
        // 4 hexagons and 4 circles are convex, 4 stars are stenciled with 5 draw calls, the open contours have no fill
        val (single, list) = assertSame(mixed(10.0)) { stroke = null }
        assertEquals(8L + 4 * 5, single)
        assertEquals(1L + 5, list)
        assertSame(mixed(10.0)) { stroke = null; drawStyle.fillRule = org.openrndr.shape.FillRule.EVEN_ODD }
    }

    @Test
    fun `contours that overlap are filled and stroked one by one`() {
        val (single, list) = assertSame(mixed(24.0)) { }
        assertEquals(single, list)
    }

    @Test
    fun `contours with a shade style are drawn one by one, in the bounds of each`() {
        val (single, list) = assertSame(centers.map { ngon(it, 6, 10.0) }) {
            stroke = null
            shadeStyle = shadeStyle { fragmentTransform = "x_fill.rgb = vec3(c_boundsPosition.xy, 0.0);" }
        }
        assertEquals(single, list)
    }
}
