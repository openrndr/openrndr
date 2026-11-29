package org.openrndr.draw

import org.openrndr.internal.Driver

/**
 * Measures how long the GPU takes to run the commands issued between [begin] and [end], without waiting for the GPU.
 *
 * The time of a measurement becomes available a frame or more after [end], [elapsedNanoseconds] holds the most recent
 * time that is available. Timers can not be nested or overlap: only one timer is between [begin] and [end] at a time.
 *
 * ```
 * val timer = gpuTimer()
 * extend {
 *     timer.time { drawer.circles(points, 4.0) }
 *     timer.elapsedNanoseconds?.let { println("circles took ${it / 1E6} ms") }
 * }
 * ```
 * @since 0.5.1
 */
interface GpuTimer : AutoCloseable {
    /**
     * Can the driver time the GPU? When it can't, [begin] and [end] do nothing and [elapsedNanoseconds] stays null
     */
    val isSupported: Boolean

    /** starts a measurement */
    fun begin()

    /** ends the measurement started by [begin] */
    fun end()

    /**
     * The time in nanoseconds of the most recent measurement whose result is available, null before any is. Results
     * that the driver reports as unreliable, for example after the GPU changed its clock, are left out.
     */
    val elapsedNanoseconds: Long?

    /** destroys the timer */
    fun destroy()

    override fun close() = destroy()
}

/**
 * A [GpuTimer] for drivers that can not time the GPU, it measures nothing
 * @since 0.5.1
 */
class UnsupportedGpuTimer : GpuTimer {
    override val isSupported = false
    override fun begin() {}
    override fun end() {}
    override val elapsedNanoseconds: Long? = null
    override fun destroy() {}
}

/**
 * Creates a [GpuTimer]
 * @since 0.5.1
 */
fun gpuTimer(): GpuTimer = Driver.instance.createGpuTimer()

/**
 * Measures the GPU time of the commands issued by [block]
 * @since 0.5.1
 */
inline fun <T> GpuTimer.time(block: () -> T): T {
    begin()
    try {
        return block()
    } finally {
        end()
    }
}
