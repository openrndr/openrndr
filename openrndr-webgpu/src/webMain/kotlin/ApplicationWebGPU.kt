package org.openrndr.webgpu

import io.github.oshai.kotlinlogging.KotlinLogging
import org.graphiks.webgpu.GPUDeviceLostReason
import js.numbers.JsNumbers.toKotlinDouble
import org.openrndr.*
import org.openrndr.draw.Drawer
import org.openrndr.draw.Session
import org.openrndr.draw.defaultFontUrl
import org.openrndr.draw.font.internal.CachingFontDriver
import org.openrndr.draw.font.internal.FontDriver
import org.openrndr.draw.font.internal.TextShapingDriver
import org.openrndr.fontdriver.harfbuzzjs.DEFAULT_FONT_URL
import org.openrndr.fontdriver.harfbuzzjs.FontDriverHarfBuzzJs
import org.openrndr.imagedriver.browser.ImageDriverBrowser
import org.openrndr.internal.Driver
import org.openrndr.internal.ImageDriver
import org.openrndr.internal.KeyboardDriver
import org.openrndr.math.Vector2
import org.openrndr.textshapingdriver.harfbuzzjs.TextShapingDriverHarfBuzzJs
import org.openrndr.webgl.ApplicationWebGL
import org.openrndr.webgl.CanvasInput
import org.openrndr.webgl.KeyboardDriverWebGL
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.Continuation
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.sync.withLock
import web.animations.requestAnimationFrame
import web.device.devicePixelRatio
import web.dom.ElementId
import web.dom.document
import web.html.HTMLCanvasElement
import web.performance.performance
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

private val logger = KotlinLogging.logger { }

/**
 * Gives [canvas] the size in CSS that it has now, in each direction in which its size on the page follows the number of
 * its pixels: that is found by changing the number, once.
 */
@OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
private fun pinCssSize(canvas: HTMLCanvasElement): Unit = js(
    """{
        var width = canvas.clientWidth, height = canvas.clientHeight;
        var pixelsWide = canvas.width, pixelsHigh = canvas.height;
        canvas.width = pixelsWide + 16;
        canvas.height = pixelsHigh + 16;
        var followsWidth = canvas.clientWidth !== width, followsHeight = canvas.clientHeight !== height;
        canvas.width = pixelsWide;
        canvas.height = pixelsHigh;
        if (followsWidth) canvas.style.width = width + 'px';
        if (followsHeight) canvas.style.height = height + 'px';
    }"""
)

/** Calls [callback] when [canvas] enters or leaves the view, which is [margin] larger than what is seen. */
@OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
private fun observeInView(canvas: HTMLCanvasElement, margin: String, callback: (Boolean) -> Unit): Unit = js(
    """new IntersectionObserver((entries) => {
        callback(entries[entries.length - 1].isIntersecting);
    }, { rootMargin: margin }).observe(canvas)"""
)

@OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
private fun hasWebGPU(): Boolean = js("!!(globalThis.navigator && globalThis.navigator.gpu)")

/**
 * Makes the driver draw on [canvas] while a coroutine runs, every time it goes on after it was suspended: several
 * coroutines that each draw on their own canvas can then wait next to each other.
 */
private class CanvasCurrent(
    private val application: ApplicationWebGPU, private val delegate: ContinuationInterceptor?
) : AbstractCoroutineContextElement(ContinuationInterceptor), ContinuationInterceptor {
    override fun <T> interceptContinuation(continuation: Continuation<T>): Continuation<T> {
        val current = object : Continuation<T> {
            override val context: CoroutineContext get() = continuation.context
            override fun resumeWith(result: Result<T>) = application.turn { continuation.resumeWith(result) }
        }
        // on the dispatcher the coroutine had
        return delegate?.interceptContinuation(current) ?: current
    }

    override fun releaseInterceptedContinuation(continuation: Continuation<*>) {
        delegate?.releaseInterceptedContinuation(continuation)
    }
}

/**
 * An application that draws its program on a canvas with WebGPU.
 *
 * This is the start of it: the program is set up and drawn every frame, and the canvas follows the size it has on the
 * page, with the input of the canvas. The applications of a page draw with one driver and one device, so what one
 * program makes can be drawn by another. In a browser without WebGPU the program is drawn with WebGL instead.
 */
class ApplicationWebGPU(override var program: Program, override var configuration: Configuration) : Application() {
    init {
        program.application = this
    }

    var canvas: HTMLCanvasElement? = null
        private set
    var driver: DriverWebGPU? = null
        private set

    /** what the driver keeps of the canvas of this application */
    var canvasState: CanvasWebGPU? = null
        private set

    /** the surface of the canvas of this application */
    val surface: SurfaceWebGPU? get() = canvasState?.surface
    private var drawRequested = true

    /** is the canvas in view, or close to it? */
    private var canvasInView = true
    private var referenceTime = 0.0

    private var input: CanvasInput? = null

    /** the application that draws the program with WebGL, when the browser has no WebGPU */
    var fallback: ApplicationWebGL? = null
        private set

    /**
     * Gives the canvas the number of pixels it covers on the page.
     *
     * @return true when that changed its size
     */
    private fun resizeCanvas(): Boolean {
        val canvas = canvas ?: return false
        val scale = windowContentScale
        val width = max(1.0, floor(canvas.clientWidth * scale)).toInt()
        val height = max(1.0, floor(canvas.clientHeight * scale)).toInt()
        if (canvas.width != width || canvas.height != height) {
            canvas.width = width
            canvas.height = height
            return true
        }
        return false
    }

    /**
     * Delivers the input and window events that were triggered since the previous frame. The events are postponed,
     * as on the other applications, so their listeners run at the start of the frame.
     */
    internal fun deliverEvents() {
        program.window.drop.deliver()
        program.window.dropTexts.deliver()
        program.window.sized.deliver()
        program.window.unfocused.deliver()
        program.window.focused.deliver()
        program.window.minimized.deliver()
        program.window.restored.deliver()
        input?.deliver()
    }

    override suspend fun setup() {
        // one application at a time makes the driver or adds its canvas to it, and loads what all of them share
        setupMutex.withLock { setupLocked() }
        // with WebGL instead: its application sets up the program too, next to the others
        fallback?.let {
            it.setup()
            return
        }
        val driver = driver ?: return
        val canvasState = canvasState ?: return
        // the programs are set up next to each other: whenever the set up of this one goes on, after it waited for an
        // image or a font, the driver draws on its canvas
        val programStart = performance.now().toKotlinDouble()
        withContext(CanvasCurrent(this, currentCoroutineContext()[ContinuationInterceptor])) {
            program.setup()
        }
        // the program listens to touches and pinches once it is set up
        input?.updateTouchAction()
        setupTimes = "$setupTimes, ${(performance.now().toKotlinDouble() - programStart).toInt()} for the program"
        logger.info { setupTimes }
    }

    private suspend fun setupLocked() {
        val canvas = document.getElementById(ElementId(configuration.canvasId)) as? HTMLCanvasElement
            ?: error("failed to get canvas #${configuration.canvasId}")
        this.canvas = canvas
        // a canvas without a size in CSS takes the size of its pixels, and would grow with every change of them
        pinCssSize(canvas)
        resizeCanvas()

        val setupStart = performance.now().toKotlinDouble()
        fun since(start: Double) = (performance.now().toKotlinDouble() - start).toInt()
        logger.debug { "requesting a WebGPU device" }
        // the translators of the shaders are fetched while the device is requested, in a browser that has WebGPU
        // a driver of which the device was lost draws nothing anymore: it is given up, and this application and the
        // ones after it get a new one
        (Driver.driver as? DriverWebGPU)?.let { if (it.deviceLost && !it.closed) it.close() }
        val translators = if (hasWebGPU() && (Driver.driver as? DriverWebGPU)?.closed != false) {
            ShaderTranslatorGlslangNaga.begin()
        } else null
        val shared = (Driver.driver as? DriverWebGPU)?.takeUnless { it.closed }
        val surface = try {
            if (shared != null) SurfaceWebGPU.create(canvas, shared.surface) else SurfaceWebGPU.create(canvas)
        } catch (e: Throwable) {
            // the canvas has no context yet, so it can still get one of WebGL. The application of WebGL makes itself
            // the application of the program, only the set up and the frames are passed on to it.
            logger.warn { "WebGPU is not available (${e.message}), the program is drawn with WebGL" }
            fallback = ApplicationWebGL(program, configuration)
            return
        }
        val deviceTime = since(setupStart)
        // shaders can be created without waiting once the translators are there
        val translatorStart = performance.now().toKotlinDouble()
        // WebGPU has 1 or 4 samples for a pixel
        val samples = if (configuration.multisample == WindowMultisample.Disabled) 1 else 4
        val driver = shared
            ?: DriverWebGPU(surface, (translators ?: ShaderTranslatorGlslangNaga.begin()).await(), samples)
        val canvasState = if (shared != null) driver.addCanvas(surface, samples) else driver.canvas
        if (shared == null) {
            // a lost device draws nothing anymore: say so once, instead of failing in every frame
            launch {
                val lost = surface.device.awaitLost().getOrNull()
                // not when the device was given up on purpose
                if (lost != null && lost.reason != GPUDeviceLostReason.Destroyed && !driver.closed) {
                    driver.deviceLost = true
                    logger.error { "the WebGPU device was lost (${lost.reason}: ${lost.message}), the programs are not drawn anymore" }
                }
            }
        }
        val translatorTime = since(translatorStart)
        this.driver = driver
        this.canvasState = canvasState
        // what the program and its drawer make is of the sessions of this application
        sessions = listOf(Session(null))
        // not with turn(): this waits for the fonts, and the applications that draw meanwhile each take their turn
        val previous = driver.makeCurrent(canvasState)
        try {
            setupProgram(canvas, driver, setupStart, deviceTime, translatorTime)
        } finally {
            driver.makeCurrent(previous)
        }
    }

    /**
     * the sessions of this application: its root session, and what the program left open on top of it. They are the
     * session stack while the application has its turn.
     */
    private var sessions: List<Session> = emptyList()

    /** the session that tracks what the program and its drawer make, which ends when the application is closed */
    val session: Session? get() = sessions.firstOrNull()

    /**
     * Runs [block] as this application: the driver draws on its canvas, and its sessions are the session stack, so
     * that what is made is of this application. Afterwards the application that had its turn goes on.
     */
    internal fun <T> turn(block: () -> T): T {
        val driver = driver ?: return block()
        val canvasState = canvasState ?: return block()
        // an application that is closed has no sessions anymore
        if (sessions.isEmpty() || driver.closed) return block()
        val previous = driver.makeCurrent(canvasState)
        val stack = Session.stack
        val others = stack.toList()
        stack.clear()
        stack.addAll(sessions)
        turns++
        try {
            return block()
        } finally {
            turns--
            if (turns == 0 && closedInTurn) {
                // the program closed its own application and ran on: the driver records again, for the others
                closedInTurn = false
                if (!driver.closed) {
                    driver.muted = false
                    driver.discard()
                }
            }
            // not of an application that was closed meanwhile: its sessions are ended
            if (!closed) sessions = stack.toList()
            stack.clear()
            stack.addAll(others)
            driver.makeCurrent(previous)
        }
    }

    /** how many turns of this application are going on, one in another */
    private var turns = 0

    /** set when the application was closed by its own program, in one of its turns */
    private var closedInTurn = false

    private suspend fun setupProgram(
        canvas: HTMLCanvasElement, driver: DriverWebGPU, setupStart: Double, deviceTime: Int, translatorTime: Int
    ) {
        fun since(start: Double) = (performance.now().toKotlinDouble() - start).toInt()
        val fontStart = performance.now().toKotlinDouble()
        if (KeyboardDriver.driver == null) {
            KeyboardDriver.driver = KeyboardDriverWebGL()
        }
        // images are decoded by the browser
        if (ImageDriver.driver == null) {
            ImageDriver.driver = ImageDriverBrowser()
        }
        // fonts and text shaping are backed by harfbuzzjs, which loads its WebAssembly module here
        if (FontDriver.driver == null) {
            FontDriver.driver = CachingFontDriver(FontDriverHarfBuzzJs.create())
        }
        if (TextShapingDriver.driver == null) {
            TextShapingDriver.driver = TextShapingDriverHarfBuzzJs()
        }
        // the default font is embedded, IBM Plex Mono like the default font on the JVM
        if (defaultFontUrl == null) {
            defaultFontUrl = DEFAULT_FONT_URL
        }

        val fontTime = since(fontStart)
        turn {
            program.drawer = Drawer(Driver.instance)
            ProgramRenderTargetWebGPU(driver, program).bind()
        }
        referenceTime = performance.now().toKotlinDouble()
        windowTitle = configuration.title

        val size = windowSize
        program.width = size.x.toInt()
        program.height = size.y.toInt()
        // the program is not drawn while its canvas is out of view, drawing starts a little before it enters; as
        // with the application of WebGL
        if (!configuration.drawOutOfView) {
            observeInView(canvas, "200px") { inView ->
                if (inView != canvasInView) {
                    canvasInView = inView
                    val event = WindowEvent(
                        if (inView) WindowEventType.RESTORED else WindowEventType.MINIMIZED,
                        windowPosition, windowSize, false
                    )
                    if (inView) program.window.restored.trigger(event) else program.window.minimized.trigger(event)
                }
            }
        }
        // keyboard, mouse, touches, pens and pinches
        val input = CanvasInput(canvas, program)
        this.input = input
        setupTimes = "the application was set up in ${since(setupStart)} ms before its program: $deviceTime for the device, " +
                "$translatorTime more for the shader translators, $fontTime for the fonts"
    }

    /** how long the parts of setting up took, for whoever wants to know why a program starts slowly */
    var setupTimes: String = ""
        private set
    private var firstFrame = true
    private var closed = false

    /**
     * Stops drawing the program, destroys what the program and its drawer made, and gives up its canvas. The device
     * is given up with the last application that draws with it.
     */
    fun close() {
        if (closed) return
        closed = true
        val inTurn = turns > 0
        // The coroutines of the program do not go on: they are cancelled and run once more to end, as this program,
        // before what it made is destroyed. Not those of a program that is drawn with WebGL: its application is not
        // closed by this.
        if (driver?.closed == false) {
            turn {
                if (fallback == null) program.dispatcher.stop()
                // what the program and its drawer made, while the device is still there
                sessions.firstOrNull()?.end()
            }
        } else if (fallback == null) {
            program.dispatcher.stop()
        }
        sessions = emptyList()
        canvasState?.let { driver?.removeCanvas(it) }
        // A program that closes its own application runs on until its frame, listener or coroutine ends, with the
        // canvas of another program current: until then nothing it draws is recorded.
        driver?.let {
            if (inTurn && !it.closed) {
                closedInTurn = true
                it.muted = true
            }
        }
    }

    companion object {
        private val setupMutex = Mutex()
    }

    override fun loop() {
        fallback?.let {
            it.loop()
            return
        }
        val driver = driver ?: return
        val canvasState = canvasState ?: return
        if (driver.deviceLost || closed) return
        // the driver draws on the canvas of this application, until the application that was drawing continues
        turn {
            if (resizeCanvas()) {
                program.window.sized.trigger(WindowEvent(WindowEventType.RESIZED, Vector2.ZERO, windowSize, true))
            }
            // events and launched coroutines are processed every frame, also when the program is not drawn
            deliverEvents()
            // not when a listener closed the application
            if (!closed) program.dispatcher.execute()
            // a requested frame is drawn once the canvas is in view; not when a listener or a coroutine closed the
            // application
            val inView = canvasInView || configuration.drawOutOfView
            if (!closed && inView && (presentationMode == PresentationMode.AUTOMATIC || drawRequested)) {
                drawRequested = false
                val size = windowSize
                program.width = size.x.toInt()
                program.height = size.y.toInt()

                @Suppress("DEPRECATION")
                program.drawer.reset()
                program.drawer.ortho()
                val frameStart = performance.now().toKotlinDouble()
                program.drawImpl()
                if (!closed) driver.submit()
                if (firstFrame) {
                    // the first frame makes the shaders and pipelines of what the program draws
                    firstFrame = false
                    val translator = driver.translator as? ShaderTranslatorGlslangNaga
                    logger.info {
                        "the first frame took ${(performance.now().toKotlinDouble() - frameStart).toInt()} ms" +
                                (translator?.let { ", ${it.translationTime.toInt()} of them for ${it.translationCount} shaders that were translated and ${it.cachedCount} of which the translation was kept" } ?: "")
                    }
                }
            } else if (!closed && !driver.closed) {
                // what the listeners and coroutines of a program that is not drawn recorded is sent to the GPU too
                driver.submit()
            }

        }
        if (closed) return
        requestAnimationFrame {
            loop()
        }
    }

    override fun requestDraw() {
        drawRequested = true
    }

    override fun requestFocus() {
        canvas?.focus()
    }

    override fun exit() {
        logger.warn { "an application in a browser does not exit" }
    }

    override val seconds: Double
        get() = (performance.now().toKotlinDouble() - referenceTime) / 1000.0

    override var presentationMode: PresentationMode = PresentationMode.AUTOMATIC

    override var windowTitle: String
        get() = document.title
        set(text) {
            document.title = text
        }

    override var windowSize: Vector2
        get() = Vector2(canvas?.clientWidth?.toDouble() ?: 0.0, canvas?.clientHeight?.toDouble() ?: 0.0)
        set(_) {
            error("the size of the canvas is set by the page")
        }

    override var windowContentScale: Double
        get() = min(configuration.maxContentScale, devicePixelRatio)
        set(_) {}

    override var windowPosition: Vector2
        get() = Vector2.ZERO
        set(_) {}

    /** what the canvas is drawn with: set it in the configuration, before the application starts */
    override var windowMultisample: WindowMultisample
        get() = when {
            fallback != null -> fallback!!.windowMultisample
            (canvasState?.sampleCount ?: 1) > 1 -> WindowMultisample.SampleCount(4)
            else -> WindowMultisample.Disabled
        }
        set(_) {
            logger.warn { "the multisampling of a canvas is set in the configuration, it can not be changed afterwards" }
        }

    override var windowResizable: Boolean
        get() = false
        set(_) {}

    override var windowHitTest: ((Vector2) -> Hit)?
        get() = null
        set(_) {
            logger.warn { "window hit test is not supported" }
        }

    override fun windowClose() {
    }

    override fun windowMaximize() {
    }

    override fun windowMinimize() {
    }

    override fun windowFullscreen(mode: Fullscreen) {
    }

    override var clipboardContents: String?
        get() = null
        set(_) {}

    override var cursorPosition: Vector2
        get() = input?.cursorPosition ?: Vector2.ZERO
        set(_) {}
    override var cursorVisible: Boolean = true
    override var cursorHideMode: MouseCursorHideMode = MouseCursorHideMode.HIDE
    override var cursorType: CursorType = CursorType.ARROW_CURSOR
}
