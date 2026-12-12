import org.openrndr.color.ColorRGBa
import org.openrndr.draw.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertEquals

/** attachments of cubemaps and array textures are cleared as those of color buffers */
class TestTextureAttachmentClearsGL3 : AbstractApplicationTestFixture() {
    private fun red(colorBuffer: ColorBuffer): Float {
        val data = ByteBuffer.allocateDirect(2 * 2 * 16).order(ByteOrder.nativeOrder())
        colorBuffer.read(data, ColorFormat.RGBa, ColorType.FLOAT32)
        return data.getFloat(0)
    }

    @Test
    fun `sides of cubemaps and layers of array textures are cleared`() {
        val cube = cubemap(2, ColorFormat.RGBa, ColorType.FLOAT32, 1, session = null)
        renderTarget(2, 2, 1.0) { cubemap(cube, CubemapSide.POSITIVE_X) }.clearColor(0, ColorRGBa(0.25, 0.0, 0.0, 1.0))
        val side = colorBuffer(2, 2, 1.0, type = ColorType.FLOAT32)
        cube.copyTo(side, CubemapSide.POSITIVE_X)
        assertEquals(0.25f, red(side))

        val array = arrayTexture(2, 2, 2, ColorFormat.RGBa, ColorType.FLOAT32, 1)
        renderTarget(2, 2, 1.0) { arrayTexture(array, 1) }.clearColor(0, ColorRGBa(0.75, 0.0, 0.0, 1.0))
        val layer = colorBuffer(2, 2, 1.0, type = ColorType.FLOAT32)
        array.copyTo(1, layer)
        assertEquals(0.75f, red(layer))
    }
}
