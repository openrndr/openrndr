package org.openrndr.internal

import org.openrndr.draw.IndexBuffer
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal actual val indexWritesSupported: Boolean = true

/** the bytes of the indices that are written, reused */
private var indexBytes: ByteBuffer = ByteBuffer.allocateDirect(4096).order(ByteOrder.nativeOrder())

internal actual fun writeIndices(buffer: IndexBuffer, indices: IntArray, count: Int) {
    if (indexBytes.capacity() < count * 4) {
        indexBytes = ByteBuffer.allocateDirect(maxOf(count * 4, indexBytes.capacity() * 2)).order(ByteOrder.nativeOrder())
    }
    val bytes = indexBytes
    bytes.clear()
    bytes.asIntBuffer().put(indices, 0, count)
    bytes.limit(count * 4)
    buffer.write(bytes, 0)
}
