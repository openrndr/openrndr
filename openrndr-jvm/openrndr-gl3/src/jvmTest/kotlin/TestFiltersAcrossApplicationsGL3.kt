import org.openrndr.color.ColorRGBa
import org.openrndr.draw.ColorFormat
import org.openrndr.draw.ColorType
import org.openrndr.draw.colorBuffer
import org.openrndr.filter.color.copy
import org.openrndr.filter.color.linearize
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The shared filters of openrndr-filter make their shaders for each application in its own context. Each test runs
 * in a new application, with the EGL backend in a new context: `./gradlew -Popenrndr.test.backend=egl`.
 */
class TestFiltersAcrossApplicationsGL3 : AbstractApplicationTestFixture() {
    private fun run() {
        val source = colorBuffer(4, 4, 1.0, ColorFormat.RGBa, ColorType.FLOAT32).apply { fill(ColorRGBa(0.25, 0.5, 0.75, 1.0)) }
        val target = colorBuffer(4, 4, 1.0, ColorFormat.RGBa, ColorType.FLOAT32)
        copy.apply(source, target)
        linearize.apply(source, source)
        val data = ByteBuffer.allocateDirect(4 * 4 * 16).order(ByteOrder.nativeOrder())
        target.read(data)
        val red = data.getFloat(0).toDouble()
        assertTrue(abs(red - 0.25) < 1E-4, "red was $red")
        source.destroy()
        target.destroy()
    }

    @Test
    fun `the first application uses the shared filters`() = run()

    @Test
    fun `a second application uses the shared filters`() = run()
}
