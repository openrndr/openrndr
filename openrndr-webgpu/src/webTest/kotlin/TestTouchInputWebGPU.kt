@file:OptIn(ExperimentalWasmJsInterop::class)

import kotlinx.coroutines.test.runTest
import org.openrndr.Configuration
import org.openrndr.PinchEvent
import org.openrndr.PointerEvent
import org.openrndr.math.Vector2
import org.openrndr.ProgramImplementation
import org.openrndr.draw.Session
import org.openrndr.webgpu.ApplicationWebGPU
import web.dom.ElementId
import web.dom.document
import web.html.HTMLCanvasElement
import kotlin.math.exp
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** dispatches a pointer event at ([x], [y]) in CSS pixels of [canvas] */
private fun dispatchPointer(canvas: HTMLCanvasElement, type: String, id: Int, pointerType: String, x: Double, y: Double): Unit = js(
    """(() => {
        const r = canvas.getBoundingClientRect();
        canvas.dispatchEvent(new PointerEvent(type, {
            pointerId: id, pointerType: pointerType, clientX: r.left + x, clientY: r.top + y,
            pressure: type === 'pointerup' ? 0 : 0.5, isPrimary: id === 1, bubbles: true, cancelable: true
        }));
    })()"""
)

private fun dispatchWheel(canvas: HTMLCanvasElement, deltaY: Double, ctrlKey: Boolean): Unit = js(
    "canvas.dispatchEvent(new WheelEvent('wheel', { deltaY: deltaY, ctrlKey: ctrlKey, bubbles: true, cancelable: true }))"
)

private fun touchAction(canvas: HTMLCanvasElement): String = js("canvas.style.touchAction")

/**
 * Touches, pens and pinches trigger the pointer and gesture events of the program of a WebGPU application, as they do
 * with WebGL: the cases of TestTouchInputWebGL. The events are postponed, the tests deliver them like a frame does.
 */
class TestTouchInputWebGPU {
    @BeforeTest
    fun canvas() = useOffscreenCanvasWhereNeeded()

    private suspend fun withApplication(
        prepare: (ProgramImplementation) -> Unit = { },
        test: (ApplicationWebGPU, HTMLCanvasElement) -> Unit
    ) {
        val configuration = Configuration()
        document.getElementById(ElementId(configuration.canvasId))?.remove()
        val canvas = document.createElement("canvas") as HTMLCanvasElement
        canvas.id = ElementId(configuration.canvasId)
        canvas.setAttribute("style", "width: 200px; height: 100px")
        document.body.appendChild(canvas)
        val program = ProgramImplementation()
        prepare(program)
        val application = ApplicationWebGPU(program, configuration)
        try {
            application.setup()
            test(application, canvas)
        } finally {
            Session.root.end()
            closeDriver()
        }
    }

    private fun close(expected: Vector2, actual: Vector2) =
        assertTrue((expected - actual).length < 1.0, "expected $expected, was $actual")

    @Test
    fun touchesArePointers() = runTest {
        withApplication { application, canvas ->
            val program = application.program
                val down = mutableListOf<PointerEvent>()
                val moved = mutableListOf<PointerEvent>()
                val up = mutableListOf<PointerEvent>()
                program.pointers.pointerDown.listen { down += it }
                program.pointers.moved.listen { moved += it }
                program.pointers.pointerUp.listen { up += it }

                dispatchPointer(canvas, "pointerdown", 7, "touch", 10.0, 20.0)
                dispatchPointer(canvas, "pointermove", 7, "touch", 15.0, 25.0)
                dispatchPointer(canvas, "pointerup", 7, "touch", 15.0, 25.0)
                application.deliverEvents()

                assertEquals(listOf(7L), down.map { it.pointerID })
                close(Vector2(10.0, 20.0), down.single().position)
                assertEquals(0.5, down.single().pressure)
                close(Vector2(15.0, 25.0), moved.single().position)
                close(Vector2(5.0, 5.0), moved.single().displacement)
                assertEquals(listOf(7L), up.map { it.pointerID })
        }
    }

    @Test
    fun cancelledTouchesAreUp() = runTest {
        withApplication { application, canvas ->
            val program = application.program
                val up = mutableListOf<PointerEvent>()
                program.pointers.pointerUp.listen { up += it }
                dispatchPointer(canvas, "pointerdown", 3, "touch", 10.0, 10.0)
                dispatchPointer(canvas, "pointercancel", 3, "touch", 10.0, 10.0)
                application.deliverEvents()
                assertEquals(listOf(3L), up.map { it.pointerID })
        }
    }

    @Test
    fun miceAreNotPointers() = runTest {
        withApplication { application, canvas ->
            val program = application.program
                val events = mutableListOf<PointerEvent>()
                program.pointers.pointerDown.listen { events += it }
                program.pointers.moved.listen { events += it }
                dispatchPointer(canvas, "pointerdown", 1, "mouse", 10.0, 10.0)
                dispatchPointer(canvas, "pointermove", 1, "mouse", 20.0, 10.0)
                application.deliverEvents()
                assertTrue(events.isEmpty())
        }
    }

    @Test
    fun twoTouchesPinch() = runTest {
        withApplication { application, canvas ->
            val program = application.program
                val pinches = mutableListOf<Pair<String, PinchEvent>>()
                program.gestures.pinchStarted.listen { pinches += "started" to it }
                program.gestures.pinchUpdated.listen { pinches += "updated" to it }
                program.gestures.pinchEnded.listen { pinches += "ended" to it }

                dispatchPointer(canvas, "pointerdown", 1, "touch", 10.0, 10.0)
                dispatchPointer(canvas, "pointerdown", 2, "touch", 50.0, 10.0)
                // the distance doubles, then halves
                dispatchPointer(canvas, "pointermove", 2, "touch", 90.0, 10.0)
                dispatchPointer(canvas, "pointermove", 2, "touch", 50.0, 10.0)
                dispatchPointer(canvas, "pointerup", 2, "touch", 50.0, 10.0)
                dispatchPointer(canvas, "pointerup", 1, "touch", 10.0, 10.0)
                application.deliverEvents()

                assertEquals(listOf("started", "updated", "updated", "ended"), pinches.map { it.first })
                assertEquals(2.0, pinches[1].second.scale, 1E-6)
                assertEquals(0.5, pinches[2].second.scale, 1E-6)
                // pinches are centred between the touches, and end where they were last updated
                close(Vector2(30.0, 10.0), pinches[0].second.position)
                close(Vector2(50.0, 10.0), pinches[1].second.position)
                close(Vector2(30.0, 10.0), pinches[2].second.position)
                close(Vector2(30.0, 10.0), pinches[3].second.position)
        }
    }

    @Test
    fun controlWheelIsATrackpadPinch() = runTest {
        withApplication { application, canvas ->
            val program = application.program
                val pinches = mutableListOf<PinchEvent>()
                var scrolled = 0
                program.gestures.pinchStarted.listen { pinches += it }
                program.gestures.pinchUpdated.listen { pinches += it }
                program.mouse.scrolled.listen { scrolled++ }

                dispatchWheel(canvas, -10.0, ctrlKey = true)
                application.deliverEvents()
                assertEquals(2, pinches.size)
                assertEquals(exp(0.1), pinches[1].scale, 1E-6)
                assertEquals(0, scrolled)

                dispatchWheel(canvas, 10.0, ctrlKey = false)
                application.deliverEvents()
                assertEquals(1, scrolled)
        }
    }

    @Test
    fun touchesAreNotScrollingWhenListenedTo() = runTest {
        withApplication { _, canvas ->
            assertEquals("", touchAction(canvas), "a program that does not listen to touches lets the page scroll")
        }
        // the program listens before it is set up, as one that listens in its setup does
        withApplication({ it.gestures.pinchUpdated.listen { } }) { _, canvas ->
            assertEquals("none", touchAction(canvas))
        }
    }
}
