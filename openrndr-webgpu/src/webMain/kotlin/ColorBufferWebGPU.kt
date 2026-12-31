@file:OptIn(ExperimentalWasmJsInterop::class)

package org.openrndr.webgpu

import js.buffer.ArrayBufferLike
import js.buffer.ArrayBufferView
import js.buffer.DataView
import org.graphiks.webgpu.ArrayBuffer
import org.graphiks.webgpu.GPUAddressMode
import org.graphiks.webgpu.GPUBufferUsage
import org.graphiks.webgpu.GPUFeatureName
import org.graphiks.webgpu.GPUFilterMode
import org.graphiks.webgpu.GPULoadOp
import org.graphiks.webgpu.GPUMapMode
import org.graphiks.webgpu.GPUMipmapFilterMode
import org.graphiks.webgpu.GPUSampler
import org.graphiks.webgpu.GPUStoreOp
import org.graphiks.webgpu.GPUTexture
import org.graphiks.webgpu.GPUTextureFormat
import org.graphiks.webgpu.GPUTextureUsage
import org.graphiks.webgpu.GPUTextureView
import org.graphiks.webgpu.descriptors.BufferDescriptor
import org.graphiks.webgpu.descriptors.Color
import org.graphiks.webgpu.descriptors.Extent3D
import org.graphiks.webgpu.descriptors.Origin3D
import org.graphiks.webgpu.descriptors.RenderPassColorAttachment
import org.graphiks.webgpu.descriptors.RenderPassDescriptor
import org.graphiks.webgpu.descriptors.SamplerDescriptor
import org.graphiks.webgpu.descriptors.TexelCopyBufferInfo
import org.graphiks.webgpu.descriptors.TexelCopyBufferLayout
import org.graphiks.webgpu.descriptors.TexelCopyTextureInfo
import org.graphiks.webgpu.descriptors.TextureDescriptor
import org.graphiks.webgpu.descriptors.TextureViewDescriptor
import org.openrndr.color.ColorRGBa
import org.openrndr.draw.*
import org.openrndr.shape.IntRectangle
import org.openrndr.utils.buffer.MPPBuffer
import web.gl.TexImageSource
import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.JsAny
import kotlin.js.unsafeCast

internal fun copyExternalImage(
    queue: JsAny, source: JsAny, texture: JsAny, level: Int, x: Int, y: Int, width: Int, height: Int, layer: Int = 0
): Unit = js(
    """{
        var from = {};
        from.source = source;
        from.flipY = true;
        var to = {};
        to.texture = texture;
        to.mipLevel = level;
        to.origin = [x, y, layer];
        queue.copyExternalImageToTexture(from, to, [width, height]);
    }"""
)

/** how a texture is sampled */
data class SamplerKey(
    val filterMin: MinifyingFilter,
    val filterMag: MagnifyingFilter,
    val wrapU: WrapMode,
    val wrapV: WrapMode
)

internal val storageFormats = setOf(
    GPUTextureFormat.RGBA8Unorm, GPUTextureFormat.RGBA16Float, GPUTextureFormat.RGBA32Float, GPUTextureFormat.R32Float
)

/** The format of the texture of a color buffer, and the size of a pixel of it in bytes. */
internal fun textureFormat(format: ColorFormat, type: ColorType): Pair<GPUTextureFormat, Int> = when (format to type) {
    ColorFormat.RGBa to ColorType.UINT8 -> GPUTextureFormat.RGBA8Unorm to 4
    ColorFormat.RGBa to ColorType.UINT8_SRGB -> GPUTextureFormat.RGBA8UnormSrgb to 4
    ColorFormat.RGBa to ColorType.FLOAT16 -> GPUTextureFormat.RGBA16Float to 8
    ColorFormat.RG to ColorType.UINT8 -> GPUTextureFormat.RG8Unorm to 2
    ColorFormat.RG to ColorType.FLOAT16 -> GPUTextureFormat.RG16Float to 4
    ColorFormat.R to ColorType.UINT8 -> GPUTextureFormat.R8Unorm to 1
    ColorFormat.R to ColorType.FLOAT16 -> GPUTextureFormat.R16Float to 2
    ColorFormat.RGBa to ColorType.FLOAT32 -> GPUTextureFormat.RGBA32Float to 16
    ColorFormat.RG to ColorType.FLOAT32 -> GPUTextureFormat.RG32Float to 8
    ColorFormat.R to ColorType.FLOAT32 -> GPUTextureFormat.R32Float to 4
    // integers, which shaders read with texelFetch from samplers as isampler2D and usampler2D
    ColorFormat.RGBa to ColorType.UINT8_INT -> GPUTextureFormat.RGBA8Uint to 4
    ColorFormat.RGBa to ColorType.SINT8_INT -> GPUTextureFormat.RGBA8Sint to 4
    ColorFormat.RGBa to ColorType.UINT16_INT -> GPUTextureFormat.RGBA16Uint to 8
    ColorFormat.RGBa to ColorType.SINT16_INT -> GPUTextureFormat.RGBA16Sint to 8
    ColorFormat.RGBa to ColorType.UINT32_INT -> GPUTextureFormat.RGBA32Uint to 16
    ColorFormat.RGBa to ColorType.SINT32_INT -> GPUTextureFormat.RGBA32Sint to 16
    ColorFormat.RG to ColorType.UINT8_INT -> GPUTextureFormat.RG8Uint to 2
    ColorFormat.RG to ColorType.SINT8_INT -> GPUTextureFormat.RG8Sint to 2
    ColorFormat.RG to ColorType.UINT16_INT -> GPUTextureFormat.RG16Uint to 4
    ColorFormat.RG to ColorType.SINT16_INT -> GPUTextureFormat.RG16Sint to 4
    ColorFormat.RG to ColorType.UINT32_INT -> GPUTextureFormat.RG32Uint to 8
    ColorFormat.RG to ColorType.SINT32_INT -> GPUTextureFormat.RG32Sint to 8
    ColorFormat.R to ColorType.UINT8_INT -> GPUTextureFormat.R8Uint to 1
    ColorFormat.R to ColorType.SINT8_INT -> GPUTextureFormat.R8Sint to 1
    ColorFormat.R to ColorType.UINT16_INT -> GPUTextureFormat.R16Uint to 2
    ColorFormat.R to ColorType.SINT16_INT -> GPUTextureFormat.R16Sint to 2
    ColorFormat.R to ColorType.UINT32_INT -> GPUTextureFormat.R32Uint to 4
    ColorFormat.R to ColorType.SINT32_INT -> GPUTextureFormat.R32Sint to 4
    else -> unsupported("color buffers of format $format and type $type")
}

/**
 * A color buffer as a texture of WebGPU.
 *
 * Its rows are kept as OpenGL keeps them: what is written goes in from row 0, and what is drawn on it through a
 * render target ends up with its bottom row in row 0.
 */
class ColorBufferWebGPU(
    private val driver: DriverWebGPU,
    override val width: Int,
    override val height: Int,
    override val contentScale: Double,
    override val format: ColorFormat,
    override val type: ColorType,
    override val levels: Int,
    override val session: Session?,
    override val multisample: BufferMultisample = BufferMultisample.Disabled,
    /** the format of the texture when it is not the one of [format] and [type], as for the samples of the canvas */
    formatOverride: GPUTextureFormat? = null
) : ColorBuffer(), SampledWebGPU {

    /** the number of samples of a pixel: WebGPU has 1 and 4 */
    val sampleCount: Int = if (multisample is BufferMultisample.SampleCount) 4 else 1

    init {
        require(sampleCount == 1 || levels == 1) { "multisampled color buffers have no mipmaps" }
        // shaders sample with filtering samplers, and draws blend
        if (type == ColorType.FLOAT32 && GPUFeatureName.Float32Filterable !in driver.surface.features) {
            unsupported("FLOAT32 color buffers in a browser without the float32-filterable feature of WebGPU")
        }
    }

    /**
     * Set for a color buffer without alpha, [ColorFormat.RGB]. WebGPU has no textures of three channels: the texture
     * has four, and its alpha is kept at 1.
     */
    val opaque: Boolean = format == ColorFormat.RGB

    val textureFormat: GPUTextureFormat

    /** the size of a pixel of the texture in bytes */
    private val texelBytes: Int

    /** the size of a pixel in bytes as it is written and read: without the alpha of the texture when [opaque] */
    private val bytesPerPixel: Int

    init {
        if (opaque) {
            require(type in setOf(ColorType.UINT8, ColorType.UINT8_SRGB, ColorType.FLOAT16, ColorType.FLOAT32)) {
                "color buffers of format $format and type $type: not supported by the WebGPU driver yet"
            }
        }
        val (textureFormat, texelBytes) = textureFormat(if (opaque) ColorFormat.RGBa else format, type)
        this.textureFormat = formatOverride ?: textureFormat
        this.texelBytes = texelBytes
        this.bytesPerPixel = if (opaque) texelBytes / 4 * 3 else texelBytes
    }

    val texture: GPUTexture = driver.device.createTexture(
        TextureDescriptor(
            size = Extent3D(effectiveWidth.toUInt(), effectiveHeight.toUInt()),
            format = textureFormat,
            // a multisampled texture is drawn on and resolved, nothing else
            usage = if (sampleCount > 1) GPUTextureUsage.RenderAttachment else
                GPUTextureUsage.TextureBinding or GPUTextureUsage.RenderAttachment or
                        GPUTextureUsage.CopyDst or GPUTextureUsage.CopySrc or
                        // the formats that shaders can read and write as images
                        (if (textureFormat in storageFormats) GPUTextureUsage.StorageBinding else GPUTextureUsage.None),
            mipLevelCount = levels.toUInt(),
            sampleCount = sampleCount.toUInt()
        )
    )

    /** the view of all levels, which shaders sample */
    val view: GPUTextureView = texture.createView()

    init {
        // a new texture is transparent black
        if (opaque) for (level in 0 until levels) clear(ColorRGBa.BLACK, level)
    }

    /** the view of one level, which is drawn on */
    fun levelView(level: Int): GPUTextureView =
        texture.createView(TextureViewDescriptor(baseMipLevel = level.toUInt(), mipLevelCount = 1u))

    private var filterMin = MinifyingFilter.LINEAR
    private var filterMag = MagnifyingFilter.LINEAR
    override var wrapU: WrapMode = WrapMode.CLAMP_TO_EDGE
    override var wrapV: WrapMode = WrapMode.CLAMP_TO_EDGE
    override var anisotropy: Double = 1.0
    override var flipV: Boolean = false

    override val samplerKey: SamplerKey get() = SamplerKey(filterMin, filterMag, wrapU, wrapV)
    override val sampledView: GPUTextureView get() = view

    override fun filter(filterMin: MinifyingFilter, filterMag: MagnifyingFilter) {
        this.filterMin = filterMin
        this.filterMag = filterMag
    }

    override fun write(
        source: ArrayBufferView<ArrayBufferLike>,
        sourceFormat: ColorFormat,
        sourceType: ColorType,
        x: Int,
        y: Int,
        width: Int,
        height: Int,
        level: Int
    ) {
        require(sampleCount == 1) { "multisampled color buffers can not be written" }
        // the bytes are written as they are: of the type of the buffer, or the other of the two types of 8 bits
        val eightBits = setOf(ColorType.UINT8, ColorType.UINT8_SRGB)
        require(sourceFormat == format && (sourceType == type || (sourceType in eightBits && type in eightBits))) {
            "can't write $sourceFormat $sourceType to a $format $type color buffer, conversions are not supported yet"
        }
        require(source.byteLength >= width * height * bytesPerPixel) {
            "the source has ${source.byteLength} bytes, $width by $height pixels need ${width * height * bytesPerPixel}"
        }
        // a write happens before the draws that are recorded but not submitted yet
        driver.submit()
        var data: ArrayBuffer = ArrayBuffer.wrap(source.buffer.unsafeCast<js.buffer.ArrayBuffer>())
        var offset = source.byteOffset
        if (opaque) {
            // every pixel gets an alpha of 1
            val from = DataView(source.buffer.unsafeCast<js.buffer.ArrayBuffer>(), source.byteOffset, source.byteLength)
            val bytes = ByteArray(width * height * texelBytes)
            val one = when (type) {
                ColorType.FLOAT16 -> byteArrayOf(0, 0x3c)
                ColorType.FLOAT32 -> byteArrayOf(0, 0, 0x80.toByte(), 0x3f)
                else -> byteArrayOf(0xff.toByte())
            }
            for (pixel in 0 until width * height) {
                for (i in 0 until bytesPerPixel) bytes[pixel * texelBytes + i] = from.getInt8(pixel * bytesPerPixel + i)
                one.copyInto(bytes, pixel * texelBytes + bytesPerPixel)
            }
            data = ArrayBuffer.of(bytes)
            offset = 0
        }
        driver.device.queue.writeTexture(
            TexelCopyTextureInfo(texture, level.toUInt(), Origin3D(x.toUInt(), y.toUInt())),
            data,
            TexelCopyBufferLayout(offset.toULong(), (width * texelBytes).toUInt(), height.toUInt()),
            Extent3D(width.toUInt(), height.toUInt())
        )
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
    ) {
        @Suppress("UNCHECKED_CAST")
        write(sourceBuffer.dataView as ArrayBufferView<ArrayBufferLike>, sourceFormat, sourceType, x, y, width, height, level)
    }

    /**
     * Writes an image of the browser: a canvas, an image, a frame of a video. Its bottom row goes to the first row,
     * as the WebGL driver writes it, so that it is drawn upright without [flipV].
     */
    override fun write(source: TexImageSource, x: Int, y: Int, width: Int, height: Int, level: Int) {
        require(sampleCount == 1) { "multisampled color buffers can not be written" }
        if (opaque) {
            // the alpha of the image is not that of the buffer: the image goes to a buffer with alpha, of which the
            // color is copied
            val image = ColorBufferWebGPU(driver, width, height, 1.0, ColorFormat.RGBa, type, 1, null)
            image.write(source, 0, 0, width, height, 0)
            val levelHeight = maxOf(1, effectiveHeight shr level)
            // the rectangles of a copy have their origin in the top-left corner, the rows of a write start at the
            // first row of the texture
            image.copyPart(
                this, 0, level, IntRectangle(0, 0, width, height),
                IntRectangle(x, levelHeight - y - height, width, height), MagnifyingFilter.NEAREST
            )
            image.destroy()
            return
        }
        // a write happens before the draws that are recorded but not submitted yet
        driver.submit()
        // the WebGPU library has this in a later version than the one that is used, so it is called on the queue of
        // the browser itself
        copyExternalImage(
            (driver.device.queue as org.graphiks.webgpu.browser.Queue).handler.unsafeCast<JsAny>(),
            source.unsafeCast<JsAny>(),
            (texture as org.graphiks.webgpu.browser.Texture).handler.unsafeCast<JsAny>(),
            level, x, y, width, height
        )
    }

    // the browser only gives the contents of a texture through a promise
    override fun read(target: ArrayBufferView<ArrayBufferLike>, x: Int, y: Int, width: Int, height: Int, level: Int) =
        error("a color buffer can not be read without waiting with WebGPU, use readSuspend")

    override suspend fun readSuspend(
        target: ArrayBufferView<ArrayBufferLike>, x: Int, y: Int, width: Int, height: Int, level: Int
    ) {
        require(sampleCount == 1) { "multisampled color buffers can not be read, resolve them first" }
        require(target.byteLength >= width * height * bytesPerPixel) {
            "the target has ${target.byteLength} bytes, $width by $height pixels need ${width * height * bytesPerPixel}"
        }
        driver.submit()
        // the rows of a copy from a texture to a buffer are aligned to 256 bytes
        val rowBytes = width * bytesPerPixel
        val bytesPerRow = (width * texelBytes + 255) / 256 * 256
        val buffer = driver.device.createBuffer(
            BufferDescriptor((bytesPerRow * height).toULong(), GPUBufferUsage.CopyDst or GPUBufferUsage.MapRead)
        )
        val encoder = driver.device.createCommandEncoder()
        encoder.copyTextureToBuffer(
            TexelCopyTextureInfo(texture, level.toUInt(), Origin3D(x.toUInt(), y.toUInt())),
            TexelCopyBufferInfo(buffer, bytesPerRow = bytesPerRow.toUInt(), rowsPerImage = height.toUInt()),
            Extent3D(width.toUInt(), height.toUInt())
        )
        driver.device.queue.submit(listOf(encoder.finish()))
        buffer.mapAsync(GPUMapMode.Read).getOrThrow()
        val padded = buffer.getMappedRange().toByteArray()
        buffer.unmap()
        buffer.close()
        val bytes = DataView(target.buffer.unsafeCast<js.buffer.ArrayBuffer>(), target.byteOffset, target.byteLength)
        for (row in 0 until height) {
            if (opaque) {
                // without the alpha of the texture
                for (pixel in 0 until width) for (i in 0 until bytesPerPixel) {
                    bytes.setInt8(row * rowBytes + pixel * bytesPerPixel + i, padded[row * bytesPerRow + pixel * texelBytes + i])
                }
            } else {
                for (i in 0 until rowBytes) bytes.setInt8(row * rowBytes + i, padded[row * bytesPerRow + i])
            }
        }
    }

    /**
     * Has [copy] copy to a level of this buffer, and keeps the alpha of a buffer without alpha at 1: [copy] then
     * copies to a buffer with alpha of the size of the level, of which the color is copied.
     *
     * @param copy copies to the level of the buffer that it is given
     */
    internal fun copiedTo(level: Int, copy: (ColorBufferWebGPU, Int) -> Unit) {
        if (!opaque) {
            copy(this, level)
            return
        }
        val withAlpha = ColorBufferWebGPU(
            driver, maxOf(1, effectiveWidth shr level), maxOf(1, effectiveHeight shr level), 1.0, ColorFormat.RGBa,
            type, 1, null
        )
        copy(withAlpha, 0)
        withAlpha.copyTo(this, 0, level, MagnifyingFilter.NEAREST)
        withAlpha.destroy()
    }

    override fun fill(color: ColorRGBa, level: Int) {
        driver.submit()
        clear(if (opaque) color.copy(alpha = 1.0) else color, level)
    }

    private fun clear(color: ColorRGBa, level: Int) {
        val encoder = driver.device.createCommandEncoder()
        val levelView = levelView(level)
        // sRGB textures encode the linear color
        val linear = color.toLinear()
        encoder.beginRenderPass(
            RenderPassDescriptor(
                listOf(
                    RenderPassColorAttachment(
                        levelView, GPULoadOp.Clear, GPUStoreOp.Store,
                        clearValue = Color(linear.r, linear.g, linear.b, linear.alpha)
                    )
                )
            )
        ).end()
        driver.device.queue.submit(listOf(encoder.finish()))
        levelView.close()
    }

    override fun copyTo(target: ColorBuffer, fromLevel: Int, toLevel: Int, filter: MagnifyingFilter) {
        target as ColorBufferWebGPU
        val levelWidth = maxOf(1, effectiveWidth shr fromLevel)
        val levelHeight = maxOf(1, effectiveHeight shr fromLevel)
        val targetWidth = maxOf(1, target.effectiveWidth shr toLevel)
        val targetHeight = maxOf(1, target.effectiveHeight shr toLevel)
        val same = target.textureFormat == textureFormat && targetWidth == levelWidth && targetHeight == levelHeight
        if (target.sampleCount > 1 || !same || (target.opaque && !opaque)) {
            // another size or format, a target with samples or one of which the alpha stays 1: the level is drawn on
            // the level of the target. What both have is copied without scaling, from the bottom-left corner, as the
            // other drivers do
            val w = minOf(levelWidth, targetWidth)
            val h = minOf(levelHeight, targetHeight)
            copyPart(
                target, fromLevel, toLevel, IntRectangle(0, levelHeight - h, w, h),
                IntRectangle(0, targetHeight - h, w, h), filter
            )
            return
        }
        driver.submit()
        val encoder = driver.device.createCommandEncoder()
        if (sampleCount > 1) {
            // the samples are resolved at the end of a render pass that draws nothing
            val targetView = target.levelView(toLevel)
            encoder.beginRenderPass(
                RenderPassDescriptor(
                    listOf(RenderPassColorAttachment(view, GPULoadOp.Load, GPUStoreOp.Store, resolveTarget = targetView))
                )
            ).end()
            driver.device.queue.submit(listOf(encoder.finish()))
            targetView.close()
            return
        }
        encoder.copyTextureToTexture(
            TexelCopyTextureInfo(texture, fromLevel.toUInt()),
            TexelCopyTextureInfo(target.texture, toLevel.toUInt()),
            Extent3D(levelWidth.toUInt(), levelHeight.toUInt())
        )
        driver.device.queue.submit(listOf(encoder.finish()))
    }

    override fun copyTo(
        target: ColorBuffer, fromLevel: Int, toLevel: Int, sourceRectangle: IntRectangle,
        targetRectangle: IntRectangle, filter: MagnifyingFilter
    ) {
        target as ColorBufferWebGPU
        val whole = IntRectangle(0, 0, maxOf(1, effectiveWidth shr fromLevel), maxOf(1, effectiveHeight shr fromLevel))
        val wholeTarget = IntRectangle(0, 0, maxOf(1, target.effectiveWidth shr toLevel), maxOf(1, target.effectiveHeight shr toLevel))
        if (sourceRectangle == whole && targetRectangle == wholeTarget && whole == wholeTarget) {
            copyTo(target, fromLevel, toLevel, filter)
        } else {
            copyPart(target, fromLevel, toLevel, sourceRectangle, targetRectangle, filter)
        }
    }

    /** Draws a part of a level on a part of a level of [target], scaled to it. */
    private fun copyPart(
        target: ColorBufferWebGPU, fromLevel: Int, toLevel: Int, sourceRectangle: IntRectangle,
        targetRectangle: IntRectangle, filter: MagnifyingFilter
    ) {
        if (sampleCount > 1) {
            // the samples are resolved first, to a color buffer that is drawn from
            val resolved = ColorBufferWebGPU(driver, width, height, contentScale, format, type, 1, null)
            copyTo(resolved, 0, 0, MagnifyingFilter.NEAREST)
            resolved.copyPart(target, 0, toLevel, sourceRectangle, targetRectangle, filter)
            resolved.destroy()
            return
        }
        val levelWidth = maxOf(1, effectiveWidth shr fromLevel).toFloat()
        val levelHeight = maxOf(1, effectiveHeight shr fromLevel).toFloat()
        val sourceView = levelView(fromLevel)
        val targetView = target.levelView(toLevel)
        // the rectangles have their origin in the top-left corner, the first row of a texture is its bottom row
        val targetHeight = maxOf(1, target.effectiveHeight shr toLevel)
        val sourceY = levelHeight - (sourceRectangle.y + sourceRectangle.height)
        val targetY = targetHeight - (targetRectangle.y + targetRectangle.height)
        driver.copies.copy(
            sourceView, targetView, target.textureFormat,
            floatArrayOf(
                sourceRectangle.x / levelWidth, sourceY / levelHeight,
                sourceRectangle.width / levelWidth, sourceRectangle.height / levelHeight
            ),
            targetRectangle.x, targetY, targetRectangle.width, targetRectangle.height,
            filter == MagnifyingFilter.LINEAR, target.sampleCount, target.opaque
        )
        sourceView.close()
        targetView.close()
    }

    override fun copyTo(target: ArrayTexture, layer: Int, fromLevel: Int, toLevel: Int) =
        (target as ArrayTextureWebGPU).texture.copy(layer, toLevel, texture, 0, fromLevel, toOther = false)

    override fun generateMipmaps() {
        if (sampleCount == 1) driver.mipmaps.generate(texture, textureFormat, levels)
    }

    private var destroyed = false
    override fun destroy() {
        if (!destroyed) {
            destroyed = true
            driver.submit()
            driver.forgetTextures()
            view.close()
            texture.close()
        }
        session?.untrack(this)
    }

    override fun close() {
        destroy()
    }

    override fun toString(): String = "ColorBufferWebGPU(width=$width, height=$height, format=$format, type=$type)"
}

/** The samplers of a device, one for every way of sampling that is used. */
internal class SamplerCacheWebGPU(private val driver: DriverWebGPU) {
    private val samplers = mutableMapOf<SamplerKey, GPUSampler>()

    private fun addressMode(wrapMode: WrapMode) = when (wrapMode) {
        WrapMode.CLAMP_TO_EDGE -> GPUAddressMode.ClampToEdge
        WrapMode.REPEAT -> GPUAddressMode.Repeat
        WrapMode.MIRRORED_REPEAT -> GPUAddressMode.MirrorRepeat
        else -> unsupported("the wrap mode $wrapMode")
    }

    operator fun get(key: SamplerKey): GPUSampler = samplers.getOrPut(key) {
        val (minFilter, mipmapFilter) = when (key.filterMin) {
            MinifyingFilter.NEAREST, MinifyingFilter.NEAREST_MIPMAP_NEAREST -> GPUFilterMode.Nearest to GPUMipmapFilterMode.Nearest
            MinifyingFilter.LINEAR, MinifyingFilter.LINEAR_MIPMAP_NEAREST -> GPUFilterMode.Linear to GPUMipmapFilterMode.Nearest
            MinifyingFilter.NEAREST_MIPMAP_LINEAR -> GPUFilterMode.Nearest to GPUMipmapFilterMode.Linear
            MinifyingFilter.LINEAR_MIPMAP_LINEAR -> GPUFilterMode.Linear to GPUMipmapFilterMode.Linear
        }
        // without mipmaps in the filter only the first level is sampled
        val mipmaps = key.filterMin != MinifyingFilter.NEAREST && key.filterMin != MinifyingFilter.LINEAR
        driver.device.createSampler(
            SamplerDescriptor(
                addressModeU = addressMode(key.wrapU),
                addressModeV = addressMode(key.wrapV),
                magFilter = if (key.filterMag == MagnifyingFilter.NEAREST) GPUFilterMode.Nearest else GPUFilterMode.Linear,
                minFilter = minFilter,
                mipmapFilter = mipmapFilter,
                lodMaxClamp = if (mipmaps) 32f else 0f
            )
        )
    }
}
