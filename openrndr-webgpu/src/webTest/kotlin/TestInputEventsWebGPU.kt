import kotlinx.coroutines.test.runTest
import org.openrndr.Configuration
import org.openrndr.KeyEventType
import org.openrndr.MouseButton
import org.openrndr.MouseEvent
import org.openrndr.MouseEventType
import org.openrndr.ProgramImplementation
import org.openrndr.draw.Session
import org.openrndr.internal.Driver
import org.openrndr.math.Vector2
import org.openrndr.webgpu.ApplicationWebGPU
import web.dom.ElementId
import web.dom.document
import web.html.HTMLCanvasElement
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** dispatches a mouse event with the main button at ([x], [y]) in CSS pixels of [canvas] */
private fun dispatchMouse(canvas: HTMLCanvasElement, type: String, x: Double, y: Double): Unit = js(
    """{
        const bounds = canvas.getBoundingClientRect();
        canvas.dispatchEvent(new MouseEvent(type, {
            clientX: bounds.left + x, clientY: bounds.top + y, button: 0, bubbles: true, cancelable: true
        }));
    }"""
)

private fun dispatchKey(canvas: HTMLCanvasElement, type: String, key: String, code: String): Unit = js(
    "canvas.dispatchEvent(new KeyboardEvent(type, { key: key, code: code, bubbles: true, cancelable: true }))"
)

/**
 * The mouse and keyboard events of the canvas reach the program of a WebGPU application, when the frame delivers
 * them.
 */
class TestInputEventsWebGPU {
    @BeforeTest
    fun canvas() = useOffscreenCanvasWhereNeeded()


    private suspend fun withApplication(test: (ApplicationWebGPU, HTMLCanvasElement) -> Unit) {
        val configuration = Configuration()
        document.getElementById(ElementId(configuration.canvasId))?.remove()
        val canvas = document.createElement("canvas") as HTMLCanvasElement
        canvas.id = ElementId(configuration.canvasId)
        canvas.setAttribute("style", "width: 200px; height: 100px")
        document.body.appendChild(canvas)
        val application = ApplicationWebGPU(ProgramImplementation(), configuration)
        try {
            application.setup()
            test(application, canvas)
        } finally {
            Session.root.end()
            Driver.driver = null
        }
    }

    @Test
    fun mouseButtonsWaitForTheFrame() = runTest {
        withApplication { application, canvas ->
            val program = application.program
            val events = mutableListOf<MouseEvent>()
            program.mouse.buttonDown.listen { events += it }
            program.mouse.buttonUp.listen { events += it }

            dispatchMouse(canvas, "mousedown", 10.0, 20.0)
            dispatchMouse(canvas, "mouseup", 10.0, 20.0)
            assertTrue(events.isEmpty())

            application.deliverEvents()
            assertEquals(listOf(MouseEventType.BUTTON_DOWN, MouseEventType.BUTTON_UP), events.map { it.type })
            assertEquals(MouseButton.LEFT, events[0].button)
            assertTrue((events[0].position - Vector2(10.0, 20.0)).length < 1.0, "was ${events[0].position}")

            application.deliverEvents()
            assertEquals(2, events.size, "an event is delivered once")
        }
    }

    @Test
    fun keysWaitForTheFrame() = runTest {
        withApplication { application, canvas ->
            val program = application.program
            val keys = mutableListOf<KeyEventType>()
            val characters = mutableListOf<Char>()
            program.keyboard.keyDown.listen { keys += it.type }
            program.keyboard.keyUp.listen { keys += it.type }
            program.keyboard.character.listen { characters += it.character }

            dispatchKey(canvas, "keydown", "a", "KeyA")
            dispatchKey(canvas, "keyup", "a", "KeyA")
            assertTrue(keys.isEmpty())

            application.deliverEvents()
            assertEquals(listOf(KeyEventType.KEY_DOWN, KeyEventType.KEY_UP), keys)
            assertEquals(listOf('a'), characters)
        }
    }
}
