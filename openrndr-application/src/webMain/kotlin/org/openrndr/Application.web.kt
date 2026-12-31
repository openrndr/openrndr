package org.openrndr

import io.github.oshai.kotlinlogging.KotlinLogging
import org.openrndr.color.ColorProfile
import org.openrndr.math.Vector2
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine

private val logger = KotlinLogging.logger {}
var applicationBaseFunc: (() -> ApplicationBase)? = null

/**
 * Makes the application base that is used instead of the one of [applicationBaseFunc], when it is set. A graphics
 * back-end that falls back on another one sets this, so that it does not matter which of the two is initialized
 * last.
 */
var preferredApplicationBaseFunc: (() -> ApplicationBase)? = null

/** The application base of programs: the preferred one, or else the one of [applicationBaseFunc]. */
internal fun applicationBase(): ApplicationBase =
    (preferredApplicationBaseFunc ?: applicationBaseFunc)?.invoke() ?: error("applicationBaseFunc not set")

fun launch(block: suspend () -> Unit) {
    block.startCoroutine(object : Continuation<Unit> {
        override val context: CoroutineContext get() = EmptyCoroutineContext
        override fun resumeWith(result: Result<Unit>) {
            // without this, exceptions thrown while setting up or running the program are lost
            result.onFailure { logger.error(it) { "application failed: ${it.stackTraceToString()}" } }
        }
    })
}

/**
 * Application interface
 */
actual abstract class Application {
    actual abstract var program: Program
    actual abstract var configuration: Configuration

    internal actual fun run() {
        logger.info { "run()" }
         launch {
            logger.debug { "calling setup()" }
            setup()
            logger.debug { "calling loop()" }
            loop()
        }
        logger.debug { "launched" }
    }

    actual abstract fun requestDraw()
    actual abstract fun requestFocus()

    actual abstract fun exit()
    actual abstract suspend fun setup()

    actual abstract fun loop()
    actual abstract var clipboardContents: String?
    actual abstract var windowTitle: String

    actual abstract var windowHitTest: ((Vector2) -> Hit)?

    actual abstract var windowPosition: Vector2
    actual abstract var windowSize: Vector2
    actual abstract var cursorPosition: Vector2
    actual abstract var cursorVisible: Boolean
    actual abstract var cursorHideMode: MouseCursorHideMode
    actual abstract var cursorType: CursorType

    actual abstract fun windowClose()
    actual abstract fun windowMinimize()
    actual abstract fun windowMaximize()
    actual abstract fun windowFullscreen(mode: Fullscreen)

    actual abstract val seconds: Double

    actual abstract var presentationMode: PresentationMode

    actual open var textInputArea: TextInputArea? = null
    actual open var textInputActive: Boolean = true
    actual abstract var windowContentScale: Double
    actual open val windowColorProfile: ColorProfile
        get() = ColorProfile.SRGB
    actual open val windowHdrHeadroom: Double
        get() = 1.0
    actual open val windowSdrWhiteLevel: Double
        get() = 1.0
    actual abstract var windowMultisample: WindowMultisample
    actual abstract var windowResizable: Boolean
}

/**
 * Runs [program] as a synchronous application with the given [configuration].
 * @see application
 */
actual fun application(program: Program, configuration: Configuration) {
    logger.info { "application, ${program}, ${configuration}" }
    val applicationBase = applicationBase()
    val application = applicationBase.build(program, configuration)
    logger.info { "application built, calling application.run()" }
    application.run()
}