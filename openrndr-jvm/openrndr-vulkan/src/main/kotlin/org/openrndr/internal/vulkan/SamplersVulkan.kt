package org.openrndr.internal.vulkan

import org.lwjgl.system.MemoryStack.stackPush
import org.lwjgl.vulkan.VK10.*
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
}

/** the samplers made so far by [SamplerKey] */
class SamplerCacheVulkan(private val device: VulkanDevice) : AutoCloseable {
    private val samplers = HashMap<SamplerKey, Long>()

    fun sampler(key: SamplerKey): Long = samplers.getOrPut(key) {
        stackPush().use { stack ->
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
