package org.openrndr.webgpu

import org.graphiks.webgpu.GPUTexture
import org.graphiks.webgpu.GPUTextureFormat
import org.graphiks.webgpu.GPUTextureUsage
import org.graphiks.webgpu.GPUTextureView
import org.graphiks.webgpu.descriptors.Extent3D
import org.graphiks.webgpu.descriptors.TexelCopyTextureInfo
import org.graphiks.webgpu.descriptors.TextureDescriptor
import org.openrndr.draw.BufferMultisample
import org.openrndr.draw.DepthBuffer
import org.openrndr.draw.DepthFormat
import org.openrndr.draw.Session

/** A depth buffer, with a stencil buffer when its format has one, as a texture of WebGPU. */
class DepthBufferWebGPU(
    private val driver: DriverWebGPU,
    override val width: Int,
    override val height: Int,
    override val format: DepthFormat,
    override val session: Session?,
    override val multisample: BufferMultisample = BufferMultisample.Disabled
) : DepthBuffer {

    /** the number of samples of a pixel: WebGPU has 1 and 4 */
    val sampleCount: Int = if (multisample is BufferMultisample.SampleCount) 4 else 1

    val textureFormat: GPUTextureFormat = when (format) {
        DepthFormat.DEPTH16 -> GPUTextureFormat.Depth16Unorm
        DepthFormat.DEPTH24 -> GPUTextureFormat.Depth24Plus
        DepthFormat.DEPTH32F -> GPUTextureFormat.Depth32Float
        DepthFormat.DEPTH24_STENCIL8, DepthFormat.DEPTH_STENCIL -> GPUTextureFormat.Depth24PlusStencil8
        else -> unsupported("depth buffers of format $format")
    }

    val texture: GPUTexture = driver.device.createTexture(
        TextureDescriptor(
            Extent3D(width.toUInt(), height.toUInt()), textureFormat,
            // a depth buffer without samples can be copied
            if (sampleCount > 1) GPUTextureUsage.RenderAttachment else
                GPUTextureUsage.RenderAttachment or GPUTextureUsage.CopySrc or GPUTextureUsage.CopyDst,
            sampleCount = sampleCount.toUInt()
        )
    )
    val view: GPUTextureView = texture.createView()

    // WebGPU resolves color only, the depth of a multisampled render target stays where it is
    override fun resolveTo(target: DepthBuffer) {
    }

    /** Copies depth and stencil to [target], which has the same size and format. Not for multisampled buffers. */
    override fun copyTo(target: DepthBuffer) {
        target as DepthBufferWebGPU
        require(sampleCount == 1 && target.sampleCount == 1) { "multisampled depth buffers can not be copied" }
        require(target.width == width && target.height == height && target.textureFormat == textureFormat) {
            "a depth buffer is copied to one of the same size and format"
        }
        driver.submit()
        val encoder = driver.device.createCommandEncoder()
        encoder.copyTextureToTexture(
            TexelCopyTextureInfo(texture), TexelCopyTextureInfo(target.texture), Extent3D(width.toUInt(), height.toUInt())
        )
        driver.device.queue.submit(listOf(encoder.finish()))
    }

    private var destroyed = false
    override fun destroy() {
        if (!destroyed) {
            destroyed = true
            driver.submit()
            view.close()
            texture.close()
        }
        session?.untrack(this)
    }

    override fun close() {
        destroy()
    }
}
