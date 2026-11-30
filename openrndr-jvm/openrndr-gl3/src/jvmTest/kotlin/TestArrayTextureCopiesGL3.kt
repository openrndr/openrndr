import org.openrndr.color.ColorRGBa
import org.openrndr.draw.*
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Copies to and from array texture layers are sized in texels, they must not depend on the content scale of the
 * program, which is 2 in the test application
 */
class TestArrayTextureCopiesGL3 : AbstractApplicationTestFixture() {

    @Test
    fun `layers are copied between color buffers and array textures`() {
        val source = colorBuffer(32, 32, contentScale = 1.0, type = ColorType.FLOAT32)
        source.fill(ColorRGBa(0.25, 0.5, 0.75, 1.0))
        val a = arrayTexture(32, 32, 2, ColorFormat.RGBa, ColorType.FLOAT32)
        val b = arrayTexture(32, 32, 2, ColorFormat.RGBa, ColorType.FLOAT32)
        val result = colorBuffer(32, 32, contentScale = 1.0, type = ColorType.FLOAT32)

        source.copyTo(a, 0)
        a.copyTo(0, b, 1)
        b.copyTo(1, result)

        result.shadow.download()
        val c = result.shadow[16, 16]
        assertTrue(abs(c.r - 0.25) < 1E-3 && abs(c.g - 0.5) < 1E-3 && abs(c.b - 0.75) < 1E-3, "got $c")

        listOf(source, result).forEach { it.destroy() }
        listOf(a, b).forEach { it.destroy() }
    }
}
