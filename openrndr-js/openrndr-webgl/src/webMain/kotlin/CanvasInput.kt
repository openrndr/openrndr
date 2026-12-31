package org.openrndr.webgl

import org.openrndr.CharacterEvent
import org.openrndr.KeyEvent
import org.openrndr.KeyEventType
import org.openrndr.KeyModifier
import org.openrndr.MouseButton
import org.openrndr.MouseEvent
import org.openrndr.MouseEventType
import org.openrndr.Program
import org.openrndr.internal.KeyboardDriver
import org.openrndr.math.Vector2
import web.events.EventType
import web.events.addEventListener
import web.html.HTMLCanvasElement
import web.mouse.AUXILIARY
import web.mouse.MAIN
import web.mouse.SECONDARY
import web.mouse.WheelEvent
import web.keyboard.KeyboardEvent as HtmlKeyboardEvent
import web.mouse.MouseButton as HtmlMouseButton
import web.mouse.MouseEvent as HtmlMouseEvent

/**
 * The keyboard, mouse, touch, pen and pinch input of a canvas for a program.
 *
 * The events are triggered when the browser reports them and wait for [deliver], which an application calls at the
 * start of a frame. It does not depend on what the canvas is drawn with.
 */
class CanvasInput(private val canvas: HTMLCanvasElement, private val program: Program) {
    /** where the pointer was seen last, in the pixels of the page */
    var cursorPosition: Vector2 = Vector2.ZERO
        private set

    init {
        // keyboard
        canvas.addEventListener(EventType("keydown"), {
            it as HtmlKeyboardEvent
            val event = keyEvent(if (it.repeat) KeyEventType.KEY_REPEAT else KeyEventType.KEY_DOWN, it)
            if (it.repeat) {
                program.keyboard.keyRepeat.trigger(event)
            } else {
                program.keyboard.keyDown.trigger(event)
            }
            // a printable key has a key value of a single character, which can be a surrogate pair. Shortcuts with
            // ctrl or meta type no characters, except ctrl+alt which is how AltGr is reported on Windows
            val text = it.key
            val printable = text.length == 1 || (text.length == 2 && text[0].isHighSurrogate())
            val shortcut = (it.ctrlKey && !it.altKey) || it.metaKey
            if (printable && !shortcut && !it.isComposing) {
                for (character in text) {
                    program.keyboard.character.trigger(CharacterEvent(character, emptySet()))
                }
            }
        })

        canvas.addEventListener(EventType("keyup"), {
            it as HtmlKeyboardEvent
            program.keyboard.keyUp.trigger(keyEvent(KeyEventType.KEY_UP, it))
        })

        // mouse
        var lastDragPosition = Vector2.ZERO
        var down = false
        canvas.addEventListener(EventType("mousedown"), {
            it as HtmlMouseEvent
            down = true
            val x = it.offsetX
            val y = it.offsetY
            lastDragPosition = Vector2(x, y)

            program.mouse.buttonDown.trigger(
                MouseEvent(
                    lastDragPosition,
                    Vector2.ZERO,
                    Vector2.ZERO,
                    MouseEventType.BUTTON_DOWN,
                    when (it.button) {
                        HtmlMouseButton.MAIN -> MouseButton.LEFT
                        HtmlMouseButton.AUXILIARY -> MouseButton.CENTER
                        HtmlMouseButton.SECONDARY -> MouseButton.RIGHT
                    },
                    emptySet()
                )
            )
        })

        canvas.addEventListener(EventType("contextmenu"), {
            it.preventDefault()
        })

        canvas.addEventListener(EventType("mouseup"), {
            it as HtmlMouseEvent
            down = false

            program.mouse.buttonUp.trigger(
                MouseEvent(
                    lastDragPosition,
                    Vector2.ZERO,
                    Vector2.ZERO,
                    MouseEventType.BUTTON_UP,
                    when (it.button) {
                        HtmlMouseButton.MAIN -> MouseButton.LEFT
                        HtmlMouseButton.AUXILIARY -> MouseButton.CENTER
                        HtmlMouseButton.SECONDARY -> MouseButton.RIGHT
                    },
                    emptySet()
                )
            )
        })

        canvas.addEventListener(EventType("wheel"), {
            it as WheelEvent
            // a wheel event with the control key held is a trackpad pinch, see listenToTouchInput
            if (it.ctrlKey) return@addEventListener
            program.mouse.scrolled.trigger(
                MouseEvent(
                    cursorPosition,
                    Vector2(it.deltaX, it.deltaY),
                    Vector2.ZERO,
                    MouseEventType.SCROLLED,
                    MouseButton.NONE,
                    emptySet()
                )
            )
        })

        canvas.addEventListener(EventType("pointermove"), {
            it as HtmlMouseEvent
            val x = it.offsetX
            val y = it.offsetY
            cursorPosition = Vector2(x, y)
            program.mouse.moved.trigger(
                MouseEvent(
                    cursorPosition,
                    Vector2.ZERO,
                    Vector2.ZERO,
                    MouseEventType.MOVED,
                    MouseButton.NONE,
                    emptySet()
                )
            )
        })

        canvas.addEventListener(EventType("mousemove"), {
            if (down) {
                it as HtmlMouseEvent
                val x = it.offsetX
                val y = it.offsetY
                cursorPosition = Vector2(x, y)
                program.mouse.dragged.trigger(
                    MouseEvent(
                        cursorPosition,
                        Vector2.ZERO,
                        cursorPosition - lastDragPosition,
                        MouseEventType.MOVED,
                        MouseButton.NONE,
                        emptySet()
                    )
                )
                lastDragPosition = cursorPosition
            }
        })


        // touches, pens and pinches
        listenToTouchInput(canvas, program)
    }

    /**
     * Creates a [KeyEvent] for [e], the key id identifies the physical key, special keys are named like on the JVM
     */
    private fun keyEvent(type: KeyEventType, e: HtmlKeyboardEvent): KeyEvent {
        val driver = KeyboardDriver.instance as KeyboardDriverWebGL
        val key = driver.getKeyIdForCode(e.code.toString())
        val name = driver.getKeyName(key).takeIf { it != "<null>" } ?: e.key
        return KeyEvent(type, key, name, getModifiers(e))
    }

    private fun getModifiers(e: HtmlKeyboardEvent): Set<KeyModifier> {
        val set = mutableSetOf<KeyModifier>()
        if (e.ctrlKey) set.add(KeyModifier.CTRL)
        if (e.altKey) set.add(KeyModifier.ALT)
        if (e.metaKey) set.add(KeyModifier.SUPER)
        if (e.shiftKey) set.add(KeyModifier.SHIFT)
        return set
    }

    /** Delivers the input events that were triggered since the last time, to the listeners of the program. */
    fun deliver() {
        program.keyboard.keyDown.deliver()
        program.keyboard.keyUp.deliver()
        program.keyboard.keyRepeat.deliver()
        program.keyboard.character.deliver()
        program.mouse.entered.deliver()
        program.mouse.moved.deliver()
        program.mouse.scrolled.deliver()
        program.mouse.buttonDown.deliver()
        program.mouse.dragged.deliver()
        program.mouse.buttonUp.deliver()
        program.mouse.exited.deliver()
        program.pointers.deliver()
        program.gestures.deliver()
    }

    /**
     * Lets the browser know which touches the program handles itself, by what it listens to. Called once the program
     * is set up.
     */
    fun updateTouchAction() = updateTouchAction(canvas, program)
}
