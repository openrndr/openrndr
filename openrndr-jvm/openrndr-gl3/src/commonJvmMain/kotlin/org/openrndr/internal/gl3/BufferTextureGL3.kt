@file:Suppress("DEPRECATION")

package org.openrndr.internal.gl3

import org.openrndr.internal.ByteBufferWriter

import io.github.oshai.kotlinlogging.KotlinLogging
import org.openrndr.draw.*
import java.nio.Buffer
import java.nio.ByteBuffer
import java.nio.ByteOrder

private val logger = KotlinLogging.logger {}

class BufferTextureShadowGL3(override val bufferTexture: BufferTextureGL3) : BufferTextureShadow() {
    val buffer: ByteBuffer =
            BufferUtils.createByteBuffer(bufferTexture.elementCount * bufferTexture.type.componentSize * bufferTexture.format.componentCount).apply {
                order(ByteOrder.nativeOrder())
            }

    override fun upload(offset: Int, sizeInBytes: Int) {
        logger.traceIfEnabled { "uploading shadow to buffer texture" }
        (buffer as Buffer).rewind()
        (buffer as Buffer).position(offset)
        (buffer as Buffer).limit(offset + sizeInBytes)
        val elementSize = bufferTexture.format.componentCount * bufferTexture.type.componentSize
        bufferTexture.write(buffer, offset / elementSize, sizeInBytes / elementSize)
        (buffer as Buffer).limit(buffer.capacity())
    }

    override fun download() {
        TODO("not implemented")
    }

    override fun destroy() {
        bufferTexture.realShadow = null
    }

    override fun writer(): BufferWriter {
        return ByteBufferWriter(buffer, bufferTexture.format.componentCount * bufferTexture.type.componentSize, BufferAlignment.NONE, null)
    }

    override fun close() {
        destroy()
    }
}

class BufferTextureGL3(val resourceId: Long, val texture: Int, val buffer: Int, override val elementCount: Int, override val format: ColorFormat, override val type: ColorType, override val session: Session?) : BufferTexture() {
    companion object {
        fun create(elementCount: Int, format: ColorFormat, type: ColorType, session: Session?): BufferTextureGL3 {
            glActiveTexture(GL_TEXTURE0)
            val sizeInBytes = format.componentCount * type.componentSize * elementCount
            val buffer = glGenBuffers()
            glBindBuffer(GL_TEXTURE_BUFFER, buffer)
            glBufferData(GL_TEXTURE_BUFFER, sizeInBytes.toLong(), GL_STREAM_DRAW)

            val current = glGetInteger(GL_TEXTURE_BINDING_BUFFER)

            val texture = glGenTextures()

            glBindTexture(GL_TEXTURE_BUFFER, texture)
            glTexBuffer(GL_TEXTURE_BUFFER, internalFormat(format, type).first, buffer)

            glBindBuffer(GL_TEXTURE_BUFFER, 0)

            glBindTexture(GL_TEXTURE_BUFFER, current)
            return BufferTextureGL3(DriverGL3.generateResourceId(), texture, buffer, elementCount, format, type, session)
        }
    }

    internal fun glFormat(): Int {
        return internalFormat(format, type).first
    }

    internal var realShadow: BufferTextureShadowGL3? = null
    override val shadow: BufferTextureShadow
        get() {
            if (realShadow == null) {
                realShadow = BufferTextureShadowGL3(this)
            }
            return realShadow!!
        }


    override fun read(target: ByteBuffer, offset: Int, elementReadCount: Int) {
        val oldLimit = target.limit()
        val elementSize = format.componentCount * type.componentSize
        target.limit(target.position() + elementReadCount * elementSize)
        glBindBuffer(GL_TEXTURE_BUFFER, this.buffer)
        glGetBufferSubData(GL_TEXTURE_BUFFER, offset.toLong() * elementSize, target)
        target.limit(oldLimit)
    }

    override fun write(source: ByteBuffer, offset: Int, elementWriteCount: Int) {
        require(source.isDirect)
        val oldLimit = source.limit()
        val elementSize = format.componentCount * type.componentSize
        source.limit(source.position() + elementWriteCount * elementSize)
        glBindBuffer(GL_TEXTURE_BUFFER, this.buffer)
        debugGLErrors()
        glBufferSubData(GL_TEXTURE_BUFFER, offset.toLong() * elementSize, source)
        debugGLErrors()
        source.limit(oldLimit)
    }

    internal var destroyed = false
    override fun destroy() {
        if (!destroyed) {
            session?.untrack(this)
            glDeleteTextures(texture)
            destroyed = true
        }
    }

    override fun close() {
        destroy()
    }
}