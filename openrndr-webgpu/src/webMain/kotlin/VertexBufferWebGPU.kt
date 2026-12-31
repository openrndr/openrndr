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
            GPUBufferUsage.Vertex or GPUBufferUsage.CopyDst or GPUBufferUsage.CopySrc
        )
    )
    private var destroyed = false

    override val shadow: VertexBufferShadow by lazy { VertexBufferShadowWebGPU(this) }

    override fun write(data: Float32Array<ArrayBuffer>, offsetBytes: Int, floatCount: Int) {
        if (floatCount == 0) return
        // a write to a buffer happens before the draws that are recorded but not submitted yet, which would then all
        // see the new vertices
        driver.submit()
        driver.device.queue.writeBuffer(
            buffer,
            offsetBytes.toULong(),
            org.graphiks.webgpu.ArrayBuffer.wrap(data.buffer),
            (data.byteOffset + offsetBytes).toULong(),
            (floatCount * 4).toULong()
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

    override fun shaderStorageBufferView(): ShaderStorageBuffer = unsupported("shader storage buffers")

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
