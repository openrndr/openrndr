package org.openrndr.awt

import io.github.oshai.kotlinlogging.KotlinLogging
import org.lwjgl.PointerBuffer
import org.lwjgl.awt.MacOSX
import org.lwjgl.system.MemoryStack.stackPush
import org.lwjgl.vulkan.EXTMetalSurface.VK_EXT_METAL_SURFACE_EXTENSION_NAME
import org.lwjgl.vulkan.EXTMetalSurface.vkCreateMetalSurfaceEXT
import org.lwjgl.vulkan.KHRSurface.VK_KHR_SURFACE_EXTENSION_NAME
import org.lwjgl.vulkan.KHRSurface.vkDestroySurfaceKHR
import org.lwjgl.vulkan.KHRSwapchain.VK_KHR_SWAPCHAIN_EXTENSION_NAME
import org.lwjgl.vulkan.VK10.VK_NULL_HANDLE
import org.lwjgl.vulkan.VK10.VK_SUCCESS
import org.lwjgl.vulkan.VkMetalSurfaceCreateInfoEXT
import org.lwjgl.vulkan.awt.AWTVK
import org.openrndr.Program
import org.openrndr.WindowMultisample
import org.openrndr.draw.BufferMultisample
import org.openrndr.internal.Driver
import org.openrndr.internal.vulkan.DriverVulkan
import org.openrndr.internal.vulkan.SwapchainVulkan
import org.openrndr.internal.vulkan.VulkanDevice
import org.openrndr.internal.vulkan.WindowSurfaceVulkan
import org.openrndr.platform.Platform
import org.openrndr.platform.PlatformType
import java.awt.AWTException
import java.awt.Canvas
import java.awt.event.HierarchyEvent
import kotlin.math.roundToInt

private val logger = KotlinLogging.logger { }

/**
 * The Vulkan driver of the AWT back-end, of openrndr-vulkan. All canvases draw with the one device, on the render
 * thread, which is the main thread of the driver.
 */
internal object VulkanAWT {
    /**
     * Guards the device: AWT's event thread destroys the surface of a canvas that is removed, while the render thread
     * draws
     */
    val lock = Any()

    private var driver: DriverVulkan? = null

    private val macOS = Platform.type == PlatformType.MAC

    /** the instance extension the surfaces of canvases are made with */
    private val surfaceExtension: String
        get() = if (macOS) VK_EXT_METAL_SURFACE_EXTENSION_NAME else AWTVK.getSurfaceExtensionName()

    /** makes the driver, once, on the render thread */
    fun ensureDriver(): DriverVulkan {
        driver?.let { return it }
        val created = DriverVulkan(
            VulkanDevice(
                instanceExtensions = listOf(VK_KHR_SURFACE_EXTENSION_NAME, surfaceExtension),
                deviceExtensions = listOf(VK_KHR_SWAPCHAIN_EXTENSION_NAME)
            )
        )
        Driver.driver = created
        driver = created
        AWTRenderLoop.mainThreadWork = { synchronized(lock) { created.processMainThreadWork() } }
        return created
    }
}

/**
 * A canvas that is drawn with Vulkan, by the driver of openrndr-vulkan.
 *
 * On macOS the canvas gets a Metal layer through JAWT that MoltenVK presents to, like the layer ANGLE draws in for
 * [AngleCanvas]. On Windows and Linux lwjgl3-awt makes the surface of the canvas, on Linux for X11.
 *
 * The render target of the program stays when the canvas is removed from its user interface, its surface and
 * swapchain are made again when the canvas is added again.
 */
internal class VulkanCanvas(
    private val vsync: Boolean,
    multisample: WindowMultisample,
    private val hdr: Boolean
) : Canvas(), CanvasSurface {
    override val canvas: Canvas get() = this

    private val multisample = when (multisample) {
        is WindowMultisample.SampleCount -> BufferMultisample.SampleCount(multisample.count)
        else -> BufferMultisample.Disabled
    }
    private val macOS = Platform.type == PlatformType.MAC

    @Volatile
    private var scale = 1.0

    private val surfaceLayersOfCanvas = SurfaceLayers(this)

    /** the JAWT surface layers of the canvas, retained, on macOS */
    private var surfaceLayers = 0L

    /** the Metal layer of the canvas, retained, on macOS */
    private var layer = 0L
    private var layerFrame = IntArray(4)
    private var layerScale = 0.0

    private var driver: DriverVulkan? = null
    private var vkSurface = VK_NULL_HANDLE
    private var swapchain: SwapchainVulkan? = null

    /** the render target of the program and the swapchain it is presented to */
    private var windowSurface: WindowSurfaceVulkan? = null

    override val pixelWidth: Int get() = (width * scale).roundToInt()
    override val pixelHeight: Int get() = (height * scale).roundToInt()

    init {
        ignoreRepaint = true
        addHierarchyListener { e ->
            if (e.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() != 0L) {
                synchronized(VulkanAWT.lock) {
                    if (layer != 0L) {
                        MacOSLayers.setHidden(layer, !isShowing)
                    }
                }
            }
        }
        addPropertyChangeListener("graphicsConfiguration") { updateScale() }
    }

    private fun updateScale() {
        scale = graphicsConfiguration?.defaultTransform?.scaleX ?: 1.0
    }

    override fun addNotify() {
        super.addNotify()
        updateScale()
    }

    override fun removeNotify() {
        synchronized(VulkanAWT.lock) {
            destroySurface()
        }
        surfaceLayersOfCanvas.clear()
        super.removeNotify()
    }

    override fun render(frame: () -> Unit): Boolean = synchronized(VulkanAWT.lock) {
        if (!isDisplayable || !isShowing || width <= 0 || height <= 0) {
            return false
        }
        val driver = VulkanAWT.ensureDriver()
        this.driver = driver
        if (swapchain == null && !createSurface(driver)) {
            return false
        }
        if (macOS) {
            updateLayer()
        }
        frame()
        // the program may have ended in the frame
        windowSurface?.present(pixelWidth, pixelHeight)
        true
    }

    override fun bindTarget(program: Program) {
        val driver = driver ?: error("the canvas has no driver")
        val swapchain = swapchain ?: error("the canvas has no swapchain")
        val windowSurface = windowSurface
            ?: WindowSurfaceVulkan(driver, swapchain, program, multisample, hdr && driver.device.hasSwapchainColorSpaces)
                .also { windowSurface = it }
        windowSurface.makeCurrent()
        windowSurface.resize()
        windowSurface.bindDefaultTarget()
    }

    override fun destroyTarget() {
        windowSurface?.destroy()
        windowSurface = null
        swapchain = null
        destroySurface()
    }

    private fun createSurface(driver: DriverVulkan): Boolean {
        val instance = driver.device.instance
        vkSurface = try {
            if (macOS) {
                surfaceLayers = surfaceLayersOfCanvas.take()
                if (surfaceLayers == 0L) {
                    // the event thread reads them
                    return false
                }
                createMetalSurface(driver)
            } else {
                AWTVK.create(this, instance)
            }
        } catch (e: AWTException) {
            logger.debug(e) { "the canvas has no drawing surface yet" }
            releaseLayers()
            return false
        }
        if (hdr && !driver.device.hasSwapchainColorSpaces) {
            logger.warn { "HDR was asked for but the Vulkan instance has no other color spaces than sRGB, output is limited to SDR" }
        }
        val created = SwapchainVulkan(driver, vkSurface, vsync, hdr && driver.device.hasSwapchainColorSpaces)
        swapchain = created
        windowSurface?.swapchain = created
        return true
    }

    /** gives the canvas a Metal layer and makes its surface */
    private fun createMetalSurface(driver: DriverVulkan): Long {
        val frame = layerBounds(this)
        layer = MacOSLayers.createLayer(
            frame[0].toDouble(), frame[1].toDouble(), frame[2].toDouble(), frame[3].toDouble(), scale, "CAMetalLayer"
        )
        layerFrame = frame
        layerScale = scale
        MacOSLayers.setSurfaceLayer(surfaceLayers, layer)
        // the layer is attached on this thread, which has no run loop to commit the transaction
        MacOSX.caFlush()

        stackPush().use { stack ->
            val info = VkMetalSurfaceCreateInfoEXT.calloc(stack).`sType$Default`().pLayer(PointerBuffer.create(layer, 1))
            val pSurface = stack.mallocLong(1)
            val result = vkCreateMetalSurfaceEXT(driver.device.instance, info, null, pSurface)
            if (result != VK_SUCCESS) {
                throw AWTException("vkCreateMetalSurfaceEXT failed: $result")
            }
            return pSurface.get(0)
        }
    }

    /** follows the bounds and the content scale of the canvas */
    private fun updateLayer() {
        val frame = layerBounds(this)
        if (!frame.contentEquals(layerFrame)) {
            layerFrame = frame
            MacOSLayers.setFrame(layer, frame[0].toDouble(), frame[1].toDouble(), frame[2].toDouble(), frame[3].toDouble())
        }
        if (scale != layerScale) {
            layerScale = scale
            MacOSLayers.setContentsScale(layer, scale)
        }
    }

    /** releases the swapchain and the surface of the canvas, the render target of the program stays */
    private fun destroySurface() {
        swapchain?.close()
        swapchain = null
        val driver = driver
        if (vkSurface != VK_NULL_HANDLE && driver != null) {
            vkDestroySurfaceKHR(driver.device.instance, vkSurface, null)
        }
        vkSurface = VK_NULL_HANDLE
        releaseLayers()
    }

    private fun releaseLayers() {
        if (surfaceLayers != 0L) {
            MacOSLayers.setSurfaceLayer(surfaceLayers, 0L)
            MacOSLayers.release(surfaceLayers)
            surfaceLayers = 0L
        }
        if (layer != 0L) {
            MacOSLayers.release(layer)
            layer = 0L
        }
    }
}
