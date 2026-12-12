package org.openrndr.internal.vulkan

import org.lwjgl.system.MemoryStack.stackPush
import org.lwjgl.system.MemoryUtil.memByteBuffer
import org.lwjgl.util.vma.Vma.*
import org.lwjgl.util.vma.VmaAllocationCreateInfo
import org.lwjgl.util.vma.VmaAllocationInfo
import org.lwjgl.vulkan.*
import org.lwjgl.vulkan.VK10.*
import org.lwjgl.vulkan.VK13.*
import java.nio.ByteBuffer

/** how the CPU accesses the memory of a [VulkanBuffer] */
enum class HostAccess {
    /** not at all, the memory is on the device */
    NONE,

    /** the CPU writes it front to back, for uploads and uniforms */
    SEQUENTIAL_WRITE,

    /** the CPU reads it, for downloads */
    READ
}

/** a buffer allocated with VMA, the memory of buffers the CPU accesses stays mapped in [mapped] */
class VulkanBuffer(
    private val device: VulkanDevice,
    val size: Long,
    usage: Int,
    val hostAccess: HostAccess = HostAccess.NONE
) : AutoCloseable {
    val buffer: Long
    private val allocation: Long

    /** the mapped memory of the buffer, null when [hostAccess] is [HostAccess.NONE] */
    val mapped: ByteBuffer?

    init {
        stackPush().use { stack ->
            val bufferInfo = VkBufferCreateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO)
                .size(size)
                .usage(usage)
                .sharingMode(VK_SHARING_MODE_EXCLUSIVE)
            val allocationInfo = VmaAllocationCreateInfo.calloc(stack)
                .usage(VMA_MEMORY_USAGE_AUTO)
                .flags(
                    when (hostAccess) {
                        HostAccess.NONE -> 0
                        HostAccess.SEQUENTIAL_WRITE -> VMA_ALLOCATION_CREATE_HOST_ACCESS_SEQUENTIAL_WRITE_BIT or VMA_ALLOCATION_CREATE_MAPPED_BIT
                        HostAccess.READ -> VMA_ALLOCATION_CREATE_HOST_ACCESS_RANDOM_BIT or VMA_ALLOCATION_CREATE_MAPPED_BIT
                    }
                )
            val pBuffer = stack.mallocLong(1)
            val pAllocation = stack.mallocPointer(1)
            val info = VmaAllocationInfo.calloc(stack)
            check(vmaCreateBuffer(device.allocator, bufferInfo, allocationInfo, pBuffer, pAllocation, info), "vmaCreateBuffer")
            buffer = pBuffer.get(0)
            allocation = pAllocation.get(0)
            mapped = if (hostAccess == HostAccess.NONE) null else memByteBuffer(info.pMappedData(), size.toInt())
        }
    }

    /** makes the CPU's writes to [mapped] visible to the GPU, a no-op on coherent memory */
    fun flush() = vmaFlushAllocation(device.allocator, allocation, 0, VK_WHOLE_SIZE)

    /** makes the GPU's writes visible to the CPU in [mapped], a no-op on coherent memory */
    fun invalidate() = vmaInvalidateAllocation(device.allocator, allocation, 0, VK_WHOLE_SIZE)

    override fun close() = vmaDestroyBuffer(device.allocator, buffer, allocation)
}

/** a 2D image allocated with VMA on the device, with a view of all of it. [layout] is the layout it was last put in */
class VulkanImage(
    private val device: VulkanDevice,
    val width: Int,
    val height: Int,
    val format: Int,
    usage: Int,
    val aspect: Int = VK_IMAGE_ASPECT_COLOR_BIT
) : AutoCloseable {
    val image: Long
    val view: Long
    private val allocation: Long
    var layout = VK_IMAGE_LAYOUT_UNDEFINED

    init {
        stackPush().use { stack ->
            val imageInfo = VkImageCreateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO)
                .imageType(VK_IMAGE_TYPE_2D)
                .format(format)
                .extent { it.width(width).height(height).depth(1) }
                .mipLevels(1)
                .arrayLayers(1)
                .samples(VK_SAMPLE_COUNT_1_BIT)
                .tiling(VK_IMAGE_TILING_OPTIMAL)
                .usage(usage)
                .sharingMode(VK_SHARING_MODE_EXCLUSIVE)
                .initialLayout(VK_IMAGE_LAYOUT_UNDEFINED)
            val allocationInfo = VmaAllocationCreateInfo.calloc(stack).usage(VMA_MEMORY_USAGE_AUTO_PREFER_DEVICE)
            val pImage = stack.mallocLong(1)
            val pAllocation = stack.mallocPointer(1)
            check(vmaCreateImage(device.allocator, imageInfo, allocationInfo, pImage, pAllocation, null), "vmaCreateImage")
            image = pImage.get(0)
            allocation = pAllocation.get(0)

        }
        view = createView(aspect)
    }

    /** makes a view of the [aspect] of all of the image, the caller destroys it */
    fun createView(aspect: Int): Long {
        stackPush().use { stack ->
            val viewInfo = VkImageViewCreateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO)
                .image(image)
                .viewType(VK_IMAGE_VIEW_TYPE_2D)
                .format(format)
                .subresourceRange { it.aspectMask(aspect).levelCount(1).layerCount(1) }
            val pView = stack.mallocLong(1)
            check(vkCreateImageView(device.device, viewInfo, null, pView), "vkCreateImageView")
            return pView.get(0)
        }
    }

    /**
     * Records a barrier that puts the image in [newLayout], after the work of [srcStage] that accessed it with
     * [srcAccess] and before the work of [dstStage] that accesses it with [dstAccess]. Stages and accesses are those of
     * synchronization2.
     */
    fun transition(
        commandBuffer: VkCommandBuffer,
        newLayout: Int,
        srcStage: Long, srcAccess: Long,
        dstStage: Long, dstAccess: Long
    ) {
        stackPush().use { stack ->
            val barrier = VkImageMemoryBarrier2.calloc(1, stack)
                .sType(VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER_2)
                .srcStageMask(srcStage).srcAccessMask(srcAccess)
                .dstStageMask(dstStage).dstAccessMask(dstAccess)
                .oldLayout(layout).newLayout(newLayout)
                .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                .image(image)
                .subresourceRange { it.aspectMask(aspect).levelCount(1).layerCount(1) }
            val dependency = VkDependencyInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_DEPENDENCY_INFO)
                .pImageMemoryBarriers(barrier)
            vkCmdPipelineBarrier2(commandBuffer, dependency)
        }
        layout = newLayout
    }

    override fun close() {
        vkDestroyImageView(device.device, view, null)
        vmaDestroyImage(device.allocator, image, allocation)
    }
}
