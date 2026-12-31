package org.openrndr.internal

import org.openrndr.draw.IndexBuffer

/**
 * Implemented by the drivers for browsers that have index buffers that can be written. The drawers draw with indices
 * when the driver is one of them.
 */
interface IndexBufferWriter {
    /** writes the first [count] of [indices] to the start of [buffer], an index buffer of 32 bit indices */
    fun writeIndices(buffer: IndexBuffer, indices: IntArray, count: Int)
}

internal actual val indexWritesSupported: Boolean
    get() = Driver.instance is IndexBufferWriter

internal actual fun writeIndices(buffer: IndexBuffer, indices: IntArray, count: Int) {
    val writer = Driver.instance as? IndexBufferWriter ?: error("index buffers are not written by this driver")
    writer.writeIndices(buffer, indices, count)
}
