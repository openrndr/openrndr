package org.openrndr.webgpu

import org.openrndr.Program
import org.openrndr.color.ColorRGBa
import org.openrndr.draw.*

/**
 * The canvas of a program as a render target.
 *
 * It is the only render target of the WebGPU driver so far, and it has no depth or stencil buffer.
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

    override fun bind() {
        driver.targets.addLast(this)
    }

    override fun unbind() {
        driver.targets.removeLast()
    }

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
