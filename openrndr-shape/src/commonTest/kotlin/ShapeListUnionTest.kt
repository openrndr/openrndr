import org.openrndr.math.Vector2
import org.openrndr.shape.Circle
import org.openrndr.shape.LineSegment
import org.openrndr.shape.Rectangle
import org.openrndr.shape.Shape
import org.openrndr.shape.compound
import org.openrndr.shape.difference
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

    /** the number of shapes and contours and the areas of the shapes, in order of area */
    private fun digest(shapes: List<Shape>) =
        Triple(shapes.size, shapes.sumOf { it.contours.size }, shapes.map { (it.area * 1E6).toLong() / 1E6 }.sorted())

    private fun assertSameShapes(expected: List<Shape>, actual: List<Shape>) {
        val e = digest(expected)
        val a = digest(actual)
        assertEquals(e.first, a.first, "shapes")
        assertEquals(e.second, a.second, "contours")
        for (i in e.third.indices) assertEquals(e.third[i], a.third[i], 1E-5, "area of shape $i")
    }

    /** operands of one or two shapes each, some overlap those of other operands, some lie apart */
    private val operands = List(20) {
        val x = it % 5
        val y = it / 5
        val square = Rectangle.fromCenter(Vector2(x * 30.0, y * 30.0), if ((x + y) % 3 == 0) 20.0 else 40.0).shape
        if (it % 4 == 0) listOf(square, Circle(x * 30.0 + 200.0, y * 30.0, 8.0).shape) else listOf(square)
    }

    @Test
    fun shouldJoinListsOfShapesLikeJoiningThemOneAfterAnother() {
        val from = listOf(Rectangle(-100.0, -100.0, 50.0, 50.0).shape)
        var expected = from
        for (operand in operands) expected = union(expected, operand)
        assertSameShapes(expected, union(from, operands))
        assertSameShapes(union(from, operands[0]), union(from, listOf(operands[0])))
        assertSame(from, union(from, emptyList<List<Shape>>()))
    }

    @Test
    fun shouldSubtractListsOfShapesLikeSubtractingThemOneAfterAnother() {
        val from = listOf(Rectangle(-40.0, -40.0, 220.0, 160.0).shape, Rectangle(190.0, -20.0, 60.0, 140.0).shape)
        var expected = from
        for (operand in operands) expected = difference(expected, operand)
        assertSameShapes(expected, difference(from, operands))
        assertSameShapes(difference(from, operands[0]), difference(from, listOf(operands[0])))
        assertSame(from, difference(from, emptyList<List<Shape>>()))
    }

    @Test
    fun shouldBuildCompoundsLikeJoiningAndSubtractingOneAfterAnother() {
        val built = compound {
            difference {
                shape(Rectangle(-40.0, -40.0, 220.0, 160.0).shape)
                for (operand in this@ShapeListUnionTest.operands) shape(operand[0])
            }
        }
        var expected = listOf(Rectangle(-40.0, -40.0, 220.0, 160.0).shape)
        for (operand in operands) expected = difference(expected, listOf(operand[0]))
        assertSameShapes(expected, built)
    }
}
