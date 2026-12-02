package org.openrndr.internal.gl3

import io.github.oshai.kotlinlogging.KotlinLogging
import org.openrndr.draw.GpuProfile

private val logger = KotlinLogging.logger {}

/**
 * Times dispatches and draws with pairs of timestamp queries for [GpuProfile.gpuTime], one per context. Results are
 * read when they are available, the oldest first, without waiting for the GPU. While [MAX_PENDING] measurements are
 * pending, no new ones are started.
 */
internal class GpuTimestampsGL3(private val disjointQueries: Boolean) {
    private class Measurement(val begin: Int, val end: Int) {
        lateinit var counters: GpuProfile.Counters
        var disjointEventsAtBegin = 0L
    }

    private val free = ArrayDeque<Measurement>()
    private val pending = ArrayDeque<Measurement>()

    /** starts a measurement for [counters], returns it or null when too many are pending */
    fun begin(counters: GpuProfile.Counters): Any? {
        collect()
        if (pending.size >= MAX_PENDING) return null
        val measurement = free.removeFirstOrNull() ?: Measurement(glGenQueries(), glGenQueries())
        measurement.counters = counters
        if (disjointQueries) {
            measurement.disjointEventsAtBegin = pollDisjoint()
        }
        glQueryCounter(measurement.begin, GL_TIMESTAMP)
        return measurement
    }

    /** ends the measurement [begin] returned */
    fun end(measurement: Any?) {
        if (measurement == null) return
        measurement as Measurement
        glQueryCounter(measurement.end, GL_TIMESTAMP)
        pending.addLast(measurement)
    }

    /** reads the measurements whose results are available, in the order they ended */
    fun collect() {
        while (pending.isNotEmpty()) {
            val measurement = pending.first()
            if (glGetQueryObjectui(measurement.end, GL_QUERY_RESULT_AVAILABLE) == 0) return
            val begin = glGetQueryObjectui64(measurement.begin, GL_QUERY_RESULT)
            val end = glGetQueryObjectui64(measurement.end, GL_QUERY_RESULT)
            pending.removeFirst()
            free.addLast(measurement)
            // after a disjoint event, such as a change of the GPU clock, the timestamps can't be compared
            val disjoint = disjointQueries && pollDisjoint() != measurement.disjointEventsAtBegin
            if (!disjoint && end >= begin) {
                measurement.counters.gpuNanoseconds += end - begin
                measurement.counters.timedRuns++
            }
        }
    }

    companion object {
        private const val MAX_PENDING = 4096

        /** timestamps for the current context, null when the driver has no timestamp queries */
        fun create(driver: DriverGL3): GpuTimestampsGL3? {
            val timestamps = when (driver.version.type) {
                // timestamp queries are core in OpenGL 3.3
                DriverTypeGL.GL -> GpuTimestampsGL3(disjointQueries = false)
                DriverTypeGL.GLES -> {
                    if ("GL_EXT_disjoint_timer_query" in driver.extensions &&
                        glGetQueryi(GL_TIMESTAMP, GL_QUERY_COUNTER_BITS) > 0
                    ) {
                        GpuTimestampsGL3(disjointQueries = true)
                    } else {
                        null
                    }
                }
            }
            if (timestamps == null) {
                logger.warn { "GPU times are not measured, the driver has no timestamp queries" }
            } else if (driver.version.type == DriverTypeGL.GLES &&
                DriverGL3Configuration.glesBackend == GlesBackend.ANGLE
            ) {
                logger.warn {
                    "GPU times of single shaders are unreliable on ANGLE: its timestamps are taken where batches of " +
                            "work start and end, not around each dispatch or draw. Use the totals, or a Metal System " +
                            "Trace with the debug groups of the profile."
                }
            }
            return timestamps
        }
    }
}
