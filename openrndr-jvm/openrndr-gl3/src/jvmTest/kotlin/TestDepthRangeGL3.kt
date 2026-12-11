import org.openrndr.color.ColorRGBa
import org.openrndr.draw.ColorFormat
import org.openrndr.draw.ColorType
import org.openrndr.draw.DepthRange
import org.openrndr.draw.isolatedWithTarget
import org.openrndr.draw.renderTarget
import org.openrndr.internal.Driver
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * With a depth range of zero to one, geometry at a negative clip space depth is clipped, with the default range of
 * minus one to one it is drawn
 */
class TestDepthRangeGL3 : AbstractApplicationTestFixture() {

    @Test
    fun `negative depths are clipped in a zero to one depth range`() {
        if (!Driver.instance.properties.hasZeroToOneDepth) return
        val target = renderTarget(16, 16, 1.0) {
            colorBuffer(ColorFormat.RGBa, ColorType.FLOAT32)
        }
        val data = ByteBuffer.allocateDirect(16 * 16 * 16).order(ByteOrder.nativeOrder())
        fun red(range: DepthRange): Float {
            program.drawer.isolatedWithTarget(target) {
                ortho(target)
                // every vertex ends up at a depth of -0.5 in normalized device coordinates
                projection = projection.copy(c2r2 = 0.0, c3r2 = -0.5)
                clear(ColorRGBa.BLACK)
                drawStyle.depthRange = range
                fill = ColorRGBa.RED
                stroke = null
                rectangle(0.0, 0.0, 16.0, 16.0)
            }
            target.colorBuffer(0).read(data, ColorFormat.RGBa, ColorType.FLOAT32)
            return data.getFloat((8 * 16 + 8) * 16)
        }
        assertEquals(1f, red(DepthRange.MINUS_ONE_TO_ONE), "minus one to one")
        assertEquals(0f, red(DepthRange.ZERO_TO_ONE), "zero to one")
        // the range is reset for draws that don't ask for it
        assertEquals(1f, red(DepthRange.MINUS_ONE_TO_ONE), "minus one to one again")
        target.colorBuffer(0).destroy()
        target.destroy()
    }
}
