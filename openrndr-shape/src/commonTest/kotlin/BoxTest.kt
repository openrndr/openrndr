import org.openrndr.math.Vector3
import org.openrndr.shape.Box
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
}
