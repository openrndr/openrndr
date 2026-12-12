package org.openrndr.internal.vulkan

import org.lwjgl.system.MemoryUtil.memCalloc
import org.lwjgl.system.MemoryUtil.memFree
import java.nio.ByteBuffer

/** at most this many unused memories of a buffer are kept for reuse */
private const val MAX_FREE_MEMORIES = 2

/**
 * The memory of a vertex or index buffer that the CPU writes and draws read.
 *
 * Writing to memory that recorded draws still read would change what they draw, so a write to a buffer that is in
 * use moves it to fresh memory, the old memory is reused once the GPU is done with it. All writes also go to [mirror],
 * a copy of the contents on the CPU, from which the fresh memory is filled in the ranges draws read, when they read
 * them. A buffer that is written as a whole or in the range that is drawn, as the Drawer does, is never copied.
 *
 * Moving takes memory, [CommandRecorderVulkan.retire] limits how much the recorded work may hold on to, a write
 * beyond that flushes and reuses the memory.
 *
 * The mirror is made at the first write, buffers that are never written, like the large buffers of the Drawer that
 * only large shapes need, take no memory on the CPU. It is allocated outside of the Java heap and freed when the
 * buffer is closed.
 */
class VersionedBufferVulkan(private val driver: DriverVulkan, val size: Long, private val usage: Int) : AutoCloseable {
    private var mirrorBuffer: ByteBuffer? = null

    /** a copy of the contents of the buffer on the CPU, zeros until it is written */
    val mirror: ByteBuffer
        get() = mirrorBuffer ?: memCalloc(size.toInt()).also { mirrorBuffer = it }

    private var memory = allocate()

    /** the ranges of [memory] that hold the contents of [mirror] */
    private val valid = ByteRanges()

    /** the submission of the last draw that read [memory] */
    private var usedIn = -1L

    private val free = ArrayDeque<VulkanBuffer>()
    private var closed = false

    /** how often the buffer was moved to fresh memory, for tests */
    var moves = 0
        private set

    private fun allocate() = VulkanBuffer(driver.device, size, usage, HostAccess.SEQUENTIAL_WRITE)

    private val inUse: Boolean get() = usedIn == driver.recorder.submission && driver.recorder.recording

    /** writes [data] at [offset] */
    fun write(data: ByteBuffer, offset: Int) {
        val length = data.remaining()
        require(offset >= 0 && offset + length <= size) { "writing $length bytes at $offset exceeds the $size bytes of the buffer" }
        mirror.duplicate().position(offset).put(data.duplicate())
        if (inUse) {
            if (driver.recorder.retire(size)) {
                val retired = memory
                memory = free.removeFirstOrNull() ?: allocate()
                valid.clear()
                moves++
                driver.recorder.afterCompletion {
                    if (closed || free.size >= MAX_FREE_MEMORIES) retired.close() else free.addLast(retired)
                }
            } else {
                driver.flush()
            }
        }
        copy(offset.toLong(), offset.toLong() + length)
    }

    /** reads the contents from [offset] to [target], from the copy on the CPU */
    fun read(target: ByteBuffer, offset: Int) {
        val source = mirror.duplicate()
        source.position(offset).limit(offset + minOf(target.remaining(), (size - offset).toInt()))
        target.duplicate().put(source)
    }

    /**
     * Makes the memory hold the contents from [start] to [end] for a draw that is recorded now.
     * @return the buffer to bind
     */
    fun prepare(start: Long = 0, end: Long = size): Long {
        // the contents of a buffer that was never written are undefined, as in OpenGL
        if (mirrorBuffer == null) {
            usedIn = driver.recorder.submission
            return memory.buffer
        }
        for ((gapStart, gapEnd) in valid.missing(start.coerceIn(0, size), end.coerceIn(0, size))) {
            copy(gapStart, gapEnd)
        }
        usedIn = driver.recorder.submission
        return memory.buffer
    }

    private fun copy(start: Long, end: Long) {
        if (end <= start) return
        val source = mirror.duplicate()
        source.position(start.toInt()).limit(end.toInt())
        memory.mapped!!.duplicate().position(start.toInt()).put(source)
        memory.flush()
        valid.add(start, end)
    }

    override fun close() {
        if (closed) return
        closed = true
        mirrorBuffer?.let { memFree(it) }
        mirrorBuffer = null
        val last = memory
        driver.recorder.afterCompletion {
            last.close()
            free.forEach { it.close() }
            free.clear()
        }
    }
}

/** disjoint, sorted byte ranges */
class ByteRanges {
    private val ranges = mutableListOf<LongArray>()

    fun clear() = ranges.clear()

    /** adds [start] until [end], merging it with the ranges it touches */
    fun add(start: Long, end: Long) {
        if (end <= start) return
        var s = start
        var e = end
        val iterator = ranges.iterator()
        var index = 0
        var insertAt = -1
        while (iterator.hasNext()) {
            val range = iterator.next()
            when {
                range[1] < s -> index++
                range[0] > e -> {
                    if (insertAt == -1) insertAt = index
                    index++
                }
                else -> {
                    s = minOf(s, range[0])
                    e = maxOf(e, range[1])
                    iterator.remove()
                }
            }
        }
        ranges.add(if (insertAt == -1) ranges.size else insertAt, longArrayOf(s, e))
    }

    /** the parts of [start] until [end] that are in no range */
    fun missing(start: Long, end: Long): List<Pair<Long, Long>> {
        val gaps = mutableListOf<Pair<Long, Long>>()
        var position = start
        for (range in ranges) {
            if (range[1] <= position) continue
            if (range[0] >= end) break
            if (range[0] > position) gaps += position to range[0]
            position = maxOf(position, range[1])
            if (position >= end) break
        }
        if (position < end) gaps += position to end
        return gaps
    }

    override fun toString() = ranges.joinToString { "[${it[0]}, ${it[1]})" }
}
