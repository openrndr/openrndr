package org.openrndr.application.sdl

import io.github.oshai.kotlinlogging.KotlinLogging
import org.openrndr.Program
import org.openrndr.WindowConfiguration
import org.openrndr.draw.ProgramRenderTarget

private val logger = KotlinLogging.logger { }

/**
 * The graphics API the SDL application draws with: how the driver is made, what windows need to be drawn to and how
 * they are presented. Everything else, windows, events and the loop, is the same for all of them.
 *
 * It is chosen with `-Dorg.openrndr.sdl.graphics`: `gl` for OpenGL or OpenGL ES as
 * [org.openrndr.internal.gl3.DriverGL3Configuration] says, or `vulkan` for the Vulkan backend of openrndr-vulkan,
 * which has to be on the class path. Without the property it is Vulkan when openrndr-vulkan is on the class path and
 * can make its driver on this machine, and OpenGL otherwise.
 */
interface GraphicsSDL {
    /** sets the SDL hints the graphics API needs, before SDL is initialized */
    fun configureHints()

    /**
     * Makes the driver and sets it as [org.openrndr.internal.Driver.driver], after SDL is initialized.
     * @param onMainThreadWork wakes the loop when other threads leave work for the main thread
     */
    fun createDriver(onMainThreadWork: () -> Unit)

    /** sets what the next window needs in [props], the properties it is created with, and in SDL's attributes */
    fun configureWindow(props: Int, configuration: WindowConfiguration)

    /** makes what the window [window] of [program] is drawn to and presented with */
    fun createSurface(window: Long, configuration: WindowConfiguration, program: Program): WindowSurfaceSDL

    /** the message of an exception when making [what] for a window failed with [error] */
    fun creationFailedMessage(what: String, error: String?, configuration: WindowConfiguration): String

    /** runs [block] with the primary context current and makes the context that was current current again */
    fun <T> withPrimaryContext(block: () -> T): T

    /** runs the work other threads left for the main thread */
    fun processMainThreadWork()

    /** releases the driver and what [createDriver] made, before SDL shuts down */
    fun shutdown()

    companion object {
        /** the graphics API of the process, see [GraphicsSDL] */
        val instance: GraphicsSDL by lazy {
            when (val name = System.getProperty("org.openrndr.sdl.graphics")) {
                null, "" -> vulkan()?.let { GraphicsSDLFallback(it, GraphicsSDLGL()) } ?: GraphicsSDLGL()
                "gl" -> GraphicsSDLGL()
                "vulkan" -> vulkan()
                    ?: throw IllegalStateException("org.openrndr.sdl.graphics is vulkan but openrndr-vulkan is not on the class path")

                else -> throw IllegalArgumentException("unknown value '$name' for org.openrndr.sdl.graphics, use gl or vulkan")
            }
        }

        /** the Vulkan backend of openrndr-vulkan, which this module doesn't depend on, null when it is not there */
        private fun vulkan(): GraphicsSDL? = try {
            Class.forName("org.openrndr.internal.vulkan.GraphicsSDLVulkan").getDeclaredConstructor()
                .newInstance() as GraphicsSDL
        } catch (e: ClassNotFoundException) {
            null
        }
    }
}

/**
 * [preferred] when it can make its driver, [fallback] otherwise: a machine may have no Vulkan library or no device
 * that the Vulkan backend can use. The hints of both are set, the driver is made before the first window.
 */
private class GraphicsSDLFallback(private val preferred: GraphicsSDL, private val fallback: GraphicsSDL) : GraphicsSDL {
    private var chosen = preferred

    override fun configureHints() {
        fallback.configureHints()
        preferred.configureHints()
    }

    override fun createDriver(onMainThreadWork: () -> Unit) {
        try {
            preferred.createDriver(onMainThreadWork)
        } catch (e: Throwable) {
            logger.warn(e) { "${preferred::class.simpleName} could not make its driver, using ${fallback::class.simpleName}" }
            chosen = fallback
            fallback.createDriver(onMainThreadWork)
        }
    }

    override fun configureWindow(props: Int, configuration: WindowConfiguration) = chosen.configureWindow(props, configuration)

    override fun createSurface(window: Long, configuration: WindowConfiguration, program: Program): WindowSurfaceSDL =
        chosen.createSurface(window, configuration, program)

    override fun creationFailedMessage(what: String, error: String?, configuration: WindowConfiguration): String =
        chosen.creationFailedMessage(what, error, configuration)

    override fun <T> withPrimaryContext(block: () -> T): T = chosen.withPrimaryContext(block)

    override fun processMainThreadWork() = chosen.processMainThreadWork()

    override fun shutdown() = chosen.shutdown()
}

/** what a window is drawn to and presented with */
interface WindowSurfaceSDL {
    /** the render target of the window */
    val defaultRenderTarget: ProgramRenderTarget

    /** makes the window the one that is drawn to, with OpenGL by making its context current */
    fun makeCurrent()

    /** binds [defaultRenderTarget] the first time, makes it the active target again after that */
    fun bindDefaultTarget()

    /** the window is [widthInPixels] by [heightInPixels] pixels, called before it is drawn */
    fun resize(widthInPixels: Int, heightInPixels: Int)

    /** presents what was drawn, waiting for a vertical blank when [waitForVerticalBlank] */
    fun present(waitForVerticalBlank: Boolean)

    /** releases what the window is drawn to, before the window is destroyed */
    fun destroy()
}
