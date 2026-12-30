package org.openrndr.internal.vulkan

import io.github.oshai.kotlinlogging.KotlinLogging
import org.openrndr.Program
import org.openrndr.draw.BufferMultisample
import org.openrndr.draw.RenderTarget

private val logger = KotlinLogging.logger { }

/**
 * The swapchain of a window, or of a component of a user interface, and the render target of [program] that it
 * presents. It is the same for all window systems, which make the surface of [swapchain] and destroy it after
 * [destroy].
 */
class WindowSurfaceVulkan(
    private val driver: DriverVulkan,
    /** the swapchain that is presented to, a window system may replace it when it made a new surface */
    var swapchain: SwapchainVulkan,
    program: Program,
    multisample: BufferMultisample = BufferMultisample.Disabled,
    hdr: Boolean = false
) {
    val defaultRenderTarget = ProgramRenderTargetVulkan(driver, program, multisample, hdr)

    /** draws without a bound target go to the window that is drawn */
    fun makeCurrent() {
        driver.defaultRenderTarget = defaultRenderTarget
    }

    /** binds [defaultRenderTarget] the first time, makes it the active target again after that */
    fun bindDefaultTarget() {
        if (RenderTarget.active !== defaultRenderTarget) {
            defaultRenderTarget.bind()
        }
    }

    /** follows the size and the content scale of the program, called before the window is drawn */
    fun resize() {
        defaultRenderTarget.resize()
    }

    /** logs the counts of the driver per frame every 60 frames with `-Dorg.openrndr.vulkan.counts=true` */
    private val logCounts = System.getProperty("org.openrndr.vulkan.counts") == "true"
    private var countsBefore = driver.counts.copy()
    private var frames = 0

    /** presents what was drawn in a window of [widthInPixels] by [heightInPixels] pixels */
    fun present(widthInPixels: Int, heightInPixels: Int) {
        if (logCounts && ++frames == 60) {
            logger.info { "per frame: ${driver.counts.perFrame(countsBefore, frames)}" }
            countsBefore = driver.counts.copy()
            frames = 0
        }
        driver.device.keepPipelineCacheWhenQuiet()
        // the frame's rendering to the window ends before the copy to the swapchain, which isn't a break of it
        driver.endRendering(defaultRenderTarget)
        val colorBuffer = defaultRenderTarget.presentedColorBuffer ?: return
        swapchain.present(colorBuffer, widthInPixels, heightInPixels)
    }

    /** releases the swapchain and the render target, the surface of the swapchain is left to the window system */
    fun destroy() {
        driver.endRendering(defaultRenderTarget)
        if (driver.defaultRenderTarget === defaultRenderTarget) driver.defaultRenderTarget = null
        swapchain.close()
        defaultRenderTarget.destroy()
    }
}
