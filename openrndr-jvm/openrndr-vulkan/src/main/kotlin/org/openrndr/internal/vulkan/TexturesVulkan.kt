package org.openrndr.internal.vulkan

import org.lwjgl.system.MemoryStack.stackPush
import org.lwjgl.vulkan.*
import org.lwjgl.vulkan.VK10.*
import org.openrndr.color.ColorRGBa
import org.openrndr.Program
import org.openrndr.draw.*
import org.openrndr.internal.ImageData
import org.openrndr.internal.ImageDriver
import org.openrndr.internal.ImageSaveConfiguration
import org.openrndr.internal.glcommon.ColorBufferShadowGLCommon
import org.openrndr.internal.glcommon.defaultCopyRectangles
import org.openrndr.shape.IntRectangle
import org.openrndr.utils.buffer.MPPBuffer
import org.lwjgl.system.MemoryUtil
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * A color buffer of the Vulkan backend. Its rows are stored bottom row first, as in OpenGL: the driver maps clip space
 * to them the way OpenGL does, so pixels, texture coordinates and [read] and [write] agree with the OpenGL driver.
 */
class ColorBufferVulkan(
    private val driver: DriverVulkan,
    override val width: Int,
    override val height: Int,
    override val contentScale: Double,
    override val format: ColorFormat,
    override val type: ColorType,
    override val levels: Int,
    override val multisample: BufferMultisample,
    override val session: Session?
) : ColorBuffer(), SampledTexture {
    init {
        require(levels >= 1) { "color buffers have at least one level, $levels were asked for" }
        require(levels == 1 || multisample == BufferMultisample.Disabled) { "multisampled color buffers have one level" }
        require(!type.compressed || driver.device.hasCompressionBC) { "the Vulkan device has no images of $type" }
        require(!type.compressed || multisample == BufferMultisample.Disabled) { "compressed color buffers have one sample" }
    }

    /** the `VK_SAMPLE_COUNT_*_BIT` of the image, the device's count closest to [multisample] */
    val samples = driver.device.sampleCount(multisample)
    private val multisampled = samples != VK_SAMPLE_COUNT_1_BIT

    /**
     * can shaders read and write the color buffer as an image? Not every format can, sRGB formats can't, multisampled
     * color buffers can't
     */
    val storage: Boolean = !multisampled && !type.compressed && driver.device.supportsStorageImage(colorFormat(format, type))

    /** compressed color buffers are written and sampled, not drawn to */
    private val compressed = type.compressed

    private fun makeImage(storageUsage: Boolean) = VulkanImage(
        driver.device, effectiveWidth, effectiveHeight, colorFormat(format, type),
        (if (compressed) 0 else VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT) or VK_IMAGE_USAGE_SAMPLED_BIT or
                VK_IMAGE_USAGE_TRANSFER_SRC_BIT or VK_IMAGE_USAGE_TRANSFER_DST_BIT or
                (if (storageUsage) VK_IMAGE_USAGE_STORAGE_BIT else 0),
        levels = levels,
        samples = samples
    )

    /**
     * The image of the color buffer. It is made without storage usage and replaced by one with it when the color buffer
     * is first bound as an image, see [useAsStorageImage]
     */
    override var image = makeImage(false)
        private set

    /** has [image] storage usage? */
    private var storageUsage = false

    /** the render targets the color buffer was attached to, they are told when [image] is replaced */
    private val attachedTo = ArrayList<java.lang.ref.WeakReference<RenderTargetVulkan>>()

    internal fun attachedTo(target: RenderTargetVulkan) {
        attachedTo.removeAll { it.get() == null }
        if (attachedTo.none { it.get() === target }) attachedTo.add(java.lang.ref.WeakReference(target))
    }

    /**
     * Gives the image storage usage, which it needs to be bound as an image; the color buffer must be one that can be,
     * see [storage]. The image is replaced by one with the usage and the contents of all levels are copied to it.
     *
     * Images are made without the usage because of what it costs: on Apple GPUs, through MoltenVK, sampling a texture
     * that shaders can write took 2 to 3 times as long as sampling one they can't. Most color buffers are never bound
     * as images.
     */
    internal fun useAsStorageImage() {
        if (storageUsage) return
        storageUsage = true
        val old = image
        val new = makeImage(true)
        // a color buffer that was never written has nothing to copy
        if (old.layout != VK_IMAGE_LAYOUT_UNDEFINED || old.pendingClear != null) {
            driver.transfer { cmd ->
                old.prepare(cmd, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL)
            }
            // the clear of a render target that was deferred was applied by a rendering
            driver.transfer { cmd ->
                new.prepare(cmd, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
                stackPush().use { stack ->
                    val regions = VkImageCopy.calloc(levels, stack)
                    for (level in 0 until levels) {
                        regions[level]
                            .srcSubresource { it.aspectMask(old.aspect).mipLevel(level).layerCount(1) }
                            .dstSubresource { it.aspectMask(new.aspect).mipLevel(level).layerCount(1) }
                            .extent { it.width(old.levelWidth(level)).height(old.levelHeight(level)).depth(1) }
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

    /** the format the pixels are stored in, three components are stored as four */
    private val stored = storedFormat(format, type)
    private val bytesPerPixel = if (type.compressed) 0 else stored.componentCount * type.componentSize
    private var destroyed = false

    override val sampledView: Long get() = image.view

    /** integer formats can only be sampled with nearest filtering */
    private var cachedSamplerKey: SamplerKey? = null

    /** made again when the filters, wrap modes or anisotropy change, draws compare it by identity first */
    override val samplerKey: SamplerKey
        get() = cachedSamplerKey ?: (if (type.colorSampling == ColorSampling.NORMALIZED) {
            SamplerKey(filterMin, filterMag, wrapU, wrapV, anisotropy.toFloat(), levels)
        } else {
            SamplerKey(MinifyingFilter.NEAREST, MagnifyingFilter.NEAREST, wrapU, wrapV, 1.0f, levels)
        }).also { cachedSamplerKey = it }

    override fun writeBuffer(
        sourceBuffer: ByteBuffer,
        sourceFormat: ColorFormat,
        sourceType: ColorType,
        level: Int,
        x: Int,
        y: Int,
        width: Int,
        height: Int
    ) {
        requireLevel(level)
        require(!multisampled) { "multisampled color buffers can't be written, draw to them or copy to them" }
        if (compressed) {
            require(sourceType == type) { "compressed color buffers of $type are written with pixels of $type" }
            writeImage(driver, image, level, 0, 1, x, y, width, height, type.compressedSize(width, height), sourceBuffer)
        } else {
            // pixels of other formats and types are converted, as OpenGL converts them
            val count = width * height
            val data = toStored(sourceBuffer, sourceFormat, sourceType, count, stored, type)
            writeImage(driver, image, level, 0, 1, x, y, width, height, count * bytesPerPixel, data)
        }
    }

    override fun write(
        sourceBuffer: MPPBuffer,
        sourceFormat: ColorFormat,
        sourceType: ColorType,
        x: Int,
        y: Int,
        width: Int,
        height: Int,
        level: Int
    ) = writeBuffer(sourceBuffer.byteBuffer, sourceFormat, sourceType, level, x, y, width, height)

    override fun read(targetBuffer: ByteBuffer, targetFormat: ColorFormat, targetType: ColorType, level: Int) {
        requireLevel(level)
        if (multisampled) {
            // multisampled images are read through a resolved copy
            val resolved = resolvedCopy()
            try {
                resolved.read(targetBuffer, targetFormat, targetType, 0)
            } finally {
                resolved.destroy()
            }
            return
        }
        require(!compressed) { "compressed color buffers can't be read" }
        if (sameBytes(stored, type, targetFormat, targetType)) {
            readImage(driver, image, level, 0, 1, bytesPerPixel, targetBuffer)
        } else {
            val count = image.levelWidth(level) * image.levelHeight(level)
            val read = ByteBuffer.allocateDirect(count * bytesPerPixel).order(ByteOrder.nativeOrder())
            readImage(driver, image, level, 0, 1, bytesPerPixel, read)
            targetBuffer.duplicate().put(convertPixels(read, stored, type, count, targetFormat, targetType))
        }
    }

    override fun fill(color: ColorRGBa, level: Int) {
        requireLevel(level)
        require(!compressed) { "compressed color buffers can't be filled" }
        driver.transfer { cmd ->
            image.prepare(cmd, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
            stackPush().use { stack ->
                val clear = VkClearColorValue.calloc(stack)
                    .float32(0, color.r.toFloat()).float32(1, color.g.toFloat())
                    .float32(2, color.b.toFloat()).float32(3, color.alpha.toFloat())
                val range = VkImageSubresourceRange.calloc(stack)
                    .aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).baseMipLevel(level).levelCount(1).layerCount(1)
                vkCmdClearColorImage(cmd, image.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, clear, range)
            }
        }
    }

    override fun destroy() {
        if (destroyed) return
        destroyed = true
        session?.untrack(this)
        driver.recorder.afterCompletion { image.close() }
    }

    override fun close() = destroy()

    internal fun requireLevel(level: Int) =
        require(level in 0 until levels) { "level $level of a color buffer of $levels levels" }

    /** a color buffer of one sample with the resolved samples of this one */
    private fun resolvedCopy(): ColorBufferVulkan =
        (driver.createColorBuffer(width, height, contentScale, format, type, BufferMultisample.Disabled, 1, null) as ColorBufferVulkan)
            .also { copyTo(it) }

    /** the pixels of the first level as image data, its rows bottom first as [flipV] says */
    private fun toImageData(): ImageData {
        val buffer = MemoryUtil.memAlloc(effectiveWidth * effectiveHeight * format.componentCount * type.componentSize)
        read(buffer)
        return ImageDriver.instance.createImageData(effectiveWidth, effectiveHeight, format, type, flipV, MPPBuffer(buffer))
    }

    override fun saveToFile(file: File, imageFileFormat: ImageFileFormat, async: Boolean) {
        toImageData().use { ImageDriver.instance.saveImage(it, file.absolutePath, imageFileFormat) }
    }

    override fun saveToFile(file: File, async: Boolean, configuration: ImageSaveConfiguration) {
        toImageData().use { ImageDriver.instance.saveImage(it, file.absolutePath, configuration) }
    }

    override fun toDataUrl(imageFileFormat: ImageFileFormat): String {
        require(type == ColorType.UINT8 || type == ColorType.UINT8_SRGB) { "only 8 bit color buffers can be data urls" }
        return toImageData().use { ImageDriver.instance.imageToDataUrl(it, imageFileFormat) }
    }

    /**
     * Makes the levels after the first by blitting each level to the next, with linear filtering when the format has
     * it, as glGenerateMipmap does
     */
    override fun generateMipmaps() {
        if (levels == 1) return
        require(!multisampled) { "multisampled color buffers have no mipmaps" }
        val vkFormat = image.format
        val linear = type.colorSampling == ColorSampling.NORMALIZED && driver.device.supportsBlit(vkFormat, true)
        require(linear || driver.device.supportsBlit(vkFormat, false)) {
            "the Vulkan device can't make mipmaps of $format $type color buffers"
        }
        driver.transfer { cmd -> generateMipmaps(cmd, image, if (linear) VK_FILTER_LINEAR else VK_FILTER_NEAREST) }
    }

    override fun copyTo(target: ColorBuffer, fromLevel: Int, toLevel: Int, filter: MagnifyingFilter) {
        val (sourceRectangle, targetRectangle) = defaultCopyRectangles(
            IntRectangle(0, 0, image.levelWidth(fromLevel), image.levelHeight(fromLevel)),
            IntRectangle(0, 0, target.effectiveWidth shr toLevel, target.effectiveHeight shr toLevel)
        )
        copyTo(target, fromLevel, toLevel, sourceRectangle, targetRectangle, filter)
    }

    /**
     * Copies [sourceRectangle] of level [fromLevel] to [targetRectangle] of level [toLevel] of [target]. The rectangles
     * are top-down, as in the OpenGL driver; negative sizes mirror. Unscaled copies of equal formats are image copies,
     * all others blits. Multisampled color buffers are resolved, unless they are copied to a color buffer of the same
     * samples, format and size; copies to multisampled color buffers are drawn.
     */
    override fun copyTo(
        target: ColorBuffer,
        fromLevel: Int,
        toLevel: Int,
        sourceRectangle: IntRectangle,
        targetRectangle: IntRectangle,
        filter: MagnifyingFilter
    ) {
        require(target is ColorBufferVulkan) { "only color buffers of the Vulkan backend can be copied to" }
        requireLevel(fromLevel)
        target.requireLevel(toLevel)
        val plain = sourceRectangle.width == targetRectangle.width && sourceRectangle.height == targetRectangle.height &&
                sourceRectangle.width >= 0 && sourceRectangle.height >= 0 && image.format == target.image.format
        if (multisampled || target.multisampled) {
            when {
                plain && samples == target.samples ->
                    copyImage(driver, ImageRegion(image, 0, 0, sourceRectangle), type, ImageRegion(target.image, 0, 0, targetRectangle), target.type, filter)

                multisampled && !target.multisampled && plain ->
                    resolveImage(driver, ImageRegion(image, 0, 0, sourceRectangle), ImageRegion(target.image, toLevel, 0, targetRectangle))

                multisampled -> {
                    val resolved = resolvedCopy()
                    try {
                        resolved.copyTo(target, 0, toLevel, sourceRectangle, targetRectangle, filter)
                    } finally {
                        resolved.destroy()
                    }
                }

                else -> drawCopy(this, target, fromLevel, toLevel, sourceRectangle, targetRectangle, filter)
            }
            return
        }
        copyImage(
            driver,
            ImageRegion(image, fromLevel, 0, sourceRectangle), type,
            ImageRegion(target.image, toLevel, 0, targetRectangle), target.type,
            filter
        )
    }

    override fun copyTo(target: ArrayTexture, layer: Int, fromLevel: Int, toLevel: Int) {
        require(target is ArrayTextureVulkan) { "only array textures of the Vulkan backend can be copied to" }
        require(!multisampled) { "multisampled color buffers are resolved before they are copied to array textures" }
        copyLayers(driver, image, fromLevel, 0, target.image, toLevel, layer, 1)
    }

    override var wrapU = WrapMode.CLAMP_TO_EDGE
        set(value) { field = value; cachedSamplerKey = null }
    override var wrapV = WrapMode.CLAMP_TO_EDGE
        set(value) { field = value; cachedSamplerKey = null }
    override var flipV = false
    override var filterMin = MinifyingFilter.LINEAR
        set(value) { field = value; cachedSamplerKey = null }
    override var filterMag = MagnifyingFilter.LINEAR
        set(value) { field = value; cachedSamplerKey = null }
    override var anisotropy = 0.0
        set(value) { field = value; cachedSamplerKey = null }

    override fun filter(filterMin: MinifyingFilter, filterMag: MagnifyingFilter) {
        this.filterMin = filterMin
        this.filterMag = filterMag
    }

    private var realShadow: ColorBufferShadow? = null

    /** a copy of the first level in memory, made at first use */
    override val shadow: ColorBufferShadow
        get() = realShadow ?: ColorBufferShadowGLCommon(this) { realShadow = null }.also { realShadow = it }
}

/** a depth buffer of the Vulkan backend */
class DepthBufferVulkan(
    private val driver: DriverVulkan,
    override val width: Int,
    override val height: Int,
    override val format: DepthFormat,
    override val multisample: BufferMultisample,
    override val session: Session?
) : DepthBuffer, SampledTexture {
    /** the `VK_SAMPLE_COUNT_*_BIT` of the image, the device's count closest to [multisample] */
    val samples = driver.device.sampleCount(multisample)

    override val image = VulkanImage(
        driver.device, width, height, depthFormat(format),
        VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT or VK_IMAGE_USAGE_SAMPLED_BIT or
                VK_IMAGE_USAGE_TRANSFER_SRC_BIT or VK_IMAGE_USAGE_TRANSFER_DST_BIT,
        depthAspect(format),
        samples = samples
    )

    /** shaders sample the depth of depth buffers that have depth, a view can have only one of depth and stencil */
    private var sampledViewHandle = VK_NULL_HANDLE
    override val sampledView: Long
        get() {
            if (sampledViewHandle == VK_NULL_HANDLE) {
                sampledViewHandle = image.createView(if (format.hasDepth) VK_IMAGE_ASPECT_DEPTH_BIT else VK_IMAGE_ASPECT_STENCIL_BIT)
            }
            return sampledViewHandle
        }

    override val samplerKey = SamplerKey(MinifyingFilter.NEAREST, MagnifyingFilter.NEAREST)

    private var destroyed = false

    /** resolves the samples of this depth buffer to [target], which has one sample, taking the first sample of each */
    override fun resolveTo(target: DepthBuffer) {
        require(target is DepthBufferVulkan) { "only depth buffers of the Vulkan backend can be resolved to" }
        require(target.samples == VK_SAMPLE_COUNT_1_BIT) { "depth buffers are resolved to depth buffers of one sample" }
        require(target.format == format && target.width == width && target.height == height) {
            "depth buffers are resolved to depth buffers of the same format and size"
        }
        driver.resolveDepth(this, target)
    }

    /** copies this depth buffer to [target], of the same format, size and samples */
    override fun copyTo(target: DepthBuffer) {
        require(target is DepthBufferVulkan) { "only depth buffers of the Vulkan backend can be copied to" }
        require(target.format == format && target.width == width && target.height == height && target.samples == samples) {
            "depth buffers are copied to depth buffers of the same format, size and samples"
        }
        driver.transfer { cmd ->
            image.prepare(cmd, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL)
            target.image.prepare(cmd, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
            stackPush().use { stack ->
                val region = VkImageCopy.calloc(1, stack)
                region[0]
                    .srcSubresource { it.aspectMask(image.aspect).layerCount(1) }
                    .dstSubresource { it.aspectMask(image.aspect).layerCount(1) }
                    .extent { it.width(width).height(height).depth(1) }
                vkCmdCopyImage(cmd, image.image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, target.image.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, region)
            }
        }
    }

    override fun destroy() {
        if (destroyed) return
        destroyed = true
        session?.untrack(this)
        driver.recorder.afterCompletion {
            image.close()
        }
    }

    override fun close() = destroy()
}

/**
 * A render target of the Vulkan backend. Binding it makes it the target of the draws that follow, the driver begins
 * rendering to it at the first draw or clear.
 */
open class RenderTargetVulkan(
    private val driver: DriverVulkan,
    override val width: Int,
    override val height: Int,
    override val contentScale: Double,
    override val multisample: BufferMultisample,
    override val session: Session?
) : RenderTarget {
    override val colorAttachments: MutableList<ColorAttachment> = mutableListOf()
    override val blendModes: MutableList<BlendMode> = mutableListOf()
    private val owned = mutableListOf<AutoCloseable>()
    private var destroyed = false

    override var depthBuffer: DepthBuffer? = null

    /** the `VK_SAMPLE_COUNT_*_BIT` of the attachments, the device's count closest to [multisample] */
    val samples: Int get() = driver.device.sampleCount(multisample)

    /**
     * The clears asked for while the target wasn't rendered to, by color attachment, which its rendering applies as the
     * load operations of its attachments, see [DriverVulkan.clearAttachments]
     */
    internal val pendingColors = HashMap<Int, ColorRGBa>()
    internal var pendingDepth: Double? = null
    internal var pendingStencil: Int? = null
    internal val hasPendingClears get() = pendingColors.isNotEmpty() || pendingDepth != null || pendingStencil != null

    /** increases when the attachments or blend modes change, pipelines chosen for the target are chosen again */
    var version = 0
        private set

    private var cachedAttachmentViews: List<ImageTarget>? = null

    /** the views of the color attachments that are rendered to, in order */
    val attachmentViews: List<ImageTarget>
        get() = cachedAttachmentViews ?: colorAttachments.map { attachmentView(it) }.also { cachedAttachmentViews = it }

    /** the color buffers of the attachments that are color buffers, in order */
    val colorBuffers: List<ColorBufferVulkan>
        get() = colorAttachments.mapNotNull { ((it as? ColorBufferAttachment)?.colorBuffer as ColorBufferVulkan?) }

    private fun attachmentView(attachment: ColorAttachment): ImageTarget {
        fun layer(texture: Any, level: Int, layer: Int): ImageTarget {
            val image = (texture as SampledTexture).image
            return ImageTarget(image, image.subresourceView(level, layer), image.levelWidth(level), image.levelHeight(level))
        }

        fun layered(texture: Any, level: Int): ImageTarget {
            val image = (texture as SampledTexture).image
            val layers = if (image.kind == ImageKind.TEXTURE_3D) image.levelDepth(level) else image.layers
            return ImageTarget(image, image.levelView(level, layered = true), image.levelWidth(level), image.levelHeight(level), layers)
        }
        return when (attachment) {
            is ColorBufferAttachment -> layer(attachment.colorBuffer, attachment.level, 0)
            is ArrayTextureAttachment -> layer(attachment.arrayTexture, attachment.level, attachment.layer)
            is CubemapAttachment -> layer(attachment.cubemap, attachment.level, attachment.side.ordinal)
            is ArrayCubemapAttachment -> layer(attachment.arrayCubemap, attachment.level, attachment.layer * 6 + attachment.side.ordinal)
            is VolumeTextureAttachment -> layer(attachment.volumeTexture, attachment.level, attachment.layer)
            is LayeredArrayTextureAttachment -> layered(attachment.arrayTexture, attachment.level)
            is LayeredCubemapAttachment -> layered(attachment.cubemap, attachment.level)
            is LayeredArrayCubemapAttachment -> layered(attachment.arrayCubemap, attachment.level)
            is LayeredVolumeTextureAttachment -> layered(attachment.volumeTexture, attachment.level)
        }
    }

    /**
     * The number of layers that are rendered to, those of the layered attachments, 1 when there are none. Vertex
     * shaders choose the layer of a primitive with gl_Layer.
     */
    val layerCount: Int get() = attachmentViews.minOfOrNull { it.layerCount } ?: 1

    /** attaches the [level] of [texture] by [attachment], when its size is the size of the render target */
    private fun attachTexture(texture: Any, level: Int, layered: Boolean, attachment: (Int) -> ColorAttachment) {
        require(texture is ImageTexture) { "only textures of the Vulkan backend can be attached" }
        val image = texture.image
        require(level in 0 until image.levels) { "level $level of a texture of ${image.levels} levels" }
        require(image.levelWidth(level) == effectiveWidth && image.levelHeight(level) == effectiveHeight) {
            "level $level of the texture is ${image.levelWidth(level)}x${image.levelHeight(level)}, the render target ${effectiveWidth}x$effectiveHeight"
        }
        require(samples == VK_SAMPLE_COUNT_1_BIT) { "textures can only be attached to render targets of one sample" }
        if (layered) {
            require(driver.device.hasVertexLayer) { "the Vulkan device can't draw to layers, vertex shaders can't write gl_Layer" }
        }
        if (image.kind == ImageKind.TEXTURE_3D) {
            require(driver.device.has2DViewsOf3DImages) { "the Vulkan device can't draw to the slices of volume textures" }
        }
        driver.endRendering(this)
        colorAttachments.add(attachment(colorAttachments.size))
        blendModes.add(BlendMode.OVER)
        changed()
    }

    private fun changed() {
        version++
        cachedAttachmentViews = null
    }

    /** the image of a color buffer that is attached was replaced, see [ColorBufferVulkan.useAsStorageImage] */
    internal fun attachmentReplaced() {
        driver.endRendering(this)
        changed()
    }

    override fun setBlendMode(index: Int, blendMode: BlendMode) {
        blendModes[index] = blendMode
        changed()
    }

    override fun attach(colorBuffer: ColorBuffer, level: Int, name: String?, ownedByRenderTarget: Boolean) {
        require(colorBuffer is ColorBufferVulkan) { "only color buffers of the Vulkan backend can be attached" }
        require(level in 0 until colorBuffer.levels) { "level $level of a color buffer of ${colorBuffer.levels} levels" }
        val levelWidth = colorBuffer.image.levelWidth(level)
        val levelHeight = colorBuffer.image.levelHeight(level)
        require(levelWidth == effectiveWidth && levelHeight == effectiveHeight) {
            "level $level of the color buffer is ${levelWidth}x$levelHeight, the render target ${effectiveWidth}x$effectiveHeight"
        }
        require(colorBuffer.samples == samples) {
            "the color buffer is ${colorBuffer.multisample}, the render target $multisample, the attachments of a render target have the same samples"
        }
        driver.endRendering(this)
        colorAttachments.add(ColorBufferAttachment(colorAttachments.size, name, colorBuffer, level, ownedByRenderTarget))
        colorBuffer.attachedTo(this)
        blendModes.add(BlendMode.OVER)
        changed()
        if (ownedByRenderTarget) owned += colorBuffer
    }

    override fun attach(depthBuffer: DepthBuffer, ownedByRenderTarget: Boolean) {
        require(depthBuffer is DepthBufferVulkan) { "only depth buffers of the Vulkan backend can be attached" }
        require(depthBuffer.samples == samples) {
            "the depth buffer is ${depthBuffer.multisample}, the render target $multisample, the attachments of a render target have the same samples"
        }
        driver.endRendering(this)
        this.depthBuffer = depthBuffer
        changed()
        if (ownedByRenderTarget) owned += depthBuffer
    }

    override fun attach(arrayTexture: ArrayTexture, layer: Int, level: Int, name: String?) =
        attachTexture(arrayTexture, level, false) { ArrayTextureAttachment(it, name, arrayTexture, layer, level) }

    override fun attach(arrayCubemap: ArrayCubemap, side: CubemapSide, layer: Int, level: Int, name: String?) =
        attachTexture(arrayCubemap, level, false) { ArrayCubemapAttachment(it, name, arrayCubemap, side, layer, level) }

    override fun attach(cubemap: Cubemap, side: CubemapSide, level: Int, name: String?) =
        attachTexture(cubemap, level, false) { CubemapAttachment(it, name, cubemap, side, level) }

    override fun attach(volumeTexture: VolumeTexture, layer: Int, level: Int, name: String?) =
        attachTexture(volumeTexture, level, false) { VolumeTextureAttachment(it, name, volumeTexture, layer, level) }

    override fun attachLayered(arrayTexture: ArrayTexture, level: Int, name: String?) =
        attachTexture(arrayTexture, level, true) { LayeredArrayTextureAttachment(it, name, arrayTexture, level) }

    override fun attachLayered(arrayCubemap: ArrayCubemap, level: Int, name: String?) =
        attachTexture(arrayCubemap, level, true) { LayeredArrayCubemapAttachment(it, name, arrayCubemap, level) }

    override fun attachLayered(cubemap: Cubemap, level: Int, name: String?) =
        attachTexture(cubemap, level, true) { LayeredCubemapAttachment(it, name, cubemap, level) }

    override fun attachLayered(volumeTexture: VolumeTexture, level: Int, name: String?) =
        attachTexture(volumeTexture, level, true) { LayeredVolumeTextureAttachment(it, name, volumeTexture, level) }

    override fun detachColorAttachments() {
        driver.endRendering(this)
        colorAttachments.clear()
        blendModes.clear()
        changed()
    }

    @Deprecated("detachColorBuffer is deprecated, use detachColorAttachments", replaceWith = ReplaceWith("detachColorAttachments"))
    override fun detachColorBuffers() = detachColorAttachments()

    override fun detachDepthBuffer() {
        driver.endRendering(this)
        depthBuffer = null
        changed()
    }

    override fun destroy() {
        if (destroyed) return
        destroyed = true
        driver.endRendering(this)
        session?.untrack(this)
        owned.forEach { it.close() }
    }

    override fun colorBuffer(index: Int): ColorBuffer = (colorAttachments[index] as ColorBufferAttachment).colorBuffer

    override fun clearColor(index: Int, color: ColorRGBa) = driver.clearAttachments(this, index, color, null, null)

    override fun clearDepth(depth: Double, stencil: Int) = driver.clearAttachments(this, null, null, depth, stencil)

    override fun bind() = driver.bindTarget(this)

    override fun unbind() = driver.unbindTarget(this)

    override val hasDepthBuffer: Boolean get() = depthBuffer != null
    override val hasStencilBuffer: Boolean get() = depthBuffer?.hasStencil == true
    override val hasColorAttachments: Boolean get() = colorAttachments.isNotEmpty()

    override fun close() = destroy()
}

/**
 * The render target of a window, it follows the size of the program. Its color buffer and depth buffer are made again
 * when the window changes size, [resize] is called before the window is drawn. The color buffer holds sRGB colors as
 * the windows of the OpenGL driver do, the depth buffer has depth and stencil.
 */
class ProgramRenderTargetVulkan(
    private val driver: DriverVulkan,
    override val program: Program,
    multisample: BufferMultisample = BufferMultisample.Disabled,
    /** does the window present HDR colors? Its color buffer then holds linear half floats instead of sRGB colors */
    private val hdr: Boolean = false
) : ProgramRenderTarget, RenderTargetVulkan(driver, 0, 0, 1.0, multisample, Session.root) {
    private var cachedWidth = 0
    private var cachedHeight = 0
    private var cachedContentScale = 1.0

    override val width: Int get() = cachedWidth
    override val height: Int get() = cachedHeight
    override val contentScale: Double get() = cachedContentScale

    /** the color buffer that is drawn to */
    val colorBuffer: ColorBufferVulkan?
        get() = colorBuffers.firstOrNull()

    private var resolved: ColorBufferVulkan? = null

    /** the color buffer that is presented, the resolved samples of [colorBuffer] when the window is multisampled */
    val presentedColorBuffer: ColorBufferVulkan?
        get() {
            val drawn = colorBuffer ?: return null
            if (drawn.samples == VK_SAMPLE_COUNT_1_BIT) return drawn
            val target = resolved?.takeIf { it.width == drawn.width && it.height == drawn.height && it.contentScale == drawn.contentScale }
                ?: (driver.createColorBuffer(drawn.width, drawn.height, drawn.contentScale, drawn.format, drawn.type, BufferMultisample.Disabled, 1, null) as ColorBufferVulkan)
                    .also { resolved?.destroy(); resolved = it }
            drawn.copyTo(target)
            return target
        }

    /** makes the buffers again when the size or content scale of the program changed */
    fun resize() {
        val width = program.width
        val height = program.height
        val contentScale = program.window.contentScale
        if (width == cachedWidth && height == cachedHeight && contentScale == cachedContentScale && hasColorAttachments) {
            return
        }
        driver.endRendering(this)
        val oldColor = colorBuffers.firstOrNull()
        val oldDepth = depthBuffer
        detachColorAttachments()
        detachDepthBuffer()
        oldColor?.destroy()
        oldDepth?.destroy()
        cachedWidth = width
        cachedHeight = height
        cachedContentScale = contentScale
        if (width > 0 && height > 0) {
            val type = if (hdr) ColorType.FLOAT16 else ColorType.UINT8_SRGB
            attach(driver.createColorBuffer(width, height, contentScale, ColorFormat.RGBa, type, multisample, 1, null))
            attach(driver.createDepthBuffer(effectiveWidth, effectiveHeight, DepthFormat.DEPTH24_STENCIL8, multisample, null))
        }
    }
}
