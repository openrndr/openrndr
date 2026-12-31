package org.openrndr.webgpu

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
    override val multisample: BufferMultisample = BufferMultisample.Disabled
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

    override fun clearColor(index: Int, color: ColorRGBa) = driver.clear(color)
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
 * A render target that draws on color buffers.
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

    /** the color buffers that are drawn on, with their levels */
    internal val colorBuffers: List<Pair<ColorBufferWebGPU, Int>>
        get() = colorAttachments.map {
            it as ColorBufferAttachment
            it.colorBuffer as ColorBufferWebGPU to it.level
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
    override fun attach(arrayTexture: ArrayTexture, layer: Int, level: Int, name: String?) = unsupported("array textures")
    override fun attach(arrayCubemap: ArrayCubemap, side: CubemapSide, layer: Int, level: Int, name: String?) =
        unsupported("array cubemaps")

    override fun attach(cubemap: Cubemap, side: CubemapSide, level: Int, name: String?) = unsupported("cubemaps")
    override fun attach(volumeTexture: VolumeTexture, layer: Int, level: Int, name: String?) =
        unsupported("volume textures")

    override fun attachLayered(arrayTexture: ArrayTexture, level: Int, name: String?) = unsupported("array textures")
    override fun attachLayered(arrayCubemap: ArrayCubemap, level: Int, name: String?) = unsupported("array cubemaps")
    override fun attachLayered(cubemap: Cubemap, level: Int, name: String?) = unsupported("cubemaps")
    override fun attachLayered(volumeTexture: VolumeTexture, level: Int, name: String?) =
        unsupported("volume textures")

    override fun colorBuffer(index: Int): ColorBuffer =
        colorAttachments.filterIsInstance<ColorBufferAttachment>()[index].colorBuffer

    override fun clearColor(index: Int, color: ColorRGBa) {
        driver.endPass()
        val (colorBuffer, level) = colorBuffers[index]
        colorBuffer.fill(color, level)
    }

    override fun clearDepth(depth: Double, stencil: Int) = driver.clearDepth(this, depth, stencil)

    override fun detachColorAttachments() {
        driver.endPass()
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
        colorAttachments.clear()
        session?.untrack(this)
    }

    override fun close() {
        destroy()
    }
}
