@file:OptIn(ExperimentalWasmJsInterop::class)

package org.openrndr.webgpu

import js.buffer.ArrayBuffer
import js.typedarrays.Float32Array
import org.graphiks.webgpu.GPUBuffer
import org.graphiks.webgpu.GPUBufferUsage
import org.graphiks.webgpu.descriptors.BufferDescriptor
import org.openrndr.draw.BufferReader
import org.openrndr.draw.BufferWriter
import org.openrndr.draw.Session
import org.openrndr.draw.ShaderStorageBuffer
import org.openrndr.draw.VertexBuffer
import org.openrndr.draw.VertexBufferShadow
import org.openrndr.draw.VertexFormat
import org.openrndr.draw.shaderStorageFormat
import org.openrndr.utils.buffer.MPPBuffer
import org.openrndr.webgl.BufferWriterWebGL
import kotlin.js.ExperimentalWasmJsInterop

/** The vertices of a vertex buffer in memory, which is where they are written before they are uploaded. */
class VertexBufferShadowWebGPU(override val vertexBuffer: VertexBufferWebGPU) : VertexBufferShadow {
    val shadow = Float32Array<ArrayBuffer>(vertexBuffer.vertexCount * (vertexBuffer.vertexFormat.size / 4))

    override fun upload(offsetInBytes: Int, sizeInBytes: Int) {
        vertexBuffer.write(shadow, offsetInBytes, sizeInBytes / 4)
    }

    override fun download() = unsupported("reading vertex buffers back")
    override fun reader(): BufferReader = unsupported("reading vertex buffers back")
    override fun writer(): BufferWriter = BufferWriterWebGL(shadow, vertexBuffer.vertexFormat.size)

    override fun destroy() {
    }

    override fun close() {
    }
}

class VertexBufferWebGPU(
    private val driver: DriverWebGPU,
    override val vertexFormat: VertexFormat,
    override val vertexCount: Int,
    override val session: Session?
) : VertexBuffer() {

    val buffer: GPUBuffer = driver.device.createBuffer(
        BufferDescriptor(
            // a buffer can not be empty
            maxOf(4, vertexFormat.size * vertexCount).toULong(),
            // also storage: compute shaders write vertices through shaderStorageBufferView
            GPUBufferUsage.Vertex or GPUBufferUsage.Storage or GPUBufferUsage.CopyDst or GPUBufferUsage.CopySrc
        )
    )
    private var destroyed = false

    override val shadow: VertexBufferShadow by lazy { VertexBufferShadowWebGPU(this) }

    /** the submission of the driver in which a recorded draw reads the buffer */
    internal var usedEpoch = -1L

    // what was written while recorded draws read the buffer: it is in the stream of the driver, for the draws that
    // follow, and goes to the buffer itself once the recorded draws are submitted
    private var streamEpoch = -1L
    private var streamBuffer: GPUBuffer? = null
    private var streamOffset = 0
    private var streamStart = 0
    private var streamEnd = 0
    private var pendingData: Float32Array<ArrayBuffer>? = null
    private var pendingStart = 0
    private var pendingEnd = 0

    override fun write(data: Float32Array<ArrayBuffer>, offsetBytes: Int, floatCount: Int) {
        if (floatCount == 0) return
        val size = floatCount * 4
        val source = org.graphiks.webgpu.ArrayBuffer.wrap(data.buffer)
        val sourceOffset = (data.byteOffset + offsetBytes).toULong()
        if (usedEpoch != driver.epoch && pendingData == null) {
            // no recorded draw reads the buffer
            driver.device.queue.writeBuffer(buffer, offsetBytes.toULong(), source, sourceOffset, size.toULong())
            return
        }
        // a write to the buffer would happen before the recorded draws, which would then all see the new vertices
        val (chunk, offset) = driver.vertexStream.allocate(size, 4, minimumOffset = offsetBytes)
        driver.device.queue.writeBuffer(chunk.buffer, offset.toULong(), source, sourceOffset, size.toULong())
        streamEpoch = driver.epoch
        streamBuffer = chunk.buffer
        streamOffset = offset
        streamStart = offsetBytes
        streamEnd = offsetBytes + size
        if (pendingData == null) {
            pendingStart = offsetBytes
            pendingEnd = offsetBytes + size
            driver.pendingVertexBuffers.add(this)
        } else {
            require(pendingData === data) { "a vertex buffer is written from one array" }
            pendingStart = minOf(pendingStart, offsetBytes)
            pendingEnd = maxOf(pendingEnd, offsetBytes + size)
        }
        pendingData = data
    }

    /**
     * Where a draw reads the bytes from [start] to [end] of the buffer.
     *
     * @return the buffer to bind and the offset of the first byte of this buffer in it, null when the bytes are not
     * all in one place before the recorded draws are submitted
     */
    internal fun source(start: Int, end: Int): Pair<GPUBuffer, Int>? = when {
        pendingData == null -> buffer to 0
        streamEpoch == driver.epoch && start >= streamStart && end <= streamEnd -> streamBuffer!! to streamOffset - streamStart
        else -> null
    }

    /** Called by the driver after it submitted the recorded draws: writes what was streamed to the buffer itself. */
    internal fun flush() {
        val data = pendingData ?: return
        pendingData = null
        if (destroyed) return
        driver.device.queue.writeBuffer(
            buffer,
            pendingStart.toULong(),
            org.graphiks.webgpu.ArrayBuffer.wrap(data.buffer),
            (data.byteOffset + pendingStart).toULong(),
            (pendingEnd - pendingStart).toULong()
        )
    }

    override fun write(data: FloatArray, offsetBytes: Int, floatCount: Int) {
        if (floatCount == 0) return
        driver.submit()
        driver.device.queue.writeBuffer(
            buffer,
            offsetBytes.toULong(),
            org.graphiks.webgpu.ArrayBuffer.of(data.copyOfRange(offsetBytes / 4, offsetBytes / 4 + floatCount))
        )
    }

    override fun write(source: MPPBuffer, targetByteOffset: Int, sourceByteOffset: Int, byteLength: Int) =
        unsupported("writing a buffer to a vertex buffer")

    private var view: ShaderStorageBufferWebGPU? = null

    /**
     * A shader storage buffer of the vertices, which shares the buffer: what a compute shader writes to it is what
     * the next draw reads. The vertices in memory, the shadow, do not follow what is computed.
     */
    override fun shaderStorageBufferView(): ShaderStorageBuffer = view ?: ShaderStorageBufferWebGPU(
        driver, vertexFormat.shaderStorageFormat(vertexCount), session, buffer
    ).also {
        it.owner = this
        view = it
    }

    /** is a part of the vertices only in the vertex stream of the driver yet? */
    internal val hasPending: Boolean get() = pendingData != null

    override fun copyTo(target: VertexBuffer, sourceOffset: Int, targetOffset: Int, sizeInBytes: Int) =
        unsupported("copying vertex buffers")

    override fun destroy() {
        if (!destroyed) {
            destroyed = true
            driver.submit()
            buffer.close()
        }
        session?.untrack(this)
    }

    override fun close() {
        destroy()
    }
}
