package org.openrndr.internal.vulkan

import org.lwjgl.system.MemoryUtil.memCalloc
import org.lwjgl.system.MemoryUtil.memFree
import java.nio.ByteBuffer

/** at most this many unused memories of a buffer are kept for reuse */
private const val MAX_FREE_MEMORIES = 2

/** where a buffer is bound for a draw: a buffer and the offset of the contents in it */
class BufferBinding(val buffer: Long, val offset: Long)

/**
 * The memory of a vertex or index buffer that the CPU writes and draws read.
 *
 * Writing to memory that submitted or recorded draws still read would change what they draw, so a write to a buffer
 * that is in use goes to fresh memory. All writes also go to [mirror], a copy of the contents on the CPU, from which
 * fresh memory is filled in the ranges draws read, when they read them. A buffer that is written as a whole or in the
 * range that is drawn, as the Drawer does, is never copied.
 *
 * Fresh memory of buffers up to a quarter of the stream memory is taken from the stream memory of the submission that
 * is recorded, [CommandRecorderVulkan.stream], which costs no allocation. It holds the contents for that submission
 * only, the next draw in a later submission takes the buffer's own memory again, or another region when the GPU still
 * reads its own memory. The own memory is out of date while the contents are elsewhere, it is filled again when the
 * GPU no longer reads it. Larger buffers take stream memory for their head only, from their start to the end of what
 * is written or drawn, when that is small enough: the Drawer writes large buffers from their start and draws what it
 * wrote. Otherwise they move to new memory of their own, [CommandRecorderVulkan.retire] limits how much unfinished
 * submissions may hold on to, a write beyond that flushes.
 *
 * The mirror is made at the first write, buffers that are never written, like the large buffers of the Drawer that
 * only large shapes need, take no memory on the CPU. It is allocated outside of the Java heap and freed when the
 * buffer is closed.
 *
 * A buffer that shaders may write, bound as a storage buffer, is [gpuOwned]: its contents stay in its own memory and
 * the mirror is dropped, it would not stay true. Writes are then copied to the memory in the order of the recorded
 * work and reads copy it back, as for shader storage buffers.
 */
class VersionedBufferVulkan(private val driver: DriverVulkan, val size: Long, private val usage: Int) : AutoCloseable {
    private var mirrorBuffer: ByteBuffer? = null

    /** a copy of the contents of the buffer on the CPU, zeros until it is written */
    val mirror: ByteBuffer
        get() = mirrorBuffer ?: memCalloc(size.toInt()).also { mirrorBuffer = it }

    private val recorder get() = driver.recorder

    /** the buffer's own memory */
    private var own = allocate()

    /** the ranges of [own] that hold the contents of [mirror], unless [ownStale] */
    private val ownValid = ByteRanges()

    /** the submission of the last draw that read [own] */
    private var ownUsedIn = -1L

    /** was the buffer written elsewhere while [own] was in use? Then [ownValid] is out of date */
    private var ownStale = false

    /**
     * the region of stream memory that holds the contents for the submission that is recorded, from the start of the
     * buffer: all of them, or their head when the region is smaller than the buffer
     */
    private var stream: CommandRecorderVulkan.StreamRegion? = null
    private val streamValid = ByteRanges()

    /** the end of what was ever written, the contents beyond it are undefined */
    private var writtenEnd = 0L

    /** did a recorded draw read [stream]? Then a write needs another region */
    private var streamUsed = false

    private val free = ArrayDeque<VulkanBuffer>()
    private var closed = false

    /** do shaders write the buffer? Then [own] holds its contents, see [makeGpuOwned] */
    var gpuOwned = false
        private set

    /**
     * Makes the buffer one that shaders may write: its contents are put in its own memory, which doesn't move after
     * this, and the copy on the CPU is dropped.
     * @return the memory of the buffer
     */
    fun makeGpuOwned(): VulkanBuffer {
        if (gpuOwned) return own
        val mirrorBuffer = mirrorBuffer
        if (mirrorBuffer != null) {
            // the own memory is written from the mirror once the GPU no longer reads it
            if (ownInUse) driver.flush()
            if (ownStale) {
                ownValid.clear()
                ownStale = false
            }
            fill(own, ownValid, 0, size)
            memFree(mirrorBuffer)
            this.mirrorBuffer = null
        }
        stream = null
        gpuOwned = true
        return own
    }

    /** how often the buffer was written elsewhere than its own memory, for tests */
    var moves = 0
        private set

    /** how often the buffer was given new memory of its own, or flushed to keep it, for tests */
    var ownMoves = 0
        private set

    /**
     * did a draw read more beyond the head that was streamed than stream memory holds? Draws with indices or commands
     * read all of a buffer. Its head is not streamed again: every such draw would move it to new memory, which can't
     * flush while a draw is recorded
     */
    private var readBeyondHead = false

    /**
     * Stream memory for the head of the contents until [end], or for all of them: the small buffers of the Drawer are
     * mostly written and drawn in part, the stream memory of a submission lasts for more of their heads
     */
    private fun streamUntil(end: Long): CommandRecorderVulkan.StreamRegion? {
        if (!readBeyondHead && end in 1 until size) {
            recorder.stream(end)?.let { return it }
        }
        return recorder.stream(size)
    }

    private fun allocate() = VulkanBuffer(driver.device, size, usage, HostAccess.SEQUENTIAL_WRITE)

    private val ownInUse: Boolean get() = ownUsedIn > recorder.completed

    /** the stream region, while it belongs to the submission that is recorded */
    private val activeStream: CommandRecorderVulkan.StreamRegion?
        get() = stream?.takeIf { recorder.recording && it.submission == recorder.submission }

    /** writes [data] at [offset] */
    fun write(data: ByteBuffer, offset: Int) {
        val length = data.remaining()
        require(offset >= 0 && offset + length <= size) { "writing $length bytes at $offset exceeds the $size bytes of the buffer" }
        if (gpuOwned) {
            uploadToBuffer(driver, own, offset.toLong(), data)
            return
        }
        mirror.duplicate().position(offset).put(data.duplicate())
        val start = offset.toLong()
        val end = start + length
        if (end > writtenEnd) writtenEnd = end

        val active = activeStream
        if (active != null && !streamUsed && end <= active.size) {
            copy(active, streamValid, start, end)
            return
        }
        if (!ownInUse) {
            stream = null
            if (ownStale) {
                ownValid.clear()
                ownStale = false
            }
            copy(own, ownValid, start, end)
            return
        }
        moves++
        val region = streamUntil(end)
        if (region != null) {
            stream = region
            streamValid.clear()
            streamUsed = false
            ownStale = true
            copy(region, streamValid, start, end)
            return
        }
        stream = null
        moveOwn()
        copy(own, ownValid, start, end)
    }

    /**
     * Gives the buffer new memory of its own, the old is reused once the GPU is done with it. Beyond the budget it
     * flushes and keeps the memory, unless [mayFlush] is false, while a draw is recorded, then it goes over the budget.
     */
    private fun moveOwn(mayFlush: Boolean = true) {
        ownMoves++
        if (recorder.retire(size, force = !mayFlush)) {
            val retired = own
            own = free.removeFirstOrNull() ?: allocate()
            recorder.afterCompletion {
                if (closed || free.size >= MAX_FREE_MEMORIES) retired.close() else free.addLast(retired)
            }
        } else {
            driver.flush()
        }
        ownValid.clear()
        ownStale = false
    }

    /** reads the contents from [offset] to [target], from the copy on the CPU or from the GPU when it is [gpuOwned] */
    fun read(target: ByteBuffer, offset: Int) {
        if (gpuOwned) {
            downloadFromBuffer(driver, own, offset.toLong(), minOf(target.remaining(), (size - offset).toInt()), target)
            return
        }
        val source = mirror.duplicate()
        source.position(offset).limit(offset + minOf(target.remaining(), (size - offset).toInt()))
        target.duplicate().put(source)
    }

    /**
     * Makes memory hold the contents from [start] to [end] for a draw that is recorded now.
     * @return where to bind the buffer
     */
    fun prepare(start: Long = 0, end: Long = size): BufferBinding {
        val s = start.coerceIn(0, size)
        // nothing was written beyond the end of what was written: a draw with indices, which may read all of the
        // buffer, doesn't read there
        val e = end.coerceIn(0, size).coerceAtMost(maxOf(s, writtenEnd))
        // the contents of a buffer that was never written are undefined, as in OpenGL, those of a buffer that is
        // owned by the GPU are in its own memory
        if (mirrorBuffer == null || gpuOwned) {
            ownUsedIn = recorder.submission
            return BufferBinding(own.buffer, 0)
        }
        // a region that holds the head of the contents only serves draws within it
        val active = activeStream
        val beyondHead = active != null && e > active.size
        active?.takeIf { e <= it.size }?.let { region ->
            fill(region, streamValid, s, e)
            streamUsed = true
            return BufferBinding(region.buffer.buffer, region.offset)
        }
        stream = null
        if (ownStale) {
            if (ownInUse) {
                // the own memory is out of date and the GPU still reads it, the contents go elsewhere again
                val region = streamUntil(e)
                if (region != null) {
                    stream = region
                    streamValid.clear()
                    fill(region, streamValid, s, e)
                    streamUsed = true
                    return BufferBinding(region.buffer.buffer, region.offset)
                }
                if (beyondHead) readBeyondHead = true
                moveOwn(mayFlush = false)
            } else {
                ownValid.clear()
                ownStale = false
            }
        }
        fill(own, ownValid, s, e)
        ownUsedIn = recorder.submission
        return BufferBinding(own.buffer, 0)
    }

    private fun fill(region: CommandRecorderVulkan.StreamRegion, valid: ByteRanges, start: Long, end: Long) {
        for ((gapStart, gapEnd) in valid.missing(start, end)) copy(region, valid, gapStart, gapEnd)
    }

    private fun fill(memory: VulkanBuffer, valid: ByteRanges, start: Long, end: Long) {
        for ((gapStart, gapEnd) in valid.missing(start, end)) copy(memory, valid, gapStart, gapEnd)
    }

    private fun copy(region: CommandRecorderVulkan.StreamRegion, valid: ByteRanges, start: Long, end: Long) {
        if (end <= start) return
        val source = mirror.duplicate()
        source.position(start.toInt()).limit(end.toInt())
        // the stream memory is flushed when the submission is submitted
        region.buffer.mapped!!.duplicate().position((region.offset + start).toInt()).put(source)
        valid.add(start, end)
    }

    private fun copy(memory: VulkanBuffer, valid: ByteRanges, start: Long, end: Long) {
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
        val last = own
        recorder.afterCompletion {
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
