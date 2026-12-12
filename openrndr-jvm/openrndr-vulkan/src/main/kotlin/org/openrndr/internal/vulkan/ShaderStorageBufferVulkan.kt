package org.openrndr.internal.vulkan

import org.lwjgl.system.MemoryStack.stackPush
import org.lwjgl.system.MemoryUtil.memAlloc
import org.lwjgl.system.MemoryUtil.memFree
import org.lwjgl.vulkan.VK10.*
import org.lwjgl.vulkan.VkBufferCopy
import org.openrndr.draw.*
import org.openrndr.internal.ByteBufferWriter
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * A shader storage buffer of the Vulkan backend. Shaders write it, so unlike vertex buffers it has no copy on the CPU
 * that stays true: it lives in device memory, writes are copied to it in the order of the recorded work and reads
 * copy it back, waiting for the GPU. Copies are put between barriers that order them after and before every other use
 * of the buffer.
 */
class ShaderStorageBufferVulkan(
    private val driver: DriverVulkan,
    override val format: ShaderStorageFormat,
    override val session: Session?
) : ShaderStorageBuffer {
    private val size = format.size.toLong().coerceAtLeast(4)

    val buffer = VulkanBuffer(
        driver.device, size,
        VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or VK_BUFFER_USAGE_VERTEX_BUFFER_BIT or VK_BUFFER_USAGE_INDEX_BUFFER_BIT or
                VK_BUFFER_USAGE_INDIRECT_BUFFER_BIT or VK_BUFFER_USAGE_TRANSFER_SRC_BIT or VK_BUFFER_USAGE_TRANSFER_DST_BIT
    )

    private var destroyed = false
    private var realShadow: ShaderStorageBufferShadowVulkan? = null

    override val shadow: ShaderStorageBufferShadow
        get() {
            check(!destroyed) { "buffer is destroyed" }
            return realShadow ?: ShaderStorageBufferShadowVulkan(this).also { realShadow = it }
        }

    private fun requireRange(offset: Int, length: Int) {
        require(offset >= 0 && length >= 0 && offset + length <= format.size) {
            "$length bytes at $offset exceed the ${format.size} bytes of the buffer"
        }
    }

    override fun write(source: ByteBuffer, writeOffset: Int) {
        val length = source.remaining()
        requireRange(writeOffset, length)
        if (length == 0) return
        // the bytes are staged in stream memory of the submission, or in memory of their own when they are many
        val region = driver.recorder.stream(length.toLong())
        val staging = region?.buffer ?: VulkanBuffer(driver.device, length.toLong(), VK_BUFFER_USAGE_TRANSFER_SRC_BIT, HostAccess.SEQUENTIAL_WRITE)
        val stagingOffset = region?.offset ?: 0L
        staging.mapped!!.duplicate().position(stagingOffset.toInt()).put(source.duplicate())
        if (region == null) {
            staging.flush()
            driver.recorder.afterCompletion { staging.close() }
        }
        driver.transfer { cmd ->
            beforeTransfer(cmd, write = true)
            stackPush().use { stack ->
                val copy = VkBufferCopy.calloc(1, stack)
                copy[0].srcOffset(stagingOffset).dstOffset(writeOffset.toLong()).size(length.toLong())
                vkCmdCopyBuffer(cmd, staging.buffer, buffer.buffer, copy)
            }
            afterTransfer(cmd)
        }
    }

    override fun read(target: ByteBuffer, readOffset: Int) {
        val length = minOf(target.remaining(), format.size - readOffset)
        requireRange(readOffset, length)
        if (length == 0) return
        VulkanBuffer(driver.device, length.toLong(), VK_BUFFER_USAGE_TRANSFER_DST_BIT, HostAccess.READ).use { readback ->
            driver.transfer { cmd ->
                beforeTransfer(cmd, write = false)
                stackPush().use { stack ->
                    val copy = VkBufferCopy.calloc(1, stack)
                    copy[0].srcOffset(readOffset.toLong()).dstOffset(0).size(length.toLong())
                    vkCmdCopyBuffer(cmd, buffer.buffer, readback.buffer, copy)
                }
            }
            driver.flush()
            readback.invalidate()
            target.duplicate().put(readback.mapped!!.duplicate().limit(length))
        }
    }

    override fun write(source: FloatArray, byteOffset: Int) {
        val bytes = memAlloc(source.size * 4)
        try {
            bytes.asFloatBuffer().put(source)
            write(bytes, byteOffset)
        } finally {
            memFree(bytes)
        }
    }

    override fun write(source: IntArray, byteOffset: Int) {
        val bytes = memAlloc(source.size * 4)
        try {
            bytes.asIntBuffer().put(source)
            write(bytes, byteOffset)
        } finally {
            memFree(bytes)
        }
    }

    override fun read(target: FloatArray, byteOffset: Int) {
        requireRange(byteOffset, target.size * 4)
        val bytes = memAlloc(target.size * 4)
        try {
            read(bytes, byteOffset)
            bytes.asFloatBuffer().get(target)
        } finally {
            memFree(bytes)
        }
    }

    override fun read(target: IntArray, byteOffset: Int) {
        requireRange(byteOffset, target.size * 4)
        val bytes = memAlloc(target.size * 4)
        try {
            read(bytes, byteOffset)
            bytes.asIntBuffer().get(target)
        } finally {
            memFree(bytes)
        }
    }

    override fun clear() {
        driver.transfer { cmd ->
            beforeTransfer(cmd, write = true)
            vkCmdFillBuffer(cmd, buffer.buffer, 0, VK_WHOLE_SIZE, 0)
            afterTransfer(cmd)
        }
    }

    override fun copyTo(target: ShaderStorageBuffer, sourceOffset: Int, targetOffset: Int, sizeInBytes: Int) {
        require(target is ShaderStorageBufferVulkan) { "only shader storage buffers of the Vulkan backend can be copied to" }
        requireRange(sourceOffset, sizeInBytes)
        require(targetOffset >= 0 && targetOffset + sizeInBytes <= target.format.size) {
            "$sizeInBytes bytes at $targetOffset exceed the ${target.format.size} bytes of the target"
        }
        if (sizeInBytes == 0) return
        driver.transfer { cmd ->
            beforeTransfer(cmd, write = true)
            stackPush().use { stack ->
                val copy = VkBufferCopy.calloc(1, stack)
                copy[0].srcOffset(sourceOffset.toLong()).dstOffset(targetOffset.toLong()).size(sizeInBytes.toLong())
                vkCmdCopyBuffer(cmd, buffer.buffer, target.buffer.buffer, copy)
            }
            afterTransfer(cmd)
        }
    }

    override fun createByteBuffer(): ByteBuffer = ByteBuffer.allocateDirect(format.size).order(ByteOrder.nativeOrder())

    override fun put(elementOffset: Int, putter: BufferWriter.() -> Unit): Int {
        val w = shadow.writer()
        w.rewind()
        w.positionElements = elementOffset
        w.putter()

        var position = w.position
        val maxAlignmentInBytes = format.elements.maxOf { it.alignmentInBytes() }
        if (position.mod(format.size) != 0 && position.mod(maxAlignmentInBytes) != 0) {
            position += maxAlignmentInBytes - (position.mod(maxAlignmentInBytes))
        }
        if (position.mod(format.size) != 0) {
            throw RuntimeException("incomplete members written (position: $position, size: ${format.size}). likely violating the specified shaders storage format $format")
        }
        val count = position / format.size - elementOffset
        shadow.uploadElements(elementOffset, count)
        return count
    }

    override fun destroy() {
        if (destroyed) return
        destroyed = true
        session?.untrack(this)
        realShadow?.destroy()
        driver.recorder.afterCompletion { buffer.close() }
    }

    override fun close() = destroy()

    internal fun shadowDestroyed() {
        realShadow = null
    }
}

/**
 * The CPU copy of a [ShaderStorageBufferVulkan], written and read in the std430 layout of its format. It is allocated
 * outside of the Java heap and freed when it is destroyed.
 */
class ShaderStorageBufferShadowVulkan(override val shaderStorageBuffer: ShaderStorageBufferVulkan) : ShaderStorageBufferShadow {
    val buffer: ByteBuffer = org.lwjgl.system.MemoryUtil.memCalloc(shaderStorageBuffer.format.size)
    private var freed = false

    override fun upload(offset: Int, size: Int) {
        val bytes = buffer.duplicate().order(ByteOrder.nativeOrder())
        bytes.position(offset).limit(offset + size)
        shaderStorageBuffer.write(bytes, offset)
    }

    override fun download() {
        shaderStorageBuffer.read(buffer.duplicate().clear())
    }

    override fun writer(): BufferWriter {
        buffer.rewind()
        return ByteBufferWriter(buffer, shaderStorageBuffer.format.size, BufferAlignment.STD430, shaderStorageBuffer.format.elementSequence().iterator())
    }

    override fun reader(): BufferReader {
        buffer.rewind()
        return org.openrndr.draw.ByteBufferReader(buffer, BufferAlignment.STD430, shaderStorageBuffer.format.elementSequence().iterator())
    }

    override fun destroy() {
        if (freed) return
        freed = true
        org.lwjgl.system.MemoryUtil.memFree(buffer)
        shaderStorageBuffer.shadowDestroyed()
    }

    override fun close() = destroy()
}
