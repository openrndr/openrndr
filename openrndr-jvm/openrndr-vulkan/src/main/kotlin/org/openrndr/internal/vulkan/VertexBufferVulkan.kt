package org.openrndr.internal.vulkan

import org.lwjgl.vulkan.VK10.*
import org.openrndr.draw.*
import org.openrndr.internal.ByteBufferWriter
import org.openrndr.utils.buffer.MPPBuffer
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * A vertex buffer of the Vulkan backend, in memory the CPU writes directly. Writing to it while recorded draws still use
 * it flushes those draws first, so that they see what they were given.
 */
class VertexBufferVulkan(
    private val driver: DriverVulkan,
    override val vertexFormat: VertexFormat,
    override val vertexCount: Int,
    override val session: Session?
) : VertexBuffer() {
    private val size = (vertexFormat.size * vertexCount).toLong().coerceAtLeast(4)

    val buffer = VulkanBuffer(
        driver.device, size,
        VK_BUFFER_USAGE_VERTEX_BUFFER_BIT or VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or
                VK_BUFFER_USAGE_TRANSFER_SRC_BIT or VK_BUFFER_USAGE_TRANSFER_DST_BIT,
        HostAccess.SEQUENTIAL_WRITE
    )

    /** the submission of the last draw that used this buffer */
    var usedIn = -1L

    private var destroyed = false
    private var realShadow: VertexBufferShadowVulkan? = null

    override val shadow: VertexBufferShadow
        get() = realShadow ?: VertexBufferShadowVulkan(this).also { realShadow = it }

    /** flushes the recorded draws when they use this buffer, before the CPU changes it */
    private fun waitUntilUnused() {
        if (usedIn == driver.recorder.submission && driver.recorder.recording) {
            driver.flush()
        }
    }

    override fun write(data: ByteBuffer, offsetInBytes: Int) {
        require(offsetInBytes + data.remaining() <= size) {
            "writing ${data.remaining()} bytes at $offsetInBytes exceeds the $size bytes of the vertex buffer"
        }
        waitUntilUnused()
        buffer.mapped!!.duplicate().position(offsetInBytes).put(data.duplicate())
        buffer.flush()
    }

    override fun write(source: MPPBuffer, targetByteOffset: Int, sourceByteOffset: Int, byteLength: Int) {
        val bytes = source.byteBuffer.duplicate()
        bytes.position(sourceByteOffset).limit(sourceByteOffset + byteLength)
        write(bytes, targetByteOffset)
    }

    override fun read(data: ByteBuffer, offsetInBytes: Int) {
        waitUntilUnused()
        val source = buffer.mapped!!.duplicate()
        source.position(offsetInBytes).limit(offsetInBytes + minOf(data.remaining(), size.toInt() - offsetInBytes))
        data.duplicate().put(source)
    }

    override fun destroy() {
        if (destroyed) return
        destroyed = true
        session?.untrack(this)
        realShadow?.destroy()
        driver.recorder.afterCompletion { buffer.close() }
    }

    override fun close() = destroy()

    override fun shaderStorageBufferView(): ShaderStorageBuffer = notImplemented("shaderStorageBufferView")

    override fun copyTo(target: VertexBuffer, sourceOffset: Int, targetOffset: Int, sizeInBytes: Int): Unit =
        notImplemented("copyTo")
}

/** the CPU copy of a [VertexBufferVulkan] that [writer] writes to and [upload] copies to the buffer */
class VertexBufferShadowVulkan(override val vertexBuffer: VertexBufferVulkan) : VertexBufferShadow {
    val buffer: ByteBuffer = ByteBuffer.allocateDirect(vertexBuffer.vertexFormat.size * vertexBuffer.vertexCount)
        .order(ByteOrder.nativeOrder())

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
    }

    override fun close() = destroy()
}

/**
 * An index buffer of the Vulkan backend, in memory the CPU writes directly. Like [VertexBufferVulkan] it flushes the
 * recorded draws that use it before it is written.
 */
class IndexBufferVulkan(
    private val driver: DriverVulkan,
    override val indexCount: Int,
    override val type: IndexType,
    override val session: Session?
) : IndexBuffer {
    private val size = (indexCount * type.sizeInBytes).toLong().coerceAtLeast(4)

    val buffer = VulkanBuffer(
        driver.device, size,
        VK_BUFFER_USAGE_INDEX_BUFFER_BIT or VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or
                VK_BUFFER_USAGE_TRANSFER_SRC_BIT or VK_BUFFER_USAGE_TRANSFER_DST_BIT,
        HostAccess.SEQUENTIAL_WRITE
    )

    /** the submission of the last draw that used this buffer */
    var usedIn = -1L

    private var destroyed = false

    val indexType: Int
        get() = when (type) {
            IndexType.INT16 -> VK_INDEX_TYPE_UINT16
            IndexType.INT32 -> VK_INDEX_TYPE_UINT32
        }

    private fun waitUntilUnused() {
        if (usedIn == driver.recorder.submission && driver.recorder.recording) {
            driver.flush()
        }
    }

    override fun write(data: ByteBuffer, offsetInBytes: Int) {
        require(offsetInBytes + data.remaining() <= size) {
            "writing ${data.remaining()} bytes at $offsetInBytes exceeds the $size bytes of the index buffer"
        }
        waitUntilUnused()
        buffer.mapped!!.duplicate().position(offsetInBytes).put(data.duplicate())
        buffer.flush()
    }

    override fun read(data: ByteBuffer, offsetInBytes: Int) {
        waitUntilUnused()
        val source = buffer.mapped!!.duplicate()
        source.position(offsetInBytes).limit(offsetInBytes + minOf(data.remaining(), size.toInt() - offsetInBytes))
        data.duplicate().put(source)
    }

    /** the [count] indices from [offsetInBytes], read from the memory the CPU wrote them to */
    fun readIndices(offsetInBytes: Int, count: Int): IntArray {
        val bytes = buffer.mapped!!.duplicate().order(ByteOrder.nativeOrder())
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
        driver.recorder.afterCompletion { buffer.close() }
    }

    override fun close() = destroy()
}
