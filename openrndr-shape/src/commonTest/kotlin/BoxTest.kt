import org.openrndr.math.Vector3
import org.openrndr.shape.Box
import org.openrndr.shape.bounds
import kotlin.test.Test
import kotlin.test.assertEquals

class BoxTest {
    @Test
    fun fromCenterPreservesDepth() {
        val center = Vector3(1.0, 2.0, 3.0)
        val box = Box.fromCenter(center, 2.0, 4.0, 8.0)

        assertEquals(Vector3(2.0, 4.0, 8.0), box.dimensions)
        assertEquals(center, box.center)
    }

    @Test
    fun mapToScalesRelativeToSourceCorner() {
        val source = Box(1.0, 2.0, 3.0, 2.0, 4.0, 8.0)
        val target = Box(-3.0, 5.0, 7.0, 8.0, 2.0, 16.0)
        val transform = source.mapTo(target)

        assertEquals(target.corner.xyz1, transform * source.corner.xyz1)
        assertEquals(target.center.xyz1, transform * source.center.xyz1)
        assertEquals(target.position(1.0, 1.0, 1.0).xyz1, transform * source.position(1.0, 1.0, 1.0).xyz1)
    }

    @Test
    fun boundsIncludeBothEndsOfReversedBoxes() {
        val reversed = Box(6.0, 8.0, 10.0, -8.0, -10.0, -12.0)
        val inner = Box(0.0, 0.0, 0.0, 1.0)

        assertEquals(reversed.normalized, listOf(reversed, inner).bounds)
    }
}
