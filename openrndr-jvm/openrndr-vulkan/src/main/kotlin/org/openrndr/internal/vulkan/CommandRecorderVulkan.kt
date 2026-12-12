package org.openrndr.internal.vulkan

import org.lwjgl.system.MemoryStack.stackPush
import org.lwjgl.vulkan.*
import org.lwjgl.vulkan.VK10.*
import org.lwjgl.vulkan.VK13.*
import java.nio.ByteBuffer

private const val UNIFORM_RING_SIZE = 4L shl 20
private const val INDEX_RING_SIZE = 4L shl 20

/** the memory of moved buffers the recorded work may hold on to before a write flushes instead of moving */
private const val RETIRE_BUDGET = 256L shl 20
private const val SETS_PER_POOL = 1024

/**
 * Records the work of the driver in one command buffer until [flush] submits it and waits for the GPU to finish it.
 * Uniform values, generated indices and descriptor sets of the recorded work are allocated from memory and pools that
 * are reused after each flush. A draw [reserve]s what it needs first, so that its allocations don't flush halfway.
 *
 * Resources remember the [submission] they were last used in: while it is the current one, the GPU may still read
 * them once the commands are submitted, and changing them from the CPU needs a [flush] first.
 */
class CommandRecorderVulkan(private val device: VulkanDevice) : AutoCloseable {
    private var current: VkCommandBuffer? = null

    /** the number of the submission that is being recorded */
    var submission = 0L
        private set

    /** called before the commands are ended, to end the rendering the driver began */
    var beforeFlush: () -> Unit = {}

    private val uniforms = VulkanBuffer(device, UNIFORM_RING_SIZE, VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT, HostAccess.SEQUENTIAL_WRITE)
    private var uniformOffset = 0L
    private val uniformAlignment = device.limits.minUniformBufferOffsetAlignment.coerceAtLeast(16)

    private val indices = VulkanBuffer(device, INDEX_RING_SIZE, VK_BUFFER_USAGE_INDEX_BUFFER_BIT, HostAccess.SEQUENTIAL_WRITE)
    private var indexOffset = 0L

    private val pools = mutableListOf<Long>()
    private var poolIndex = 0
    private var retired = 0L
    private val afterCompletion = mutableListOf<() -> Unit>()

    /** is there work that has not been submitted? */
    val recording: Boolean get() = current != null

    /** the command buffer that is being recorded, it is begun when needed */
    val commandBuffer: VkCommandBuffer
        get() = current ?: begin()

    private fun begin(): VkCommandBuffer {
        stackPush().use { stack ->
            val allocateInfo = VkCommandBufferAllocateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO)
                .commandPool(device.commandPool)
                .level(VK_COMMAND_BUFFER_LEVEL_PRIMARY)
                .commandBufferCount(1)
            val pCommandBuffer = stack.mallocPointer(1)
            check(vkAllocateCommandBuffers(device.device, allocateInfo, pCommandBuffer), "vkAllocateCommandBuffers")
            val commandBuffer = VkCommandBuffer(pCommandBuffer.get(0), device.device)
            val beginInfo = VkCommandBufferBeginInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO)
                .flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT)
            check(vkBeginCommandBuffer(commandBuffer, beginInfo), "vkBeginCommandBuffer")
            current = commandBuffer
            return commandBuffer
        }
    }

    /**
     * Copies [values] to the uniform memory of this submission.
     * @return the offset of the copy in [uniformBuffer]
     */
    fun uniforms(values: ByteBuffer): Long {
        val size = values.remaining().toLong()
        require(size <= UNIFORM_RING_SIZE) { "a uniform block of $size bytes is larger than the uniform memory" }
        if (uniformOffset + size > UNIFORM_RING_SIZE) {
            flush()
        }
        val offset = uniformOffset
        uniforms.mapped!!.duplicate().position(offset.toInt()).put(values.duplicate())
        uniformOffset = (offset + size + uniformAlignment - 1) / uniformAlignment * uniformAlignment
        return offset
    }

    /** the buffer [uniforms] copies to */
    val uniformBuffer: Long get() = uniforms.buffer

    /** the bytes [uniforms] takes for a block of [size] bytes, with the alignment of uniform buffer offsets */
    fun uniformSize(size: Int): Long = (size + uniformAlignment - 1) / uniformAlignment * uniformAlignment

    /**
     * Flushes when [uniformBytes] of uniforms and [indexBytes] of indices don't fit in what is left of their memory,
     * so that allocating them after this doesn't flush. Indices that don't fit at all get memory of their own.
     */
    fun reserve(uniformBytes: Long, indexBytes: Long) {
        val indicesFit = indexBytes > INDEX_RING_SIZE || indexOffset + indexBytes <= INDEX_RING_SIZE
        if (uniformOffset + uniformBytes > UNIFORM_RING_SIZE || !indicesFit) {
            flush()
        }
    }

    /**
     * Copies 32 bit [values] to the index memory of this submission.
     * @return the buffer and the offset in it the indices were copied to
     */
    fun indices(values: IntArray): Pair<Long, Long> {
        val size = values.size * 4L
        if (size > INDEX_RING_SIZE) {
            val own = VulkanBuffer(device, size, VK_BUFFER_USAGE_INDEX_BUFFER_BIT, HostAccess.SEQUENTIAL_WRITE)
            own.mapped!!.asIntBuffer().put(values)
            own.flush()
            afterCompletion { own.close() }
            return own.buffer to 0L
        }
        if (indexOffset + size > INDEX_RING_SIZE) {
            flush()
        }
        val offset = indexOffset
        indices.mapped!!.duplicate().order(java.nio.ByteOrder.nativeOrder()).position(offset.toInt()).asIntBuffer().put(values)
        indexOffset = offset + size
        return indices.buffer to offset
    }

    /** allocates a descriptor set of [layout] that is valid until the next flush */
    fun descriptorSet(layout: Long): Long {
        stackPush().use { stack ->
            while (true) {
                if (poolIndex == pools.size) {
                    pools += createPool()
                }
                val allocateInfo = VkDescriptorSetAllocateInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO)
                    .descriptorPool(pools[poolIndex])
                    .pSetLayouts(stack.longs(layout))
                val pSet = stack.mallocLong(1)
                when (val result = vkAllocateDescriptorSets(device.device, allocateInfo, pSet)) {
                    VK_SUCCESS -> return pSet.get(0)
                    VK_ERROR_OUT_OF_POOL_MEMORY, VK_ERROR_FRAGMENTED_POOL -> poolIndex++
                    else -> check(result, "vkAllocateDescriptorSets")
                }
            }
        }
    }

    private fun createPool(): Long {
        stackPush().use { stack ->
            val types = listOf(
                VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
                VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER
            )
            val sizes = VkDescriptorPoolSize.calloc(types.size, stack)
            types.forEachIndexed { i, type -> sizes[i].type(type).descriptorCount(SETS_PER_POOL * 4) }
            val poolInfo = VkDescriptorPoolCreateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO)
                .maxSets(SETS_PER_POOL)
                .pPoolSizes(sizes)
            val pPool = stack.mallocLong(1)
            check(vkCreateDescriptorPool(device.device, poolInfo, null, pPool), "vkCreateDescriptorPool")
            return pPool.get(0)
        }
    }

    /**
     * Asks to hold on to [bytes] of memory of a buffer that moves to fresh memory until the recorded work is done.
     * @return false when that exceeds the budget, then the caller flushes instead
     */
    fun retire(bytes: Long): Boolean {
        if (retired + bytes > RETIRE_BUDGET) return false
        retired += bytes
        return true
    }

    /** runs [f] once the GPU has finished the work recorded so far, to release what it uses */
    fun afterCompletion(f: () -> Unit) {
        if (recording) afterCompletion += f else f()
    }

    /** submits the recorded work and waits for the GPU to finish it */
    fun flush() {
        if (current == null) return
        beforeFlush()
        val commandBuffer = current!!
        current = null
        check(vkEndCommandBuffer(commandBuffer), "vkEndCommandBuffer")
        stackPush().use { stack ->
            val fenceInfo = VkFenceCreateInfo.calloc(stack).sType(VK_STRUCTURE_TYPE_FENCE_CREATE_INFO)
            val pFence = stack.mallocLong(1)
            check(vkCreateFence(device.device, fenceInfo, null, pFence), "vkCreateFence")
            try {
                uniforms.flush()
                indices.flush()
                val submitInfo = VkSubmitInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_SUBMIT_INFO)
                    .pCommandBuffers(stack.pointers(commandBuffer))
                check(vkQueueSubmit(device.queue, submitInfo, pFence.get(0)), "vkQueueSubmit")
                check(vkWaitForFences(device.device, pFence, true, Long.MAX_VALUE), "vkWaitForFences")
            } finally {
                vkDestroyFence(device.device, pFence.get(0), null)
            }
        }
        vkFreeCommandBuffers(device.device, device.commandPool, commandBuffer)
        pools.forEach { vkResetDescriptorPool(device.device, it, 0) }
        poolIndex = 0
        uniformOffset = 0
        indexOffset = 0
        retired = 0
        submission++
        val completions = afterCompletion.toList()
        afterCompletion.clear()
        completions.forEach { it() }
    }

    override fun close() {
        flush()
        pools.forEach { vkDestroyDescriptorPool(device.device, it, null) }
        uniforms.close()
        indices.close()
    }
}

/** the stages and accesses of the work that uses an image in [layout], for the barriers between layouts */
private fun layoutAccess(layout: Int): Pair<Long, Long> = when (layout) {
    VK_IMAGE_LAYOUT_UNDEFINED -> VK_PIPELINE_STAGE_2_NONE to VK_ACCESS_2_NONE
    VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL -> VK_PIPELINE_STAGE_2_COLOR_ATTACHMENT_OUTPUT_BIT to
            (VK_ACCESS_2_COLOR_ATTACHMENT_READ_BIT or VK_ACCESS_2_COLOR_ATTACHMENT_WRITE_BIT)
    VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL ->
        (VK_PIPELINE_STAGE_2_EARLY_FRAGMENT_TESTS_BIT or VK_PIPELINE_STAGE_2_LATE_FRAGMENT_TESTS_BIT) to
                (VK_ACCESS_2_DEPTH_STENCIL_ATTACHMENT_READ_BIT or VK_ACCESS_2_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT)
    VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL -> VK_PIPELINE_STAGE_2_ALL_GRAPHICS_BIT or VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT to
            VK_ACCESS_2_SHADER_SAMPLED_READ_BIT
    VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL -> VK_PIPELINE_STAGE_2_ALL_TRANSFER_BIT to VK_ACCESS_2_TRANSFER_READ_BIT
    VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL -> VK_PIPELINE_STAGE_2_ALL_TRANSFER_BIT to VK_ACCESS_2_TRANSFER_WRITE_BIT
    else -> VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT to (VK_ACCESS_2_MEMORY_READ_BIT or VK_ACCESS_2_MEMORY_WRITE_BIT)
}

/**
 * Records the barrier that puts the image in [layout] for the work that follows, after the work that used it in its
 * current layout. Images that are only read stay as they are, images that are written are put behind a barrier even
 * when their layout doesn't change.
 */
fun VulkanImage.prepare(commandBuffer: VkCommandBuffer, layout: Int) {
    if (this.layout == layout && layout == VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL) return
    val (srcStage, srcAccess) = layoutAccess(this.layout)
    val (dstStage, dstAccess) = layoutAccess(layout)
    transition(commandBuffer, layout, srcStage, srcAccess, dstStage, dstAccess)
}
