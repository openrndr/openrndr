import kotlinx.coroutines.test.runTest
import org.openrndr.color.ColorRGBa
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
        // a width that is not a multiple of 64 pixels, so that the rows of the read back are padded
        val surface = SurfaceWebGPU.create(createCanvas(100, 48))
        val clear = ColorRGBa(0.0, 0.0, 1.0, 1.0)
        surface.pass(clear) { }
        val pixels = surface.readPixels()
        assertEquals(100, pixels.width)
        assertEquals(48, pixels.height)
        assertColor(clear, pixels.color(0, 0))
        assertColor(clear, pixels.color(99, 47))
        surface.close()
    }
}
