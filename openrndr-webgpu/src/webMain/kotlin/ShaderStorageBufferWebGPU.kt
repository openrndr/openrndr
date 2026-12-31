package org.openrndr.webgpu

import org.graphiks.webgpu.ArrayBuffer
import org.graphiks.webgpu.GPUBuffer
import org.graphiks.webgpu.GPUBufferUsage
import org.graphiks.webgpu.GPUMapMode
import org.graphiks.webgpu.descriptors.BufferDescriptor
import org.openrndr.draw.BufferWriter
import org.openrndr.draw.Session
import org.openrndr.draw.ShaderStorageBuffer
import org.openrndr.draw.ShaderStorageBufferShadow
import org.openrndr.draw.ShaderStorageFormat

/**
 * A buffer that shaders read and compute shaders write.
 *
 * It is written with arrays of floats or integers. What it holds can only be read with [readSuspend], the browser
 * gives the contents of a buffer through a promise.
 */
class ShaderStorageBufferWebGPU(
    private val driver: DriverWebGPU,
    override val format: ShaderStorageFormat,
    override val session: Session?
) : ShaderStorageBuffer {
    /** the size of the buffer in bytes, a multiple of 4 */
    val size = maxOf(4, (format.size + 3) / 4 * 4)

    val buffer: GPUBuffer = driver.device.createBuffer(
        BufferDescriptor(
            size.toULong(), GPUBufferUsage.Storage or GPUBufferUsage.CopyDst or GPUBufferUsage.CopySrc
        )
    )
    private var destroyed = false

    private fun write(data: ArrayBuffer, byteOffset: Int) {
        // a write happens before the draws that are recorded but not submitted yet
        driver.submit()
        driver.device.queue.writeBuffer(buffer, byteOffset.toULong(), data)
    }

    override fun write(source: FloatArray, byteOffset: Int) {
        require(byteOffset + source.size * 4 <= size) { "${source.size} floats do not fit in the buffer at $byteOffset" }
        write(ArrayBuffer.of(source), byteOffset)
    }

    override fun write(source: IntArray, byteOffset: Int) {
        require(byteOffset + source.size * 4 <= size) { "${source.size} integers do not fit in the buffer at $byteOffset" }
        write(ArrayBuffer.of(source), byteOffset)
    }

    override fun clear() = write(ArrayBuffer.of(IntArray(size / 4)), 0)

    /** Gives [read] the bytes from [byteOffset] of the buffer, once they are there. */
    private suspend fun readSuspend(byteOffset: Int, byteCount: Int, read: (ArrayBuffer) -> Unit) {
        require(byteOffset + byteCount <= size) { "$byteCount bytes are not in the buffer at $byteOffset" }
        driver.submit()
        val staging = driver.device.createBuffer(
            BufferDescriptor(byteCount.toULong(), GPUBufferUsage.CopyDst or GPUBufferUsage.MapRead)
        )
        val encoder = driver.device.createCommandEncoder()
        encoder.copyBufferToBuffer(buffer, byteOffset.toULong(), staging, 0uL, byteCount.toULong())
        driver.device.queue.submit(listOf(encoder.finish()))
        staging.mapAsync(GPUMapMode.Read).getOrThrow()
        read(staging.getMappedRange())
        staging.unmap()
        staging.close()
    }

    /** Reads floats from the buffer, from [byteOffset], and suspends until they are there. */
    suspend fun readSuspend(target: FloatArray, byteOffset: Int = 0) =
        readSuspend(byteOffset, target.size * 4) { it.toFloatArray().copyInto(target) }

    /** Reads integers from the buffer, from [byteOffset], and suspends until they are there. */
    suspend fun readSuspend(target: IntArray, byteOffset: Int = 0) =
        readSuspend(byteOffset, target.size * 4) { it.toIntArray().copyInto(target) }

    override fun read(target: FloatArray, byteOffset: Int) =
        error("a buffer can not be read without waiting with WebGPU, use readSuspend")

    override fun read(target: IntArray, byteOffset: Int) =
        error("a buffer can not be read without waiting with WebGPU, use readSuspend")

    override val shadow: ShaderStorageBufferShadow get() = unsupported("shadows of shader storage buffers")

    override fun put(elementOffset: Int, putter: BufferWriter.() -> Unit): Int =
        unsupported("writing shader storage buffers with a buffer writer, write arrays of floats or integers")

    override fun copyTo(target: ShaderStorageBuffer, sourceOffset: Int, targetOffset: Int, sizeInBytes: Int) {
        target as ShaderStorageBufferWebGPU
        driver.submit()
        val encoder = driver.device.createCommandEncoder()
        encoder.copyBufferToBuffer(
            buffer, sourceOffset.toULong(), target.buffer, targetOffset.toULong(), sizeInBytes.toULong()
        )
        driver.device.queue.submit(listOf(encoder.finish()))
    }

    override fun destroy() {
        if (!destroyed) {
            destroyed = true
            driver.submit()
            driver.forgetTextures()
            buffer.close()
        }
        session?.untrack(this)
    }

    override fun close() = destroy()
}
