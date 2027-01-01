import kotlinx.coroutines.test.runTest
import org.openrndr.Configuration
import org.openrndr.ProgramImplementation
import org.openrndr.preferredApplicationBaseFunc
import org.openrndr.color.ColorRGBa
import org.openrndr.draw.Session
import org.openrndr.internal.Driver
import org.openrndr.webgl.DriverWebGL
import org.openrndr.webgpu.ApplicationBaseWebGPU
import org.openrndr.webgpu.ApplicationWebGPU
import org.openrndr.webgpu.DriverWebGPU
import web.dom.ElementId
import web.dom.document
import web.html.HTMLCanvasElement
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import org.openrndr.launch
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** makes the browser answer that it has no adapter for WebGPU, returns what it answered with before */
private fun withoutAdapter(): JsAny = js(
    """(function () {
        var original = navigator.gpu.requestAdapter;
        navigator.gpu.requestAdapter = function () { return Promise.resolve(null); };
        return original;
    })()"""
)

private fun restoreAdapter(original: JsAny): Unit = js("navigator.gpu.requestAdapter = original")

/**
 * Which application draws a program.
 */
class TestFallbackWebGPU {
    @BeforeTest
    fun canvas() = useOffscreenCanvasWhereNeeded()


    private fun canvas(configuration: Configuration) {
        document.getElementById(ElementId(configuration.canvasId))?.remove()
        val canvas = document.createElement("canvas") as HTMLCanvasElement
        canvas.id = ElementId(configuration.canvasId)
        canvas.setAttribute("style", "width: 200px; height: 100px")
        document.body.appendChild(canvas)
    }

    @Test
    fun theModuleMakesItselfTheApplicationOfPrograms() {
        assertTrue(preferredApplicationBaseFunc?.invoke() is ApplicationBaseWebGPU)
    }

    @Test
    fun drawsWithWebGPUWhenTheBrowserHasIt() = runTest {
        val configuration = Configuration()
        canvas(configuration)
        val application = ApplicationBaseWebGPU().build(ProgramImplementation(), configuration) as ApplicationWebGPU
        try {
            application.setup()
            assertNull(application.fallback)
            assertTrue(Driver.instance is DriverWebGPU)
        } finally {
            Session.root.end()
            closeDriver()
        }
    }

    @Test
    fun drawsWithWebGLWhenThereIsNoAdapter() = runTest {
        val configuration = Configuration()
        canvas(configuration)
        val program = ProgramImplementation()
        val application = ApplicationBaseWebGPU().build(program, configuration) as ApplicationWebGPU
        val original = withoutAdapter()
        try {
            application.setup()
            assertNotNull(application.fallback)
            assertTrue(Driver.instance is DriverWebGL)
            assertTrue(program.application === application.fallback)
            // the program draws
            program.drawer.clear(ColorRGBa.PINK)
            program.drawer.circle(100.0, 50.0, 20.0)
        } finally {
            restoreAdapter(original)
            Session.root.end()
            closeDriver()
        }
    }

    @Test
    fun leavesTheCoroutinesOfAProgramThatIsDrawnWithWebGLWhenItIsClosed() = runTest {
        val configuration = Configuration()
        canvas(configuration)
        val program = ProgramImplementation()
        val application = ApplicationBaseWebGPU().build(program, configuration) as ApplicationWebGPU
        val original = withoutAdapter()
        try {
            application.setup()
            assertNotNull(application.fallback)
            var ran = false
            program.launch { ran = true }
            // the application of WebGL is the one of the program, and is not closed by this
            application.close()
            assertFalse(program.dispatcher.stopped)
            program.dispatcher.execute()
            assertTrue(ran)
        } finally {
            restoreAdapter(original)
            Session.root.end()
            closeDriver()
        }
    }
}
