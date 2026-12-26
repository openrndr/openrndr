package org.openrndr.internal.vulkan

import org.lwjgl.system.MemoryStack.stackPush
import org.lwjgl.vulkan.VK10.*
import org.lwjgl.vulkan.VkImageCopy
import org.lwjgl.vulkan.VkSamplerCreateInfo
import org.openrndr.draw.MagnifyingFilter
import org.openrndr.draw.MinifyingFilter
import org.openrndr.draw.WrapMode

/**
 * How a texture is sampled. OpenGL keeps this in the texture, Vulkan in separate samplers, which the driver makes once
 * per key.
 */
data class SamplerKey(
    val filterMin: MinifyingFilter = MinifyingFilter.LINEAR,
    val filterMag: MagnifyingFilter = MagnifyingFilter.LINEAR,
    val wrapU: WrapMode = WrapMode.CLAMP_TO_EDGE,
    val wrapV: WrapMode = WrapMode.CLAMP_TO_EDGE,
    val anisotropy: Float = 1.0f,
    val levels: Int = 1,
    val wrapW: WrapMode = WrapMode.CLAMP_TO_EDGE
)

/** a texture the driver can bind to a sampler of a shader */
interface SampledTexture {
    val image: VulkanImage

    /** the view shaders sample, of the color or depth aspect only */
    val sampledView: Long

    val samplerKey: SamplerKey

    /** tells the texture it is attached to [target], which is told when [image] is replaced by another */
    fun attachedTo(target: RenderTargetVulkan) {}

    /** gives [image] the usage it needs to be bound as an image when it doesn't have it, see [StorageOnDemandImage] */
    fun useAsStorageImage() {}
}

/**
 * The image of a texture, made by [make] without storage usage and replaced by one with it when the texture is first
 * bound as an image: the contents of all levels and layers are copied to the new image and the render targets the
 * texture is attached to are told.
 *
 * Images are made without the usage because of what it costs: on Apple GPUs, through MoltenVK, sampling a texture that
 * shaders can write took 2 to 3 times as long as sampling one they can't. Most textures are never bound as images.
 */
class StorageOnDemandImage(private val driver: DriverVulkan, private val make: (storageUsage: Boolean) -> VulkanImage) {
    var image = make(false)
        private set

    /** has [image] storage usage? */
    private var storageUsage = false

    /** the render targets the texture was attached to */
    private val attachedTo = ArrayList<java.lang.ref.WeakReference<RenderTargetVulkan>>()

    fun attachedTo(target: RenderTargetVulkan) {
        attachedTo.removeAll { it.get() == null }
        if (attachedTo.none { it.get() === target }) attachedTo.add(java.lang.ref.WeakReference(target))
    }

    fun useAsStorageImage() {
        if (storageUsage) return
        storageUsage = true
        val old = image
        val new = make(true)
        // a texture that was never written has nothing to copy
        if (old.layout != VK_IMAGE_LAYOUT_UNDEFINED || old.pendingClear != null) {
            // the clear of a render target that was deferred is applied by a rendering
            driver.transfer { cmd -> old.prepare(cmd, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL) }
            driver.transfer { cmd ->
                new.prepare(cmd, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
                stackPush().use { stack ->
                    val regions = VkImageCopy.calloc(old.levels, stack)
                    for (level in 0 until old.levels) {
                        regions[level]
                            .srcSubresource { it.aspectMask(old.aspect).mipLevel(level).layerCount(old.layers) }
                            .dstSubresource { it.aspectMask(new.aspect).mipLevel(level).layerCount(new.layers) }
                            .extent { it.width(old.levelWidth(level)).height(old.levelHeight(level)).depth(old.levelDepth(level)) }
                    }
                    vkCmdCopyImage(cmd, old.image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, new.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, regions)
                }
            }
        } else {
            driver.endRendering()
        }
        image = new
        attachedTo.forEach { it.get()?.attachmentReplaced() }
        driver.recorder.afterCompletion { old.close() }
    }
}

/** the samplers made so far by [SamplerKey] */
class SamplerCacheVulkan(private val device: VulkanDevice) : AutoCloseable {
    private val samplers = HashMap<SamplerKey, Long>()

    fun sampler(key: SamplerKey): Long = synchronized(samplers) { samplers.getOrPut(key) { createSampler(key) } }

    private fun createSampler(key: SamplerKey): Long {
        return stackPush().use { stack ->
            val anisotropy = key.anisotropy.coerceAtMost(device.maxSamplerAnisotropy)
            val info = VkSamplerCreateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO)
                .magFilter(if (key.filterMag == MagnifyingFilter.NEAREST) VK_FILTER_NEAREST else VK_FILTER_LINEAR)
                .minFilter(
                    when (key.filterMin) {
                        MinifyingFilter.NEAREST, MinifyingFilter.NEAREST_MIPMAP_NEAREST, MinifyingFilter.NEAREST_MIPMAP_LINEAR -> VK_FILTER_NEAREST
                        else -> VK_FILTER_LINEAR
                    }
                )
                .mipmapMode(
                    when (key.filterMin) {
                        MinifyingFilter.NEAREST_MIPMAP_LINEAR, MinifyingFilter.LINEAR_MIPMAP_LINEAR -> VK_SAMPLER_MIPMAP_MODE_LINEAR
                        else -> VK_SAMPLER_MIPMAP_MODE_NEAREST
                    }
                )
                .addressModeU(addressMode(key.wrapU))
                .addressModeV(addressMode(key.wrapV))
                .addressModeW(addressMode(key.wrapW))
                .anisotropyEnable(anisotropy > 1.0f)
                .maxAnisotropy(anisotropy.coerceAtLeast(1.0f))
                .minLod(0.0f)
                // without mipmap filtering only the first level is sampled, as in OpenGL
                .maxLod(
                    when (key.filterMin) {
                        MinifyingFilter.NEAREST, MinifyingFilter.LINEAR -> 0.0f
                        else -> key.levels.toFloat()
                    }
                )
                .borderColor(VK_BORDER_COLOR_FLOAT_TRANSPARENT_BLACK)
            val pSampler = stack.mallocLong(1)
            check(vkCreateSampler(device.device, info, null, pSampler), "vkCreateSampler")
            pSampler.get(0)
        }
    }

    override fun close() {
        samplers.values.forEach { vkDestroySampler(device.device, it, null) }
        samplers.clear()
    }
}

private fun addressMode(mode: WrapMode): Int = when (mode) {
    WrapMode.CLAMP_TO_EDGE -> VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE
    WrapMode.REPEAT -> VK_SAMPLER_ADDRESS_MODE_REPEAT
    WrapMode.MIRRORED_REPEAT -> VK_SAMPLER_ADDRESS_MODE_MIRRORED_REPEAT
}
