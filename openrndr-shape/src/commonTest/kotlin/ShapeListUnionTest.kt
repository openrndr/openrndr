import org.openrndr.math.Vector2
import org.openrndr.shape.Circle
import org.openrndr.shape.LineSegment
import org.openrndr.shape.Rectangle
import org.openrndr.shape.Shape
import org.openrndr.shape.union
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

class ShapeListUnionTest {
    /** squares on a grid that overlap their neighbours, and some that lie apart */
    private val squares = List(7 * 7) {
        val x = it % 7
        val y = it / 7
        Rectangle.fromCenter(Vector2(x * 30.0, y * 30.0), if ((x + y) % 3 == 0) 20.0 else 40.0).shape
    }

    @Test
    fun shouldJoinAllShapesLikeJoiningThemOneAfterAnother() {
        val expected = squares.reduce { a, b -> a.union(b) }
        val union = squares.union()
        assertEquals(expected.contours.size, union.contours.size)
        assertEquals(expected.contours.sumOf { it.segments.size }, union.contours.sumOf { it.segments.size })
        assertEquals(expected.area, union.area, 1E-6)
        // also for a number of shapes that is not a power of two, and with curves
        val circles = List(5) { Circle(it * 15.0, 0.0, 10.0).shape }
        assertEquals(circles.reduce { a, b -> a.union(b) }.area, circles.union().area, 1E-6)
    }

    @Test
    fun shouldReturnTheShapeOfAListOfOne() {
        assertSame(squares[0], listOf(squares[0]).union())
        assertSame(Shape.EMPTY, emptyList<Shape>().union())
    }

    @Test
    fun shouldLeaveOutShapesWithOpenContours() {
        val open = LineSegment(0.0, 0.0, 100.0, 100.0).contour.shape
        val union = listOf(open, squares[0], open, squares[1]).union()
        assertEquals(squares[0].union(squares[1]).area, union.area, 1E-6)
        assertSame(Shape.EMPTY, listOf(open).union())
    }
}
