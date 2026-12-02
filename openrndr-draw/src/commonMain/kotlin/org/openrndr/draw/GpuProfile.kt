package org.openrndr.draw

/**
 * Profiling of the work openrndr gives the GPU. While [enabled], the driver counts the dispatches, draws, buffer and
 * texture binds and uniform uploads of each shader, and those its caches skipped. When the driver supports debug
 * labels it also labels the programs of shaders with their names and puts each dispatch and draw in a debug group
 * named after its shader, so that GPU traces, such as a Metal System Trace of ANGLE, show which shader ran.
 *
 * Shaders made from compute styles and shade styles are named after the [ComputeStyle.name] and [ShadeStyle.name] of
 * the style that made them. Styles that generate the same code share a shader, and the name of the first.
 *
 * Profiling is turned on with `-Dorg.openrndr.gl3.profile=true`, or by setting [enabled]. Programs are labelled when
 * they are made, so set it before the shaders to profile are made. GPU time is measured as well with
 * `-Dorg.openrndr.gl3.profile_gpu_time=true`, or by setting [gpuTime].
 * @since 0.5.1
 */
object GpuProfile {
    /** Are the dispatches, draws, binds and uploads counted and put in debug groups? */
    var enabled = false

    /**
     * Are the dispatches and draws timed on the GPU while [enabled]? Each is put between two timestamp queries, whose
     * results are read when the GPU has finished, usually a frame or two later, and added to [Counters.gpuNanoseconds].
     *
     * The times are only as good as the timestamps of the driver. ANGLE on Metal, which openrndr uses on macOS, takes
     * timestamps where the GPU work it batches starts and ends rather than around each dispatch: the time of a whole
     * batch goes to one dispatch and the others get next to nothing. There the times of single shaders can't be
     * trusted, the sum over all shaders is closer to the truth. Use a Metal System Trace with the debug groups instead.
     */
    var gpuTime = false

    /** The counts of the work of one shader */
    class Counters {
        /** the compute shader runs */
        var dispatches = 0L

        /** the draw calls */
        var draws = 0L

        /** the buffers bound to binding points */
        var bufferBinds = 0L

        /** the binds of buffers that were bound already, which were skipped */
        var bufferBindsSkipped = 0L

        /** the textures bound to texture units */
        var textureBinds = 0L

        /** the binds of textures that were bound already, which were skipped */
        var textureBindsSkipped = 0L

        /** the uniform values uploaded */
        var uniformUploads = 0L

        /** the uploads of uniform values that were set already, which were skipped */
        var uniformUploadsSkipped = 0L

        /** the GPU time of the dispatches and draws that were timed, see [gpuTime] */
        var gpuNanoseconds = 0L

        /** the dispatches and draws whose GPU time was read */
        var timedRuns = 0L

        /** sets all counts to zero */
        fun reset() {
            dispatches = 0L; draws = 0L
            bufferBinds = 0L; bufferBindsSkipped = 0L
            textureBinds = 0L; textureBindsSkipped = 0L
            uniformUploads = 0L; uniformUploadsSkipped = 0L
            gpuNanoseconds = 0L; timedRuns = 0L
        }

        /** adds the counts of [other] to these */
        fun add(other: Counters) {
            dispatches += other.dispatches; draws += other.draws
            bufferBinds += other.bufferBinds; bufferBindsSkipped += other.bufferBindsSkipped
            textureBinds += other.textureBinds; textureBindsSkipped += other.textureBindsSkipped
            uniformUploads += other.uniformUploads; uniformUploadsSkipped += other.uniformUploadsSkipped
            gpuNanoseconds += other.gpuNanoseconds; timedRuns += other.timedRuns
        }

        /** is every count zero? */
        val isEmpty: Boolean
            get() = dispatches == 0L && draws == 0L && bufferBinds == 0L && bufferBindsSkipped == 0L &&
                    textureBinds == 0L && textureBindsSkipped == 0L && uniformUploads == 0L &&
                    uniformUploadsSkipped == 0L && timedRuns == 0L

        override fun toString(): String =
            "dispatches=$dispatches draws=$draws bufferBinds=$bufferBinds/${bufferBinds + bufferBindsSkipped} " +
                    "textureBinds=$textureBinds/${textureBinds + textureBindsSkipped} " +
                    "uniformUploads=$uniformUploads/${uniformUploads + uniformUploadsSkipped}" +
                    if (timedRuns > 0) " gpuMicroseconds=${gpuNanoseconds / 1000}/$timedRuns" else ""
    }

    private val counters = LinkedHashMap<String, Counters>()

    /** The counters of the shaders named [name], drivers count into them */
    fun counters(name: String): Counters = counters.getOrPut(name) { Counters() }

    /** The counts by shader name since the last [reset], shaders that did nothing included */
    val byName: Map<String, Counters> get() = counters

    /** The counts of all shaders together since the last [reset] */
    val total: Counters
        get() = Counters().also { total -> counters.values.forEach { total.add(it) } }

    /** Sets all counts to zero, to count a frame for example */
    fun reset() {
        counters.values.forEach { it.reset() }
    }

    /**
     * The counts since the last [reset] as a table, a line per shader that did something, those that dispatched and
     * drew most first. Binds and uploads are written as done/asked: the difference was skipped by caches. When
     * [gpuTime] is on, the GPU time is written in microseconds with the number of runs it was read for.
     */
    fun report(): String {
        val rows = counters.entries.filter { !it.value.isEmpty }
            .sortedByDescending { it.value.dispatches + it.value.draws }
        val nameWidth = (rows.maxOfOrNull { it.key.length } ?: 0).coerceIn(5, 60)
        val timed = rows.any { it.value.timedRuns > 0 }
        val header = "shader".padEnd(nameWidth) + " dispatches      draws  buffer binds  texture binds  uniform uploads" +
                if (timed) "     gpu µs/runs" else ""
        fun line(name: String, c: Counters): String =
            name.take(nameWidth).padEnd(nameWidth) +
                    c.dispatches.toString().padStart(11) +
                    c.draws.toString().padStart(11) +
                    "${c.bufferBinds}/${c.bufferBinds + c.bufferBindsSkipped}".padStart(14) +
                    "${c.textureBinds}/${c.textureBinds + c.textureBindsSkipped}".padStart(15) +
                    "${c.uniformUploads}/${c.uniformUploads + c.uniformUploadsSkipped}".padStart(17) +
                    if (timed) "${c.gpuNanoseconds / 1000}/${c.timedRuns}".padStart(16) else ""
        return (listOf(header) + rows.map { line(it.key, it.value) } + line("total", total)).joinToString("\n")
    }
}
