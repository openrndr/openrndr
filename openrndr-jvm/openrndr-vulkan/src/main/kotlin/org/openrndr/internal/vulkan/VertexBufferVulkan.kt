package org.openrndr.internal.vulkan

import org.lwjgl.system.MemoryUtil.memAlloc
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

    private var view: ShaderStorageBufferVulkan? = null

    /**
     * A shader storage buffer that shares the memory of this buffer, of a struct `vertex` with a member for each
     * attribute. Shaders may write it: the buffer becomes one the GPU owns, see [VersionedBufferVulkan.gpuOwned].
     */
    override fun shaderStorageBufferView(): ShaderStorageBuffer = view ?: ShaderStorageBufferVulkan(
        driver, vertexFormat.shaderStorageFormat(vertexCount), session, memory.makeGpuOwned()
    ).also { view = it }

    /**
     * Copies [sizeInBytes] bytes from [sourceOffset] to [targetOffset] in [target]. A buffer the CPU owns is copied
     * through its copy on the CPU, one the GPU owns on the GPU, the target then becomes one the GPU owns too.
     */
    override fun copyTo(target: VertexBuffer, sourceOffset: Int, targetOffset: Int, sizeInBytes: Int) {
        require(target is VertexBufferVulkan) { "only vertex buffers of the Vulkan backend can be copied to" }
        require(sourceOffset >= 0 && sourceOffset + sizeInBytes <= vertexFormat.size * vertexCount) {
            "$sizeInBytes bytes at $sourceOffset exceed the ${vertexFormat.size * vertexCount} bytes of the buffer"
        }
        require(targetOffset >= 0 && targetOffset + sizeInBytes <= target.vertexFormat.size * target.vertexCount) {
            "$sizeInBytes bytes at $targetOffset exceed the ${target.vertexFormat.size * target.vertexCount} bytes of the target"
        }
        if (memory.gpuOwned) {
            copyBuffer(driver, memory.makeGpuOwned(), sourceOffset.toLong(), target.memory.makeGpuOwned(), targetOffset.toLong(), sizeInBytes.toLong())
        } else {
            val bytes = memAlloc(sizeInBytes)
            try {
                memory.read(bytes, sourceOffset)
                target.memory.write(bytes, targetOffset)
            } finally {
                memFree(bytes)
            }
        }
    }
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

    override fun reader(): BufferReader {
        buffer.rewind()
        return ByteBufferReader(buffer, vertexBuffer.vertexFormat.alignment, null)
    }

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

    /** the [count] indices from [offsetInBytes], from the copy on the CPU, or from the GPU when it owns the buffer */
    fun readIndices(offsetInBytes: Int, count: Int): IntArray {
        val length = count * type.sizeInBytes
        val bytes = memAlloc(length).order(ByteOrder.nativeOrder())
        try {
            memory.read(bytes, offsetInBytes)
            return when (type) {
                IndexType.INT16 -> bytes.asShortBuffer().let { shorts -> IntArray(count) { shorts.get(it).toInt() and 0xffff } }
                IndexType.INT32 -> bytes.asIntBuffer().let { ints -> IntArray(count) { ints.get(it) } }
            }
        } finally {
            memFree(bytes)
        }
    }

    private var view: ShaderStorageBufferVulkan? = null

    /** a shader storage buffer of the 32 bit indices that shares the memory of this buffer, see [VertexBufferVulkan.shaderStorageBufferView] */
    override fun shaderStorageBufferView(): ShaderStorageBuffer {
        require(type == IndexType.INT32) { "only buffers of 32 bit indices can be shader storage buffers" }
        return view ?: ShaderStorageBufferVulkan(
            driver, shaderStorageFormat { primitive("indices", BufferPrimitiveType.INT32, indexCount) }, session, memory.makeGpuOwned()
        ).also { view = it }
    }

    override fun destroy() {
        if (destroyed) return
        destroyed = true
        session?.untrack(this)
        memory.close()
    }

    override fun close() = destroy()
}
