package org.openrndr.internal.vulkan

import org.lwjgl.system.MemoryStack.stackPush
import org.lwjgl.vulkan.EXTDebugUtils.VK_STRUCTURE_TYPE_DEBUG_UTILS_LABEL_EXT
import org.lwjgl.vulkan.EXTDebugUtils.vkCmdBeginDebugUtilsLabelEXT
import org.lwjgl.vulkan.EXTDebugUtils.vkCmdEndDebugUtilsLabelEXT
import org.lwjgl.vulkan.VK10.*
import org.lwjgl.vulkan.VK12.vkResetQueryPool
import org.lwjgl.vulkan.VK13.VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT
import org.lwjgl.vulkan.VK13.vkCmdWriteTimestamp2
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkDebugUtilsLabelEXT
import org.lwjgl.vulkan.VkQueryPoolCreateInfo
import org.openrndr.draw.GpuProfile
import org.openrndr.draw.GpuTimer

/**
 * Pairs of timestamp queries of a ring of [QUERY_PAIRS], for GPU timers and the GPU times of [GpuProfile]. Queries
 * are reset by the CPU once the submission that wrote them has finished, a pair whose submission hasn't finished yet
 * is not reused and the measurement that would use it is not made: timestamps never wait for the GPU.
 */
internal class TimestampsVulkan(private val device: VulkanDevice, private val recorder: CommandRecorderVulkan) : AutoCloseable {
    val supported = device.timestampBits > 0 && device.hasHostQueryReset

    private val pool: Long = if (!supported) VK_NULL_HANDLE else stackPush().use { stack ->
        val info = VkQueryPoolCreateInfo.calloc(stack)
            .sType(VK_STRUCTURE_TYPE_QUERY_POOL_CREATE_INFO)
            .queryType(VK_QUERY_TYPE_TIMESTAMP)
            .queryCount(QUERY_PAIRS * 2)
        val pPool = stack.mallocLong(1)
        check(vkCreateQueryPool(device.device, info, null, pPool), "vkCreateQueryPool")
        pPool.get(0).also { vkResetQueryPool(device.device, it, 0, QUERY_PAIRS * 2) }
    }

    /**
     * Submits the work recorded so far when timestamps are only taken where the work of a submission ends, see
     * [CommandRecorderVulkan.split]. Timestamps measure the work between them when each is followed by a split. Outside
     * of rendering only.
     */
    fun split() {
        if (device.submissionTimestamps) recorder.split()
    }

    /** the submission each pair was written in, -1 for pairs that are free */
    private val submissions = LongArray(QUERY_PAIRS) { -1L }
    private var next = 0

    /** the valid bits of the timestamps, the higher bits are masked */
    private val mask = if (device.timestampBits >= 64) -1L else (1L shl device.timestampBits) - 1

    /**
     * Writes the first timestamp of a pair after the work recorded so far, returns the pair or -1 when the next pair is
     * still in use
     */
    fun begin(cmd: VkCommandBuffer): Int {
        if (!supported) return -1
        val pair = next
        val written = submissions[pair]
        if (written != -1L) {
            // the results of a pair are read before it is reused, or it is in use by the GPU
            if (written > recorder.completed) return -1
            vkResetQueryPool(device.device, pool, pair * 2, 2)
            submissions[pair] = -1L
        }
        next = (next + 1) % QUERY_PAIRS
        vkCmdWriteTimestamp2(cmd, VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT, pool, pair * 2)
        submissions[pair] = recorder.submission
        return pair
    }

    /** writes the second timestamp of [pair] after the work recorded since [begin] */
    fun end(cmd: VkCommandBuffer, pair: Int) {
        if (pair < 0) return
        vkCmdWriteTimestamp2(cmd, VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT, pool, pair * 2 + 1)
        submissions[pair] = recorder.submission
    }

    /** has the GPU finished the submission [pair] was written in? */
    fun available(pair: Int) = submissions[pair] != -1L && submissions[pair] <= recorder.completed

    /** the nanoseconds between the timestamps of [pair] once [available], null when they can't be compared */
    fun nanoseconds(pair: Int): Long? = stackPush().use { stack ->
        val results = stack.mallocLong(2)
        val result = vkGetQueryPoolResults(device.device, pool, pair * 2, 2, results, 8, VK_QUERY_RESULT_64_BIT)
        if (result != VK_SUCCESS) return null
        val ticks = (results.get(1) and mask) - (results.get(0) and mask)
        if (ticks < 0) null else (ticks * device.limits.timestampPeriod.toDouble()).toLong()
    }

    /** the measurements of [GpuProfile.gpuTime] that were made and whose results haven't been read */
    private val profiled = ArrayDeque<Pair<Int, GpuProfile.Counters>>()

    /** starts timing a dispatch or draw of [counters] */
    fun beginProfiled(cmd: VkCommandBuffer, counters: GpuProfile.Counters): Int {
        collectProfiled()
        return begin(cmd).also { if (it >= 0) profiled.addLast(it to counters) }
    }

    /** adds the times of the measurements whose submissions have finished to their counters, oldest first */
    fun collectProfiled() {
        while (profiled.isNotEmpty() && available(profiled.first().first)) {
            val (pair, counters) = profiled.removeFirst()
            nanoseconds(pair)?.let {
                counters.gpuNanoseconds += it
                counters.timedRuns++
            }
            vkResetQueryPool(device.device, pool, pair * 2, 2)
            submissions[pair] = -1L
        }
    }

    override fun close() {
        if (pool != VK_NULL_HANDLE) vkDestroyQueryPool(device.device, pool, null)
    }

    companion object {
        /**
         * MoltenVK keeps the timestamps of a pool in a Metal counter sample buffer, of at most 32 KiB: 4096 timestamps.
         * Larger pools are emulated, with timestamps of the CPU.
         */
        const val QUERY_PAIRS = 2048
    }
}

/** opens a debug label named [name] in [cmd] for GPU traces, when debug labels are available */
internal fun beginLabel(device: VulkanDevice, cmd: VkCommandBuffer, name: String) {
    if (!device.hasDebugUtils) return
    stackPush().use { stack ->
        val label = VkDebugUtilsLabelEXT.calloc(stack).sType(VK_STRUCTURE_TYPE_DEBUG_UTILS_LABEL_EXT).pLabelName(stack.UTF8(name))
        vkCmdBeginDebugUtilsLabelEXT(cmd, label)
    }
}

/** closes the label [beginLabel] opened */
internal fun endLabel(device: VulkanDevice, cmd: VkCommandBuffer) {
    if (device.hasDebugUtils) vkCmdEndDebugUtilsLabelEXT(cmd)
}

/**
 * A [GpuTimer] of the Vulkan backend: the GPU time between two timestamps of the recorded work. The result of a
 * measurement is available once the GPU has finished the submission it ended in. Beginning and ending end the
 * rendering that is going on. On Apple GPUs, whose timestamps are taken where the parts of a submission end, beginning
 * and ending also split the submission into parts: a measurement then includes the time the GPU waits for the CPU to
 * submit the work.
 */
class GpuTimerVulkan internal constructor(private val driver: DriverVulkan, private val timestamps: TimestampsVulkan) : GpuTimer {
    override val isSupported: Boolean get() = timestamps.supported

    private val pending = ArrayDeque<Int>()
    private var running = -1
    private var begun = false
    private var destroyed = false

    override var elapsedNanoseconds: Long? = null
        get() {
            collect()
            return field
        }
        private set

    override fun begin() {
        check(!destroyed) { "the timer is destroyed" }
        check(!begun) { "the timer has begun already" }
        begun = true
        collect()
        driver.endRendering()
        running = timestamps.begin(driver.recorder.commandBuffer)
        timestamps.split()
    }

    override fun end() {
        check(begun) { "the timer has not begun" }
        begun = false
        if (running >= 0) {
            driver.endRendering()
            timestamps.end(driver.recorder.commandBuffer, running)
            timestamps.split()
            pending.addLast(running)
        }
        running = -1
    }

    private fun collect() {
        while (pending.isNotEmpty() && timestamps.available(pending.first())) {
            timestamps.nanoseconds(pending.removeFirst())?.let { elapsedNanoseconds = it }
        }
    }

    override fun destroy() {
        destroyed = true
    }
}
