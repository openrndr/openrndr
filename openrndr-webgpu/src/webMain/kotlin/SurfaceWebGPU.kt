package org.openrndr.webgpu

import org.graphiks.webgpu.ArrayBuffer
import org.graphiks.webgpu.GPUAdapter
import org.graphiks.webgpu.GPUBufferUsage
import org.graphiks.webgpu.GPUDevice
import org.graphiks.webgpu.GPUFeatureName
import org.graphiks.webgpu.GPULoadOp
import org.graphiks.webgpu.GPUMapMode
import org.graphiks.webgpu.GPURenderPassEncoder
import org.graphiks.webgpu.GPURenderPipeline
import org.graphiks.webgpu.GPUStoreOp
import org.graphiks.webgpu.GPUTexture
import org.graphiks.webgpu.GPUTextureFormat
import org.graphiks.webgpu.GPUTextureUsage
import org.graphiks.webgpu.GPUVertexFormat
import org.graphiks.webgpu.browser.CanvasSurface
import org.graphiks.webgpu.browser.SurfaceConfiguration
import org.graphiks.webgpu.browser.getCanvasSurface
import org.graphiks.webgpu.browser.requestAdapter
import org.graphiks.webgpu.descriptors.BufferDescriptor
import org.graphiks.webgpu.descriptors.Color
import org.graphiks.webgpu.descriptors.ColorTargetState
import org.graphiks.webgpu.descriptors.DeviceDescriptor
import org.graphiks.webgpu.descriptors.Extent3D
import org.graphiks.webgpu.descriptors.FragmentState
import org.graphiks.webgpu.descriptors.RenderPassColorAttachment
import org.graphiks.webgpu.descriptors.RenderPassDescriptor
import org.graphiks.webgpu.descriptors.RenderPipelineDescriptor
import org.graphiks.webgpu.descriptors.ShaderModuleDescriptor
import org.graphiks.webgpu.descriptors.TexelCopyBufferInfo
import org.graphiks.webgpu.descriptors.TextureDescriptor
import org.graphiks.webgpu.descriptors.TextureViewDescriptor
import org.graphiks.webgpu.descriptors.TexelCopyTextureInfo
import org.graphiks.webgpu.descriptors.VertexAttribute
import org.graphiks.webgpu.descriptors.VertexBufferLayout
import org.graphiks.webgpu.descriptors.VertexState
import org.openrndr.color.ColorRGBa
import org.openrndr.shape.Rectangle
import web.html.HTMLCanvasElement
import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.unsafeCast

private const val rectangleShader = """
struct VertexOutput {
    @builtin(position) position: vec4f,
    @location(0) color: vec4f,
}

@vertex
fn vertexMain(@location(0) position: vec2f, @location(1) color: vec4f) -> VertexOutput {
    var output: VertexOutput;
    output.position = vec4f(position, 0.0, 1.0);
    output.color = color;
    return output;
}

@fragment
fn fragmentMain(input: VertexOutput) -> @location(0) vec4f {
    return input.color;
}
"""

/** The number of floats of a vertex: a position of two and a color of four. */
private const val vertexFloats = 6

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

/**
 * A canvas that is drawn with WebGPU.
 *
 * This is the start of a WebGPU backend: it holds the device and the configured canvas, and draws filled rectangles
 * with one shader that is written in WGSL. It is not a [org.openrndr.internal.Driver] yet.
 */
@OptIn(ExperimentalWasmJsInterop::class)
class SurfaceWebGPU private constructor(
    val canvas: HTMLCanvasElement,
    val adapter: GPUAdapter,
    val device: GPUDevice,
    val surface: CanvasSurface,
    val format: GPUTextureFormat,
    /** the optional features of WebGPU that the device has */
    val features: Set<GPUFeatureName> = emptySet()
) : AutoCloseable {

    private val shaderModule = device.createShaderModule(ShaderModuleDescriptor(rectangleShader))

    private val pipeline: GPURenderPipeline = device.createRenderPipeline(
        RenderPipelineDescriptor(
            vertex = VertexState(
                module = shaderModule,
                entryPoint = "vertexMain",
                buffers = listOf(
                    VertexBufferLayout(
                        arrayStride = (vertexFloats * 4).toULong(),
                        attributes = listOf(
                            VertexAttribute(GPUVertexFormat.Float32x2, 0uL, 0u),
                            VertexAttribute(GPUVertexFormat.Float32x4, 8uL, 1u)
                        )
                    )
                )
            ),
            fragment = FragmentState(
                targets = listOf(ColorTargetState(format)),
                module = shaderModule,
                entryPoint = "fragmentMain"
            )
        )
    )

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
                usage = GPUTextureUsage.RenderAttachment or GPUTextureUsage.CopySrc,
                viewFormats = listOf(format)
            )
        ).also { offscreenTexture = it }
    }

    /**
     * Clears the canvas with [clearColor] and draws [rectangles] over it, in pixels with the origin in the top-left
     * corner.
     */
    fun draw(clearColor: ColorRGBa, rectangles: List<Pair<Rectangle, ColorRGBa>> = emptyList()) {
        val vertices = FloatArray(rectangles.size * 6 * vertexFloats)
        var offset = 0
        for ((rectangle, color) in rectangles) {
            val x0 = (rectangle.x / width * 2.0 - 1.0).toFloat()
            val x1 = ((rectangle.x + rectangle.width) / width * 2.0 - 1.0).toFloat()
            val y0 = (1.0 - rectangle.y / height * 2.0).toFloat()
            val y1 = (1.0 - (rectangle.y + rectangle.height) / height * 2.0).toFloat()
            val srgb = color.toSRGB()
            for ((x, y) in listOf(x0 to y0, x0 to y1, x1 to y0, x1 to y0, x0 to y1, x1 to y1)) {
                vertices[offset++] = x
                vertices[offset++] = y
                vertices[offset++] = srgb.r.toFloat()
                vertices[offset++] = srgb.g.toFloat()
                vertices[offset++] = srgb.b.toFloat()
                vertices[offset++] = srgb.alpha.toFloat()
            }
        }
        val vertexBuffer = if (vertices.isNotEmpty()) {
            device.createBuffer(
                BufferDescriptor((vertices.size * 4).toULong(), GPUBufferUsage.Vertex or GPUBufferUsage.CopyDst)
            ).also { device.queue.writeBuffer(it, 0uL, ArrayBuffer.of(vertices)) }
        } else null

        pass(clearColor) { pass ->
            if (vertexBuffer != null) {
                pass.setPipeline(pipeline)
                pass.setVertexBuffer(0u, vertexBuffer)
                pass.draw((rectangles.size * 6).toUInt())
            }
        }
        // the submitted commands keep the contents of the buffer alive
        vertexBuffer?.close()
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
        pipeline.close()
        shaderModule.close()
        surface.close()
        device.close()
        adapter.close()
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
         * Requests a WebGPU device and configures [canvas] for it.
         *
         * @throws IllegalStateException when the browser has no WebGPU, or no adapter or device for it
         */
        suspend fun create(canvas: HTMLCanvasElement): SurfaceWebGPU {
            val adapter = requestAdapter().getOrThrow()
            // float textures with 32 bits can only be filtered and blended with these
            val features = listOf(GPUFeatureName.Float32Filterable, GPUFeatureName.Float32Blendable)
                .filter { it in adapter.features }
            val device = adapter.requestDevice(DeviceDescriptor(requiredFeatures = features)).getOrThrow()
            val surface = canvas.unsafeCast<org.graphiks.webgpu.browser.HTMLCanvasElement>().getCanvasSurface()
            val format = surface.preferredCanvasFormat ?: GPUTextureFormat.BGRA8Unorm
            surface.configure(
                SurfaceConfiguration(
                    device = device,
                    format = format,
                    // the driver draws linear colors into a view that encodes them as sRGB
                    viewFormats = setOf(srgbFormat(format)),
                    // copy source, to read the pixels of the canvas
                    usage = GPUTextureUsage.RenderAttachment or GPUTextureUsage.CopySrc
                )
            )
            return SurfaceWebGPU(canvas, adapter, device, surface, format, features.toSet())
        }
    }
}
