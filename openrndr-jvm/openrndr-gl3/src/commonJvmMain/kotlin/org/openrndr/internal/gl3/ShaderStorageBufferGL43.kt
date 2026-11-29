package org.openrndr.internal.gl3

import org.openrndr.draw.*
import org.openrndr.internal.Driver
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Represents an OpenGL Shader Storage Buffer Object (SSBO) for use in the OpenGL 4.3+ context.
 *
 * This class is utilized to manage shader storage buffers, allowing them to be cleared, written to,
 * read from, and manipulated as per the shader storage format provided. The ShaderStorageBufferGL43
 * is tied to a session and its lifecycle can be controlled through the session or its manual destruction.
 *
 * @property buffer The OpenGL buffer identifier (ID), representing the underlying SSBO.
 * @property ownsBuffer Indicates if this instance owns the buffer, determining responsibility for cleanup.
 * @property format Defines the shader storage format specifying the data layout in the shader storage buffer.
 * @property session The session tied to the buffer, used for tracking and resource management.
 */
data class ShaderStorageBufferGL43(
    val buffer: Int,
    val ownsBuffer: Boolean,
    override val format: ShaderStorageFormat,
    override val session: Session? = Session.active
) : ShaderStorageBuffer {
    private var destroyed = false

    override fun clear() {
        when (Driver.glType) {
            DriverTypeGL.GL -> {
                if ((Driver.instance as DriverGL3).version >= DriverVersionGL.GL_VERSION_4_5) {
                    glClearNamedBufferData(
                        buffer,
                        GL_R8UI,
                        GL_RED_INTEGER,
                        GL_UNSIGNED_BYTE,
                        intArrayOf(0)
                    )
                } else {
                    glBindBuffer(GL_SHADER_STORAGE_BUFFER, buffer)
                    glClearBufferData(
                        GL_SHADER_STORAGE_BUFFER,
                        GL_R8UI,
                        GL_RED_INTEGER,
                        GL_UNSIGNED_BYTE,
                        intArrayOf(0)
                    )
                }
            }

            DriverTypeGL.GLES -> {
                // GLES has no glClearBufferData, zeros are uploaded in chunks instead
                glBindBuffer(GL_SHADER_STORAGE_BUFFER, buffer)
                var offset = 0
                while (offset < format.size) {
                    val length = minOf(zeros.capacity(), format.size - offset)
                    val chunk = zeros.duplicate()
                    chunk.limit(length)
                    glBufferSubData(GL_SHADER_STORAGE_BUFFER, offset.toLong(), chunk)
                    offset += length
                }
                debugGLErrors()
                glBindBuffer(GL_SHADER_STORAGE_BUFFER, 0)
            }
        }
    }


    override fun write(source: ByteBuffer, writeOffset: Int) {
        val allowed = format.size - writeOffset
        require(source.remaining() <= allowed)
        if (Driver.glType == DriverTypeGL.GL && Driver.glVersion <= DriverVersionGL.GL_VERSION_4_5 ||
            Driver.glType == DriverTypeGL.GLES
        ) {
            glBindBuffer(GL_SHADER_STORAGE_BUFFER, buffer)
            debugGLErrors()
            glBufferSubData(GL_SHADER_STORAGE_BUFFER, writeOffset.toLong(), source)
            debugGLErrors()
            glBindBuffer(GL_SHADER_STORAGE_BUFFER, 0)
        } else {
            glNamedBufferSubData(buffer, writeOffset.toLong(), source)
            debugGLErrors()
        }
    }

    override fun read(target: ByteBuffer, readOffset: Int) {
        val needed = format.size - readOffset
        require(target.remaining() >= needed) {
            "target buffer remaining bytes: ${target.remaining()}, need $needed bytes"
        }

        when (Driver.glType) {
            DriverTypeGL.GL -> {
                glBindBuffer(GL_SHADER_STORAGE_BUFFER, buffer)
                debugGLErrors()
                glGetBufferSubData(GL_SHADER_STORAGE_BUFFER, readOffset.toLong(), target)
                debugGLErrors()
                glBindBuffer(GL_SHADER_STORAGE_BUFFER, 0)
                debugGLErrors()
            }

            DriverTypeGL.GLES -> {
                glBindBuffer(GL_SHADER_STORAGE_BUFFER, buffer)
                debugGLErrors()
                val mappedBuffer = glMapBufferRange(
                    GL_SHADER_STORAGE_BUFFER,
                    readOffset.toLong(),
                    target.remaining().toLong(),
                    GL_MAP_READ_BIT
                )
                checkGLErrors()
                require(mappedBuffer != null)
                target.put(mappedBuffer)
                glUnmapBuffer(GL_SHADER_STORAGE_BUFFER)
                glBindBuffer(GL_COPY_READ_BUFFER, 0)
                debugGLErrors()
            }
        }
    }

    override fun write(source: FloatArray, byteOffset: Int) {
        val bytes = ByteBuffer.allocateDirect(source.size * 4).order(ByteOrder.nativeOrder())
        bytes.asFloatBuffer().put(source)
        write(bytes, byteOffset)
    }

    override fun write(source: IntArray, byteOffset: Int) {
        val bytes = ByteBuffer.allocateDirect(source.size * 4).order(ByteOrder.nativeOrder())
        bytes.asIntBuffer().put(source)
        write(bytes, byteOffset)
    }

    override fun read(target: FloatArray, byteOffset: Int) {
        readBytes(byteOffset, target.size * 4).asFloatBuffer().get(target)
    }

    override fun read(target: IntArray, byteOffset: Int) {
        readBytes(byteOffset, target.size * 4).asIntBuffer().get(target)
    }

    /** reads [length] bytes from [offset] */
    private fun readBytes(offset: Int, length: Int): ByteBuffer {
        require(offset >= 0 && offset + length <= format.size) {
            "can't read $length bytes from offset $offset, the buffer holds ${format.size} bytes"
        }
        val bytes = ByteBuffer.allocateDirect(length).order(ByteOrder.nativeOrder())
        glBindBuffer(GL_SHADER_STORAGE_BUFFER, buffer)
        debugGLErrors()
        when (Driver.glType) {
            DriverTypeGL.GL -> glGetBufferSubData(GL_SHADER_STORAGE_BUFFER, offset.toLong(), bytes)
            DriverTypeGL.GLES -> {
                val mapped = glMapBufferRange(GL_SHADER_STORAGE_BUFFER, offset.toLong(), length.toLong(), GL_MAP_READ_BIT)
                checkGLErrors()
                require(mapped != null)
                bytes.put(mapped)
                bytes.rewind()
                glUnmapBuffer(GL_SHADER_STORAGE_BUFFER)
            }
        }
        debugGLErrors()
        glBindBuffer(GL_SHADER_STORAGE_BUFFER, 0)
        return bytes
    }

    override fun copyTo(target: ShaderStorageBuffer, sourceOffset: Int, targetOffset: Int, sizeInBytes: Int) {
        require(target is ShaderStorageBufferGL43)
        copyBufferGL3(buffer, format.size, sourceOffset, target.buffer, target.format.size, targetOffset, sizeInBytes)
    }

    /**
     * Create a byte buffer matching the format size
     * to be able to download the SSBO to the CPU.
     * Note that the buffer will contain padding
     * following elements that need it.
     *
     * @return a [ByteBuffer] with the expected size.
     */
    override fun createByteBuffer(): ByteBuffer =
        ByteBuffer.allocateDirect(format.size).order(ByteOrder.nativeOrder())

    override fun destroy() {
        if (!destroyed) {
            if (ownsBuffer) {
                glDeleteBuffers(buffer)
            }
            session?.untrack(this)
        }
    }

    override fun put(elementOffset: Int, putter: BufferWriter.() -> Unit): Int {
        val w = shadow.writer()
        w.rewind()
        w.positionElements = elementOffset
        w.putter()

        var position = w.position
        val maxAlignmentInBytes = format.elements.maxOf { it.alignmentInBytes() }

        if (position.mod(format.size) != 0) {
            if (position.mod(maxAlignmentInBytes) != 0) {
                position += maxAlignmentInBytes - (position.mod(maxAlignmentInBytes))
            }
        }

        if (position.mod(format.size) != 0) {
            throw RuntimeException("incomplete members written (position: ${position}, size: ${format.size}). likely violating the specified shaders storage format $format")
        }
        val count = position / format.size - elementOffset
        shadow.uploadElements(elementOffset, count)
        return count
    }


    internal var realShadow: ShaderStorageBufferShadowGL3? = null
    override val shadow: ShaderStorageBufferShadow
        get() {
            if (destroyed) {
                throw IllegalStateException("buffer is destroyed")
            }
            if (realShadow == null) {
                realShadow = ShaderStorageBufferShadowGL3(this)
            }
            return realShadow!!
        }

    private fun elementPosition(elementName: String): Long {
        var position = 0L
        for (element in format.elements) {
            if (element.name == elementName) {
                break
            } else {
                if (element is ShaderStorageStruct) {
                    TODO("struct sizes not implemented yet")
                } else {
                    val s = when (val t = (element as ShaderStoragePrimitive).type) {
                        BufferPrimitiveType.VECTOR3_FLOAT32, BufferPrimitiveType.VECTOR3_INT32,
                        BufferPrimitiveType.VECTOR4_FLOAT32, BufferPrimitiveType.VECTOR4_INT32 -> 16

                        BufferPrimitiveType.VECTOR2_FLOAT32, BufferPrimitiveType.VECTOR2_INT32 -> 8
                        BufferPrimitiveType.FLOAT32, BufferPrimitiveType.INT32 -> 4
                        else -> TODO("size not implemented for $t")
                    }
                    position += s * element.arraySize.coerceAtLeast(1)
                }
            }
        }
        return position
    }


    override fun close() {
        destroy()
    }

    companion object {
        /** the zeros that [clear] uploads on GLES */
        private val zeros: ByteBuffer by lazy { ByteBuffer.allocateDirect(64 * 1024) }

        fun create(format: ShaderStorageFormat, session: Session?): ShaderStorageBufferGL43 {
            val ssbo = glGenBuffers()
            glBindBuffer(GL_SHADER_STORAGE_BUFFER, ssbo)
            checkGLErrors()

            val useBufferStorage =
                (Driver.instance as DriverGL3).version >= DriverVersionGL.GL_VERSION_4_4 && Driver.glType == DriverTypeGL.GL

            if (useBufferStorage) {
                glBufferStorage(GL_SHADER_STORAGE_BUFFER, format.size.toLong(), GL_DYNAMIC_STORAGE_BIT)
            } else {
                glBufferData(GL_SHADER_STORAGE_BUFFER, format.size.toLong(), GL_DYNAMIC_COPY)
            }
            checkGLErrors()
            return ShaderStorageBufferGL43(ssbo, true, format, session)
        }
    }
}
