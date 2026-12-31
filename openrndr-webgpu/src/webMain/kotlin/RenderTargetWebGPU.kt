package org.openrndr.webgpu

import org.openrndr.Program
import org.openrndr.color.ColorRGBa
import org.openrndr.draw.*

/**
 * The canvas of a program as a render target.
 *
 * It has no depth or stencil buffer yet.
 */
class ProgramRenderTargetWebGPU(private val driver: DriverWebGPU, override val program: Program) : ProgramRenderTarget {
    override val session: Session? = Session.root
    override val width: Int get() = program.window.size.x.toInt()
    override val height: Int get() = program.window.size.y.toInt()
    override val contentScale: Double get() = program.window.contentScale
    override val multisample: BufferMultisample = BufferMultisample.Disabled
    override val colorAttachments: List<ColorAttachment> = emptyList()
    override val blendModes: MutableList<BlendMode> = mutableListOf(BlendMode.OVER)
    override val depthBuffer: DepthBuffer? = null
    override val hasColorAttachments = true
    override val hasDepthBuffer = false
    override val hasStencilBuffer = false

    override fun setBlendMode(index: Int, blendMode: BlendMode) {
        blendModes[index] = blendMode
    }

    override fun bind() = driver.bind(this)
    override fun unbind() = driver.unbind(this)

    override fun clearColor(index: Int, color: ColorRGBa) = driver.clear(color)

    override fun clearDepth(depth: Double, stencil: Int) {
    }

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
 * What is drawn has its bottom row in the first row of the color buffers, as in OpenGL. Depth buffers are not
 * supported yet.
 */
class RenderTargetWebGPU(
    private val driver: DriverWebGPU,
    override val width: Int,
    override val height: Int,
    override val contentScale: Double,
    override val session: Session?
) : RenderTarget {
    override val multisample: BufferMultisample = BufferMultisample.Disabled
    override val colorAttachments: MutableList<ColorAttachment> = mutableListOf()
    override val blendModes: MutableList<BlendMode> = mutableListOf()
    override val depthBuffer: DepthBuffer? = null
    override val hasColorAttachments: Boolean get() = colorAttachments.isNotEmpty()
    override val hasDepthBuffer = false
    override val hasStencilBuffer = false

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
        // the recorded draws are for the attachments as they were
        driver.endPass()
        colorAttachments.add(ColorBufferAttachment(colorAttachments.size, name, colorBuffer, level, ownedByRenderTarget))
        blendModes.add(BlendMode.OVER)
    }

    override fun attach(depthBuffer: DepthBuffer, ownedByRenderTarget: Boolean) = unsupported("depth buffers")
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

    override fun clearDepth(depth: Double, stencil: Int) {
    }

    override fun detachColorAttachments() {
        driver.endPass()
        colorAttachments.clear()
        blendModes.clear()
    }

    @Deprecated("detachColorBuffer is deprecated, use detachColorAttachments", replaceWith = ReplaceWith("detachColorAttachments"))
    override fun detachColorBuffers() = detachColorAttachments()

    override fun detachDepthBuffer() {
    }

    override fun destroy() {
        driver.endPass()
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
