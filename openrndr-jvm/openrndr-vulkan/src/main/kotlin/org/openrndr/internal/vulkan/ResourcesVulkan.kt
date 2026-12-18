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
        device.own(this)
    }

    /** makes the CPU's writes to [mapped] visible to the GPU, a no-op on coherent memory */
    fun flush() = vmaFlushAllocation(device.allocator, allocation, 0, VK_WHOLE_SIZE)

    /** makes the GPU's writes visible to the CPU in [mapped], a no-op on coherent memory */
    fun invalidate() = vmaInvalidateAllocation(device.allocator, allocation, 0, VK_WHOLE_SIZE)

    override fun close() {
        if (device.disown(this)) vmaDestroyBuffer(device.allocator, buffer, allocation)
    }
}

/**
 * A view of [image] that is rendered to or bound as a storage image: one level, of one layer or of [layerCount]
 * layers, of [width] by [height] pixels
 */
data class ImageTarget(val image: VulkanImage, val view: Long, val width: Int, val height: Int, val layerCount: Int = 1)

/** the kinds of images and the views shaders see them through */
enum class ImageKind(val viewType: Int) {
    TEXTURE_2D(VK_IMAGE_VIEW_TYPE_2D),
    TEXTURE_2D_ARRAY(VK_IMAGE_VIEW_TYPE_2D_ARRAY),
    CUBE(VK_IMAGE_VIEW_TYPE_CUBE),
    CUBE_ARRAY(VK_IMAGE_VIEW_TYPE_CUBE_ARRAY),
    TEXTURE_3D(VK_IMAGE_VIEW_TYPE_3D)
}

/**
 * An image allocated with VMA on the device, with a view of all of it. Images have [levels] mip levels and [layers]
 * array layers, six for each cube of cube images, or a [depth] of more than one for 3D images. [layout] is the layout
 * all of its levels and layers were last put in.
 */
class VulkanImage(
    private val device: VulkanDevice,
    val width: Int,
    val height: Int,
    val format: Int,
    usage: Int,
    val aspect: Int = VK_IMAGE_ASPECT_COLOR_BIT,
    val levels: Int = 1,
    val kind: ImageKind = ImageKind.TEXTURE_2D,
    val layers: Int = 1,
    val depth: Int = 1,
    /** a `VK_SAMPLE_COUNT_*_BIT` */
    val samples: Int = VK_SAMPLE_COUNT_1_BIT,
    /**
     * an image that was made, and whose memory was allocated, outside of VMA, such as one of imported memory. The
     * [VulkanImage] owns it and destroys it when it is closed. [usage] is then not used, null to make an image.
     */
    private val imported: ImportedImage? = null
) : AutoCloseable {
    val image: Long
    val view: Long
    private val allocation: Long
    var layout = VK_IMAGE_LAYOUT_UNDEFINED

    /**
     * The layout the image is sampled in. Depth images are sampled in the layout in which they are also read as the
     * depth attachment of a rendering, so draws that don't write depth can test against a depth buffer and sample it.
     */
    val sampledLayout: Int =
        if (aspect and (VK_IMAGE_ASPECT_DEPTH_BIT or VK_IMAGE_ASPECT_STENCIL_BIT) != 0) VK_IMAGE_LAYOUT_DEPTH_STENCIL_READ_ONLY_OPTIMAL
        else VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL

    /** the views made by [createView] that are not destroyed yet */
    private val views = HashSet<Long>()

    /**
     * Applies the clear of a render target the image is attached to that was deferred to the start of its rendering,
     * set while there is one. Work that uses the image otherwise applies it first, see [prepare].
     */
    var pendingClear: (() -> Unit)? = null

    init {
        if (imported != null) {
            image = imported.image
            allocation = VK_NULL_HANDLE
        } else stackPush().use { stack ->
            val flags = when (kind) {
                ImageKind.CUBE, ImageKind.CUBE_ARRAY -> VK_IMAGE_CREATE_CUBE_COMPATIBLE_BIT
                // the slices of 3D images are seen as layers of 2D images to draw to them
                // and as 2D images to bind them as storage images
                ImageKind.TEXTURE_3D -> (if (device.has2DViewsOf3DImages) VK11.VK_IMAGE_CREATE_2D_ARRAY_COMPATIBLE_BIT else 0) or
                        (if (device.has2DImagesOf3DImages) EXTImage2dViewOf3d.VK_IMAGE_CREATE_2D_VIEW_COMPATIBLE_BIT_EXT else 0)
                else -> 0
            }
            val imageInfo = VkImageCreateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO)
                .flags(flags)
                .imageType(if (kind == ImageKind.TEXTURE_3D) VK_IMAGE_TYPE_3D else VK_IMAGE_TYPE_2D)
                .format(format)
                .extent { it.width(width).height(height).depth(depth) }
                .mipLevels(levels)
                .arrayLayers(layers)
                .samples(samples)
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
        device.own(this)
    }

    /** the width of [level] */
    fun levelWidth(level: Int) = (width shr level).coerceAtLeast(1)

    /** the height of [level] */
    fun levelHeight(level: Int) = (height shr level).coerceAtLeast(1)

    /** the depth of [level], of 3D images */
    fun levelDepth(level: Int) = (depth shr level).coerceAtLeast(1)

    /**
     * Makes a view of the [aspect] of [levelCount] levels from [baseLevel] and [layerCount] layers from [baseLayer],
     * all of them by default, seen as [viewType]. It is destroyed with the image, or before with [destroyView].
     */
    fun createView(
        aspect: Int,
        viewType: Int = kind.viewType,
        baseLevel: Int = 0,
        levelCount: Int = levels - baseLevel,
        baseLayer: Int = 0,
        layerCount: Int = layers - baseLayer
    ): Long {
        stackPush().use { stack ->
            val viewInfo = VkImageViewCreateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO)
                .image(image)
                .viewType(viewType)
                .format(format)
                .subresourceRange {
                    it.aspectMask(aspect).baseMipLevel(baseLevel).levelCount(levelCount)
                        .baseArrayLayer(baseLayer).layerCount(layerCount)
                }
            val pView = stack.mallocLong(1)
            check(vkCreateImageView(device.device, viewInfo, null, pView), "vkCreateImageView")
            return pView.get(0).also { views.add(it) }
        }
    }

    /** destroys [view], which [createView] made, before the image is closed */
    fun destroyView(view: Long) {
        if (views.remove(view)) vkDestroyImageView(device.device, view, null)
    }

    /** the views of single levels and layers made by [subresourceView], destroyed with the image */
    private val subresourceViews = HashMap<Long, Long>()

    /**
     * A 2D view of [level] and [layer] of the [aspect] of the image, for rendering to them and for binding them as
     * images, the layer of 3D images is a slice. It is made once and destroyed with the image.
     */
    fun subresourceView(level: Int, layer: Int, aspect: Int = this.aspect): Long {
        if (level == 0 && layer == 0 && layers == 1 && levels == 1 && aspect == this.aspect && kind == ImageKind.TEXTURE_2D) {
            return view
        }
        val key = (level.toLong() shl 40) or (layer.toLong() shl 8) or aspect.toLong()
        return subresourceViews.getOrPut(key) {
            createView(aspect, VK_IMAGE_VIEW_TYPE_2D, level, 1, layer, 1)
        }
    }

    /**
     * A view of [level] with all layers, seen as the kind of the image, or as a 2D array of all layers of cube images
     * and of all slices of 3D images when [layered] is true. Made once and destroyed with the image.
     */
    fun levelView(level: Int, layered: Boolean = false, aspect: Int = this.aspect): Long {
        if (level == 0 && levels == 1 && !layered && aspect == this.aspect) return view
        val key = (1L shl 62) or (level.toLong() shl 40) or (if (layered) 1L shl 32 else 0L) or aspect.toLong()
        return subresourceViews.getOrPut(key) {
            when {
                !layered -> createView(aspect, kind.viewType, level, 1)
                // the slices of the level of a 3D image as layers
                kind == ImageKind.TEXTURE_3D -> createView(aspect, VK_IMAGE_VIEW_TYPE_2D_ARRAY, level, 1, 0, levelDepth(level))
                else -> createView(aspect, VK_IMAGE_VIEW_TYPE_2D_ARRAY, level, 1)
            }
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
        transition(commandBuffer, layout, newLayout, srcStage, srcAccess, dstStage, dstAccess, 0, levels)
        layout = newLayout
    }

    /**
     * Records a barrier that puts [levelCount] levels from [baseLevel] of all layers from [oldLayout] in [newLayout],
     * without changing [layout]. For work that puts levels in different layouts for a while, such as making mipmaps.
     */
    fun transition(
        commandBuffer: VkCommandBuffer,
        oldLayout: Int,
        newLayout: Int,
        srcStage: Long, srcAccess: Long,
        dstStage: Long, dstAccess: Long,
        baseLevel: Int,
        levelCount: Int
    ) {
        stackPush().use { stack ->
            val barrier = VkImageMemoryBarrier2.calloc(1, stack)
                .sType(VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER_2)
                .srcStageMask(srcStage).srcAccessMask(srcAccess)
                .dstStageMask(dstStage).dstAccessMask(dstAccess)
                .oldLayout(oldLayout).newLayout(newLayout)
                .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                .image(image)
                .subresourceRange {
                    // all slices of 3D images, whose slices can be seen as layers: what a count of layers is differs
                    // between versions of Vulkan
                    it.aspectMask(aspect).baseMipLevel(baseLevel).levelCount(levelCount)
                        .baseArrayLayer(0).layerCount(if (kind == ImageKind.TEXTURE_3D) VK_REMAINING_ARRAY_LAYERS else layers)
                }
            val dependency = VkDependencyInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_DEPENDENCY_INFO)
                .pImageMemoryBarriers(barrier)
            vkCmdPipelineBarrier2(commandBuffer, dependency)
        }
    }

    override fun close() {
        if (!device.disown(this)) return
        views.forEach { vkDestroyImageView(device.device, it, null) }
        views.clear()
        subresourceViews.clear()
        if (imported != null) {
            if (imported.owned) vkDestroyImage(device.device, image, null)
            if (imported.memory != VK_NULL_HANDLE) vkFreeMemory(device.device, imported.memory, null)
        } else {
            vmaDestroyImage(device.allocator, image, allocation)
        }
    }
}

/**
 * An image made outside of VMA for a [VulkanImage]: one of imported memory, which the [VulkanImage] destroys and whose
 * [memory] it frees, or one that someone else owns, of which only the views are destroyed when [owned] is false
 */
class ImportedImage(val image: Long, val memory: Long = VK_NULL_HANDLE, val owned: Boolean = true)
