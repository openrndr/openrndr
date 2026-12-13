package org.openrndr.internal.vulkan

import org.lwjgl.system.MemoryStack.stackPush
import org.lwjgl.vulkan.*
import org.lwjgl.vulkan.VK10.*
import org.openrndr.color.ColorRGBa
import org.openrndr.draw.*
import org.openrndr.shape.IntRectangle
import org.openrndr.utils.buffer.MPPBuffer
import java.nio.ByteBuffer

/**
 * are pixels of [otherFormat] and [otherType] stored as pixels of [format] and [type]? 8 bit sRGB and linear colors
 * are the same bytes, which OpenGL reads and writes without conversion
 */
internal fun sameBytes(format: ColorFormat, type: ColorType, otherFormat: ColorFormat, otherType: ColorType): Boolean {
    fun ColorType.bytes() = if (this == ColorType.UINT8_SRGB) ColorType.UINT8 else this
    return otherFormat == format && otherType.bytes() == type.bytes()
}

/** the usage of images of textures, with storage for those that are bound as images, see [StorageOnDemandImage] */
internal fun textureUsage(storageUsage: Boolean): Int =
    VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT or VK_IMAGE_USAGE_SAMPLED_BIT or VK_IMAGE_USAGE_TRANSFER_SRC_BIT or
            VK_IMAGE_USAGE_TRANSFER_DST_BIT or (if (storageUsage) VK_IMAGE_USAGE_STORAGE_BIT else 0)

/** the layers of [image] from [layer], or the slices from [layer] of 3D images, of [level] */
private fun subresource(image: VulkanImage, level: Int, layer: Int, layerCount: Int, set: VkImageSubresourceLayers) {
    val threeD = image.kind == ImageKind.TEXTURE_3D
    set.aspectMask(image.aspect).mipLevel(level)
        .baseArrayLayer(if (threeD) 0 else layer).layerCount(if (threeD) 1 else layerCount)
}

/**
 * Copies the pixels in [source] to [width] by [height] pixels at ([x], [y]) of [layerCount] layers from [layer] of
 * [level] of [image], or of as many slices from [layer] of 3D images. Layers follow each other in [source].
 */
internal fun writeImage(
    driver: DriverVulkan,
    image: VulkanImage,
    level: Int,
    layer: Int,
    layerCount: Int,
    x: Int,
    y: Int,
    width: Int,
    height: Int,
    size: Int,
    source: ByteBuffer
) {
    require(source.remaining() >= size) { "the buffer has ${source.remaining()} bytes, $size are needed" }
    val staging = VulkanBuffer(driver.device, size.toLong(), VK_BUFFER_USAGE_TRANSFER_SRC_BIT, HostAccess.SEQUENTIAL_WRITE)
    staging.mapped!!.put(source.duplicate().limit(source.position() + size))
    staging.flush()
    driver.transfer { cmd ->
        image.prepare(cmd, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
        stackPush().use { stack ->
            val region = VkBufferImageCopy.calloc(1, stack)
            subresource(image, level, layer, layerCount, region[0].imageSubresource())
            val threeD = image.kind == ImageKind.TEXTURE_3D
            region[0]
                .imageOffset { it.x(x).y(y).z(if (threeD) layer else 0) }
                .imageExtent { it.width(width).height(height).depth(if (threeD) layerCount else 1) }
            vkCmdCopyBufferToImage(cmd, staging.buffer, image.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, region)
        }
    }
    driver.recorder.afterCompletion { staging.close() }
}

/**
 * Copies all pixels of [layerCount] layers from [layer] of [level] of [image], or of as many slices from [layer] of 3D
 * images, to [target], layer after layer. Waits for the GPU.
 */
internal fun readImage(
    driver: DriverVulkan,
    image: VulkanImage,
    level: Int,
    layer: Int,
    layerCount: Int,
    bytesPerPixel: Int,
    target: ByteBuffer
) {
    val width = image.levelWidth(level)
    val height = image.levelHeight(level)
    val size = width * height * layerCount * bytesPerPixel
    require(target.remaining() >= size) { "the buffer has ${target.remaining()} bytes, $size are needed" }
    VulkanBuffer(driver.device, size.toLong(), VK_BUFFER_USAGE_TRANSFER_DST_BIT, HostAccess.READ).use { readback ->
        driver.transfer { cmd ->
            image.prepare(cmd, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL)
            stackPush().use { stack ->
                val region = VkBufferImageCopy.calloc(1, stack)
                subresource(image, level, layer, layerCount, region[0].imageSubresource())
                val threeD = image.kind == ImageKind.TEXTURE_3D
                region[0]
                    .imageOffset { it.z(if (threeD) layer else 0) }
                    .imageExtent { it.width(width).height(height).depth(if (threeD) layerCount else 1) }
                vkCmdCopyImageToBuffer(cmd, image.image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, readback.buffer, region)
            }
        }
        driver.flush()
        readback.invalidate()
        target.duplicate().put(readback.mapped!!.duplicate().limit(size))
    }
}

/** clears [layerCount] layers from [layer] of [level] of [image] to [color], all of the level of 3D images */
internal fun clearImage(driver: DriverVulkan, image: VulkanImage, level: Int, layer: Int, layerCount: Int, color: ColorRGBa) {
    driver.transfer { cmd ->
        image.prepare(cmd, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
        stackPush().use { stack ->
            val clear = VkClearColorValue.calloc(stack)
                .float32(0, color.r.toFloat()).float32(1, color.g.toFloat())
                .float32(2, color.b.toFloat()).float32(3, color.alpha.toFloat())
            val threeD = image.kind == ImageKind.TEXTURE_3D
            val range = VkImageSubresourceRange.calloc(stack)
                .aspectMask(image.aspect).baseMipLevel(level).levelCount(1)
                .baseArrayLayer(if (threeD) 0 else layer).layerCount(if (threeD) 1 else layerCount)
            vkCmdClearColorImage(cmd, image.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, clear, range)
        }
    }
}

/** copies [layerCount] layers from [sourceLayer] of level [sourceLevel] of [source] to [target], of the same size and format */
internal fun copyLayers(
    driver: DriverVulkan,
    source: VulkanImage, sourceLevel: Int, sourceLayer: Int,
    target: VulkanImage, targetLevel: Int, targetLayer: Int,
    layerCount: Int
) {
    val width = source.levelWidth(sourceLevel)
    val height = source.levelHeight(sourceLevel)
    require(width == target.levelWidth(targetLevel) && height == target.levelHeight(targetLevel)) {
        "level $sourceLevel of the source is ${width}x$height, level $targetLevel of the target ${target.levelWidth(targetLevel)}x${target.levelHeight(targetLevel)}"
    }
    require(source.format == target.format) { "copies between layers are between images of the same format" }
    val sameImage = source === target
    val sourceLayout = if (sameImage) VK_IMAGE_LAYOUT_GENERAL else VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL
    val targetLayout = if (sameImage) VK_IMAGE_LAYOUT_GENERAL else VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL
    driver.transfer { cmd ->
        source.prepare(cmd, sourceLayout)
        if (!sameImage) target.prepare(cmd, targetLayout)
        stackPush().use { stack ->
            val region = VkImageCopy.calloc(1, stack)
            subresource(source, sourceLevel, sourceLayer, layerCount, region[0].srcSubresource())
            subresource(target, targetLevel, targetLayer, layerCount, region[0].dstSubresource())
            region[0]
                .srcOffset { it.z(if (source.kind == ImageKind.TEXTURE_3D) sourceLayer else 0) }
                .dstOffset { it.z(if (target.kind == ImageKind.TEXTURE_3D) targetLayer else 0) }
                .extent { it.width(width).height(height).depth(1) }
            vkCmdCopyImage(cmd, source.image, sourceLayout, target.image, targetLayout, region)
        }
    }
}

/**
 * Makes the levels after the first of [image] of a texture of [format] and [type], with linear filtering when the
 * format has it
 */
internal fun generateTextureMipmaps(driver: DriverVulkan, image: VulkanImage, format: ColorFormat, type: ColorType) {
    if (image.levels == 1) return
    val linear = type.colorSampling == ColorSampling.NORMALIZED && driver.device.supportsBlit(image.format, true)
    require(linear || driver.device.supportsBlit(image.format, false)) {
        "the Vulkan device can't make mipmaps of $format $type textures"
    }
    driver.transfer { cmd -> generateMipmaps(cmd, image, if (linear) VK_FILTER_LINEAR else VK_FILTER_NEAREST) }
}

/** the sampler of a texture of [type], integer colors are only sampled with nearest filtering */
internal fun textureSamplerKey(
    type: ColorType, filterMin: MinifyingFilter, filterMag: MagnifyingFilter,
    wrapU: WrapMode, wrapV: WrapMode, wrapW: WrapMode, levels: Int
): SamplerKey = if (type.colorSampling == ColorSampling.NORMALIZED) {
    SamplerKey(filterMin, filterMag, wrapU, wrapV, 1.0f, levels, wrapW)
} else {
    SamplerKey(MinifyingFilter.NEAREST, MagnifyingFilter.NEAREST, wrapU, wrapV, 1.0f, levels, wrapW)
}

/** a texture that is drawn to and bound as an image, with its image of [format] and [type] */
internal interface ImageTexture : SampledTexture {
    val textureFormat: ColorFormat
    val textureType: ColorType
}

/**
 * The parts of the textures with layers: their image, writing, reading and clearing layers, mipmaps and destroying.
 * [untrack] removes the texture from its session.
 */
internal class LayeredImage(
    private val driver: DriverVulkan,
    private val format: ColorFormat,
    private val type: ColorType,
    private val untrack: () -> Unit,
    /** makes the image of the texture, with storage usage or without */
    make: (storageUsage: Boolean) -> VulkanImage
) {
    val onDemand = StorageOnDemandImage(driver, make)
    val image: VulkanImage get() = onDemand.image
    private val stored = storedFormat(format, type)
    val bytesPerPixel = stored.componentCount * type.componentSize
    private var destroyed = false

    fun requireLevel(level: Int) = require(level in 0 until image.levels) { "level $level of a texture of ${image.levels} levels" }

    /** writes pixels of any format and type, they are converted to those of the texture */
    fun write(layer: Int, layerCount: Int, source: ByteBuffer, sourceFormat: ColorFormat, sourceType: ColorType, level: Int,
              x: Int = 0, y: Int = 0, width: Int = image.levelWidth(level), height: Int = image.levelHeight(level)) {
        requireLevel(level)
        val count = width * height * layerCount
        val data = toStored(source, sourceFormat, sourceType, count, stored, type)
        writeImage(driver, image, level, layer, layerCount, x, y, width, height, count * bytesPerPixel, data)
    }

    /** reads pixels as any format and type, they are converted from those of the texture */
    fun read(layer: Int, layerCount: Int, target: ByteBuffer, targetFormat: ColorFormat, targetType: ColorType, level: Int) {
        requireLevel(level)
        if (sameBytes(stored, type, targetFormat, targetType)) {
            readImage(driver, image, level, layer, layerCount, bytesPerPixel, target)
        } else {
            val count = image.levelWidth(level) * image.levelHeight(level) * layerCount
            val read = ByteBuffer.allocateDirect(count * bytesPerPixel).order(java.nio.ByteOrder.nativeOrder())
            readImage(driver, image, level, layer, layerCount, bytesPerPixel, read)
            target.duplicate().put(convertPixels(read, stored, type, count, targetFormat, targetType))
        }
    }

    fun fill(layer: Int, layerCount: Int, color: ColorRGBa, level: Int) {
        requireLevel(level)
        clearImage(driver, image, level, layer, layerCount, color)
    }

    fun generateMipmaps() = generateTextureMipmaps(driver, image, format, type)

    fun destroy() {
        if (destroyed) return
        destroyed = true
        untrack()
        val image = image
        driver.recorder.afterCompletion { image.close() }
    }
}

/** the default number of levels: all of them when [levels] is -1 */
private fun levelCount(levels: Int, size: Int): Int =
    if (levels == -1) 32 - Integer.numberOfLeadingZeros(size.coerceAtLeast(1)) else levels.also {
        require(it >= 1) { "textures have at least one level, $it were asked for" }
    }

/** a cubemap of the Vulkan backend, its sides are layers in the order of [CubemapSide] */
class CubemapVulkan(
    private val driver: DriverVulkan,
    override val width: Int,
    override val format: ColorFormat,
    override val type: ColorType,
    levels: Int,
    override val session: Session?
) : Cubemap, ImageTexture {
    override val levels = levelCount(levels, width)
    private val layered = LayeredImage(driver, format, type, { session?.untrack(this) }) { storageUsage ->
        VulkanImage(driver.device, width, width, colorFormat(format, type), textureUsage(storageUsage), levels = this.levels, kind = ImageKind.CUBE, layers = 6)
    }
    override val image: VulkanImage get() = layered.image
    override fun attachedTo(target: RenderTargetVulkan) = layered.onDemand.attachedTo(target)
    override fun useAsStorageImage() = layered.onDemand.useAsStorageImage()
    override val textureFormat get() = format
    override val textureType get() = type

    var filterMin = MinifyingFilter.LINEAR
    var filterMag = MagnifyingFilter.LINEAR

    override val sampledView: Long get() = image.view
    override val samplerKey: SamplerKey
        get() = textureSamplerKey(type, filterMin, filterMag, WrapMode.CLAMP_TO_EDGE, WrapMode.CLAMP_TO_EDGE, WrapMode.CLAMP_TO_EDGE, levels)

    override fun filter(min: MinifyingFilter, mag: MagnifyingFilter) {
        filterMin = min
        filterMag = mag
    }

    override fun read(side: CubemapSide, target: ByteBuffer, targetFormat: ColorFormat, targetType: ColorType, level: Int) =
        layered.read(side.ordinal, 1, target, targetFormat, targetType, level)

    override fun write(side: CubemapSide, source: ByteBuffer, sourceFormat: ColorFormat, sourceType: ColorType, level: Int) =
        layered.write(side.ordinal, 1, source, sourceFormat, sourceType, level)

    override fun write(
        side: CubemapSide, source: MPPBuffer, sourceFormat: ColorFormat, sourceType: ColorType,
        x: Int, y: Int, width: Int, height: Int, level: Int
    ) = layered.write(side.ordinal, 1, source.byteBuffer, sourceFormat, sourceType, level, x, y, width, height)

    override fun copyTo(target: ArrayCubemap, layer: Int, fromLevel: Int, toLevel: Int) {
        require(target is ArrayCubemapVulkan) { "only array cubemaps of the Vulkan backend can be copied to" }
        copyLayers(driver, image, fromLevel, 0, target.image, toLevel, layer * 6, 6)
    }

    override fun copyTo(target: Cubemap, fromLevel: Int, toLevel: Int) {
        require(target is CubemapVulkan) { "only cubemaps of the Vulkan backend can be copied to" }
        copyLayers(driver, image, fromLevel, 0, target.image, toLevel, 0, 6)
    }

    override fun copyTo(target: ColorBuffer, fromSide: CubemapSide, fromLevel: Int, toLevel: Int) {
        require(target is ColorBufferVulkan) { "only color buffers of the Vulkan backend can be copied to" }
        copyLayers(driver, image, fromLevel, fromSide.ordinal, target.image, toLevel, 0, 1)
    }

    override fun generateMipmaps() = layered.generateMipmaps()
    override fun destroy() = layered.destroy()
    override fun close() = destroy()
}

/** an array texture of the Vulkan backend */
class ArrayTextureVulkan(
    private val driver: DriverVulkan,
    override val width: Int,
    override val height: Int,
    override val layers: Int,
    override val format: ColorFormat,
    override val type: ColorType,
    levels: Int,
    override val session: Session?
) : ArrayTexture(), ImageTexture {
    override val levels = levelCount(levels, maxOf(width, height))
    private val layered = LayeredImage(driver, format, type, { session?.untrack(this) }) { storageUsage ->
        VulkanImage(driver.device, width, height, colorFormat(format, type), textureUsage(storageUsage), levels = this.levels, kind = ImageKind.TEXTURE_2D_ARRAY, layers = layers)
    }
    override val image: VulkanImage get() = layered.image
    override fun attachedTo(target: RenderTargetVulkan) = layered.onDemand.attachedTo(target)
    override fun useAsStorageImage() = layered.onDemand.useAsStorageImage()
    override val textureFormat get() = format
    override val textureType get() = type

    override var wrapU = WrapMode.CLAMP_TO_EDGE
    override var wrapV = WrapMode.CLAMP_TO_EDGE
    override var filterMin = MinifyingFilter.LINEAR
    override var filterMag = MagnifyingFilter.LINEAR
    override var flipV = false

    override val sampledView: Long get() = image.view
    override val samplerKey: SamplerKey
        get() = textureSamplerKey(type, filterMin, filterMag, wrapU, wrapV, WrapMode.CLAMP_TO_EDGE, levels)

    private fun requireLayer(layer: Int) = require(layer in 0 until layers) { "layer $layer of an array texture of $layers layers" }

    override fun write(layer: Int, buffer: ByteBuffer, sourceFormat: ColorFormat, sourceType: ColorType, level: Int) {
        requireLayer(layer)
        layered.write(layer, 1, buffer, sourceFormat, sourceType, level)
    }

    override fun read(layer: Int, buffer: ByteBuffer, level: Int) {
        requireLayer(layer)
        layered.read(layer, 1, buffer, format, type, level)
    }

    override fun fill(color: ColorRGBa, layer: Int, level: Int) {
        requireLayer(layer)
        layered.fill(layer, 1, color, level)
    }

    override fun copyTo(layer: Int, target: ColorBuffer, fromLevel: Int, toLevel: Int) {
        require(target is ColorBufferVulkan) { "only color buffers of the Vulkan backend can be copied to" }
        requireLayer(layer)
        copyLayers(driver, image, fromLevel, layer, target.image, toLevel, 0, 1)
    }

    override fun copyTo(layer: Int, target: ArrayTexture, targetLayer: Int, fromLevel: Int, toLevel: Int) {
        require(target is ArrayTextureVulkan) { "only array textures of the Vulkan backend can be copied to" }
        requireLayer(layer)
        copyLayers(driver, image, fromLevel, layer, target.image, toLevel, targetLayer, 1)
    }

    override fun generateMipmaps() = layered.generateMipmaps()
    override fun destroy() = layered.destroy()
    override fun close() = destroy()
}

/** an array of cubemaps of the Vulkan backend, the sides of each cube are layers in the order of [CubemapSide] */
class ArrayCubemapVulkan(
    private val driver: DriverVulkan,
    override val width: Int,
    override val layers: Int,
    override val format: ColorFormat,
    override val type: ColorType,
    levels: Int,
    override val session: Session?
) : ArrayCubemap, ImageTexture {
    init {
        require(driver.device.hasCubeArrays) { "the Vulkan device has no arrays of cubemaps" }
    }

    override val levels = levelCount(levels, width)
    private val layered = LayeredImage(driver, format, type, { session?.untrack(this) }) { storageUsage ->
        VulkanImage(driver.device, width, width, colorFormat(format, type), textureUsage(storageUsage), levels = this.levels, kind = ImageKind.CUBE_ARRAY, layers = layers * 6)
    }
    override val image: VulkanImage get() = layered.image
    override fun attachedTo(target: RenderTargetVulkan) = layered.onDemand.attachedTo(target)
    override fun useAsStorageImage() = layered.onDemand.useAsStorageImage()
    override val textureFormat get() = format
    override val textureType get() = type

    override var filterMin = MinifyingFilter.LINEAR
    override var filterMag = MagnifyingFilter.LINEAR
    override var flipV = false

    override val sampledView: Long get() = image.view
    override val samplerKey: SamplerKey
        get() = textureSamplerKey(type, filterMin, filterMag, WrapMode.CLAMP_TO_EDGE, WrapMode.CLAMP_TO_EDGE, WrapMode.CLAMP_TO_EDGE, levels)

    private fun requireLayer(layer: Int) = require(layer in 0 until layers) { "cube $layer of an array of $layers cubemaps" }

    override fun write(side: CubemapSide, layer: Int, buffer: ByteBuffer, sourceFormat: ColorFormat, sourceType: ColorType, level: Int) {
        requireLayer(layer)
        layered.write(layer * 6 + side.ordinal, 1, buffer, sourceFormat, sourceType, level)
    }

    /** reads the six sides of cube [layer], one after the other in the order of [CubemapSide] */
    override fun read(layer: Int, buffer: ByteBuffer, level: Int) {
        requireLayer(layer)
        layered.read(layer * 6, 6, buffer, format, type, level)
    }

    override fun copyTo(layer: Int, target: Cubemap, fromLevel: Int, toLevel: Int) {
        require(target is CubemapVulkan) { "only cubemaps of the Vulkan backend can be copied to" }
        requireLayer(layer)
        copyLayers(driver, image, fromLevel, layer * 6, target.image, toLevel, 0, 6)
    }

    override fun copyTo(layer: Int, target: ArrayCubemap, targetLayer: Int, fromLevel: Int, toLevel: Int) {
        require(target is ArrayCubemapVulkan) { "only array cubemaps of the Vulkan backend can be copied to" }
        requireLayer(layer)
        copyLayers(driver, image, fromLevel, layer * 6, target.image, toLevel, targetLayer * 6, 6)
    }

    override fun generateMipmaps() = layered.generateMipmaps()
    override fun destroy() = layered.destroy()
    override fun close() = destroy()
}

/** a volume texture of the Vulkan backend, its layers are the slices of a 3D image */
class VolumeTextureVulkan(
    private val driver: DriverVulkan,
    override val width: Int,
    override val height: Int,
    override val depth: Int,
    override val format: ColorFormat,
    override val type: ColorType,
    levels: Int,
    override val session: Session?
) : VolumeTexture, ImageTexture {
    override val levels = levelCount(levels, maxOf(width, height, depth))
    private val layered = LayeredImage(driver, format, type, { session?.untrack(this) }) { storageUsage ->
        VulkanImage(driver.device, width, height, colorFormat(format, type), textureUsage(storageUsage), levels = this.levels, kind = ImageKind.TEXTURE_3D, depth = depth)
    }
    override val image: VulkanImage get() = layered.image
    override fun attachedTo(target: RenderTargetVulkan) = layered.onDemand.attachedTo(target)
    override fun useAsStorageImage() = layered.onDemand.useAsStorageImage()
    override val textureFormat get() = format
    override val textureType get() = type

    var filterMin = MinifyingFilter.LINEAR
    var filterMag = MagnifyingFilter.LINEAR

    override val sampledView: Long get() = image.view
    override val samplerKey: SamplerKey
        get() = textureSamplerKey(type, filterMin, filterMag, WrapMode.CLAMP_TO_EDGE, WrapMode.CLAMP_TO_EDGE, WrapMode.CLAMP_TO_EDGE, levels)

    override fun filter(min: MinifyingFilter, mag: MagnifyingFilter) {
        filterMin = min
        filterMag = mag
    }

    private fun requireLayer(layer: Int, level: Int) =
        require(layer in 0 until image.levelDepth(level)) { "slice $layer of level $level of a volume texture of ${image.levelDepth(level)} slices" }

    override fun write(source: ByteBuffer, sourceFormat: ColorFormat, sourceType: ColorType, level: Int) =
        layered.write(0, image.levelDepth(level), source, sourceFormat, sourceType, level)

    override fun read(target: ByteBuffer, targetFormat: ColorFormat, targetType: ColorType, level: Int) =
        layered.read(0, image.levelDepth(level), target, targetFormat, targetType, level)

    override fun read(layer: Int, target: ByteBuffer, targetFormat: ColorFormat, targetType: ColorType, level: Int) {
        requireLayer(layer, level)
        layered.read(layer, 1, target, targetFormat, targetType, level)
    }

    override fun write(layer: Int, source: ByteBuffer, sourceFormat: ColorFormat, sourceType: ColorType, level: Int) {
        requireLayer(layer, level)
        layered.write(layer, 1, source, sourceFormat, sourceType, level)
    }

    override fun fill(color: ColorRGBa) {
        for (level in 0 until levels) layered.fill(0, 1, color, level)
    }

    override fun copyTo(target: ColorBuffer, layer: Int, fromLevel: Int, toLevel: Int) {
        require(target is ColorBufferVulkan) { "only color buffers of the Vulkan backend can be copied to" }
        requireLayer(layer, fromLevel)
        copyLayers(driver, image, fromLevel, layer, target.image, toLevel, 0, 1)
    }

    override fun generateMipmaps() = layered.generateMipmaps()
    override fun destroy() = layered.destroy()
    override fun close() = destroy()
}
