package org.openrndr.webgpu

import org.graphiks.webgpu.ArrayBuffer
import org.graphiks.webgpu.GPUBuffer
import org.graphiks.webgpu.GPUBufferUsage
import org.graphiks.webgpu.descriptors.BufferDescriptor
import org.openrndr.draw.IndexBuffer
import org.openrndr.draw.IndexType
import org.openrndr.draw.BufferPrimitiveType
import org.openrndr.draw.Session
import org.openrndr.draw.shaderStorageFormat

/**
 * An index buffer of 32 bit indices.
 *
 * As with vertex buffers, what is written while recorded draws read the buffer goes to a stream of the driver first.
 */
class IndexBufferWebGPU(
    private val driver: DriverWebGPU,
    override val indexCount: Int,
    override val type: IndexType,
    override val session: Session?
) : IndexBuffer {
    // Indices are written as integers of 32 bits whatever the type is, see [write], and are kept that way: an index
    // buffer of 16 bit indices takes twice the memory it would in OpenGL.

    val buffer: GPUBuffer = driver.device.createBuffer(
        BufferDescriptor(
            maxOf(4, indexCount * 4).toULong(),
            // also storage: shaders read and compute shaders write the indices through shaderStorageBufferView
            GPUBufferUsage.Index or GPUBufferUsage.Storage or GPUBufferUsage.CopyDst or GPUBufferUsage.CopySrc
        )
    )
    private var destroyed = false

    /** the submission of the driver in which a recorded draw reads the buffer */
    internal var usedEpoch = -1L

    /** one more than the highest index that was written, which bounds the vertices that draws read */
    internal val vertexCount: Int
        // a shader can have written any index once it has a view of the buffer
        get() = if (view != null) Int.MAX_VALUE else highest + 1

    private var highest = -1

    private var view: ShaderStorageBufferWebGPU? = null

    /**
     * A shader storage buffer of the indices, which shares the buffer: a shader reads them as an array of `uint`, and
     * what a compute shader writes to it is what the next draw reads.
     */
    fun shaderStorageBufferView(): ShaderStorageBufferWebGPU = view ?: ShaderStorageBufferWebGPU(
        driver, shaderStorageFormat { primitive("indices", BufferPrimitiveType.UINT32, indexCount) }, session, buffer
    ).also {
        it.indexOwner = this
        view = it
    }

    /** Reads indices from the buffer, from the index [first], and suspends until they are there. */
    suspend fun readSuspend(target: IntArray, first: Int = 0) = shaderStorageBufferView().readSuspend(target, first * 4)

    /** is a part of the indices only in the index stream of the driver yet? */
    internal val hasPending: Boolean get() = pending != null

    private var streamEpoch = -1L
    private var streamBuffer: GPUBuffer? = null
    private var streamOffset = 0
    private var streamCount = 0
    private var pending: IntArray? = null

    /** Writes the first [count] of [indices] to the start of the buffer. */
    fun write(indices: IntArray, count: Int) {
        require(count <= indexCount) { "$count indices do not fit in an index buffer of $indexCount" }
        if (count == 0 || destroyed) return
        val copy = indices.copyOf(count)
        highest = copy.maxOrNull() ?: -1
        val data = ArrayBuffer.of(copy)
        if (usedEpoch != driver.epoch && pending == null) {
            driver.device.queue.writeBuffer(buffer, 0uL, data)
            return
        }
        val (chunk, offset) = driver.indexStream.allocate(count * 4, 4)
        driver.device.queue.writeBuffer(chunk.buffer, offset.toULong(), data)
        streamEpoch = driver.epoch
        streamBuffer = chunk.buffer
        streamOffset = offset
        streamCount = count
        if (pending == null) driver.pendingIndexBuffers.add(this)
        pending = copy
    }

    /**
     * Where a draw reads [count] indices from [first].
     *
     * @return the buffer to bind and the offset of the first index of this buffer in it, null when the indices are
     * not there before the recorded draws are submitted
     */
    internal fun source(first: Int, count: Int): Pair<GPUBuffer, Int>? = when {
        pending == null -> buffer to 0
        streamEpoch == driver.epoch && first + count <= streamCount -> streamBuffer!! to streamOffset
        else -> null
    }

    /** Called by the driver after it submitted the recorded draws: writes what was streamed to the buffer itself. */
    internal fun flush() {
        val indices = pending ?: return
        pending = null
        if (!destroyed) driver.device.queue.writeBuffer(buffer, 0uL, ArrayBuffer.of(indices))
    }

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
