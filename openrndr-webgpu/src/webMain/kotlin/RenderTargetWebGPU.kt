package org.openrndr.webgpu

import org.graphiks.webgpu.GPUTextureFormat
import org.graphiks.webgpu.GPUTextureView
import org.openrndr.Program
import org.openrndr.color.ColorRGBa
import org.openrndr.draw.*

/**
 * The canvas of a program as a render target.
 *
 * It has a depth and stencil buffer, which the driver keeps at the size of the canvas.
 */
class ProgramRenderTargetWebGPU(private val driver: DriverWebGPU, override val program: Program) : ProgramRenderTarget {
    override val session: Session? = Session.root
    override val width: Int get() = program.window.size.x.toInt()
    override val height: Int get() = program.window.size.y.toInt()
    override val contentScale: Double get() = program.window.contentScale
    override val multisample: BufferMultisample
        get() = driver.canvasSampleCount.let { if (it > 1) BufferMultisample.SampleCount(it) else BufferMultisample.Disabled }
    override val colorAttachments: List<ColorAttachment> = emptyList()
    override val blendModes: MutableList<BlendMode> = mutableListOf(BlendMode.OVER)
    override val depthBuffer: DepthBuffer? get() = driver.canvasDepthBuffer()
    override val hasColorAttachments = true
    override val hasDepthBuffer = true
    override val hasStencilBuffer = true

    override fun setBlendMode(index: Int, blendMode: BlendMode) {
        blendModes[index] = blendMode
    }

    override fun bind() = driver.bind(this)
    override fun unbind() = driver.unbind(this)

    // the color of the canvas only, whatever is bound
    override fun clearColor(index: Int, color: ColorRGBa) = driver.clearColor(this, color)
    override fun clearDepth(depth: Double, stencil: Int) = driver.clearDepth(this, depth, stencil)

    private fun attachments(): Nothing = unsupported("attachments of the canvas")
    override fun attach(colorBuffer: ColorBuffer, level: Int, name: String?, ownedByRenderTarget: Boolean) = attachments()
    override fun attach(depthBuffer: DepthBuffer, ownedByRenderTarget: Boolean) = attachments()
    override fun attach(arrayTexture: ArrayTexture, layer: Int, level: Int, name: String?) = attachments()
    override fun attach(arrayCubemap: ArrayCubemap, side: CubemapSide, layer: Int, level: Int, name: String?) = attachments()
    override fun attach(cubemap: Cubemap, side: CubemapSide, level: Int, name: String?) = attachments()
    override fun attach(volumeTexture: VolumeTexture, layer: Int, level: Int, name: String?) = attachments()
    override fun attachLayered(arrayTexture: ArrayTexture, level: Int, name: String?) = attachments()
    override fun attachLayered(arrayCubemap: ArrayCubemap, level: Int, name: String?) = attachments()
    override fun attachLayered(cubemap: Cubemap, level: Int, name: String?) = attachments()
    override fun attachLayered(volumeTexture: VolumeTexture, level: Int, name: String?) = attachments()
    override fun colorBuffer(index: Int): ColorBuffer = attachments()

    override fun detachColorAttachments() {
    }

    override fun detachColorBuffers() {
    }

    override fun detachDepthBuffer() {
    }

    override fun destroy() {
    }

    override fun close() {
    }
}

/**
 * A render target that draws on color buffers, layers of array textures and sides of cubemaps.
 *
 * What is drawn has its bottom row in the first row of the color buffers, as in OpenGL.
 */
class RenderTargetWebGPU(
    private val driver: DriverWebGPU,
    override val width: Int,
    override val height: Int,
    override val contentScale: Double,
    override val session: Session?,
    override val multisample: BufferMultisample = BufferMultisample.Disabled
) : RenderTarget {

    /** the number of samples of a pixel: WebGPU has 1 and 4 */
    val sampleCount: Int = if (multisample is BufferMultisample.SampleCount) 4 else 1
    override val colorAttachments: MutableList<ColorAttachment> = mutableListOf()
    override val blendModes: MutableList<BlendMode> = mutableListOf()
    override var depthBuffer: DepthBuffer? = null
        private set
    private var ownsDepthBuffer = false
    override val hasColorAttachments: Boolean get() = colorAttachments.isNotEmpty()
    override val hasDepthBuffer: Boolean get() = depthBuffer?.hasDepth == true
    override val hasStencilBuffer: Boolean get() = depthBuffer?.hasStencil == true

    /** what is drawn on: the level of a color buffer, of a layer of an array texture or of a side of a cubemap */
    internal class Target(
        val format: GPUTextureFormat, val view: () -> GPUTextureView,
        /** without alpha: the alpha of the texture stays 1 */
        val opaque: Boolean = false,
        /** the layer of a texture of three dimensions that is drawn on, of which [view] is a level */
        val depthSlice: Int? = null,
        val fill: (ColorRGBa) -> Unit
    )

    // made once for the attachments as they are: every draw asks for them
    private var cachedTargets: List<Target>? = null
    private var cachedFormats: List<GPUTextureFormat>? = null
    private var cachedOpaque: List<Boolean>? = null

    /** Called when the attachments changed. */
    private fun attachmentsChanged() {
        cachedTargets = null
        cachedFormats = null
        cachedOpaque = null
    }

    /** the formats of [targets] */
    internal val targetFormats: List<GPUTextureFormat>
        get() = cachedFormats ?: targets.map { it.format }.also { cachedFormats = it }

    /** which of [targets] have no alpha */
    internal val opaqueTargets: List<Boolean>
        get() = cachedOpaque ?: targets.map { it.opaque }.also { cachedOpaque = it }

    internal val targets: List<Target>
        get() = cachedTargets ?: makeTargets().also { cachedTargets = it }

    private fun makeTargets(): List<Target> = colorAttachments.map {
            when (it) {
                is ColorBufferAttachment -> (it.colorBuffer as ColorBufferWebGPU).let { colorBuffer ->
                    Target(colorBuffer.textureFormat, { colorBuffer.levelView(it.level) }, colorBuffer.opaque) { color ->
                        colorBuffer.fill(color, it.level)
                    }
                }

                is ArrayTextureAttachment -> (it.arrayTexture as ArrayTextureWebGPU).texture.let { layers ->
                    Target(layers.textureFormat, { layers.layerView(it.layer, it.level) }) { color ->
                        layers.fill(color, it.layer, it.level)
                    }
                }

                is CubemapAttachment -> (it.cubemap as CubemapWebGPU).layers.let { layers ->
                    Target(layers.textureFormat, { layers.layerView(it.side.ordinal, it.level) }) { color ->
                        layers.fill(color, it.side.ordinal, it.level)
                    }
                }

                is ArrayCubemapAttachment -> (it.arrayCubemap as ArrayCubemapWebGPU).let { cubemaps ->
                    val layer = cubemaps.textureLayer(it.side, it.layer)
                    Target(cubemaps.texture.textureFormat, { cubemaps.texture.layerView(layer, it.level) }) { color ->
                        cubemaps.texture.fill(color, layer, it.level)
                    }
                }

                is VolumeTextureAttachment -> (it.volumeTexture as VolumeTextureWebGPU).let { volume ->
                    Target(volume.textureFormat, { volume.levelView(it.level) }, depthSlice = it.layer) { color ->
                        volume.fill(color, it.layer, it.level)
                    }
                }

                else -> unsupported("${it::class.simpleName} attachments")
            }
        }

    override fun setBlendMode(index: Int, blendMode: BlendMode) {
        blendModes[index] = blendMode
    }

    override fun bind() = driver.bind(this)
    override fun unbind() = driver.unbind(this)

    override fun attach(colorBuffer: ColorBuffer, level: Int, name: String?, ownedByRenderTarget: Boolean) {
        colorBuffer as ColorBufferWebGPU
        require(
            colorBuffer.effectiveWidth shr level == effectiveWidth && colorBuffer.effectiveHeight shr level == effectiveHeight
        ) {
            "buffer dimension mismatch. expected: $effectiveWidth x $effectiveHeight, got: ${colorBuffer.effectiveWidth shr level} x ${colorBuffer.effectiveHeight shr level} (level $level)"
        }
        require(colorBuffer.sampleCount == sampleCount) {
            "the color buffer has ${colorBuffer.sampleCount} samples, the render target $sampleCount"
        }
        // the recorded draws are for the attachments as they were
        driver.endPass()
        attachmentsChanged()
        colorAttachments.add(ColorBufferAttachment(colorAttachments.size, name, colorBuffer, level, ownedByRenderTarget))
        blendModes.add(BlendMode.OVER)
    }

    override fun attach(depthBuffer: DepthBuffer, ownedByRenderTarget: Boolean) {
        depthBuffer as DepthBufferWebGPU
        require(depthBuffer.width == effectiveWidth && depthBuffer.height == effectiveHeight) {
            "buffer dimension mismatch. expected: $effectiveWidth x $effectiveHeight, got: ${depthBuffer.width} x ${depthBuffer.height}"
        }
        require(depthBuffer.sampleCount == sampleCount) {
            "the depth buffer has ${depthBuffer.sampleCount} samples, the render target $sampleCount"
        }
        driver.endPass()
        this.depthBuffer = depthBuffer
        ownsDepthBuffer = ownedByRenderTarget
    }
    override fun attach(arrayTexture: ArrayTexture, layer: Int, level: Int, name: String?) {
        require(sampleCount == 1) { "a multisampled render target does not draw on array textures" }
        require(arrayTexture.width shr level == effectiveWidth && arrayTexture.height shr level == effectiveHeight) {
            "buffer dimension mismatch. expected: $effectiveWidth x $effectiveHeight, got: ${arrayTexture.width shr level} x ${arrayTexture.height shr level} (level $level)"
        }
        driver.endPass()
        attachmentsChanged()
        colorAttachments.add(ArrayTextureAttachment(colorAttachments.size, name, arrayTexture, layer, level))
        blendModes.add(BlendMode.OVER)
    }

    override fun attach(arrayCubemap: ArrayCubemap, side: CubemapSide, layer: Int, level: Int, name: String?) {
        require(sampleCount == 1) { "a multisampled render target does not draw on array cubemaps" }
        require(arrayCubemap.width shr level == effectiveWidth && arrayCubemap.width shr level == effectiveHeight) {
            "buffer dimension mismatch. expected: $effectiveWidth x $effectiveHeight, got: ${arrayCubemap.width shr level} (level $level)"
        }
        driver.endPass()
        attachmentsChanged()
        colorAttachments.add(ArrayCubemapAttachment(colorAttachments.size, name, arrayCubemap, side, layer, level))
        blendModes.add(BlendMode.OVER)
    }

    override fun attach(cubemap: Cubemap, side: CubemapSide, level: Int, name: String?) {
        require(sampleCount == 1) { "a multisampled render target does not draw on cubemaps" }
        require(cubemap.width shr level == effectiveWidth && cubemap.width shr level == effectiveHeight) {
            "buffer dimension mismatch. expected: $effectiveWidth x $effectiveHeight, got: ${cubemap.width shr level} (level $level)"
        }
        driver.endPass()
        attachmentsChanged()
        colorAttachments.add(CubemapAttachment(colorAttachments.size, name, cubemap, side, level))
        blendModes.add(BlendMode.OVER)
    }
    override fun attach(volumeTexture: VolumeTexture, layer: Int, level: Int, name: String?) {
        require(sampleCount == 1) { "a multisampled render target does not draw on volume textures" }
        require(volumeTexture.width shr level == effectiveWidth && volumeTexture.height shr level == effectiveHeight) {
            "buffer dimension mismatch. expected: $effectiveWidth x $effectiveHeight, got: ${volumeTexture.width shr level} x ${volumeTexture.height shr level} (level $level)"
        }
        driver.endPass()
        attachmentsChanged()
        colorAttachments.add(VolumeTextureAttachment(colorAttachments.size, name, volumeTexture, layer, level))
        blendModes.add(BlendMode.OVER)
    }

    override fun attachLayered(arrayTexture: ArrayTexture, level: Int, name: String?) = unsupported("array textures")
    override fun attachLayered(arrayCubemap: ArrayCubemap, level: Int, name: String?) = unsupported("array cubemaps")
    override fun attachLayered(cubemap: Cubemap, level: Int, name: String?) = unsupported("cubemaps")
    override fun attachLayered(volumeTexture: VolumeTexture, level: Int, name: String?) =
        unsupported("volume textures")

    override fun colorBuffer(index: Int): ColorBuffer =
        colorAttachments.filterIsInstance<ColorBufferAttachment>()[index].colorBuffer

    override fun clearColor(index: Int, color: ColorRGBa) {
        driver.endPass()
        targets[index].fill(color)
    }

    override fun clearDepth(depth: Double, stencil: Int) = driver.clearDepth(this, depth, stencil)

    override fun detachColorAttachments() {
        driver.endPass()
        attachmentsChanged()
        colorAttachments.clear()
        blendModes.clear()
    }

    @Deprecated("detachColorBuffer is deprecated, use detachColorAttachments", replaceWith = ReplaceWith("detachColorAttachments"))
    override fun detachColorBuffers() = detachColorAttachments()

    override fun detachDepthBuffer() {
        driver.endPass()
        depthBuffer = null
    }

    override fun destroy() {
        driver.endPass()
        if (ownsDepthBuffer) depthBuffer?.destroy()
        depthBuffer = null
        for (attachment in colorAttachments) {
            if (attachment is ColorBufferAttachment && attachment.ownedByRenderTarget) attachment.colorBuffer.destroy()
        }
        attachmentsChanged()
        colorAttachments.clear()
        session?.untrack(this)
    }

    override fun close() {
        destroy()
    }
}
