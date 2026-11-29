package org.openrndr.internal.gl3

import org.openrndr.draw.GpuTimer
import org.openrndr.internal.Driver

/** the timer that is between begin and end, time elapsed queries can not overlap */
private var activeTimer: GpuTimerGL3? = null

/**
 * A [GpuTimer] that measures with time elapsed queries. It cycles through [queryCount] queries so that it never
 * waits for the result of a measurement: when all of them are still pending, the oldest measurement is lost.
 */
class GpuTimerGL3(override val isSupported: Boolean, private val disjointQueries: Boolean) : GpuTimer {
    private val queryCount = 4
    private val queries = if (isSupported) IntArray(queryCount) { glGenQueries() } else IntArray(0)

    /** the queries that have ended and whose results have not been read, oldest first */
    private val pending = ArrayDeque<Int>()
    private var next = 0
    private var running = false
    private var destroyed = false

    override var elapsedNanoseconds: Long? = null
        get() {
            collect()
            return field
        }
        private set

    override fun begin() {
        check(!destroyed) { "the timer is destroyed" }
        if (!isSupported) return
        check(!running) { "the timer has begun already" }
        check(activeTimer == null) { "another timer has begun, timers can not be nested or overlap" }
        collect()
        val query = queries[next]
        // a query that is still pending is reused, its measurement is lost
        pending.remove(query)
        next = (next + 1) % queryCount
        if (disjointQueries) {
            // reading GPU_DISJOINT clears it, a disjoint event from before this measurement does not count
            glGetInteger(GL_GPU_DISJOINT_EXT)
        }
        glBeginQuery(GL_TIME_ELAPSED, query)
        debugGLErrors { "failed to begin a time elapsed query" }
        running = true
        activeTimer = this
    }

    override fun end() {
        if (!isSupported) return
        check(running) { "the timer has not begun" }
        glEndQuery(GL_TIME_ELAPSED)
        debugGLErrors { "failed to end a time elapsed query" }
        pending.addLast(queries[(next + queryCount - 1) % queryCount])
        running = false
        activeTimer = null
    }

    /** reads the results of the pending queries that are available, in the order they ended */
    private fun collect() {
        while (pending.isNotEmpty()) {
            val query = pending.first()
            if (glGetQueryObjectui(query, GL_QUERY_RESULT_AVAILABLE) == 0) return
            val elapsed = glGetQueryObjectui64(query, GL_QUERY_RESULT)
            pending.removeFirst()
            // after a disjoint event, such as a change of the GPU clock, the results that are available are unreliable
            if (!disjointQueries || glGetInteger(GL_GPU_DISJOINT_EXT) == 0) {
                elapsedNanoseconds = elapsed
            }
        }
    }

    override fun destroy() {
        if (destroyed) return
        destroyed = true
        if (running) {
            glEndQuery(GL_TIME_ELAPSED)
            activeTimer = null
        }
        queries.forEach { glDeleteQueries(it) }
    }

    companion object {
        /** a timer for the current context, which measures when the driver supports time elapsed queries */
        fun create(): GpuTimerGL3 {
            val driver = Driver.instance as DriverGL3
            return when (driver.version.type) {
                // time elapsed queries are core in OpenGL 3.3
                DriverTypeGL.GL -> GpuTimerGL3(isSupported = true, disjointQueries = false)
                DriverTypeGL.GLES -> {
                    val supported = "GL_EXT_disjoint_timer_query" in driver.extensions
                    GpuTimerGL3(isSupported = supported, disjointQueries = supported)
                }
            }
        }
    }
}
