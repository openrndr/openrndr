package org.openrndr.internal

import org.openrndr.draw.IndexBuffer

internal actual val indexWritesSupported: Boolean = false

internal actual fun writeIndices(buffer: IndexBuffer, indices: IntArray, count: Int) {
    error("index buffers are not written on this platform")
}
