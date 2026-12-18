package org.openrndr.internal.vulkan

import io.github.oshai.kotlinlogging.KotlinLogging
import org.lwjgl.system.MemoryStack.stackPush
import org.lwjgl.vulkan.*
import org.lwjgl.vulkan.VK10.*
import org.lwjgl.vulkan.VK11.*
import org.lwjgl.vulkan.VK13.*
import org.openrndr.draw.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock

private val logger = KotlinLogging.logger { }

/**
 * The formats of the luma and the chroma plane of a 2-plane 4:2:0 format, and the type of the color buffers they are
 * imported as. Samples of 10 and 12 bits are stored in the high bits of 16, as in 16 bit formats.
 */
private class PlaneFormats(val luma: Int, val chroma: Int, val type: ColorType)

private fun planeFormats(format: Int): PlaneFormats? = when (format) {
    VK_FORMAT_G8_B8R8_2PLANE_420_UNORM -> PlaneFormats(VK_FORMAT_R8_UNORM, VK_FORMAT_R8G8_UNORM, ColorType.UINT8)
    VK_FORMAT_G10X6_B10X6R10X6_2PLANE_420_UNORM_3PACK16,
    VK_FORMAT_G12X4_B12X4R12X4_2PLANE_420_UNORM_3PACK16,
    VK_FORMAT_G16_B16R16_2PLANE_420_UNORM -> PlaneFormats(VK_FORMAT_R16_UNORM, VK_FORMAT_R16G16_UNORM, ColorType.UINT16)
    else -> null
}

/**
 * Shares the device of the Vulkan driver with decoders, such as FFmpeg's Vulkan video decoders, and samples the frames
 * they decode on it without copying them.
 *
 * The planes of a frame are seen through views of the frame's image, which the decoder owns. A decoder may use its
 * images on its own queues while the driver samples them, they are made to be used by the queue families of
 * [queueFamilies] at the same time: the timeline semaphore of an image orders the work on it, see [acquire] and
 * [release], no ownership is transferred.
 *
 * The decoder submits to the driver's queue family too, for its transfers and compute work. It locks the queue it
 * submits to with [lockQueue], which the driver also holds when it submits.
 */
class VulkanImageImporterVulkan internal constructor(private val driver: DriverVulkan) : VulkanImageImporter {
    private val vulkan = driver.device

    override val instance: Long = vulkan.instance.address()
    override val physicalDevice: Long = vulkan.physicalDevice.address()
    override val device: Long = vulkan.device.address()
    override val getInstanceProcAddr: Long = VK.getFunctionProvider()!!.getFunctionAddress("vkGetInstanceProcAddr")
    override val instanceExtensions: List<String> = vulkan.enabledInstanceExtensions.toList()
    override val deviceExtensions: List<String> = vulkan.enabledExtensions.toList()

    override fun writeEnabledFeatures(address: Long) {
        val features = VkPhysicalDeviceFeatures2.create(address)
            .sType(VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2)
            .pNext(0L)
        vulkan.copyEnabledFeatures(features.features())
    }

    override val queueFamilies: List<VulkanQueueFamily> = buildList {
        val decode = vulkan.videoDecodeQueueFamilyIndex
        val ownFlags = VK_QUEUE_GRAPHICS_BIT or VK_QUEUE_COMPUTE_BIT or VK_QUEUE_TRANSFER_BIT
        if (decode == vulkan.queueFamilyIndex) {
            add(VulkanQueueFamily(decode, 1, ownFlags or KHRVideoDecodeQueue.VK_QUEUE_VIDEO_DECODE_BIT_KHR, vulkan.videoDecodeOperations))
        } else {
            add(VulkanQueueFamily(vulkan.queueFamilyIndex, 1, ownFlags, 0))
            if (decode != -1) {
                add(VulkanQueueFamily(decode, 1, KHRVideoDecodeQueue.VK_QUEUE_VIDEO_DECODE_BIT_KHR, vulkan.videoDecodeOperations))
            }
        }
    }

    /** the locks of the queues other than the driver's own, by family and index */
    private val queueLocks = ConcurrentHashMap<Long, ReentrantLock>()

    private fun queueLock(family: Int, index: Int): ReentrantLock =
        if (family == vulkan.queueFamilyIndex && index == 0) vulkan.queueLock
        else queueLocks.computeIfAbsent((family.toLong() shl 32) or index.toLong()) { ReentrantLock() }

    override fun lockQueue(family: Int, index: Int) = queueLock(family, index).lock()

    override fun unlockQueue(family: Int, index: Int) = queueLock(family, index).unlock()

    /** the imported color buffers that are not released, to destroy what is left when the importer is closed */
    private val imports = HashSet<ColorBuffer>()

    private var unsupportedFormatLogged = false

    override fun importPlanes(image: Long, format: Int, width: Int, height: Int): Pair<ColorBuffer, ColorBuffer>? {
        val formats = planeFormats(format) ?: run {
            if (!unsupportedFormatLogged) {
                logger.warn { "can not import the planes of images of VkFormat $format" }
                unsupportedFormatLogged = true
            }
            return null
        }
        // 4:2:0 chroma has half the resolution of luma, rounded up
        val chromaWidth = (width + 1) / 2
        val chromaHeight = (height + 1) / 2
        val luma = try {
            planeImage(image, formats.luma, VK_IMAGE_ASPECT_PLANE_0_BIT, width, height)
        } catch (e: IllegalStateException) {
            logger.error(e) { "failed to make a view of the luma plane of an image" }
            return null
        }
        val chroma = try {
            planeImage(image, formats.chroma, VK_IMAGE_ASPECT_PLANE_1_BIT, chromaWidth, chromaHeight)
        } catch (e: IllegalStateException) {
            logger.error(e) { "failed to make a view of the chroma plane of an image" }
            luma.close()
            return null
        }
        val lumaBuffer = ColorBufferVulkan(
            driver, width, height, 1.0, ColorFormat.R, formats.type, 1, BufferMultisample.Disabled, null, importedImage = luma
        )
        val chromaBuffer = ColorBufferVulkan(
            driver, chromaWidth, chromaHeight, 1.0, ColorFormat.RG, formats.type, 1, BufferMultisample.Disabled, null,
            importedImage = chroma
        )
        imports += lumaBuffer
        imports += chromaBuffer
        return lumaBuffer to chromaBuffer
    }

    /**
     * A [VulkanImage] of a plane of [image] seen as [format], whose views are destroyed with it while the image is not:
     * the decoder owns the image
     */
    private fun planeImage(image: Long, format: Int, aspect: Int, width: Int, height: Int) = VulkanImage(
        vulkan, width, height, format, VK_IMAGE_USAGE_SAMPLED_BIT, aspect = aspect,
        imported = ImportedImage(image, owned = false)
    )

    override fun acquire(image: Long, planes: Pair<ColorBuffer, ColorBuffer>, layout: Int, semaphore: Long, value: Long): Int {
        val sampled = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL
        driver.recorder.waitFor(semaphore, value)
        if (layout != sampled) {
            // the planes of an image that is not disjoint change layout together, as the color aspect
            driver.transfer { cmd ->
                stackPush().use { stack ->
                    val barrier = VkImageMemoryBarrier2.calloc(1, stack)
                        .sType(VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER_2)
                        // after the wait for the semaphore, which makes the decoder's writes visible
                        .srcStageMask(VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT).srcAccessMask(VK_ACCESS_2_NONE)
                        .dstStageMask(VK_PIPELINE_STAGE_2_ALL_GRAPHICS_BIT or VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT)
                        .dstAccessMask(VK_ACCESS_2_SHADER_SAMPLED_READ_BIT)
                        .oldLayout(layout).newLayout(sampled)
                        .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                        .image(image)
                        .subresourceRange { it.aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1) }
                    vkCmdPipelineBarrier2(
                        cmd, VkDependencyInfo.calloc(stack).sType(VK_STRUCTURE_TYPE_DEPENDENCY_INFO).pImageMemoryBarriers(barrier)
                    )
                }
            }
        }
        // the draws that sample the planes find them in the layout they are sampled in
        (planes.first as ColorBufferVulkan).image.layout = sampled
        (planes.second as ColorBufferVulkan).image.layout = sampled
        return sampled
    }

    override fun release(semaphore: Long, value: Long) = driver.recorder.signal(semaphore, value)

    override fun release(colorBuffer: ColorBuffer) {
        if (!imports.remove(colorBuffer)) return
        // the views are destroyed once the GPU has finished the work that samples them
        colorBuffer.destroy()
    }

    override fun runWhenGpuFinished(action: () -> Unit) = driver.recorder.afterCompletion(action)

    override fun update() = driver.recorder.collectCompleted()

    override fun close() {
        driver.recorder.flush()
        imports.toList().forEach { release(it) }
        driver.recorder.flush()
    }
}
