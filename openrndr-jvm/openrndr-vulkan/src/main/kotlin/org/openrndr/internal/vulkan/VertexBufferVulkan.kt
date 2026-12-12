package org.openrndr.internal.vulkan

import org.lwjgl.system.MemoryUtil.memCalloc
import org.lwjgl.system.MemoryUtil.memFree
import org.lwjgl.vulkan.VK10.*
import org.openrndr.draw.*
import org.openrndr.internal.ByteBufferWriter
import org.openrndr.utils.buffer.MPPBuffer
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * A vertex buffer of the Vulkan backend. Its memory moves when it is written while recorded draws use it, so that
 * they draw what they were given, see [VersionedBufferVulkan].
 */
class VertexBufferVulkan(
    private val driver: DriverVulkan,
    override val vertexFormat: VertexFormat,
    override val vertexCount: Int,
    override val session: Session?
) : VertexBuffer() {
    val memory = VersionedBufferVulkan(
        driver, (vertexFormat.size * vertexCount).toLong().coerceAtLeast(4),
        VK_BUFFER_USAGE_VERTEX_BUFFER_BIT or VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or
                VK_BUFFER_USAGE_TRANSFER_SRC_BIT or VK_BUFFER_USAGE_TRANSFER_DST_BIT
    )

    private var destroyed = false
    private var realShadow: VertexBufferShadowVulkan? = null

    override val shadow: VertexBufferShadow
        get() = realShadow ?: VertexBufferShadowVulkan(this).also { realShadow = it }

    override fun write(data: ByteBuffer, offsetInBytes: Int) = memory.write(data, offsetInBytes)

    override fun write(source: MPPBuffer, targetByteOffset: Int, sourceByteOffset: Int, byteLength: Int) {
        val bytes = source.byteBuffer.duplicate()
        bytes.position(sourceByteOffset).limit(sourceByteOffset + byteLength)
        write(bytes, targetByteOffset)
    }

    override fun read(data: ByteBuffer, offsetInBytes: Int) = memory.read(data, offsetInBytes)

    override fun destroy() {
        if (destroyed) return
        destroyed = true
        session?.untrack(this)
        realShadow?.destroy()
        memory.close()
    }

    override fun close() = destroy()

    override fun shaderStorageBufferView(): ShaderStorageBuffer = notImplemented("shaderStorageBufferView")

    override fun copyTo(target: VertexBuffer, sourceOffset: Int, targetOffset: Int, sizeInBytes: Int): Unit =
        notImplemented("copyTo")
}

/**
 * The CPU copy of a [VertexBufferVulkan] that [writer] writes to and [upload] copies to the buffer. It is allocated
 * outside of the Java heap and freed when it is destroyed.
 */
class VertexBufferShadowVulkan(override val vertexBuffer: VertexBufferVulkan) : VertexBufferShadow {
    private var freed = false
    val buffer: ByteBuffer = memCalloc(vertexBuffer.vertexFormat.size * vertexBuffer.vertexCount)

    override fun upload(offsetInBytes: Int, sizeInBytes: Int) {
        val bytes = buffer.duplicate()
        bytes.position(offsetInBytes).limit(offsetInBytes + sizeInBytes)
        vertexBuffer.write(bytes, offsetInBytes)
    }

    override fun download() {
        vertexBuffer.read(buffer.duplicate().clear(), 0)
    }

    override fun writer(): BufferWriter =
        ByteBufferWriter(buffer, vertexBuffer.vertexFormat.size, vertexBuffer.vertexFormat.alignment, null)

    override fun reader(): BufferReader = notImplemented("vertex buffer readers")

    override fun destroy() {
        if (freed) return
        freed = true
        memFree(buffer)
    }

    override fun close() = destroy()
}

/**
 * An index buffer of the Vulkan backend. Like [VertexBufferVulkan] its memory moves when it is written while recorded
 * draws use it.
 */
class IndexBufferVulkan(
    private val driver: DriverVulkan,
    override val indexCount: Int,
    override val type: IndexType,
    override val session: Session?
) : IndexBuffer {
    val memory = VersionedBufferVulkan(
        driver, (indexCount * type.sizeInBytes).toLong().coerceAtLeast(4),
        VK_BUFFER_USAGE_INDEX_BUFFER_BIT or VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or
                VK_BUFFER_USAGE_TRANSFER_SRC_BIT or VK_BUFFER_USAGE_TRANSFER_DST_BIT
    )

    private var destroyed = false

    val indexType: Int
        get() = when (type) {
            IndexType.INT16 -> VK_INDEX_TYPE_UINT16
            IndexType.INT32 -> VK_INDEX_TYPE_UINT32
        }

    override fun write(data: ByteBuffer, offsetInBytes: Int) = memory.write(data, offsetInBytes)

    override fun read(data: ByteBuffer, offsetInBytes: Int) = memory.read(data, offsetInBytes)

    /** the [count] indices from [offsetInBytes], from the copy on the CPU */
    fun readIndices(offsetInBytes: Int, count: Int): IntArray {
        val bytes = memory.mirror.duplicate().order(ByteOrder.nativeOrder())
        bytes.position(offsetInBytes)
        return when (type) {
            IndexType.INT16 -> bytes.asShortBuffer().let { shorts -> IntArray(count) { shorts.get(it).toInt() and 0xffff } }
            IndexType.INT32 -> bytes.asIntBuffer().let { ints -> IntArray(count) { ints.get(it) } }
        }
    }

    override fun shaderStorageBufferView(): ShaderStorageBuffer = notImplemented("shaderStorageBufferView")

    override fun destroy() {
        if (destroyed) return
        destroyed = true
        session?.untrack(this)
        memory.close()
    }

    override fun close() = destroy()
}
