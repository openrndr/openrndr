import kotlinx.coroutines.test.runTest
import org.openrndr.Configuration
import org.openrndr.WindowMultisample
import org.openrndr.draw.DrawPrimitive
import org.openrndr.draw.vertexBuffer
import org.openrndr.draw.vertexFormat
import org.openrndr.math.Vector3
import org.openrndr.ProgramImplementation
import org.openrndr.color.ColorRGBa
import org.openrndr.draw.Session
import org.openrndr.internal.Driver
import org.openrndr.webgpu.ApplicationWebGPU
import org.openrndr.webgpu.DriverWebGPU
import web.dom.ElementId
import web.dom.document
import web.html.HTMLCanvasElement
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The canvas of a WebGPU application over several frames.
 */
class TestCanvasWebGPU {
    @BeforeTest
    fun canvas() = useOffscreenCanvasWhereNeeded()

    private suspend fun withApplication(
        multisample: WindowMultisample = WindowMultisample.Disabled,
        test: suspend (ApplicationWebGPU, HTMLCanvasElement, DriverWebGPU) -> Unit
    ) {
        val configuration = Configuration()
        configuration.multisample = multisample
        document.getElementById(ElementId(configuration.canvasId))?.remove()
        val canvas = document.createElement("canvas") as HTMLCanvasElement
        canvas.id = ElementId(configuration.canvasId)
        canvas.setAttribute("style", "width: 200px; height: 100px")
        document.body.appendChild(canvas)
        val application = ApplicationWebGPU(ProgramImplementation(), configuration)
        try {
            application.setup()
            test(application, canvas, Driver.instance as DriverWebGPU)
        } finally {
            Session.root.end()
            closeDriver()
        }
    }

    private fun ApplicationWebGPU.draw(color: ColorRGBa) {
        @Suppress("DEPRECATION")
        program.drawer.reset()
        program.drawer.ortho()
        program.drawer.clear(ColorRGBa.BLACK)
        program.drawer.stroke = null
        program.drawer.fill = color
        program.drawer.rectangle(0.0, 0.0, program.width.toDouble(), program.height.toDouble())
    }

    // That a frame stays on the canvas while the program draws nothing, as with PresentationMode.MANUAL, is not
    // tested here: the browser does not give the pixels of a canvas of WebGPU after it has shown them. The "still"
    // program of openrndr-webgpu-js-demo shows it.

    @Test
    fun multisamplesTheCanvasWhenTheConfigurationAsksForIt() = runTest {
        // how many pixels of a red triangle with a slanted edge are neither red nor black
        suspend fun partlyCovered(multisample: WindowMultisample): Int {
            var count = 0
            withApplication(multisample) { application, _, driver ->
                assertEquals(multisample, application.windowMultisample)
                val drawer = application.program.drawer
                @Suppress("DEPRECATION")
                drawer.reset()
                drawer.ortho()
                drawer.clear(ColorRGBa.BLACK)
                drawer.stroke = null
                drawer.fill = ColorRGBa.RED
                // a triangle of a vertex buffer: the drawer smooths the edges of shapes itself
                val triangle = vertexBuffer(vertexFormat { position(3) }, 3)
                triangle.put {
                    write(Vector3(10.0, 10.0, 0.0)); write(Vector3(190.0, 37.0, 0.0)); write(Vector3(10.0, 90.0, 0.0))
                }
                drawer.vertexBuffer(triangle, DrawPrimitive.TRIANGLES)
                driver.submit()
                val pixels = driver.surface.readPixels()
                assertEquals(1.0, pixels.color(pixels.width / 5, pixels.height / 2).r, 0.01)
                for (y in 0 until pixels.height) for (x in 0 until pixels.width) {
                    val red = pixels.color(x, y).r
                    if (red > 0.02 && red < 0.98) count++
                }
                assertEquals(emptyList(), driver.surface.errors.take())
            }
            return count
        }
        assertEquals(0, partlyCovered(WindowMultisample.Disabled))
        assertTrue(partlyCovered(WindowMultisample.SampleCount(4)) > 20)
    }

    @Test
    fun drawsOnACanvasThatChangesSize() = runTest {
        withApplication { application, canvas, driver ->
            application.draw(ColorRGBa.RED)
            driver.submit()
            var pixels = driver.surface.readPixels()
            assertEquals(canvas.width, pixels.width)
            assertEquals(1.0, pixels.color(pixels.width - 1, pixels.height - 1).r, 0.01)
            nextFrame()

            // larger, then smaller: the buffers of the canvas follow
            for ((width, height) in listOf(300 to 150, 120 to 60)) {
                canvas.width = width
                canvas.height = height
                application.draw(ColorRGBa.GREEN)
                driver.submit()
                pixels = driver.surface.readPixels()
                assertEquals(width, pixels.width)
                assertEquals(height, pixels.height)
                assertEquals(1.0, pixels.color(width - 1, height - 1).g, 0.01)
                assertEquals(0.0, pixels.color(width - 1, height - 1).r, 0.01)
                nextFrame()
            }
        }
    }
}
