package org.openrndr.internal.vulkan

import io.github.oshai.kotlinlogging.KotlinLogging
import org.lwjgl.sdl.SDLError.SDL_GetError
import org.lwjgl.sdl.SDLProperties.SDL_SetBooleanProperty
import org.lwjgl.sdl.SDLVideo.SDL_GetWindowSizeInPixels
import org.lwjgl.sdl.SDLVideo.SDL_PROP_WINDOW_CREATE_VULKAN_BOOLEAN
import org.lwjgl.sdl.SDLVulkan.*
import org.lwjgl.system.MemoryStack.stackPush
import org.lwjgl.system.SharedLibrary
import org.lwjgl.vulkan.KHRSwapchain.VK_KHR_SWAPCHAIN_EXTENSION_NAME
import org.lwjgl.vulkan.VK
import org.openrndr.Program
import org.openrndr.WindowConfiguration
import org.openrndr.WindowMultisample
import org.openrndr.application.sdl.GraphicsSDL
import org.openrndr.application.sdl.WindowSurfaceSDL
import org.openrndr.draw.BufferMultisample
import org.openrndr.draw.RenderTarget
import org.openrndr.internal.Driver

private val logger = KotlinLogging.logger { }

/**
 * Vulkan for the SDL application, chosen with `-Dorg.openrndr.sdl.graphics=vulkan`, and without that property when
 * it can make its driver. SDL loads the Vulkan library
 * LWJGL uses, MoltenVK on macOS, and makes the surfaces of the windows, each window has a swapchain.
 */
class GraphicsSDLVulkan : GraphicsSDL {
    private lateinit var driver: DriverVulkan

    override fun configureHints() {
    }

    override fun createDriver(onMainThreadWork: () -> Unit) {
        // SDL makes surfaces with the functions of the library it loaded, it is the library LWJGL loaded
        val library = VK.getFunctionProvider() as? SharedLibrary
        val loaded = if (library?.path != null) SDL_Vulkan_LoadLibrary(library.path!!) else SDL_Vulkan_LoadLibrary(null as CharSequence?)
        require(loaded) { "SDL could not load the Vulkan library: ${SDL_GetError()}" }

        try {
            val sdlExtensions = SDL_Vulkan_GetInstanceExtensions() ?: error("SDL has no Vulkan instance extensions: ${SDL_GetError()}")
            val instanceExtensions = (0 until sdlExtensions.remaining()).map { sdlExtensions.getStringUTF8(it) }
            driver = DriverVulkan(
                VulkanDevice(instanceExtensions = instanceExtensions, deviceExtensions = listOf(VK_KHR_SWAPCHAIN_EXTENSION_NAME))
            )
        } catch (e: Throwable) {
            // the application may go on with another graphics API
            SDL_Vulkan_UnloadLibrary()
            throw e
        }
        Driver.driver = driver
        driver.onMainThreadWork = onMainThreadWork
    }

    override fun configureWindow(props: Int, configuration: WindowConfiguration) {
        SDL_SetBooleanProperty(props, SDL_PROP_WINDOW_CREATE_VULKAN_BOOLEAN, true)
    }

    override fun createSurface(window: Long, configuration: WindowConfiguration, program: Program): WindowSurfaceSDL {
        stackPush().use { stack ->
            val pSurface = stack.mallocLong(1)
            require(SDL_Vulkan_CreateSurface(window, driver.device.instance, null, pSurface)) {
                creationFailedMessage("Vulkan surface", SDL_GetError(), configuration)
            }
            val multisample = when (val m = configuration.multisample) {
                is WindowMultisample.SampleCount -> BufferMultisample.SampleCount(m.count)
                else -> BufferMultisample.Disabled
            }
            val hdr = configuration.hdr && driver.device.hasSwapchainColorSpaces
            if (configuration.hdr && !hdr) {
                logger.warn { "HDR was asked for but the Vulkan instance has no other color spaces than sRGB, output is limited to SDR" }
            }
            val swapchain = SwapchainVulkan(driver, pSurface.get(0), configuration.vsync, hdr)
            return WindowSurfaceSDLVulkan(driver, window, swapchain, program, multisample, hdr)
        }
    }

    override fun creationFailedMessage(what: String, error: String?, configuration: WindowConfiguration): String =
        "Failed to create $what for a window of ${configuration.width}x${configuration.height}: $error"

    /** Vulkan has no current context, all windows draw with the same device */
    override fun <T> withPrimaryContext(block: () -> T): T = block()

    /** the work of draw threads and resource threads, which runs on the main thread with the Vulkan driver */
    override fun processMainThreadWork() = driver.processMainThreadWork()

    override fun shutdown() {
        driver.close()
        SDL_Vulkan_UnloadLibrary()
    }
}

/** the swapchain of a window and the render target it presents */
class WindowSurfaceSDLVulkan(
    private val driver: DriverVulkan,
    private val window: Long,
    private val swapchain: SwapchainVulkan,
    program: Program,
    multisample: BufferMultisample = BufferMultisample.Disabled,
    hdr: Boolean = false
) : WindowSurfaceSDL {
    override val defaultRenderTarget = ProgramRenderTargetVulkan(driver, program, multisample, hdr)

    /** draws without a bound target go to the window that is drawn */
    override fun makeCurrent() {
        driver.defaultRenderTarget = defaultRenderTarget
    }

    override fun bindDefaultTarget() {
        if (RenderTarget.active !== defaultRenderTarget) {
            defaultRenderTarget.bind()
        }
    }

    override fun resize(widthInPixels: Int, heightInPixels: Int) {
        defaultRenderTarget.resize()
    }

    /** logs the counts of the driver per frame every 60 frames with `-Dorg.openrndr.vulkan.counts=true` */
    private val logCounts = System.getProperty("org.openrndr.vulkan.counts") == "true"
    private var countsBefore = driver.counts.copy()
    private var frames = 0

    /** the swapchain waits for vertical blanks when the window was configured with vsync, independent of pacing */
    override fun present(waitForVerticalBlank: Boolean) {
        if (logCounts && ++frames == 60) {
            logger.info { "per frame: ${driver.counts.perFrame(countsBefore, frames)}" }
            countsBefore = driver.counts.copy()
            frames = 0
        }
        driver.device.keepPipelineCacheWhenQuiet()
        // the frame's rendering to the window ends before the copy to the swapchain, which isn't a break of it
        driver.endRendering(defaultRenderTarget)
        val colorBuffer = defaultRenderTarget.presentedColorBuffer ?: return
        stackPush().use { stack ->
            val w = stack.mallocInt(1)
            val h = stack.mallocInt(1)
            SDL_GetWindowSizeInPixels(window, w, h)
            swapchain.present(colorBuffer, w.get(0), h.get(0))
        }
    }

    override fun destroy() {
        driver.endRendering(defaultRenderTarget)
        if (driver.defaultRenderTarget === defaultRenderTarget) driver.defaultRenderTarget = null
        swapchain.close()
        SDL_Vulkan_DestroySurface(driver.device.instance, swapchain.surface, null)
        defaultRenderTarget.destroy()
    }
}
