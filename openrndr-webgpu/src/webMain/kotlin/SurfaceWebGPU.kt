package org.openrndr.webgpu

import io.github.oshai.kotlinlogging.KotlinLogging
import org.graphiks.webgpu.GPUAdapter
import org.graphiks.webgpu.GPUBufferUsage
import org.graphiks.webgpu.browser.GPUCanvasAlphaMode
import org.graphiks.webgpu.GPUDevice
import org.graphiks.webgpu.GPUFeatureName
import org.graphiks.webgpu.GPULoadOp
import org.graphiks.webgpu.GPUMapMode
import org.graphiks.webgpu.GPURenderPassEncoder
import org.graphiks.webgpu.GPUStoreOp
import org.graphiks.webgpu.GPUTexture
import org.graphiks.webgpu.GPUTextureFormat
import org.graphiks.webgpu.GPUTextureUsage
import org.graphiks.webgpu.browser.CanvasSurface
import org.graphiks.webgpu.browser.SurfaceConfiguration
import org.graphiks.webgpu.browser.getCanvasSurface
import org.graphiks.webgpu.browser.requestAdapter
import org.graphiks.webgpu.descriptors.BufferDescriptor
import org.graphiks.webgpu.descriptors.Color
import org.graphiks.webgpu.descriptors.DeviceDescriptor
import org.graphiks.webgpu.descriptors.Extent3D
import org.graphiks.webgpu.descriptors.RenderPassColorAttachment
import org.graphiks.webgpu.descriptors.RenderPassDescriptor
import org.graphiks.webgpu.descriptors.TexelCopyBufferInfo
import org.graphiks.webgpu.descriptors.TextureDescriptor
import org.graphiks.webgpu.descriptors.TextureViewDescriptor
import org.graphiks.webgpu.descriptors.TexelCopyTextureInfo
import org.openrndr.color.ColorRGBa
import web.html.HTMLCanvasElement
import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.unsafeCast

/**
 * The pixels of a canvas as they are read back from the GPU.
 *
 * @property data four bytes per pixel, in rows from the top of the canvas
 * @property bgra the bytes of a pixel are in the order blue, green, red, alpha instead of red, green, blue, alpha
 */
class PixelsWebGPU(val width: Int, val height: Int, val data: ByteArray, val bgra: Boolean) {
    /** The color of the pixel at ([x], [y]), with the origin in the top-left corner. */
    fun color(x: Int, y: Int): ColorRGBa {
        val offset = (y * width + x) * 4
        fun channel(index: Int) = (data[offset + index].toInt() and 0xff) / 255.0
        return if (bgra) {
            ColorRGBa(channel(2), channel(1), channel(0), channel(3))
        } else {
            ColorRGBa(channel(0), channel(1), channel(2), channel(3))
        }
    }
}

private val logger = KotlinLogging.logger { }

/**
 * What a device rejected. WebGPU does not fail the call that asks for something invalid: it reports the error to the
 * device a moment later, and what was asked for is not drawn or made. The errors are logged, each message once, and
 * kept here.
 */
class ErrorsWebGPU {
    private val seen = mutableSetOf<String>()

    /** the errors that were reported and not [taken][take] yet */
    private val pending = mutableListOf<String>()

    internal fun report(message: String) {
        pending.add(message)
        if (seen.size < 50 && seen.add(message)) {
            logger.error { "WebGPU rejected something that was asked of it: $message" }
        }
    }

    /** The errors that were reported since the last time, which are then forgotten. */
    fun take(): List<String> = pending.toList().also { pending.clear() }
}

/**
 * A canvas that is drawn on with WebGPU: the device and the configured canvas, the texture of a frame and the pixels
 * that were drawn. [DriverWebGPU] draws on it.
 */
@OptIn(ExperimentalWasmJsInterop::class)
class SurfaceWebGPU private constructor(
    val canvas: HTMLCanvasElement,
    val adapter: GPUAdapter,
    val device: GPUDevice,
    val surface: CanvasSurface,
    val format: GPUTextureFormat,
    /** the optional features of WebGPU that the device has */
    val features: Set<GPUFeatureName> = emptySet(),
    /** what the device rejected */
    val errors: ErrorsWebGPU = ErrorsWebGPU(),
    /** counts the surfaces of the device */
    private val users: Users = Users()
) : AutoCloseable {
    internal class Users {
        var count = 0
    }

    init {
        users.count++
    }

    private var closed = false

    val width: Int get() = canvas.width
    val height: Int get() = canvas.height

    /** drawn on in place of the canvas, see [offscreen] */
    private var offscreenTexture: GPUTexture? = null
    private val drawsOffscreen = offscreen

    /**
     * The texture that is drawn on for the frame: that of the canvas, or one of the size of the canvas when the
     * surface was created with [offscreen] set.
     */
    fun currentTexture(): GPUTexture {
        if (!drawsOffscreen) return surface.getCurrentTexture().texture
        offscreenTexture?.let {
            if (it.width.toInt() == width && it.height.toInt() == height) return it
            it.close()
        }
        // in the sRGB format itself: the software adapter does not encode what is drawn through an sRGB view of a
        // texture of the other format
        return device.createTexture(
            TextureDescriptor(
                size = Extent3D(width.toUInt(), height.toUInt()),
                format = srgbFormat,
                usage = GPUTextureUsage.RenderAttachment or GPUTextureUsage.CopySrc or GPUTextureUsage.CopyDst,
                viewFormats = listOf(format)
            )
        ).also { offscreenTexture = it }
    }

    /** Clears the canvas with [clearColor] and submits what [draw] puts in a render pass on it. */
    fun pass(clearColor: ColorRGBa, draw: (GPURenderPassEncoder) -> Unit) {
        val clear = clearColor.toSRGB()
        // the colors of this pass are sRGB already
        val view = currentTexture().createView(TextureViewDescriptor(format = format))
        val encoder = device.createCommandEncoder()
        val pass = encoder.beginRenderPass(
            RenderPassDescriptor(
                colorAttachments = listOf(
                    RenderPassColorAttachment(
                        view = view,
                        loadOp = GPULoadOp.Clear,
                        storeOp = GPUStoreOp.Store,
                        clearValue = Color(clear.r, clear.g, clear.b, clear.alpha)
                    )
                )
            )
        )
        draw(pass)
        pass.end()
        device.queue.submit(listOf(encoder.finish()))
        view.close()
    }

    /**
     * Reads the pixels of the canvas.
     *
     * The texture of a canvas only lives until the browser presents it, so this has to be called right after [draw],
     * without suspending in between.
     */
    suspend fun readPixels(): PixelsWebGPU {
        val width = width
        val height = height
        // the rows of a copy from a texture to a buffer are aligned to 256 bytes
        val bytesPerRow = (width * 4 + 255) / 256 * 256
        val buffer = device.createBuffer(
            BufferDescriptor((bytesPerRow * height).toULong(), GPUBufferUsage.CopyDst or GPUBufferUsage.MapRead)
        )
        val encoder = device.createCommandEncoder()
        encoder.copyTextureToBuffer(
            TexelCopyTextureInfo(currentTexture()),
            TexelCopyBufferInfo(buffer, bytesPerRow = bytesPerRow.toUInt(), rowsPerImage = height.toUInt()),
            Extent3D(width.toUInt(), height.toUInt())
        )
        device.queue.submit(listOf(encoder.finish()))

        buffer.mapAsync(GPUMapMode.Read).getOrThrow()
        val padded = buffer.getMappedRange().toByteArray()
        buffer.unmap()
        buffer.close()

        val data = ByteArray(width * height * 4)
        for (y in 0 until height) {
            padded.copyInto(data, y * width * 4, y * bytesPerRow, y * bytesPerRow + width * 4)
        }
        return PixelsWebGPU(width, height, data, format == GPUTextureFormat.BGRA8Unorm)
    }

    override fun close() {
        offscreenTexture?.close()
        if (closed) return
        closed = true
        surface.close()
        // the device is given up with its last surface
        if (--users.count == 0) {
            device.close()
            adapter.close()
        }
    }

    /** the format of the views of the canvas that take linear colors and store them as sRGB */
    val srgbFormat: GPUTextureFormat get() = srgbFormat(format)

    companion object {
        /**
         * Set to draw on a texture instead of on the canvas, for surfaces that are created afterwards. Nothing is
         * shown then, [readPixels] reads what is drawn.
         *
         * This is for browsers that lose the device when a canvas is presented, as headless Chrome on Linux does with
         * the software adapter of WebGPU.
         */
        var offscreen = false

        private fun srgbFormat(format: GPUTextureFormat) = when (format) {
            GPUTextureFormat.BGRA8Unorm -> GPUTextureFormat.BGRA8UnormSrgb
            GPUTextureFormat.RGBA8Unorm -> GPUTextureFormat.RGBA8UnormSrgb
            else -> format
        }

        /**
         * Configures [canvas] for the device of [other], so that one driver can draw on both.
         */
        fun create(canvas: HTMLCanvasElement, other: SurfaceWebGPU): SurfaceWebGPU {
            val surface = canvas.unsafeCast<org.graphiks.webgpu.browser.HTMLCanvasElement>().getCanvasSurface()
            configure(surface, other.device, other.format)
            return SurfaceWebGPU(
                canvas, other.adapter, other.device, surface, other.format, other.features, other.errors, other.users
            )
        }

        private fun configure(surface: CanvasSurface, device: GPUDevice, format: GPUTextureFormat) {
            surface.configure(
                SurfaceConfiguration(
                    device = device,
                    format = format,
                    // the driver draws linear colors into a view that encodes them as sRGB
                    viewFormats = setOf(srgbFormat(format)),
                    // copy source, to read the pixels of the canvas, and destination: a canvas without samples is
                    // drawn on a buffer that keeps what was drawn, which is copied to the canvas
                    usage = GPUTextureUsage.RenderAttachment or GPUTextureUsage.CopySrc or GPUTextureUsage.CopyDst,
                    // as the canvas of WebGL: where a program leaves the canvas partly transparent the page shows
                    // through, the colors of openrndr are multiplied with their alpha
                    alphaMode = GPUCanvasAlphaMode.Premultiplied
                )
            )
        }

        /**
         * Requests a WebGPU device and configures [canvas] for it.
         *
         * @throws IllegalStateException when the browser has no WebGPU, or no adapter or device for it
         */
        suspend fun create(canvas: HTMLCanvasElement): SurfaceWebGPU {
            val adapter = requestAdapter().getOrThrow()
            // float textures with 32 bits can only be filtered and blended with these
            // and draw commands start at another instance than the first one with this
            val features = listOf(
                GPUFeatureName.Float32Filterable, GPUFeatureName.Float32Blendable, GPUFeatureName.IndirectFirstInstance
            )
                .filter { it in adapter.features }
            // WebGPU reports what it rejects to the device, not to the call that asked for it
            val errors = ErrorsWebGPU()
            val device = adapter.requestDevice(
                DeviceDescriptor(requiredFeatures = features, onUncapturedError = { errors.report(it.message) })
            ).getOrThrow()
            val surface = canvas.unsafeCast<org.graphiks.webgpu.browser.HTMLCanvasElement>().getCanvasSurface()
            val format = surface.preferredCanvasFormat ?: GPUTextureFormat.BGRA8Unorm
            configure(surface, device, format)
            return SurfaceWebGPU(canvas, adapter, device, surface, format, features.toSet(), errors)
        }
    }
}
