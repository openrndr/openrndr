package org.openrndr.internal.vulkan

import io.github.oshai.kotlinlogging.KotlinLogging
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryStack.stackPush
import org.lwjgl.vulkan.*
import org.lwjgl.vulkan.KHRSurface.*
import org.lwjgl.vulkan.KHRSwapchain.*
import org.lwjgl.vulkan.VK10.*
import org.lwjgl.vulkan.VK13.*

private val logger = KotlinLogging.logger { }

/**
 * The swapchain of a window's [surface]. [present] copies a color buffer to its next image, flipped vertically: color
 * buffers have their bottom row first, as in OpenGL, swapchain images their top row. It is made again when the window
 * changes size or the swapchain is out of date.
 *
 * Presenting waits for the copy to finish, as everything the driver submits does for now.
 */
class SwapchainVulkan(
    private val driver: DriverVulkan,
    val surface: Long,
    /** wait for vertical blanks, with FIFO presentation, or present right away */
    private val vsync: Boolean
) : AutoCloseable {
    private val device = driver.device
    private var swapchain = VK_NULL_HANDLE
    private var images = LongArray(0)
    private var extentWidth = 0
    private var extentHeight = 0

    /** the format of the images, sRGB when the surface has it so that sRGB color buffers are copied as they are */
    var format = VK_FORMAT_UNDEFINED
        private set

    init {
        stackPush().use { stack ->
            val supported = stack.mallocInt(1)
            vkGetPhysicalDeviceSurfaceSupportKHR(device.physicalDevice, device.queueFamilyIndex, surface, supported)
            require(supported.get(0) == VK_TRUE) { "the queue of the Vulkan device can't present to the window" }
        }
    }

    /** makes the swapchain for images of [width] by [height] pixels, unless the surface decides their size */
    private fun create(width: Int, height: Int) {
        stackPush().use { stack ->
            val capabilities = VkSurfaceCapabilitiesKHR.malloc(stack)
            check(vkGetPhysicalDeviceSurfaceCapabilitiesKHR(device.physicalDevice, surface, capabilities), "vkGetPhysicalDeviceSurfaceCapabilitiesKHR")

            val surfaceFormat = chooseFormat(stack)
            format = surfaceFormat.first
            val presentMode = choosePresentMode(stack)

            val current = capabilities.currentExtent()
            if (current.width() != -1) {
                extentWidth = current.width()
                extentHeight = current.height()
            } else {
                extentWidth = width.coerceIn(capabilities.minImageExtent().width(), capabilities.maxImageExtent().width())
                extentHeight = height.coerceIn(capabilities.minImageExtent().height(), capabilities.maxImageExtent().height())
            }
            if (extentWidth == 0 || extentHeight == 0) return

            var imageCount = capabilities.minImageCount() + 1
            if (capabilities.maxImageCount() > 0) imageCount = minOf(imageCount, capabilities.maxImageCount())
            require(capabilities.supportedUsageFlags() and VK_IMAGE_USAGE_TRANSFER_DST_BIT != 0) {
                "the images of the window can't be copied to"
            }
            val compositeAlpha = listOf(
                VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR, VK_COMPOSITE_ALPHA_INHERIT_BIT_KHR,
                VK_COMPOSITE_ALPHA_PRE_MULTIPLIED_BIT_KHR, VK_COMPOSITE_ALPHA_POST_MULTIPLIED_BIT_KHR
            ).first { capabilities.supportedCompositeAlpha() and it != 0 }

            val old = swapchain
            val info = VkSwapchainCreateInfoKHR.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_SWAPCHAIN_CREATE_INFO_KHR)
                .surface(surface)
                .minImageCount(imageCount)
                .imageFormat(surfaceFormat.first)
                .imageColorSpace(surfaceFormat.second)
                .imageExtent { it.width(extentWidth).height(extentHeight) }
                .imageArrayLayers(1)
                .imageUsage(VK_IMAGE_USAGE_TRANSFER_DST_BIT)
                .imageSharingMode(VK_SHARING_MODE_EXCLUSIVE)
                .preTransform(capabilities.currentTransform())
                .compositeAlpha(compositeAlpha)
                .presentMode(presentMode)
                .clipped(true)
                .oldSwapchain(old)
            val pSwapchain = stack.mallocLong(1)
            check(vkCreateSwapchainKHR(device.device, info, null, pSwapchain), "vkCreateSwapchainKHR")
            swapchain = pSwapchain.get(0)
            if (old != VK_NULL_HANDLE) {
                vkDestroySwapchainKHR(device.device, old, null)
            }

            val count = stack.mallocInt(1)
            vkGetSwapchainImagesKHR(device.device, swapchain, count, null)
            val handles = stack.mallocLong(count.get(0))
            vkGetSwapchainImagesKHR(device.device, swapchain, count, handles)
            images = LongArray(count.get(0)) { handles.get(it) }
            logger.debug { "swapchain of ${images.size} images of ${extentWidth}x$extentHeight in format $format" }
        }
    }

    private fun chooseFormat(stack: MemoryStack): Pair<Int, Int> {
        val count = stack.mallocInt(1)
        vkGetPhysicalDeviceSurfaceFormatsKHR(device.physicalDevice, surface, count, null)
        val formats = VkSurfaceFormatKHR.malloc(count.get(0), stack)
        vkGetPhysicalDeviceSurfaceFormatsKHR(device.physicalDevice, surface, count, formats)
        val all = formats.map { it.format() to it.colorSpace() }
        return all.firstOrNull { it.first == VK_FORMAT_B8G8R8A8_SRGB && it.second == VK_COLOR_SPACE_SRGB_NONLINEAR_KHR }
            ?: all.firstOrNull { it.first == VK_FORMAT_R8G8B8A8_SRGB && it.second == VK_COLOR_SPACE_SRGB_NONLINEAR_KHR }
            ?: all.first()
    }

    private fun choosePresentMode(stack: MemoryStack): Int {
        if (vsync) return VK_PRESENT_MODE_FIFO_KHR
        val count = stack.mallocInt(1)
        vkGetPhysicalDeviceSurfacePresentModesKHR(device.physicalDevice, surface, count, null)
        val modes = stack.mallocInt(count.get(0))
        vkGetPhysicalDeviceSurfacePresentModesKHR(device.physicalDevice, surface, count, modes)
        val available = (0 until count.get(0)).map { modes.get(it) }
        return listOf(VK_PRESENT_MODE_MAILBOX_KHR, VK_PRESENT_MODE_IMMEDIATE_KHR).firstOrNull { it in available }
            ?: VK_PRESENT_MODE_FIFO_KHR
    }

    /**
     * Copies [source] to the next image of the swapchain, flipped vertically and scaled to the size of the image, and
     * presents it. A swapchain that is out of date or of another size than [width] by [height] is made again first.
     */
    fun present(source: ColorBufferVulkan, width: Int, height: Int) {
        if (swapchain == VK_NULL_HANDLE || width != extentWidth || height != extentHeight) {
            driver.flush()
            create(width, height)
        }
        if (swapchain == VK_NULL_HANDLE || extentWidth == 0 || extentHeight == 0) return

        stackPush().use { stack ->
            val fenceInfo = VkFenceCreateInfo.calloc(stack).sType(VK_STRUCTURE_TYPE_FENCE_CREATE_INFO)
            val pFence = stack.mallocLong(1)
            check(vkCreateFence(device.device, fenceInfo, null, pFence), "vkCreateFence")
            val fence = pFence.get(0)
            try {
                val pIndex = stack.mallocInt(1)
                when (val result = vkAcquireNextImageKHR(device.device, swapchain, Long.MAX_VALUE, VK_NULL_HANDLE, fence, pIndex)) {
                    VK_SUCCESS, VK_SUBOPTIMAL_KHR -> Unit
                    VK_ERROR_OUT_OF_DATE_KHR -> {
                        create(width, height)
                        return
                    }

                    else -> check(result, "vkAcquireNextImageKHR")
                }
                check(vkWaitForFences(device.device, pFence, true, Long.MAX_VALUE), "vkWaitForFences")
                val image = images[pIndex.get(0)]

                driver.transfer { cmd ->
                    imageBarrier(
                        cmd, image, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                        VK_PIPELINE_STAGE_2_NONE, VK_ACCESS_2_NONE,
                        VK_PIPELINE_STAGE_2_ALL_TRANSFER_BIT, VK_ACCESS_2_TRANSFER_WRITE_BIT
                    )
                    source.image.prepare(cmd, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL)
                    stackPush().use { s ->
                        val blit = VkImageBlit.calloc(1, s)
                        blit[0].srcSubresource { it.aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1) }
                        blit[0].srcOffsets(0).set(0, 0, 0)
                        blit[0].srcOffsets(1).set(source.image.width, source.image.height, 1)
                        blit[0].dstSubresource { it.aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1) }
                        // the bottom row of the color buffer goes to the bottom of the image, which is its last row
                        blit[0].dstOffsets(0).set(0, extentHeight, 0)
                        blit[0].dstOffsets(1).set(extentWidth, 0, 1)
                        vkCmdBlitImage(
                            cmd, source.image.image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                            image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, blit, VK_FILTER_LINEAR
                        )
                    }
                    imageBarrier(
                        cmd, image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_PRESENT_SRC_KHR,
                        VK_PIPELINE_STAGE_2_ALL_TRANSFER_BIT, VK_ACCESS_2_TRANSFER_WRITE_BIT,
                        VK_PIPELINE_STAGE_2_NONE, VK_ACCESS_2_NONE
                    )
                }
                // the copy is done when the flush returns, presenting needs no semaphore
                driver.flush()

                val presentInfo = VkPresentInfoKHR.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_PRESENT_INFO_KHR)
                    .swapchainCount(1)
                    .pSwapchains(stack.longs(swapchain))
                    .pImageIndices(pIndex)
                when (val result = vkQueuePresentKHR(device.queue, presentInfo)) {
                    VK_SUCCESS -> Unit
                    VK_SUBOPTIMAL_KHR, VK_ERROR_OUT_OF_DATE_KHR -> create(width, height)
                    else -> check(result, "vkQueuePresentKHR")
                }
            } finally {
                vkDestroyFence(device.device, fence, null)
            }
        }
    }

    override fun close() {
        driver.flush()
        vkQueueWaitIdle(device.queue)
        if (swapchain != VK_NULL_HANDLE) {
            vkDestroySwapchainKHR(device.device, swapchain, null)
            swapchain = VK_NULL_HANDLE
        }
    }
}

/** records a barrier that puts the color image [image] from layout [from] in layout [to] */
private fun imageBarrier(
    commandBuffer: VkCommandBuffer, image: Long, from: Int, to: Int,
    srcStage: Long, srcAccess: Long, dstStage: Long, dstAccess: Long
) {
    stackPush().use { stack ->
        val barrier = VkImageMemoryBarrier2.calloc(1, stack)
            .sType(VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER_2)
            .srcStageMask(srcStage).srcAccessMask(srcAccess)
            .dstStageMask(dstStage).dstAccessMask(dstAccess)
            .oldLayout(from).newLayout(to)
            .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
            .image(image)
            .subresourceRange { it.aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1) }
        vkCmdPipelineBarrier2(
            commandBuffer,
            VkDependencyInfo.calloc(stack).sType(VK_STRUCTURE_TYPE_DEPENDENCY_INFO).pImageMemoryBarriers(barrier)
        )
    }
}
