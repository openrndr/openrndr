package org.openrndr.internal

import org.openrndr.draw.IndexBuffer

/** can [writeIndices] write index buffers on this platform? */
internal expect val indexWritesSupported: Boolean

/** writes the first [count] of [indices] to the start of [buffer], an index buffer of 32 bit indices */
internal expect fun writeIndices(buffer: IndexBuffer, indices: IntArray, count: Int)
