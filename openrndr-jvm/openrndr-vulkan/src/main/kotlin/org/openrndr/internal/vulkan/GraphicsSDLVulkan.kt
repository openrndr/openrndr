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

    /** the work threads left for the main thread, see [DriverVulkan.runOnMainThread] */
    override fun processMainThreadWork() = driver.processMainThreadWork()

    override fun shutdown() {
        driver.close()
        SDL_Vulkan_UnloadLibrary()
    }
}

/** the swapchain of an SDL window and the render target it presents */
class WindowSurfaceSDLVulkan(
    private val driver: DriverVulkan,
    private val window: Long,
    swapchain: SwapchainVulkan,
    program: Program,
    multisample: BufferMultisample = BufferMultisample.Disabled,
    hdr: Boolean = false
) : WindowSurfaceSDL {
    private val surface = WindowSurfaceVulkan(driver, swapchain, program, multisample, hdr)
    override val defaultRenderTarget get() = surface.defaultRenderTarget

    override fun makeCurrent() = surface.makeCurrent()

    override fun bindDefaultTarget() = surface.bindDefaultTarget()

    override fun resize(widthInPixels: Int, heightInPixels: Int) = surface.resize()

    /** the swapchain waits for vertical blanks when the window was configured with vsync, independent of pacing */
    override fun present(waitForVerticalBlank: Boolean) {
        stackPush().use { stack ->
            val w = stack.mallocInt(1)
            val h = stack.mallocInt(1)
            SDL_GetWindowSizeInPixels(window, w, h)
            surface.present(w.get(0), h.get(0))
        }
    }

    override fun destroy() {
        val vkSurface = surface.swapchain.surface
        surface.destroy()
        SDL_Vulkan_DestroySurface(driver.device.instance, vkSurface, null)
    }
}
