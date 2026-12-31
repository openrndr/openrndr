@file:OptIn(ExperimentalWasmJsInterop::class)

package org.openrndr.webgpu

import js.buffer.ArrayBufferLike
import js.buffer.ArrayBufferView
import org.graphiks.webgpu.ArrayBuffer
import org.graphiks.webgpu.GPULoadOp
import org.graphiks.webgpu.GPUStoreOp
import org.graphiks.webgpu.GPUTexture
import org.graphiks.webgpu.GPUTextureDimension
import org.graphiks.webgpu.GPUTextureFormat
import org.graphiks.webgpu.GPUTextureUsage
import org.graphiks.webgpu.GPUTextureView
import org.graphiks.webgpu.GPUTextureViewDimension
import org.graphiks.webgpu.descriptors.Color
import org.graphiks.webgpu.descriptors.Extent3D
import org.graphiks.webgpu.descriptors.Origin3D
import org.graphiks.webgpu.descriptors.RenderPassColorAttachment
import org.graphiks.webgpu.descriptors.RenderPassDescriptor
import org.graphiks.webgpu.descriptors.TexelCopyBufferLayout
import org.graphiks.webgpu.descriptors.TexelCopyTextureInfo
import org.graphiks.webgpu.descriptors.TextureDescriptor
import org.graphiks.webgpu.descriptors.TextureViewDescriptor
import org.openrndr.color.ColorRGBa
import org.openrndr.draw.*
import org.openrndr.utils.buffer.MPPBuffer
import web.gl.TexImageSource
import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.JsAny
import kotlin.js.unsafeCast

/** the width or the height of an image of the browser: an image, a canvas, a frame of a video, a bitmap */
private fun imageSize(source: JsAny, width: Boolean): Int = js(
    """(width ? (source.videoWidth || source.naturalWidth || source.displayWidth || source.width)
              : (source.videoHeight || source.naturalHeight || source.displayHeight || source.height)) | 0"""
)

/** What a shader samples: a view of a texture and how it is sampled. */
interface SampledWebGPU {
    val sampledView: GPUTextureView
    val samplerKey: SamplerKey

    /** the number of layers of an array texture, 1 for other textures */
    val sampledLayers: Int get() = 1
}

/**
 * A texture of layers of the same size, which is what cubemaps and array textures are in WebGPU.
 *
 * @param dimension how shaders see the layers: as the sides of a cube or as the layers of an array
 */
internal class LayersWebGPU(
    private val driver: DriverWebGPU,
    val width: Int,
    val height: Int,
    val layers: Int,
    format: ColorFormat,
    type: ColorType,
    val levels: Int,
    dimension: GPUTextureViewDimension
) {
    val textureFormat: GPUTextureFormat
    private val bytesPerPixel: Int

    init {
        val (textureFormat, bytesPerPixel) = textureFormat(format, type)
        this.textureFormat = textureFormat
        this.bytesPerPixel = bytesPerPixel
    }

    val texture: GPUTexture = driver.device.createTexture(
        TextureDescriptor(
            size = Extent3D(width.toUInt(), height.toUInt(), layers.toUInt()),
            format = textureFormat,
            usage = GPUTextureUsage.TextureBinding or GPUTextureUsage.RenderAttachment or
                    GPUTextureUsage.CopyDst or GPUTextureUsage.CopySrc or
                    // the formats that shaders can read and write as images, a layer at a time
                    (if (textureFormat in storageFormats) GPUTextureUsage.StorageBinding else GPUTextureUsage.None),
            mipLevelCount = levels.toUInt()
        )
    )

    /** the view of all layers and levels, which shaders sample */
    val view: GPUTextureView = texture.createView(TextureViewDescriptor(dimension = dimension))

    /** the view of all layers of one level, which a shader reads and writes as an image of layers */
    fun levelView(level: Int): GPUTextureView = texture.createView(
        TextureViewDescriptor(dimension = GPUTextureViewDimension.TwoDArray, baseMipLevel = level.toUInt(), mipLevelCount = 1u)
    )

    /** the view of one level of one layer, which is drawn on */
    fun layerView(layer: Int, level: Int): GPUTextureView = texture.createView(
        TextureViewDescriptor(
            dimension = GPUTextureViewDimension.TwoD, baseMipLevel = level.toUInt(), mipLevelCount = 1u,
            baseArrayLayer = layer.toUInt(), arrayLayerCount = 1u
        )
    )

    fun write(
        layer: Int, source: ArrayBufferView<ArrayBufferLike>, sourceFormat: ColorFormat, sourceType: ColorType,
        x: Int, y: Int, width: Int, height: Int, level: Int
    ) {
        require(textureFormat(sourceFormat, sourceType).second == bytesPerPixel) {
            "can't write $sourceFormat $sourceType to this texture, conversions are not supported yet"
        }
        require(source.byteLength >= width * height * bytesPerPixel) {
            "the source has ${source.byteLength} bytes, $width by $height pixels need ${width * height * bytesPerPixel}"
        }
        // a write happens before the draws that are recorded but not submitted yet
        driver.submit()
        driver.device.queue.writeTexture(
            TexelCopyTextureInfo(texture, level.toUInt(), Origin3D(x.toUInt(), y.toUInt(), layer.toUInt())),
            ArrayBuffer.wrap(source.buffer.unsafeCast<js.buffer.ArrayBuffer>()),
            TexelCopyBufferLayout(source.byteOffset.toULong(), (width * bytesPerPixel).toUInt(), height.toUInt()),
            Extent3D(width.toUInt(), height.toUInt())
        )
    }

    /** Writes an image of the browser to a layer, with its bottom row in the first row as color buffers have it. */
    fun writeImage(layer: Int, source: TexImageSource, x: Int, y: Int, width: Int, height: Int, level: Int) {
        driver.submit()
        copyExternalImage(
            (driver.device.queue as org.graphiks.webgpu.browser.Queue).handler.unsafeCast<JsAny>(),
            source.unsafeCast<JsAny>(),
            (texture as org.graphiks.webgpu.browser.Texture).handler.unsafeCast<JsAny>(),
            level, x, y, width, height, layer
        )
    }

    fun fill(color: ColorRGBa, layer: Int, level: Int) {
        driver.submit()
        val encoder = driver.device.createCommandEncoder()
        val layerView = layerView(layer, level)
        // sRGB textures encode the linear color
        val linear = color.toLinear()
        encoder.beginRenderPass(
            RenderPassDescriptor(
                listOf(
                    RenderPassColorAttachment(
                        layerView, GPULoadOp.Clear, GPUStoreOp.Store,
                        clearValue = Color(linear.r, linear.g, linear.b, linear.alpha)
                    )
                )
            )
        ).end()
        driver.device.queue.submit(listOf(encoder.finish()))
        layerView.close()
    }

    /** Copies a level of a layer to or from a level of [other], a texture of one layer of the same size and format. */
    fun copy(layer: Int, level: Int, other: GPUTexture, otherLayer: Int, otherLevel: Int, toOther: Boolean) {
        driver.submit()
        val encoder = driver.device.createCommandEncoder()
        val here = TexelCopyTextureInfo(texture, level.toUInt(), Origin3D(0u, 0u, layer.toUInt()))
        val there = TexelCopyTextureInfo(other, otherLevel.toUInt(), Origin3D(0u, 0u, otherLayer.toUInt()))
        val size = Extent3D(maxOf(1, width shr level).toUInt(), maxOf(1, height shr level).toUInt())
        if (toOther) encoder.copyTextureToTexture(here, there, size) else encoder.copyTextureToTexture(there, here, size)
        driver.device.queue.submit(listOf(encoder.finish()))
    }

    fun generateMipmaps() = driver.mipmaps.generate(texture, textureFormat, levels, layers)

    private var destroyed = false
    fun destroy() {
        if (!destroyed) {
            destroyed = true
            driver.submit()
            driver.forgetTextures()
            view.close()
            texture.close()
        }
    }
}

/** A cubemap: a texture of six layers, in the order of [CubemapSide]. */
class CubemapWebGPU(
    driver: DriverWebGPU,
    override val width: Int,
    override val format: ColorFormat,
    override val type: ColorType,
    override val levels: Int,
    override val session: Session?
) : Cubemap, SampledWebGPU {
    internal val layers = LayersWebGPU(driver, width, width, 6, format, type, levels, GPUTextureViewDimension.Cube)
    private var filterMin = MinifyingFilter.LINEAR
    private var filterMag = MagnifyingFilter.LINEAR

    override val sampledView: GPUTextureView get() = layers.view
    override val samplerKey: SamplerKey
        get() = SamplerKey(filterMin, filterMag, WrapMode.CLAMP_TO_EDGE, WrapMode.CLAMP_TO_EDGE)

    override fun filter(min: MinifyingFilter, mag: MagnifyingFilter) {
        filterMin = min
        filterMag = mag
    }

    override fun write(
        side: CubemapSide, source: ArrayBufferView<ArrayBufferLike>, sourceFormat: ColorFormat, sourceType: ColorType,
        x: Int, y: Int, width: Int, height: Int, level: Int
    ) = layers.write(side.ordinal, source, sourceFormat, sourceType, x, y, width, height, level)

    override fun write(
        side: CubemapSide, source: MPPBuffer, sourceFormat: ColorFormat, sourceType: ColorType,
        x: Int, y: Int, width: Int, height: Int, level: Int
    ) {
        @Suppress("UNCHECKED_CAST")
        write(side, source.dataView as ArrayBufferView<ArrayBufferLike>, sourceFormat, sourceType, x, y, width, height, level)
    }

    override fun write(
        side: CubemapSide, source: TexImageSource, sourceFormat: ColorFormat, sourceType: ColorType,
        x: Int, y: Int, level: Int
    ) {
        // the image covers the side from (x, y) on, up to its own size and to the edges of the side
        val size = maxOf(1, width shr level)
        val imageWidth = minOf(imageSize(source.unsafeCast<JsAny>(), true), size - x)
        val imageHeight = minOf(imageSize(source.unsafeCast<JsAny>(), false), size - y)
        if (imageWidth > 0 && imageHeight > 0) layers.writeImage(side.ordinal, source, x, y, imageWidth, imageHeight, level)
    }

    override fun copyTo(target: ColorBuffer, fromSide: CubemapSide, fromLevel: Int, toLevel: Int) =
        (target as ColorBufferWebGPU).copiedTo(toLevel) { buffer, level ->
            layers.copy(fromSide.ordinal, fromLevel, buffer.texture, 0, level, toOther = true)
        }

    override fun copyTo(target: Cubemap, fromLevel: Int, toLevel: Int) {
        target as CubemapWebGPU
        for (side in 0 until 6) layers.copy(side, fromLevel, target.layers.texture, side, toLevel, toOther = true)
    }

    override fun copyTo(target: ArrayCubemap, layer: Int, fromLevel: Int, toLevel: Int) {
        target as ArrayCubemapWebGPU
        for (side in 0 until 6) {
            layers.copy(side, fromLevel, target.texture.texture, layer * 6 + side, toLevel, toOther = true)
        }
    }
    override fun generateMipmaps() = layers.generateMipmaps()

    override fun destroy() {
        layers.destroy()
        session?.untrack(this)
    }

    override fun close() = destroy()
}

/**
 * An array of cubemaps: a texture of six layers for every cubemap, in the order of [CubemapSide].
 *
 * The interface of the browser has nothing to write one with: it is drawn on through a render target, copied to from a
 * cubemap, or written with [write] and [fill] of this class.
 */
class ArrayCubemapWebGPU(
    driver: DriverWebGPU,
    override val width: Int,
    override val layers: Int,
    override val format: ColorFormat,
    override val type: ColorType,
    override val levels: Int,
    override val session: Session?
) : ArrayCubemap, SampledWebGPU {
    internal val texture =
        LayersWebGPU(driver, width, width, layers * 6, format, type, levels, GPUTextureViewDimension.CubeArray)

    override var filterMin: MinifyingFilter = MinifyingFilter.LINEAR
    override var filterMag: MagnifyingFilter = MagnifyingFilter.LINEAR
    override var flipV: Boolean = false

    override val sampledView: GPUTextureView get() = texture.view
    override val samplerKey: SamplerKey
        get() = SamplerKey(filterMin, filterMag, WrapMode.CLAMP_TO_EDGE, WrapMode.CLAMP_TO_EDGE)

    /** the layer of the texture that is [side] of the cubemap [layer] */
    internal fun textureLayer(side: CubemapSide, layer: Int) = layer * 6 + side.ordinal

    /** Writes pixels to a side of the cubemap [layer]. */
    fun write(
        side: CubemapSide, layer: Int, source: MPPBuffer, sourceFormat: ColorFormat = format,
        sourceType: ColorType = type, level: Int = 0
    ) {
        val size = maxOf(1, width shr level)
        @Suppress("UNCHECKED_CAST")
        texture.write(
            textureLayer(side, layer), source.dataView as ArrayBufferView<ArrayBufferLike>, sourceFormat, sourceType,
            0, 0, size, size, level
        )
    }

    /** Fills a side of the cubemap [layer] with [color]. */
    fun fill(color: ColorRGBa, side: CubemapSide, layer: Int, level: Int = 0) =
        texture.fill(color, textureLayer(side, layer), level)

    override fun copyTo(layer: Int, target: Cubemap, fromLevel: Int, toLevel: Int) {
        target as CubemapWebGPU
        for (side in 0 until 6) {
            texture.copy(layer * 6 + side, fromLevel, target.layers.texture, side, toLevel, toOther = true)
        }
    }

    override fun copyTo(layer: Int, target: ArrayCubemap, targetLayer: Int, fromLevel: Int, toLevel: Int) {
        target as ArrayCubemapWebGPU
        for (side in 0 until 6) {
            texture.copy(layer * 6 + side, fromLevel, target.texture.texture, targetLayer * 6 + side, toLevel, toOther = true)
        }
    }

    override fun generateMipmaps() = texture.generateMipmaps()

    override fun destroy() {
        texture.destroy()
        session?.untrack(this)
    }

    override fun close() = destroy()
}

/**
 * A volume texture: a texture of three dimensions.
 *
 * The interface of the browser has nothing to write one with: its layers are drawn on through a render target, or
 * written with [write] and [fill] of this class.
 */
class VolumeTextureWebGPU(
    private val driver: DriverWebGPU,
    override val width: Int,
    override val height: Int,
    override val depth: Int,
    override val format: ColorFormat,
    override val type: ColorType,
    override val levels: Int,
    override val session: Session?
) : VolumeTexture, SampledWebGPU {
    val textureFormat: GPUTextureFormat
    private val bytesPerPixel: Int

    init {
        val (textureFormat, bytesPerPixel) = textureFormat(format, type)
        this.textureFormat = textureFormat
        this.bytesPerPixel = bytesPerPixel
    }

    val texture: GPUTexture = driver.device.createTexture(
        TextureDescriptor(
            size = Extent3D(width.toUInt(), height.toUInt(), depth.toUInt()),
            format = textureFormat,
            usage = GPUTextureUsage.TextureBinding or GPUTextureUsage.RenderAttachment or
                    GPUTextureUsage.CopyDst or GPUTextureUsage.CopySrc or
                    // the formats that shaders can read and write as images
                    (if (textureFormat in storageFormats) GPUTextureUsage.StorageBinding else GPUTextureUsage.None),
            mipLevelCount = levels.toUInt(),
            dimension = GPUTextureDimension.ThreeD
        )
    )

    /** the view of all levels, which shaders sample */
    val view: GPUTextureView = texture.createView()

    /** the view of one level, of which a layer is drawn on */
    fun levelView(level: Int): GPUTextureView = texture.createView(
        TextureViewDescriptor(dimension = GPUTextureViewDimension.ThreeD, baseMipLevel = level.toUInt(), mipLevelCount = 1u)
    )

    private var filterMin = MinifyingFilter.LINEAR
    private var filterMag = MagnifyingFilter.LINEAR

    override val sampledView: GPUTextureView get() = view
    override val samplerKey: SamplerKey
        get() = SamplerKey(filterMin, filterMag, WrapMode.CLAMP_TO_EDGE, WrapMode.CLAMP_TO_EDGE)

    override fun filter(min: MinifyingFilter, mag: MagnifyingFilter) {
        filterMin = min
        filterMag = mag
    }

    /**
     * Writes the pixels of [layerCount] layers from [layer] on, one layer after the other, each with its first row
     * first.
     *
     * @param layerCount the number of layers, all that the level has from [layer] on when it is not given
     */
    fun write(
        source: MPPBuffer, layer: Int = 0, layerCount: Int = -1, sourceFormat: ColorFormat = format,
        sourceType: ColorType = type, level: Int = 0
    ) {
        val levelWidth = maxOf(1, width shr level)
        val levelHeight = maxOf(1, height shr level)
        // a level has half the layers of the one before it
        val levelDepth = maxOf(1, depth shr level)
        @Suppress("NAME_SHADOWING")
        val layerCount = if (layerCount < 0) levelDepth - layer else layerCount
        require(layer >= 0 && layerCount > 0 && layer + layerCount <= levelDepth) {
            "the layers $layer to ${layer + layerCount} are not all in level $level, which has $levelDepth layers"
        }
        require(textureFormat(sourceFormat, sourceType).second == bytesPerPixel) {
            "can't write $sourceFormat $sourceType to this texture, conversions are not supported yet"
        }
        @Suppress("UNCHECKED_CAST")
        val view = source.dataView as ArrayBufferView<ArrayBufferLike>
        require(view.byteLength >= levelWidth * levelHeight * layerCount * bytesPerPixel) {
            "the source has ${view.byteLength} bytes, $layerCount layers of $levelWidth by $levelHeight pixels need ${levelWidth * levelHeight * layerCount * bytesPerPixel}"
        }
        // a write happens before the draws that are recorded but not submitted yet
        driver.submit()
        driver.device.queue.writeTexture(
            TexelCopyTextureInfo(texture, level.toUInt(), Origin3D(0u, 0u, layer.toUInt())),
            ArrayBuffer.wrap(view.buffer.unsafeCast<js.buffer.ArrayBuffer>()),
            TexelCopyBufferLayout(view.byteOffset.toULong(), (levelWidth * bytesPerPixel).toUInt(), levelHeight.toUInt()),
            Extent3D(levelWidth.toUInt(), levelHeight.toUInt(), layerCount.toUInt())
        )
    }

    /** Fills a layer with [color]. */
    fun fill(color: ColorRGBa, layer: Int, level: Int = 0) {
        driver.submit()
        val encoder = driver.device.createCommandEncoder()
        val levelView = levelView(level)
        // sRGB textures encode the linear color
        val linear = color.toLinear()
        encoder.beginRenderPass(
            RenderPassDescriptor(
                listOf(
                    RenderPassColorAttachment(
                        levelView, GPULoadOp.Clear, GPUStoreOp.Store, depthSlice = layer.toUInt(),
                        clearValue = Color(linear.r, linear.g, linear.b, linear.alpha)
                    )
                )
            )
        ).end()
        driver.device.queue.submit(listOf(encoder.finish()))
        levelView.close()
    }

    override fun copyTo(target: ColorBuffer, layer: Int, fromLevel: Int, toLevel: Int) =
        (target as ColorBufferWebGPU).copiedTo(toLevel) { buffer, level ->
            driver.submit()
            val encoder = driver.device.createCommandEncoder()
            encoder.copyTextureToTexture(
                TexelCopyTextureInfo(texture, fromLevel.toUInt(), Origin3D(0u, 0u, layer.toUInt())),
                TexelCopyTextureInfo(buffer.texture, level.toUInt()),
                Extent3D(maxOf(1, width shr fromLevel).toUInt(), maxOf(1, height shr fromLevel).toUInt())
            )
            driver.device.queue.submit(listOf(encoder.finish()))
        }

    override fun generateMipmaps() = driver.mipmaps.generateVolume(texture, textureFormat, levels, depth)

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

    override fun close() = destroy()
}

/** An array texture. */
class ArrayTextureWebGPU(
    driver: DriverWebGPU,
    override val width: Int,
    override val height: Int,
    override val layers: Int,
    override val format: ColorFormat,
    override val type: ColorType,
    override val levels: Int,
    override val session: Session?
) : ArrayTexture(), SampledWebGPU {
    internal val texture = LayersWebGPU(driver, width, height, layers, format, type, levels, GPUTextureViewDimension.TwoDArray)

    override var wrapU: WrapMode = WrapMode.CLAMP_TO_EDGE
    override var wrapV: WrapMode = WrapMode.CLAMP_TO_EDGE
    override var filterMin: MinifyingFilter = MinifyingFilter.LINEAR
    override var filterMag: MagnifyingFilter = MagnifyingFilter.LINEAR
    override var flipV: Boolean = false

    override val sampledView: GPUTextureView get() = texture.view
    override val samplerKey: SamplerKey get() = SamplerKey(filterMin, filterMag, wrapU, wrapV)
    override val sampledLayers: Int get() = layers

    override fun fill(color: ColorRGBa, layer: Int, level: Int) = texture.fill(color, layer, level)

    override fun copyTo(layer: Int, target: ColorBuffer, fromLevel: Int, toLevel: Int) =
        (target as ColorBufferWebGPU).copiedTo(toLevel) { buffer, level ->
            texture.copy(layer, fromLevel, buffer.texture, 0, level, toOther = true)
        }

    override fun copyTo(layer: Int, target: ArrayTexture, targetLayer: Int, fromLevel: Int, toLevel: Int) =
        texture.copy(layer, fromLevel, (target as ArrayTextureWebGPU).texture.texture, targetLayer, toLevel, toOther = true)

    override fun generateMipmaps() = texture.generateMipmaps()

    override fun destroy() {
        texture.destroy()
        session?.untrack(this)
    }

    override fun close() = destroy()
}
