package org.openrndr.application.sdl

import io.github.oshai.kotlinlogging.KotlinLogging
import org.lwjgl.opengl.GL
import org.lwjgl.opengl.GL11.GL_RENDERER
import org.lwjgl.opengl.GL11.GL_VENDOR
import org.lwjgl.opengl.GL11.GL_VERSION
import org.lwjgl.opengl.GL30.GL_MAJOR_VERSION
import org.lwjgl.opengl.GL30.GL_MINOR_VERSION
import org.lwjgl.opengles.GLES
import org.lwjgl.opengles.GLES30
import org.lwjgl.sdl.SDLError.SDL_GetError
import org.lwjgl.sdl.SDLHints.*
import org.lwjgl.sdl.SDLProperties.*
import org.lwjgl.sdl.SDLVideo.*
import org.lwjgl.system.MemoryUtil.NULL
import org.lwjgl.system.linux.LinuxLibrary
import org.openrndr.Program
import org.openrndr.WindowConfiguration
import org.openrndr.WindowMultisample
import org.openrndr.draw.DrawThread
import org.openrndr.draw.ProgramRenderTarget
import org.openrndr.draw.RenderTarget
import org.openrndr.draw.Session
import org.openrndr.internal.Driver
import org.openrndr.internal.ResourceThread
import org.openrndr.internal.gl3.*
import org.openrndr.internal.gl3.angle.angleEGLLibrary
import org.openrndr.internal.gl3.angle.angleGLESLibrary
import org.openrndr.internal.gl3.angle.extractAngleLibraries
import org.openrndr.platform.Platform
import org.openrndr.platform.PlatformType

private val logger = KotlinLogging.logger { }

/**
 * libEGL, loaded for as long as the process runs. SDL unloads libEGL when it shuts down, and NVIDIA's libEGL crashes
 * at exit when it was unloaded.
 */
private var eglLibrary: LinuxLibrary? = null

/**
 * Loads libEGL and keeps it loaded
 * @return false when libEGL is not available, SDL can then only create GLX contexts on X11
 */
private fun loadEGL(): Boolean {
    if (eglLibrary == null) {
        eglLibrary = try {
            LinuxLibrary("libEGL.so.1")
        } catch (e: Throwable) {
            logger.debug(e) { "libEGL.so.1 could not be loaded, using GLX on X11" }
            null
        }
    }
    return eglLibrary != null
}

/**
 * OpenGL and OpenGL ES for the SDL application. A hidden primary window holds the primary context, the contexts of
 * the windows and threads share with it.
 */
class GraphicsSDLGL : GraphicsSDL {
    private var primaryWindow: Long = 0L
    private var primaryGlContext: Long = 0L

    override fun configureHints() {
        if (DriverGL3Configuration.driverType == DriverTypeGL.GLES && DriverGL3Configuration.glesBackend == GlesBackend.ANGLE) {
            extractAngleLibraries()
            SDL_SetHint(SDL_HINT_OPENGL_ES_DRIVER, "1")
            // SDL loads the libraries by their absolute paths, not from the working directory
            SDL_SetHint(SDL_HINT_EGL_LIBRARY, angleEGLLibrary!!.absolutePath)
            SDL_SetHint(SDL_HINT_OPENGL_LIBRARY, angleGLESLibrary!!.absolutePath)
        }

        if ((Platform.type == PlatformType.GENERIC || Platform.type == PlatformType.LINUX) && Platform.property("org.openrndr.sdl.egl") != "false" &&
            loadEGL()
        ) {
            // SDL creates GLX contexts on X11 by default, EGL contexts can import DMA-BUFs, like VAAPI video frames
            SDL_SetHint(SDL_HINT_VIDEO_FORCE_EGL, "1")
        }
    }

    override fun createDriver(onMainThreadWork: () -> Unit) {
        SDL_GL_ResetAttributes()
        SDL_GL_SetAttribute(SDL_GL_DOUBLEBUFFER, 1)
        SDL_GL_SetAttribute(SDL_GL_ACCELERATED_VISUAL, 1)

        SDL_GL_SetAttribute(SDL_GL_DEPTH_SIZE, 24)
        SDL_GL_SetAttribute(SDL_GL_STENCIL_SIZE, 8)
        SDL_GL_SetAttribute(SDL_GL_FRAMEBUFFER_SRGB_CAPABLE, 1)

        SDL_GL_SetAttribute(SDL_GL_RED_SIZE, 8)
        SDL_GL_SetAttribute(SDL_GL_GREEN_SIZE, 8)
        SDL_GL_SetAttribute(SDL_GL_BLUE_SIZE, 8)
        SDL_GL_SetAttribute(SDL_GL_ALPHA_SIZE, 8)
        // the windows and threads share with the primary context, it has their multisample attributes
        setMultisampleAttributes(WindowMultisample.Disabled)

        for (version in DriverGL3Configuration.candidateVersions()) {
            when (version.type) {
                DriverTypeGL.GL -> {
                    SDL_GL_SetAttribute(SDL_GL_CONTEXT_FLAGS, SDL_GL_CONTEXT_FORWARD_COMPATIBLE_FLAG)
                    SDL_GL_SetAttribute(SDL_GL_CONTEXT_MAJOR_VERSION, version.majorVersion)
                    SDL_GL_SetAttribute(SDL_GL_CONTEXT_MINOR_VERSION, version.minorVersion)
                    SDL_GL_SetAttribute(SDL_GL_CONTEXT_PROFILE_MASK, SDL_GL_CONTEXT_PROFILE_CORE)
                }

                DriverTypeGL.GLES -> {
                    SDL_GL_SetAttribute(SDL_GL_CONTEXT_MAJOR_VERSION, version.majorVersion)
                    SDL_GL_SetAttribute(SDL_GL_CONTEXT_MINOR_VERSION, version.minorVersion)
                    SDL_GL_SetAttribute(SDL_GL_CONTEXT_PROFILE_MASK, SDL_GL_CONTEXT_PROFILE_ES)
                }
            }
            val windowFlags = SDL_WINDOW_HIDDEN or SDL_WINDOW_OPENGL
            primaryWindow = SDL_CreateWindow("OPENRNDR - hidden window", 640, 480, windowFlags)
            require(primaryWindow != 0L) { "failed to create primary window: ${SDL_GetError()}" }

            primaryGlContext = SDL_GL_CreateContext(primaryWindow)
            if (primaryGlContext != 0L) {
                logger.debug { "Created GL context ${version.type} ${version.majorVersion}.${version.minorVersion}" }
                break
            } else {
                SDL_DestroyWindow(primaryWindow)
            }
        }

        require(primaryGlContext != 0L) {
            "Failed to create primary GL context. '${SDL_GetError()}', tried versions ${
                DriverGL3Configuration.candidateVersions()
                    .joinToString(", ") { "${it.type} ${it.majorVersion}.${it.minorVersion}" }
            }"
        }
        SDL_GL_MakeCurrent(primaryWindow, primaryGlContext)

        when (DriverGL3Configuration.driverType) {
            DriverTypeGL.GL -> GL.createCapabilities()
            DriverTypeGL.GLES -> GLES.createCapabilities()
        }


        if (DriverGL3Configuration.driverType == DriverTypeGL.GLES) {
            val extensions = IntArray(1)
            glGetIntegerv(GL_NUM_EXTENSIONS, extensions)
            logger.debug {
                "OpenGL ES extensions: ${(0 until extensions[0]).joinToString(" ") { GLES30.glGetStringi(GL_EXTENSIONS, it) ?: "" }}"
            }

        }

        val driverVersion =
            DriverVersionGL.find(
                DriverGL3Configuration.driverType,
                glGetInteger(GL_MAJOR_VERSION),
                glGetInteger(GL_MINOR_VERSION)
            )
                ?: error("unsupported driver version")

        logger.info { "OpenGL vendor: ${glGetString(GL_VENDOR)}" }
        logger.info { "OpenGL renderer: ${glGetString(GL_RENDERER)}" }
        logger.info { "OpenGL version: ${glGetString(GL_VERSION)}" }

        Driver.driver = object : DriverGL3(driverVersion) {
            override fun createDrawThread(session: Session?): DrawThread = DrawThreadSDL.create()

            override fun createResourceThread(session: Session?, f: () -> Unit): ResourceThread =
                ResourceThreadSDL.create(f)

            override val contextID: Long
                get() = SDL_GL_GetCurrentContext()
        }
        (Driver.driver as DriverGL3).onMainThreadWork = onMainThreadWork
        logger.debug { "Created primary window with id ${SDL_GetWindowID(primaryWindow)}" }
        // the windows are created while the primary context is current
        SDL_GL_MakeCurrent(primaryWindow, primaryGlContext)
    }

    /** the callback that makes the next EGL surface scRGB linear, between [configureWindow] and [createSurface] */
    private var scrgbCallback: org.lwjgl.sdl.SDL_EGLIntArrayCallback? = null

    override fun configureWindow(props: Int, configuration: WindowConfiguration) {
        SDL_GL_ResetAttributes()
        SDL_GL_SetAttribute(SDL_GL_DOUBLEBUFFER, 1)
        SDL_GL_SetAttribute(SDL_GL_ACCELERATED_VISUAL, 1)

        SDL_GL_SetAttribute(SDL_GL_DEPTH_SIZE, 24)
        SDL_GL_SetAttribute(SDL_GL_STENCIL_SIZE, 8)
        // windows are created while the primary context is current, sharing with it puts all window contexts in one
        // share group so a Drawer and resources can be used in all windows, VAOs are kept per context by the driver
        SDL_GL_SetAttribute(SDL_GL_SHARE_WITH_CURRENT_CONTEXT, 1)
        SDL_GL_SetAttribute(SDL_GL_FRAMEBUFFER_SRGB_CAPABLE, 1)

        if (configuration.hdr) {
            SDL_GL_SetAttribute(SDL_GL_FLOATBUFFERS, 1)
            SDL_GL_SetAttribute(SDL_GL_RED_SIZE, 16)
            SDL_GL_SetAttribute(SDL_GL_GREEN_SIZE, 16)
            SDL_GL_SetAttribute(SDL_GL_BLUE_SIZE, 16)
            SDL_GL_SetAttribute(SDL_GL_ALPHA_SIZE, 16)
        }
        // the EGL surface may be created with the window or with the context, keep this until both exist
        scrgbCallback = if (configuration.hdr && DriverGL3Configuration.driverType == DriverTypeGL.GLES) {
            installScrgbLinearEglSurface()
        } else {
            null
        }

        SDL_GL_SetAttribute(SDL_GL_CONTEXT_MAJOR_VERSION, Driver.glVersion.majorVersion)
        SDL_GL_SetAttribute(SDL_GL_CONTEXT_MINOR_VERSION, Driver.glVersion.minorVersion)

        if (DriverGL3Configuration.driverType == DriverTypeGL.GLES) {
            SDL_GL_SetAttribute(SDL_GL_CONTEXT_PROFILE_MASK, SDL_GL_CONTEXT_PROFILE_ES)
        } else {
            SDL_GL_SetAttribute(SDL_GL_CONTEXT_FLAGS, SDL_GL_CONTEXT_FORWARD_COMPATIBLE_FLAG)
            SDL_GL_SetAttribute(SDL_GL_CONTEXT_PROFILE_MASK, SDL_GL_CONTEXT_PROFILE_CORE)
        }

        SDL_SetBooleanProperty(props, SDL_PROP_WINDOW_CREATE_OPENGL_BOOLEAN, true)
        setMultisampleAttributes(configuration.multisample)
    }

    override fun createSurface(window: Long, configuration: WindowConfiguration, program: Program): WindowSurfaceSDL {
        val glContext = SDL_GL_CreateContext(window)
        scrgbCallback?.let { uninstallScrgbLinearEglSurface(it) }
        scrgbCallback = null
        require(glContext != 0L) { creationFailedMessage("OpenGL context", SDL_GetError(), configuration) }

        if (configuration.hdr) {
            if (!isDefaultFramebufferFloat()) {
                logger.warn { "HDR requested but the window framebuffer is not floating point, output is limited to SDR" }
            } else if (Platform.type == PlatformType.MAC && DriverGL3Configuration.driverType == DriverTypeGL.GL
                && !enableExtendedDynamicRangeMac(window)) {
                // with OpenGL ES the (ANGLE) EGL surface enables extended dynamic range for the scRGB colorspace
                logger.warn { "HDR requested but extended dynamic range could not be enabled, output is limited to SDR" }
            } else {
                logger.info { "Created HDR window, display HDR enabled: ${SDL_GetBooleanProperty(SDL_GetWindowProperties(window), SDL_PROP_WINDOW_HDR_ENABLED_BOOLEAN, false)}" }
            }
        }

        // the default swap interval differs per platform, windows do not wait for vertical blanks until they pace the
        // loop, see ApplicationWindowSDL.pacing
        setSwapInterval(window, false)
        return WindowSurfaceSDLGL(window, glContext, program)
    }

    override fun creationFailedMessage(what: String, error: String?, configuration: WindowConfiguration): String =
        // the primary context is current, it tells how many samples the renderer supports
        windowCreationFailedMessage(what, error, configuration.multisample, currentMaxSamples(), configuration)

    override fun <T> withPrimaryContext(block: () -> T): T {
        val previousWindow = SDL_GL_GetCurrentWindow()
        val previousContext = SDL_GL_GetCurrentContext()
        SDL_GL_MakeCurrent(primaryWindow, primaryGlContext)
        try {
            return block()
        } finally {
            if (previousContext != NULL) {
                SDL_GL_MakeCurrent(previousWindow, previousContext)
            }
        }
    }

    override fun processMainThreadWork() {
        // the functions resource threads leave for the main thread, such as destroying their contexts
        (Driver.instance as DriverGL3).processMainThreadExecutables()
    }

    /** destroys the primary context and window */
    override fun shutdown() {
        SDL_GL_MakeCurrent(0L, 0L)
        SDL_GL_DestroyContext(primaryGlContext)
        SDL_DestroyWindow(primaryWindow)
        primaryGlContext = 0L
        primaryWindow = 0L
    }
}

/** the OpenGL context of a window */
class WindowSurfaceSDLGL(private val window: Long, var glContext: Long, private val program: Program) : WindowSurfaceSDL {
    override val defaultRenderTarget: ProgramRenderTargetGL3 by lazy { ProgramRenderTargetGL3(program) }

    /** The pacing the swap interval of the context was set for, null before it was set */
    private var swapIntervalPacing: Boolean? = null

    override fun makeCurrent() {
        SDL_GL_MakeCurrent(window, glContext)
    }

    override fun bindDefaultTarget() {
        // binding the target every frame would grow the stack of bound targets, it is bound once and made current
        // again in the frames after that
        if (RenderTarget.active !== defaultRenderTarget) {
            defaultRenderTarget.bind()
        } else {
            defaultRenderTarget.bindTarget()
        }
    }

    override fun resize(widthInPixels: Int, heightInPixels: Int) {
        glViewport(0, 0, widthInPixels, heightInPixels)
    }

    override fun present(waitForVerticalBlank: Boolean) {
        // swapping and the swap interval act on the current context
        SDL_GL_MakeCurrent(window, glContext)
        if (swapIntervalPacing != waitForVerticalBlank) {
            setSwapInterval(window, waitForVerticalBlank)
            swapIntervalPacing = waitForVerticalBlank
        }
        SDL_GL_SwapWindow(window)
    }

    override fun destroy() {
        // the context of another window may be current, it is made current again after this context is destroyed
        val previousWindow = SDL_GL_GetCurrentWindow()
        val previousContext = SDL_GL_GetCurrentContext()
        // the driver keys its state by GL context, it deletes the VAOs of the context when it is current
        SDL_GL_MakeCurrent(window, glContext)
        Driver.instance.destroyContext(glContext)
        SDL_GL_DestroyContext(glContext)
        if (previousContext != NULL && previousContext != glContext && previousWindow != window) {
            SDL_GL_MakeCurrent(previousWindow, previousContext)
        }
    }

    fun recreateContext() {
        SDL_GL_MakeCurrent(window, glContext)
        SDL_GL_DestroyContext(glContext)
        glContext = SDL_GL_CreateContext(window)
        require(glContext != 0L) { "Failed to create OpenGL context. ${SDL_GetError()}" }
    }
}

/** Is adaptive vsync supported? Set to false when it could not be set, it is not tried again */
private var adaptiveVsyncSupported = true

/**
 * Sets the swap interval of the current context, adaptive vsync when [vsync] is true and it is supported
 */
private fun setSwapInterval(window: Long, vsync: Boolean) {
    if (vsync) {
        if (!adaptiveVsyncSupported || !SDL_GL_SetSwapInterval(-1)) {
            if (adaptiveVsyncSupported) {
                logger.warn { "Failed to set adaptive vsync for window $window: ${SDL_GetError()}" }
                adaptiveVsyncSupported = false
            }
            if (!SDL_GL_SetSwapInterval(1)) {
                logger.warn { "Failed to set vsync for window $window: ${SDL_GetError()}" }
            }
        }
    } else if (!SDL_GL_SetSwapInterval(0)) {
        logger.warn { "Failed to disable vsync for window $window: ${SDL_GetError()}" }
    }
}
