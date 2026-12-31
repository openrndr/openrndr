import kotlinx.coroutines.test.runTest
import org.openrndr.color.ColorRGBa
import org.openrndr.shape.Rectangle
import org.openrndr.webgpu.SurfaceWebGPU
import web.dom.document
import web.html.HTMLCanvasElement
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

class TestSurfaceWebGPU {
    @BeforeTest
    fun canvas() = useOffscreenCanvasWhereNeeded()


    private fun createCanvas(width: Int, height: Int): HTMLCanvasElement {
        val canvas = document.createElement("canvas") as HTMLCanvasElement
        canvas.width = width
        canvas.height = height
        document.body.appendChild(canvas)
        return canvas
    }

    private fun assertColor(expected: ColorRGBa, actual: ColorRGBa) {
        assertEquals(expected.r, actual.r, 1.0 / 255.0)
        assertEquals(expected.g, actual.g, 1.0 / 255.0)
        assertEquals(expected.b, actual.b, 1.0 / 255.0)
        assertEquals(expected.alpha, actual.alpha, 1.0 / 255.0)
    }

    @Test
    fun clearsTheCanvas() = runTest {
        val surface = SurfaceWebGPU.create(createCanvas(64, 48))
        val clear = ColorRGBa(0.0, 0.0, 1.0, 1.0)
        surface.draw(clear)
        val pixels = surface.readPixels()
        assertEquals(64, pixels.width)
        assertEquals(48, pixels.height)
        assertColor(clear, pixels.color(0, 0))
        assertColor(clear, pixels.color(63, 47))
        surface.close()
    }

    @Test
    fun drawsARectangle() = runTest {
        // a width that is not a multiple of 64 pixels, so that the rows of the read back are padded
        val surface = SurfaceWebGPU.create(createCanvas(100, 80))
        val clear = ColorRGBa(0.0, 0.0, 0.0, 1.0)
        val red = ColorRGBa(1.0, 0.0, 0.0, 1.0)
        val green = ColorRGBa(0.0, 1.0, 0.0, 1.0)
        surface.draw(
            clear, listOf(
                Rectangle(10.0, 20.0, 30.0, 40.0) to red,
                Rectangle(60.0, 0.0, 40.0, 10.0) to green
            )
        )
        val pixels = surface.readPixels()
        // the corners of the red rectangle, and the pixels just outside of them
        assertColor(red, pixels.color(10, 20))
        assertColor(red, pixels.color(39, 59))
        assertColor(clear, pixels.color(9, 20))
        assertColor(clear, pixels.color(10, 19))
        assertColor(clear, pixels.color(40, 59))
        assertColor(clear, pixels.color(39, 60))
        // the green rectangle touches the top-right corner of the canvas
        assertColor(green, pixels.color(99, 0))
        assertColor(green, pixels.color(60, 9))
        assertColor(clear, pixels.color(59, 0))
        assertColor(clear, pixels.color(99, 10))
        surface.close()
    }
}
