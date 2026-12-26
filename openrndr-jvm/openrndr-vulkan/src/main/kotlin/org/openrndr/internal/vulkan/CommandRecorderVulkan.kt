package org.openrndr.internal.vulkan

import org.lwjgl.system.MemoryStack.stackPush
import org.lwjgl.vulkan.*
import org.lwjgl.vulkan.VK10.*
import org.lwjgl.vulkan.VK13.*
import java.nio.ByteBuffer
import java.nio.ByteOrder

private const val UNIFORM_RING_SIZE = 4L shl 20

/** the most buffers of uniform memory a submission takes before it is submitted for more, see [CommandRecorderVulkan.reserve] */
private const val MAX_UNIFORM_CHUNKS = 8
private const val INDEX_RING_SIZE = 4L shl 20
private const val STREAM_SIZE = 16L shl 20

/** the alignment of the memory [CommandRecorderVulkan.stream] hands out, enough for every kind of buffer binding */
private const val STREAM_ALIGNMENT = 256L

/** the submissions the GPU may work on while the next one is recorded */
private const val SUBMISSIONS_IN_FLIGHT = 3

/** the bits of the number of a submission that count the submissions of its recorder, the bits above are the recorder's */
private const val SUBMISSION_BITS = 40

/** the memory of moved buffers that submissions the GPU has not finished may hold on to */
private const val RETIRE_BUDGET = 256L shl 20
private const val SETS_PER_POOL = 1024

/**
 * Records the work of the driver in a command buffer and submits it. Up to [SUBMISSIONS_IN_FLIGHT] submissions run on
 * the GPU while the next is recorded, each has a slot with its own command buffer, uniform and index memory and
 * descriptor pools, which are reused once the GPU has finished the submission that last used them. [submit] submits
 * without waiting, [flush] also waits until the GPU has finished all submissions, for when the CPU needs their results.
 *
 * A draw [reserve]s the memory it needs first, so that its allocations don't submit halfway.
 *
 * Resources remember the [submission] they were last used in: until it is [finished], the GPU may still use them, and
 * changing them from the CPU needs another copy or a [flush] first.
 *
 * A recorder is used by one thread. Each thread that records has its own, with its own command pool: their submissions
 * go to the same queue, in the order they are submitted. The numbers of submissions and [setsEpoch] are not shared
 * between the recorders of a device, so that what one recorder left with a resource is not taken for its own by another.
 */
class CommandRecorderVulkan(private val device: VulkanDevice) : AutoCloseable {
    /** the number of the recorder among those of its device, the first is 0 */
    val id: Long = device.registerRecorder(this)

    /** the pool of the command buffers of the recorder: pools are used by one thread at a time */
    private val commandPool: Long = stackPush().use { stack ->
        val poolInfo = VkCommandPoolCreateInfo.calloc(stack)
            .sType(VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO)
            .flags(VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT or VK_COMMAND_POOL_CREATE_TRANSIENT_BIT)
            .queueFamilyIndex(device.queueFamilyIndex)
        val pPool = stack.mallocLong(1)
        check(vkCreateCommandPool(device.device, poolInfo, null, pPool), "vkCreateCommandPool")
        pPool.get(0)
    }

    /**
     * The memory, pools and command buffers of a submission. A submission is recorded in one command buffer, or in
     * several when it is [split]; the last signals the fence.
     */
    private inner class Slot {
        private val commandBuffers = mutableListOf<VkCommandBuffer>()

        /** the command buffer of the submission that is recorded, of the parts it was split in */
        var part = 0

        val commandBuffer: VkCommandBuffer
            get() {
                while (part >= commandBuffers.size) commandBuffers += allocateCommandBuffer()
                return commandBuffers[part]
            }
        val fence: Long
        /**
         * the buffers of uniform memory of the submission, the first [uniformChunk] are full and [uniforms] is the one
         * that is written; a submission of many draws takes more, which stay with the slot
         */
        private val uniformChunks = mutableListOf(newUniformChunk())
        var uniformChunk = 0
        val uniforms: VulkanBuffer get() = uniformChunks[uniformChunk]
        var uniformOffset = 0L

        private fun newUniformChunk() =
            VulkanBuffer(device, UNIFORM_RING_SIZE, VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT, HostAccess.SEQUENTIAL_WRITE)

        /** goes on in the next buffer of uniform memory, false when the submission has [MAX_UNIFORM_CHUNKS] already */
        fun nextUniformChunk(): Boolean {
            if (uniformChunk + 1 >= MAX_UNIFORM_CHUNKS) return false
            uniforms.flush()
            uniformChunk++
            if (uniformChunk == uniformChunks.size) uniformChunks += newUniformChunk()
            uniformOffset = 0
            // sets hold the buffer of the uniforms, those made so far are of the buffer before
            descriptorSets.clear()
            return true
        }

        fun closeUniforms() = uniformChunks.forEach { it.close() }

        // index and stream memory are made when they are first used: threads that only dispatch or upload take none
        private val indicesMemory = lazy {
            VulkanBuffer(device, INDEX_RING_SIZE, VK_BUFFER_USAGE_INDEX_BUFFER_BIT, HostAccess.SEQUENTIAL_WRITE)
        }
        val indices: VulkanBuffer by indicesMemory
        var indexOffset = 0L
        private val streamMemory = lazy {
            VulkanBuffer(
                device, STREAM_SIZE,
                VK_BUFFER_USAGE_VERTEX_BUFFER_BIT or VK_BUFFER_USAGE_INDEX_BUFFER_BIT or VK_BUFFER_USAGE_STORAGE_BUFFER_BIT or
                        VK_BUFFER_USAGE_TRANSFER_SRC_BIT,
                HostAccess.SEQUENTIAL_WRITE
            )
        }
        val stream: VulkanBuffer by streamMemory
        var streamOffset = 0L

        /** flushes the memory of the submission that was written */
        fun flushMemory() {
            uniforms.flush()
            if (indicesMemory.isInitialized()) indices.flush()
            if (streamMemory.isInitialized()) stream.flush()
        }
        val pools = mutableListOf<Long>()
        var poolIndex = 0
        val completions = mutableListOf<() -> Unit>()

        /** the descriptor sets made in this slot by what they hold, see [cachedDescriptorSet] */
        val descriptorSets = HashMap<Any, Long>()

        /** the submission the GPU works on with this slot, -1 when it has none */
        var pending = -1L

        private fun allocateCommandBuffer(): VkCommandBuffer = stackPush().use { stack ->
            val allocateInfo = VkCommandBufferAllocateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO)
                .commandPool(commandPool)
                .level(VK_COMMAND_BUFFER_LEVEL_PRIMARY)
                .commandBufferCount(1)
            val pCommandBuffer = stack.mallocPointer(1)
            check(vkAllocateCommandBuffers(device.device, allocateInfo, pCommandBuffer), "vkAllocateCommandBuffers")
            VkCommandBuffer(pCommandBuffer.get(0), device.device)
        }

        init {
            stackPush().use { stack ->
                val fenceInfo = VkFenceCreateInfo.calloc(stack).sType(VK_STRUCTURE_TYPE_FENCE_CREATE_INFO)
                val pFence = stack.mallocLong(1)
                check(vkCreateFence(device.device, fenceInfo, null, pFence), "vkCreateFence")
                fence = pFence.get(0)
            }
        }

        /** waits until the GPU has finished the submission of the slot, then makes it ready for the next */
        fun complete() {
            if (pending == -1L) return
            stackPush().use { stack ->
                check(vkWaitForFences(device.device, stack.longs(fence), true, Long.MAX_VALUE), "vkWaitForFences")
                check(vkResetFences(device.device, stack.longs(fence)), "vkResetFences")
            }
            completed = maxOf(completed, pending)
            pending = -1L
            part = 0
            pools.forEach { vkResetDescriptorPool(device.device, it, 0) }
            poolIndex = 0
            descriptorSets.clear()
            uniformChunk = 0
            uniformOffset = 0
            indexOffset = 0
            streamOffset = 0
            val callbacks = completions.toList()
            completions.clear()
            callbacks.forEach { it() }
        }

        fun destroy() {
            complete()
            vkDestroyFence(device.device, fence, null)
            commandBuffers.forEach { vkFreeCommandBuffers(device.device, commandPool, it) }
            pools.forEach { vkDestroyDescriptorPool(device.device, it, null) }
            closeUniforms()
            if (indicesMemory.isInitialized()) indices.close()
            if (streamMemory.isInitialized()) stream.close()
        }
    }

    private val slots = List(SUBMISSIONS_IN_FLIGHT) { Slot() }

    /** the number of the submission that is being recorded, no other recorder of the device has a submission of it */
    var submission = id shl SUBMISSION_BITS
        private set

    /**
     * Changes when descriptor sets made before can't be used again: with each submission, and when a submission goes
     * on in another buffer of uniform memory, see [reserve]
     */
    var setsEpoch = id shl SUBMISSION_BITS
        private set

    /** the number of the last submission the GPU has finished, one less than that of the first before any */
    @Volatile
    var completed = (id shl SUBMISSION_BITS) - 1
        private set

    /**
     * Has the GPU finished [submission], of this recorder or of another of the device? A negative number is of no
     * submission. Those of other recorders are finished once their thread has seen so, as it does when it flushes:
     * a thread flushes before it hands what it worked on to another, see [DriverVulkan].
     */
    fun finished(submission: Long): Boolean = when {
        submission < 0 -> true
        submission ushr SUBMISSION_BITS == id -> submission <= completed
        else -> device.recorder(submission ushr SUBMISSION_BITS)?.let { submission <= it.completed } ?: true
    }

    /** called before the commands are ended, to end the rendering the driver began */
    var beforeFlush: () -> Unit = {}

    private val uniformAlignment = device.limits.minUniformBufferOffsetAlignment.coerceAtLeast(16)
    private var retired = 0L

    /** is there work that has not been submitted? */
    var recording = false
        private set

    /** the slot of the submission that is being recorded */
    private val slot: Slot get() = slots[(submission % SUBMISSIONS_IN_FLIGHT).toInt()]

    private var closed = false

    /** the command buffer that is being recorded, it is begun when needed */
    val commandBuffer: VkCommandBuffer
        get() {
            if (!recording) begin()
            return slot.commandBuffer
        }

    /** begins recording in the slot of [submission], once the GPU has finished what it was used for before */
    private fun begin() {
        val slot = slot
        slot.complete()
        stackPush().use { stack ->
            val beginInfo = VkCommandBufferBeginInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO)
                .flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT)
            check(vkBeginCommandBuffer(slot.commandBuffer, beginInfo), "vkBeginCommandBuffer")
        }
        recording = true
    }

    /**
     * Copies [values] to the uniform memory of this submission.
     * @return the offset of the copy in [uniformBuffer]
     */
    fun uniforms(values: ByteBuffer): Long {
        val size = values.remaining().toLong()
        require(size <= UNIFORM_RING_SIZE) { "a uniform block of $size bytes is larger than the uniform memory" }
        if (!recording) begin()
        if (slot.uniformOffset + size > UNIFORM_RING_SIZE) {
            submit()
            begin()
        }
        val slot = slot
        val offset = slot.uniformOffset
        slot.uniforms.mapped!!.duplicate().position(offset.toInt()).put(values.duplicate())
        slot.uniformOffset = (offset + size + uniformAlignment - 1) / uniformAlignment * uniformAlignment
        uniformBytes += size
        return offset
    }

    /** the bytes copied to uniform memory so far, see [uniforms] */
    var uniformBytes = 0L
        private set

    /** the submissions made because the memory of a submission was full, see [reserve] */
    var submitsForMemory = 0L
        private set

    /** the buffer [uniforms] copies to */
    val uniformBuffer: Long get() = slot.uniforms.buffer

    /** the bytes [uniforms] takes for a block of [size] bytes, with the alignment of uniform buffer offsets */
    fun uniformSize(size: Int): Long = (size + uniformAlignment - 1) / uniformAlignment * uniformAlignment

    /**
     * Makes room for [uniformBytes] of uniforms and [indexBytes] of indices in the memory of this submission, so that
     * allocating them after this doesn't submit. Uniforms that don't fit in what is left go to another buffer of uniform
     * memory, without ending the rendering: only after [MAX_UNIFORM_CHUNKS] of them, or when the indices don't fit,
     * the submission is submitted. Indices that don't fit at all get memory of their own.
     */
    fun reserve(uniformBytes: Long, indexBytes: Long) {
        if (!recording) begin()
        val slot = slot
        val indicesFit = indexBytes > INDEX_RING_SIZE || slot.indexOffset + indexBytes <= INDEX_RING_SIZE
        if (indicesFit && slot.uniformOffset + uniformBytes > UNIFORM_RING_SIZE && slot.nextUniformChunk()) {
            setsEpoch++
            return
        }
        if (slot.uniformOffset + uniformBytes > UNIFORM_RING_SIZE || !indicesFit) {
            submitsForMemory++
            submit()
            begin()
        }
    }

    /**
     * Copies 32 bit [values] to the index memory of this submission.
     * @return the buffer and the offset in it the indices were copied to
     */
    fun indices(values: IntArray): Pair<Long, Long> {
        val size = values.size * 4L
        if (!recording) begin()
        if (size > INDEX_RING_SIZE) {
            val own = VulkanBuffer(device, size, VK_BUFFER_USAGE_INDEX_BUFFER_BIT, HostAccess.SEQUENTIAL_WRITE)
            own.mapped!!.asIntBuffer().put(values)
            own.flush()
            afterCompletion { own.close() }
            return own.buffer to 0L
        }
        if (slot.indexOffset + size > INDEX_RING_SIZE) {
            submit()
            begin()
        }
        val slot = slot
        val offset = slot.indexOffset
        slot.indices.mapped!!.duplicate().order(ByteOrder.nativeOrder()).position(offset.toInt()).asIntBuffer().put(values)
        slot.indexOffset = offset + size
        return slot.indices.buffer to offset
    }

    /** memory of a buffer for one submission, see [stream] */
    class StreamRegion(val buffer: VulkanBuffer, val offset: Long, val size: Long, val submission: Long)

    /**
     * Hands out [size] bytes of memory the CPU writes for buffers that are drawn in this submission, without
     * allocating: it is taken from the stream memory of the submission's slot, which is reused once the GPU has
     * finished the submission.
     * @return null when it doesn't fit in what is left of the stream memory
     */
    fun stream(size: Long): StreamRegion? {
        if (size > STREAM_SIZE / 4) return null
        if (!recording) begin()
        val slot = slot
        val offset = (slot.streamOffset + STREAM_ALIGNMENT - 1) / STREAM_ALIGNMENT * STREAM_ALIGNMENT
        if (offset + size > STREAM_SIZE) return null
        slot.streamOffset = offset + size
        return StreamRegion(slot.stream, offset, size, submission)
    }

    /**
     * The descriptor set of [layout] that holds what [key] stands for, made with [write] the first time in this
     * submission. Sets are made again for each submission: the uniform memory they refer to is the submission's.
     */
    fun cachedDescriptorSet(key: Any, layout: Long, write: (Long) -> Unit): Long {
        if (!recording) begin()
        val slot = slot
        return slot.descriptorSets[key] ?: descriptorSet(layout).also {
            write(it)
            slot.descriptorSets[key] = it
        }
    }

    /** allocates a descriptor set of [layout] that is valid until the GPU has finished this submission */
    fun descriptorSet(layout: Long): Long {
        if (!recording) begin()
        val slot = slot
        stackPush().use { stack ->
            while (true) {
                if (slot.poolIndex == slot.pools.size) {
                    slot.pools += createPool()
                }
                val allocateInfo = VkDescriptorSetAllocateInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO)
                    .descriptorPool(slot.pools[slot.poolIndex])
                    .pSetLayouts(stack.longs(layout))
                val pSet = stack.mallocLong(1)
                when (val result = vkAllocateDescriptorSets(device.device, allocateInfo, pSet)) {
                    VK_SUCCESS -> return pSet.get(0)
                    VK_ERROR_OUT_OF_POOL_MEMORY, VK_ERROR_FRAGMENTED_POOL -> slot.poolIndex++
                    else -> check(result, "vkAllocateDescriptorSets")
                }
            }
        }
    }

    private fun createPool(): Long {
        stackPush().use { stack ->
            val types = listOf(
                VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER_DYNAMIC, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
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
     * Asks to hold on to [bytes] of memory of a buffer that moves to fresh memory until the GPU has finished the
     * submissions that use it.
     * @param force hold on to it even beyond the budget
     * @return false when that exceeds the budget, then the caller flushes instead
     */
    fun retire(bytes: Long, force: Boolean = false): Boolean {
        if (!force && retired + bytes > RETIRE_BUDGET) return false
        retired += bytes
        afterCompletion { retired -= bytes }
        return true
    }

    /**
     * Runs [f] once the GPU has finished the work submitted and recorded so far, to release what it uses. Submissions
     * finish in the order they were submitted.
     */
    fun afterCompletion(f: () -> Unit) {
        when {
            recording -> slot.completions += f
            else -> {
                val last = slots.filter { it.pending != -1L }.maxByOrNull { it.pending }
                if (last != null) last.completions += f else f()
            }
        }
    }

    /** a semaphore a submission waits for in the stages of [stage] or signals, with the [value] of timeline semaphores */
    private class SemaphoreOperation(val semaphore: Long, val value: Long, val stage: Int)

    /** the timeline semaphores the next submission waits for, before the work recorded after they were asked for */
    private val pendingWaits = mutableListOf<SemaphoreOperation>()

    /** the timeline semaphores the next submission that ends a slot signals, after the work recorded so far */
    private val pendingSignals = mutableListOf<SemaphoreOperation>()

    /**
     * Makes the work recorded from now on wait in the stages of [stage] until the timeline semaphore [semaphore] has
     * reached [value]: the next submission, which holds that work, waits for it
     */
    fun waitFor(semaphore: Long, value: Long, stage: Int = VK_PIPELINE_STAGE_ALL_COMMANDS_BIT) {
        if (!recording) begin()
        pendingWaits += SemaphoreOperation(semaphore, value, stage)
    }

    /** signals the timeline semaphore [semaphore] with [value] once the GPU has finished the work recorded so far */
    fun signal(semaphore: Long, value: Long) {
        if (!recording) begin()
        pendingSignals += SemaphoreOperation(semaphore, value, 0)
    }

    /**
     * Submits [commandBuffer] to the queue with [fence], waiting for and signalling the binary semaphores [waits]
     * and [signals] and the timeline semaphores that are pending, the signals only when [signalTimelines] is true
     */
    private fun queueSubmit(
        commandBuffer: VkCommandBuffer,
        fence: Long,
        waits: List<SemaphoreOperation>,
        signals: List<SemaphoreOperation>,
        signalTimelines: Boolean
    ) = stackPush().use { stack ->
        val allWaits = waits + pendingWaits
        val allSignals = signals + if (signalTimelines) pendingSignals else emptyList()
        pendingWaits.clear()
        if (signalTimelines) pendingSignals.clear()
        val submitInfo = VkSubmitInfo.calloc(stack)
            .sType(VK_STRUCTURE_TYPE_SUBMIT_INFO)
            .pCommandBuffers(stack.pointers(commandBuffer))
        if (allWaits.isNotEmpty()) {
            submitInfo.waitSemaphoreCount(allWaits.size)
                .pWaitSemaphores(stack.longs(*allWaits.map { it.semaphore }.toLongArray()))
                .pWaitDstStageMask(stack.ints(*allWaits.map { it.stage }.toIntArray()))
        }
        if (allSignals.isNotEmpty()) {
            submitInfo.pSignalSemaphores(stack.longs(*allSignals.map { it.semaphore }.toLongArray()))
        }
        // the values of binary semaphores are ignored
        if (allWaits.size > waits.size || allSignals.size > signals.size) {
            val timeline = VkTimelineSemaphoreSubmitInfo.calloc(stack)
                .sType(VK12.VK_STRUCTURE_TYPE_TIMELINE_SEMAPHORE_SUBMIT_INFO)
                .pWaitSemaphoreValues(stack.longs(*allWaits.map { it.value }.toLongArray()))
                .pSignalSemaphoreValues(stack.longs(*allSignals.map { it.value }.toLongArray()))
            submitInfo.pNext(timeline.address())
        }
        device.withQueue { check(vkQueueSubmit(device.queue, submitInfo, fence), "vkQueueSubmit") }
    }

    /**
     * Submits the recorded work without waiting for it. The submission waits for [waitSemaphore] in the stages of
     * [waitStage] and signals [signalSemaphore] when it is done, when they are given, and the timeline semaphores asked
     * for with [waitFor] and [signal].
     */
    fun submit(waitSemaphore: Long = VK_NULL_HANDLE, waitStage: Int = 0, signalSemaphore: Long = VK_NULL_HANDLE) {
        if (!recording) {
            if (waitSemaphore == VK_NULL_HANDLE && signalSemaphore == VK_NULL_HANDLE) return
            begin()
        }
        beforeFlush()
        val slot = slot
        check(vkEndCommandBuffer(slot.commandBuffer), "vkEndCommandBuffer")
        recording = false
        slot.flushMemory()
        queueSubmit(
            slot.commandBuffer, slot.fence,
            if (waitSemaphore != VK_NULL_HANDLE) listOf(SemaphoreOperation(waitSemaphore, 0, waitStage)) else emptyList(),
            if (signalSemaphore != VK_NULL_HANDLE) listOf(SemaphoreOperation(signalSemaphore, 0, 0)) else emptyList(),
            signalTimelines = true
        )
        slot.pending = submission
        submission++
        setsEpoch++
    }

    /**
     * Submits the work recorded so far and goes on recording the same submission in another command buffer, which
     * keeps the memory and descriptor sets of the submission. For timestamps that are only taken where the work of a
     * submission ends: unlike [submit] it doesn't use up the slot of a submission, which the recording would wait for.
     */
    fun split() {
        if (!recording) return
        beforeFlush()
        val slot = slot
        check(vkEndCommandBuffer(slot.commandBuffer), "vkEndCommandBuffer")
        slot.flushMemory()
        // submissions finish in order, the fence of the last part tells when all parts are finished; the part waits
        // for what the work in it waits for, the last part signals
        queueSubmit(slot.commandBuffer, VK_NULL_HANDLE, emptyList(), emptyList(), signalTimelines = false)
        slot.part++
        stackPush().use { stack ->
            val beginInfo = VkCommandBufferBeginInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO)
                .flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT)
            check(vkBeginCommandBuffer(slot.commandBuffer, beginInfo), "vkBeginCommandBuffer")
        }
    }

    /**
     * Completes the submissions the GPU has finished, without waiting: their [afterCompletion] functions run now instead
     * of when their slots are used again
     */
    fun collectCompleted() {
        for (slot in slots.filter { it.pending != -1L }.sortedBy { it.pending }) {
            // submissions finish in order, the first that isn't finished holds back the ones after it
            if (vkGetFenceStatus(device.device, slot.fence) != VK_SUCCESS) return
            slot.complete()
        }
    }

    /** submits the recorded work and waits until the GPU has finished all submissions */
    fun flush() {
        submit()
        slots.filter { it.pending != -1L }.sortedBy { it.pending }.forEach { it.complete() }
    }

    /** waits for the work of the recorder and frees what it holds, its submissions are [finished] after this */
    override fun close() {
        if (closed) return
        closed = true
        flush()
        slots.forEach { it.destroy() }
        vkDestroyCommandPool(device.device, commandPool, null)
        device.unregisterRecorder(this)
    }
}

/**
 * Records a barrier between all memory accesses in [srcStage] of [srcAccess] before it and those in [dstStage] of
 * [dstAccess] after it, for buffers. Stages and accesses are those of synchronization2.
 */
fun memoryBarrier(commandBuffer: VkCommandBuffer, srcStage: Long, srcAccess: Long, dstStage: Long, dstAccess: Long) {
    stackPush().use { stack ->
        val barrier = VkMemoryBarrier2.calloc(1, stack)
            .sType(VK_STRUCTURE_TYPE_MEMORY_BARRIER_2)
            .srcStageMask(srcStage).srcAccessMask(srcAccess)
            .dstStageMask(dstStage).dstAccessMask(dstAccess)
        vkCmdPipelineBarrier2(
            commandBuffer,
            VkDependencyInfo.calloc(stack).sType(VK_STRUCTURE_TYPE_DEPENDENCY_INFO).pMemoryBarriers(barrier)
        )
    }
}

/** the work before a transfer of a buffer, which may read or write it in any stage */
internal fun beforeTransfer(commandBuffer: VkCommandBuffer, write: Boolean) = memoryBarrier(
    commandBuffer,
    VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT, VK_ACCESS_2_MEMORY_READ_BIT or VK_ACCESS_2_MEMORY_WRITE_BIT,
    VK_PIPELINE_STAGE_2_ALL_TRANSFER_BIT, if (write) VK_ACCESS_2_TRANSFER_WRITE_BIT or VK_ACCESS_2_TRANSFER_READ_BIT else VK_ACCESS_2_TRANSFER_READ_BIT
)

/** the work after a transfer to a buffer, which may read or write it in any stage */
internal fun afterTransfer(commandBuffer: VkCommandBuffer) = memoryBarrier(
    commandBuffer,
    VK_PIPELINE_STAGE_2_ALL_TRANSFER_BIT, VK_ACCESS_2_TRANSFER_WRITE_BIT,
    VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT, VK_ACCESS_2_MEMORY_READ_BIT or VK_ACCESS_2_MEMORY_WRITE_BIT
)

/** the stages and accesses of the work that uses an image in [layout], for the barriers between layouts */
private fun layoutAccess(layout: Int): Pair<Long, Long> = when (layout) {
    VK_IMAGE_LAYOUT_UNDEFINED -> VK_PIPELINE_STAGE_2_NONE to VK_ACCESS_2_NONE
    VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL -> VK_PIPELINE_STAGE_2_COLOR_ATTACHMENT_OUTPUT_BIT to
            (VK_ACCESS_2_COLOR_ATTACHMENT_READ_BIT or VK_ACCESS_2_COLOR_ATTACHMENT_WRITE_BIT)
    // the samples of depth attachments are resolved as color attachments are written, at the end of a rendering
    VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL ->
        (VK_PIPELINE_STAGE_2_EARLY_FRAGMENT_TESTS_BIT or VK_PIPELINE_STAGE_2_LATE_FRAGMENT_TESTS_BIT or
                VK_PIPELINE_STAGE_2_COLOR_ATTACHMENT_OUTPUT_BIT) to
                (VK_ACCESS_2_DEPTH_STENCIL_ATTACHMENT_READ_BIT or VK_ACCESS_2_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT or
                        VK_ACCESS_2_COLOR_ATTACHMENT_WRITE_BIT)
    // sampled, and read by the depth and stencil tests of renderings that don't write them
    VK_IMAGE_LAYOUT_DEPTH_STENCIL_READ_ONLY_OPTIMAL -> VK_PIPELINE_STAGE_2_ALL_GRAPHICS_BIT or VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT to
            (VK_ACCESS_2_SHADER_SAMPLED_READ_BIT or VK_ACCESS_2_DEPTH_STENCIL_ATTACHMENT_READ_BIT)
    VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL -> VK_PIPELINE_STAGE_2_ALL_GRAPHICS_BIT or VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT to
            VK_ACCESS_2_SHADER_SAMPLED_READ_BIT
    VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL -> VK_PIPELINE_STAGE_2_ALL_TRANSFER_BIT to VK_ACCESS_2_TRANSFER_READ_BIT
    VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL -> VK_PIPELINE_STAGE_2_ALL_TRANSFER_BIT to VK_ACCESS_2_TRANSFER_WRITE_BIT
    else -> VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT to (VK_ACCESS_2_MEMORY_READ_BIT or VK_ACCESS_2_MEMORY_WRITE_BIT)
}

/**
 * Records the barrier that puts the image in [layout] for the work that follows, after the work that used it in its
 * current layout. Images that are only read stay as they are, images that are written are put behind a barrier even
 * when their layout doesn't change. The layout for sampling is the image's own, see [VulkanImage.sampledLayout].
 */
fun VulkanImage.prepare(commandBuffer: VkCommandBuffer, layout: Int) {
    pendingClear?.let {
        pendingClear = null
        it()
    }
    @Suppress("NAME_SHADOWING") val layout = if (layout == VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL) sampledLayout else layout
    if (this.layout == layout && layout == sampledLayout) return
    val (srcStage, srcAccess) = layoutAccess(this.layout)
    val (dstStage, dstAccess) = layoutAccess(layout)
    transition(commandBuffer, layout, srcStage, srcAccess, dstStage, dstAccess)
}
