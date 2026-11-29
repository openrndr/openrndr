package org.openrndr.draw

import java.nio.ByteBuffer

actual interface ShaderStorageBuffer: AutoCloseable {

    fun write(source: ByteBuffer, writeOffset: Int = 0)
    fun read(target: ByteBuffer, readOffset: Int = 0)
    fun createByteBuffer(): ByteBuffer
    actual val session: Session?
    actual val format: ShaderStorageFormat
    actual fun clear()
    actual fun destroy()

    actual fun put(elementOffset: Int, putter: BufferWriter.() -> Unit): Int
    actual val shadow: ShaderStorageBufferShadow
    actual fun write(source: FloatArray, byteOffset: Int)
    actual fun write(source: IntArray, byteOffset: Int)
    actual fun read(target: FloatArray, byteOffset: Int)
    actual fun read(target: IntArray, byteOffset: Int)
    actual fun copyTo(target: ShaderStorageBuffer, sourceOffset: Int, targetOffset: Int, sizeInBytes: Int)
}
