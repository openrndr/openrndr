package org.openrndr.internal.nullgl

import org.openrndr.draw.IndexBuffer
import org.openrndr.draw.IndexType
import org.openrndr.draw.Session
import org.openrndr.draw.ShaderStorageBuffer
import java.nio.ByteBuffer

/** an index buffer that keeps nothing, the fills of the Drawer are drawn with indices */
class IndexBufferNullGL(override val indexCount: Int, override val type: IndexType, override val session: Session?) : IndexBuffer {
    override fun write(data: ByteBuffer, offsetInBytes: Int) {
    }

    override fun read(data: ByteBuffer, offsetInBytes: Int) {
    }

    override fun shaderStorageBufferView(): ShaderStorageBuffer {
        TODO("Not yet implemented")
    }

    override fun destroy() {
    }

    override fun close() {
        destroy()
    }
}
