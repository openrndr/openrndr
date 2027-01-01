package org.openrndr.webgpu

import js.typedarrays.Uint8Array
import org.graphiks.webgpu.GPUBuffer
import org.graphiks.webgpu.GPUBufferUsage
import org.graphiks.webgpu.GPUDevice
import org.graphiks.webgpu.descriptors.BufferDescriptor

/**
 * Memory for what the draws of one submission read: every draw gets a part of its own, so that what is written for
 * one draw does not change what the draws before it read. All of it is given out again after [reset].
 *
 * @param usage what the buffers are used for, besides being written
 * @param chunkSize the size of the buffers the memory is made of
 */
internal class StreamWebGPU(private val device: GPUDevice, private val usage: GPUBufferUsage, private val chunkSize: Int) {
    /** a buffer of the stream, [id] tells it apart from the others */
    class Chunk(val buffer: GPUBuffer, val size: Int, val id: Int) {
        /** what was [staged] for the buffer and is not written to it yet, and the bytes of it that were staged */
        internal var staged: Uint8Array<js.buffer.ArrayBuffer>? = null
        internal var stagedStart = Int.MAX_VALUE
        internal var stagedEnd = 0
    }

    /** the chunks that have staged bytes */
    private val stagedChunks = mutableListOf<Chunk>()

    /**
     * Keeps [bytes] to be written at [offset] of [chunk] with the next [upload], instead of writing them now: what
     * many draws need is then written in one call.
     */
    fun stage(chunk: Chunk, offset: Int, bytes: Uint8Array<js.buffer.ArrayBuffer>) {
        val staged = chunk.staged ?: Uint8Array<js.buffer.ArrayBuffer>(js.buffer.ArrayBuffer(chunk.size)).also { chunk.staged = it }
        staged.set(bytes, offset)
        if (chunk.stagedEnd == 0) stagedChunks.add(chunk)
        chunk.stagedStart = minOf(chunk.stagedStart, offset)
        chunk.stagedEnd = maxOf(chunk.stagedEnd, offset + bytes.length)
    }

    /** Writes what was staged to the buffers. Called before what reads it is submitted. */
    fun upload() {
        for (chunk in stagedChunks) {
            val staged = chunk.staged ?: continue
            // in multiples of 4 bytes
            val start = chunk.stagedStart / 4 * 4
            val end = minOf(chunk.size, (chunk.stagedEnd + 3) / 4 * 4)
            device.queue.writeBuffer(
                chunk.buffer, start.toULong(), org.graphiks.webgpu.ArrayBuffer.wrap(staged.buffer), start.toULong(),
                (end - start).toULong()
            )
            chunk.stagedStart = Int.MAX_VALUE
            chunk.stagedEnd = 0
        }
        stagedChunks.clear()
    }

    private val chunks = mutableListOf<Chunk>()
    private var current = 0
    private var cursor = 0
    private var nextId = 0

    private fun chunk(size: Int) = Chunk(
        device.createBuffer(BufferDescriptor(size.toULong(), usage or GPUBufferUsage.CopyDst)), size, nextId++
    )

    /**
     * Gives out [size] bytes.
     *
     * @param alignment the offset of the bytes is a multiple of this
     * @param minimumOffset the offset of the bytes is at least this
     * @return the buffer and the offset of the bytes in it
     */
    fun allocate(size: Int, alignment: Int, minimumOffset: Int = 0): Pair<Chunk, Int> {
        while (true) {
            if (current == chunks.size) {
                chunks.add(chunk(maxOf(chunkSize, minimumOffset + size + alignment)))
            }
            val chunk = chunks[current]
            val offset = (maxOf(cursor, minimumOffset) + alignment - 1) / alignment * alignment
            if (offset + size <= chunk.size) {
                cursor = offset + size
                return chunk to offset
            }
            if (cursor == 0) {
                // too small for this even when it is empty
                chunk.buffer.close()
                chunks[current] = chunk(minimumOffset + size + alignment)
            } else {
                current++
                cursor = 0
            }
        }
    }

    fun close() {
        chunks.forEach { it.buffer.close() }
        chunks.clear()
        reset()
    }

    /** After the draws that read the memory are submitted: gives all of it out again. */
    fun reset() {
        // what was staged and not uploaded is of draws that were dropped
        for (chunk in stagedChunks) {
            chunk.stagedStart = Int.MAX_VALUE
            chunk.stagedEnd = 0
        }
        stagedChunks.clear()
        current = 0
        cursor = 0
    }
}
