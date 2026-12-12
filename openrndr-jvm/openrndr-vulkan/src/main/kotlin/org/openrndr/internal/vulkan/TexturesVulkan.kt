package org.openrndr.internal.vulkan

import org.lwjgl.system.MemoryStack.stackPush
import org.lwjgl.vulkan.*
import org.lwjgl.vulkan.VK10.*
import org.openrndr.color.ColorRGBa
import org.openrndr.Program
import org.openrndr.draw.*
import org.openrndr.internal.ImageSaveConfiguration
import org.openrndr.shape.IntRectangle
import org.openrndr.utils.buffer.MPPBuffer
import java.io.File
import java.nio.ByteBuffer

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
        require(levels == 1) { "mipmapped color buffers are not supported by the Vulkan backend yet" }
        require(multisample == BufferMultisample.Disabled) { "multisampled color buffers are not supported by the Vulkan backend yet" }
    }

    /** can shaders read and write the color buffer as an image? Not every format can, sRGB formats can't */
    val storage: Boolean = driver.device.supportsStorageImage(colorFormat(format, type))

    override val image = VulkanImage(
        driver.device, effectiveWidth, effectiveHeight, colorFormat(format, type),
        VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT or VK_IMAGE_USAGE_SAMPLED_BIT or
                VK_IMAGE_USAGE_TRANSFER_SRC_BIT or VK_IMAGE_USAGE_TRANSFER_DST_BIT or
                (if (storage) VK_IMAGE_USAGE_STORAGE_BIT else 0)
    )

    private val bytesPerPixel = format.componentCount * type.componentSize
    private var destroyed = false

    override val sampledView: Long get() = image.view

    /**
     * are pixels of [otherFormat] and [otherType] stored as the pixels of this color buffer? 8 bit sRGB and linear
     * colors are the same bytes, which OpenGL reads and writes without conversion
     */
    private fun sameBytes(otherFormat: ColorFormat, otherType: ColorType): Boolean {
        fun ColorType.bytes() = if (this == ColorType.UINT8_SRGB) ColorType.UINT8 else this
        return otherFormat == format && otherType.bytes() == type.bytes()
    }

    /** integer formats can only be sampled with nearest filtering */
    override val samplerKey: SamplerKey
        get() = if (type.colorSampling == ColorSampling.NORMALIZED) {
            SamplerKey(filterMin, filterMag, wrapU, wrapV, anisotropy.toFloat(), levels)
        } else {
            SamplerKey(MinifyingFilter.NEAREST, MagnifyingFilter.NEAREST, wrapU, wrapV, 1.0f, levels)
        }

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
        require(sameBytes(sourceFormat, sourceType)) {
            "writing $sourceFormat $sourceType to a $format $type color buffer is not supported by the Vulkan backend yet"
        }
        require(level == 0) { "color buffers of the Vulkan backend have one level" }
        val size = width * height * bytesPerPixel
        require(sourceBuffer.remaining() >= size) { "the buffer has ${sourceBuffer.remaining()} bytes, $size are needed" }
        val staging = VulkanBuffer(driver.device, size.toLong(), VK_BUFFER_USAGE_TRANSFER_SRC_BIT, HostAccess.SEQUENTIAL_WRITE)
        staging.mapped!!.put(sourceBuffer.duplicate().limit(sourceBuffer.position() + size))
        staging.flush()
        driver.transfer { cmd ->
            image.prepare(cmd, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
            stackPush().use { stack ->
                val region = VkBufferImageCopy.calloc(1, stack)
                region[0]
                    .imageSubresource { it.aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1) }
                    .imageOffset { it.x(x).y(y) }
                    .imageExtent { it.width(width).height(height).depth(1) }
                vkCmdCopyBufferToImage(cmd, staging.buffer, image.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, region)
            }
        }
        driver.recorder.afterCompletion { staging.close() }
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
        require(sameBytes(targetFormat, targetType)) {
            "reading a $format $type color buffer as $targetFormat $targetType is not supported by the Vulkan backend yet"
        }
        require(level == 0) { "color buffers of the Vulkan backend have one level" }
        val size = effectiveWidth * effectiveHeight * bytesPerPixel
        VulkanBuffer(driver.device, size.toLong(), VK_BUFFER_USAGE_TRANSFER_DST_BIT, HostAccess.READ).use { readback ->
            driver.transfer { cmd ->
                image.prepare(cmd, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL)
                stackPush().use { stack ->
                    val region = VkBufferImageCopy.calloc(1, stack)
                    region[0]
                        .imageSubresource { it.aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1) }
                        .imageExtent { it.width(effectiveWidth).height(effectiveHeight).depth(1) }
                    vkCmdCopyImageToBuffer(cmd, image.image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, readback.buffer, region)
                }
            }
            driver.flush()
            readback.invalidate()
            targetBuffer.duplicate().put(readback.mapped!!.duplicate())
        }
    }

    override fun fill(color: ColorRGBa, level: Int) {
        require(level == 0) { "color buffers of the Vulkan backend have one level" }
        driver.transfer { cmd ->
            image.prepare(cmd, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
            stackPush().use { stack ->
                val clear = VkClearColorValue.calloc(stack)
                    .float32(0, color.r.toFloat()).float32(1, color.g.toFloat())
                    .float32(2, color.b.toFloat()).float32(3, color.alpha.toFloat())
                val range = VkImageSubresourceRange.calloc(stack)
                    .aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1)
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

    override fun saveToFile(file: File, imageFileFormat: ImageFileFormat, async: Boolean): Unit =
        notImplemented("saveToFile")

    override fun saveToFile(file: File, async: Boolean, configuration: ImageSaveConfiguration): Unit =
        notImplemented("saveToFile")

    override fun toDataUrl(imageFileFormat: ImageFileFormat): String = notImplemented("toDataUrl")
    override fun generateMipmaps(): Unit = notImplemented("generateMipmaps")
    override fun copyTo(target: ColorBuffer, fromLevel: Int, toLevel: Int, filter: MagnifyingFilter): Unit =
        notImplemented("copyTo")

    override fun copyTo(
        target: ColorBuffer,
        fromLevel: Int,
        toLevel: Int,
        sourceRectangle: IntRectangle,
        targetRectangle: IntRectangle,
        filter: MagnifyingFilter
    ): Unit = notImplemented("copyTo")

    override fun copyTo(target: ArrayTexture, layer: Int, fromLevel: Int, toLevel: Int): Unit = notImplemented("copyTo")

    override var wrapU = WrapMode.CLAMP_TO_EDGE
    override var wrapV = WrapMode.CLAMP_TO_EDGE
    override var flipV = false
    override var filterMin = MinifyingFilter.LINEAR
    override var filterMag = MagnifyingFilter.LINEAR
    override var anisotropy = 0.0

    override fun filter(filterMin: MinifyingFilter, filterMag: MagnifyingFilter) {
        this.filterMin = filterMin
        this.filterMag = filterMag
    }

    override val shadow: ColorBufferShadow
        get() = notImplemented("color buffer shadows")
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
    init {
        require(multisample == BufferMultisample.Disabled) { "multisampled depth buffers are not supported by the Vulkan backend yet" }
    }

    override val image = VulkanImage(
        driver.device, width, height, depthFormat(format),
        VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT or VK_IMAGE_USAGE_SAMPLED_BIT or
                VK_IMAGE_USAGE_TRANSFER_SRC_BIT or VK_IMAGE_USAGE_TRANSFER_DST_BIT,
        depthAspect(format)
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

    override fun resolveTo(target: DepthBuffer): Unit = notImplemented("resolveTo")
    override fun copyTo(target: DepthBuffer): Unit = notImplemented("copyTo")

    override fun destroy() {
        if (destroyed) return
        destroyed = true
        session?.untrack(this)
        driver.recorder.afterCompletion {
            if (sampledViewHandle != VK_NULL_HANDLE) vkDestroyImageView(driver.device.device, sampledViewHandle, null)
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

    /** increases when the attachments or blend modes change, pipelines chosen for the target are chosen again */
    var version = 0
        private set

    private var cachedColorBuffers: List<ColorBufferVulkan>? = null

    /** the color buffers of the attachments, in order */
    val colorBuffers: List<ColorBufferVulkan>
        get() = cachedColorBuffers ?: colorAttachments.map { ((it as ColorBufferAttachment).colorBuffer as ColorBufferVulkan) }
            .also { cachedColorBuffers = it }

    private fun changed() {
        version++
        cachedColorBuffers = null
    }

    override fun setBlendMode(index: Int, blendMode: BlendMode) {
        blendModes[index] = blendMode
        changed()
    }

    override fun attach(colorBuffer: ColorBuffer, level: Int, name: String?, ownedByRenderTarget: Boolean) {
        require(colorBuffer is ColorBufferVulkan) { "only color buffers of the Vulkan backend can be attached" }
        require(level == 0) { "color buffers of the Vulkan backend have one level" }
        require(colorBuffer.effectiveWidth == effectiveWidth && colorBuffer.effectiveHeight == effectiveHeight) {
            "the color buffer is ${colorBuffer.effectiveWidth}x${colorBuffer.effectiveHeight}, the render target ${effectiveWidth}x$effectiveHeight"
        }
        driver.endRendering(this)
        colorAttachments.add(ColorBufferAttachment(colorAttachments.size, name, colorBuffer, level, ownedByRenderTarget))
        blendModes.add(BlendMode.OVER)
        changed()
        if (ownedByRenderTarget) owned += colorBuffer
    }

    override fun attach(depthBuffer: DepthBuffer, ownedByRenderTarget: Boolean) {
        require(depthBuffer is DepthBufferVulkan) { "only depth buffers of the Vulkan backend can be attached" }
        driver.endRendering(this)
        this.depthBuffer = depthBuffer
        changed()
        if (ownedByRenderTarget) owned += depthBuffer
    }

    override fun attach(arrayTexture: ArrayTexture, layer: Int, level: Int, name: String?): Unit = notImplemented("attaching array textures")
    override fun attach(arrayCubemap: ArrayCubemap, side: CubemapSide, layer: Int, level: Int, name: String?): Unit =
        notImplemented("attaching array cubemaps")

    override fun attach(cubemap: Cubemap, side: CubemapSide, level: Int, name: String?): Unit = notImplemented("attaching cubemaps")
    override fun attach(volumeTexture: VolumeTexture, layer: Int, level: Int, name: String?): Unit =
        notImplemented("attaching volume textures")

    override fun attachLayered(arrayTexture: ArrayTexture, level: Int, name: String?): Unit = notImplemented("layered attachments")
    override fun attachLayered(arrayCubemap: ArrayCubemap, level: Int, name: String?): Unit = notImplemented("layered attachments")
    override fun attachLayered(cubemap: Cubemap, level: Int, name: String?): Unit = notImplemented("layered attachments")
    override fun attachLayered(volumeTexture: VolumeTexture, level: Int, name: String?): Unit = notImplemented("layered attachments")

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
class ProgramRenderTargetVulkan(private val driver: DriverVulkan, override val program: Program) : ProgramRenderTarget,
    RenderTargetVulkan(driver, 0, 0, 1.0, BufferMultisample.Disabled, Session.root) {
    private var cachedWidth = 0
    private var cachedHeight = 0
    private var cachedContentScale = 1.0

    override val width: Int get() = cachedWidth
    override val height: Int get() = cachedHeight
    override val contentScale: Double get() = cachedContentScale

    /** the color buffer that is presented */
    val colorBuffer: ColorBufferVulkan?
        get() = colorBuffers.firstOrNull()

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
            attach(driver.createColorBuffer(width, height, contentScale, ColorFormat.RGBa, ColorType.UINT8_SRGB, BufferMultisample.Disabled, 1, null))
            attach(driver.createDepthBuffer(effectiveWidth, effectiveHeight, DepthFormat.DEPTH24_STENCIL8, BufferMultisample.Disabled, null))
        }
    }
}
