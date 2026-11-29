package org.openrndr.draw

actual interface ShaderStorageBuffer: AutoCloseable {
    actual val session: Session?
    actual val format: ShaderStorageFormat
    actual fun clear()
    actual fun destroy()
    actual val shadow: ShaderStorageBufferShadow
    actual fun put(
        elementOffset: Int,
        putter: BufferWriter.() -> Unit
    ): Int
    actual fun write(source: FloatArray, byteOffset: Int)
    actual fun write(source: IntArray, byteOffset: Int)
    actual fun read(target: FloatArray, byteOffset: Int)
    actual fun read(target: IntArray, byteOffset: Int)
    actual fun copyTo(target: ShaderStorageBuffer, sourceOffset: Int, targetOffset: Int, sizeInBytes: Int)
}
