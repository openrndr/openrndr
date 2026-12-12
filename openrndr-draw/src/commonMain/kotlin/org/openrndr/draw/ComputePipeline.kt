package org.openrndr.draw

import org.openrndr.internal.ComputePipelineExecutor
import org.openrndr.internal.Driver

/**
 * One dispatch of a [ComputePipeline]: a compute style or a compute shader, run for [width] by [height] by [depth]
 * work groups
 * @since 0.5.1
 */
sealed class ComputeDispatch(val width: Int, val height: Int, val depth: Int) {
    /**
     * A dispatch of [style], its shader is made by the compute style manager of the context. [parameters] sets values
     * that are used instead of those of the style, it runs each time the dispatch is executed so the values can change
     * from one time to the next. They must be parameters of the style of the same types.
     */
    class Style(
        val style: ComputeStyle,
        width: Int,
        height: Int,
        depth: Int,
        val parameters: (ComputeDispatchParameters.() -> Unit)? = null
    ) : ComputeDispatch(width, height, depth) {
        /** the values [parameters] sets, reused from one execution to the next */
        internal val values = ComputeDispatchParameters()

        /** the names and types of the parameters last found to be parameters of [style], and its structure version */
        private var checkedNames = emptyArray<String?>()
        private var checkedTypes = emptyArray<Any?>()
        private var checkedVersion = -1L

        /** the values of the style the parameters of the dispatch replaced */
        private var previous = arrayOfNulls<Any>(0)

        /**
         * Checks that the parameters [values] has are parameters of [style] of the same types. Blocks set the same
         * parameters each time, so this compares the names and types with those checked the time before, mostly the
         * same strings, and looks them up in the style only when they differ.
         */
        private fun checkParameters() {
            val names = values.recordedValues.names
            val types = values.recordedTypes.items
            val count = values.recordedValues.size
            var same = checkedVersion == style.structureVersion && count == checkedNames.size &&
                    values.recordedTypes.size == count
            var i = 0
            while (same && i < count) {
                same = names[i] == checkedNames[i] && types[i] == checkedTypes[i]
                i++
            }
            if (same) return
            for (j in 0 until count) {
                val name = names[j]!!
                val type = values.recordedTypes[name]
                require(style.parameterTypes[name] == type) {
                    "the dispatch sets '$name' as $type, the style has it as ${style.parameterTypes[name] ?: "no parameter"}: " +
                            "parameters of dispatches must be parameters of the style of the same type"
                }
            }
            checkedNames = names.copyOf(count)
            checkedTypes = types.copyOf(values.recordedTypes.size)
            checkedVersion = style.structureVersion
        }

        /** the shader of [style] with the values [parameters] sets put on the style, taken off after */
        internal fun shaderWithParameters(set: ComputeDispatchParameters.() -> Unit): ComputeShader {
            values.recordedValues.clear()
            values.recordedTypes.clear()
            values.set()
            checkParameters()
            val recorded = values.recordedValues
            val count = recorded.size
            if (previous.size < count) previous = arrayOfNulls(count)
            val styleValues = style.parameterValues
            // a name set more than once is put once for each time, the values are put back in reverse
            for (i in 0 until count) {
                previous[i] = styleValues.put(recorded.names[i]!!, recorded.items[i]!!)
            }
            try {
                return computeStyleManager.shader(style, style.name ?: "compute-style")
            } finally {
                for (i in count - 1 downTo 0) {
                    val value = previous[i]
                    if (value == null) styleValues.remove(recorded.names[i]!!) else styleValues[recorded.names[i]!!] = value
                    previous[i] = null
                }
            }
        }
    }

    /** a dispatch of [shader] */
    class Shader(val shader: ComputeShader, width: Int, height: Int, depth: Int) : ComputeDispatch(width, height, depth)

    /**
     * The compute shader of the dispatch, with the parameters and bindings of its style set. Parameters of the
     * dispatch are put on the style while the shader is set and taken off after.
     */
    fun shader(): ComputeShader = when (this) {
        is Shader -> shader
        is Style -> {
            val set = parameters
            if (set == null) computeStyleManager.shader(style, style.name ?: "compute-style") else shaderWithParameters(set)
        }
    }
}

/**
 * The parameters of one dispatch of a compute style in a [ComputePipeline], set with the `parameter` functions of
 * styles. They are used instead of the values the style has, so a style can be dispatched with other values in one
 * pipeline. Their types must be the types the style has.
 * @since 0.5.1
 */
class ComputeDispatchParameters : StyleParameters {
    internal val recordedValues = RecordedParameters<Any>()
    internal val recordedTypes = RecordedParameters<String>()
    override var parameterValues: MutableMap<String, Any> = recordedValues
    override var parameterTypes: ObservableHashmap<String, String> = ObservableHashmap(recordedTypes) {}
    override var textureBaseIndex: Int = 2
}

/**
 * The parameters a block sets, in the order it sets them: puts are appended to arrays without hashing, a name put
 * more than once is there more than once and [get] finds the last value
 */
internal class RecordedParameters<V : Any> : AbstractMutableMap<String, V>() {
    var names = arrayOfNulls<String>(8)
        private set
    var items = arrayOfNulls<Any>(8)
        private set
    private var count = 0

    override val size: Int get() = count

    override fun put(key: String, value: V): V? {
        if (count == names.size) {
            names = names.copyOf(count * 2)
            items = items.copyOf(count * 2)
        }
        names[count] = key
        items[count] = value
        count++
        return null
    }

    @Suppress("UNCHECKED_CAST")
    override fun get(key: String): V? {
        for (i in count - 1 downTo 0) {
            if (names[i] == key) return items[i] as V
        }
        return null
    }

    override fun containsKey(key: String): Boolean = get(key) != null

    override fun clear() {
        names.fill(null, 0, count)
        items.fill(null, 0, count)
        count = 0
    }

    @Suppress("UNCHECKED_CAST")
    override val entries: MutableSet<MutableMap.MutableEntry<String, V>>
        get() {
            val map = LinkedHashMap<String, V>()
            for (i in 0 until count) map[names[i]!!] = items[i] as V
            return map.entries
        }
}

/**
 * Dispatches of a [ComputePipeline] that don't depend on each other: none of them reads or writes what another
 * writes. They may run in any order and at the same time.
 * @since 0.5.1
 */
class ComputeStage(val dispatches: List<ComputeDispatch>)

/**
 * Compute work with its dependencies made explicit: a list of [stages] that run one after the other, each after the
 * writes of the stages before it, the dispatches within a stage don't depend on each other. The work after the
 * pipeline sees all of its writes.
 *
 * Drivers run it as they can do best. The OpenGL driver runs the dispatches one by one with a memory barrier for what
 * compute shaders read after each stage and one for all kinds of memory access after the pipeline, the Vulkan driver
 * records them with barriers only between stages.
 *
 * ```
 * val step = computePipeline {
 *     stage {
 *         dispatch(predict, groups)
 *         dispatch(clearCounts, groups)
 *     }
 *     stage {
 *         dispatch(constrain, groups) { parameter("omega", 1.5) }
 *     }
 * }
 * step.execute(iterations)
 * ```
 * @see computePipeline
 * @since 0.5.1
 */
class ComputePipeline(val stages: List<ComputeStage>) {
    private companion object {
        /** the kinds of memory access of compute shaders, which a stage makes wait for the stages before it */
        val betweenStages = setOf(
            MemoryBarrier.SHADER_STORAGE, MemoryBarrier.SHADER_IMAGE_ACCESS, MemoryBarrier.TEXTURE_FETCH,
            MemoryBarrier.UNIFORM
        )
    }

    /** runs the stages in order, [times] times, each time after the writes of the time before */
    fun execute(times: Int = 1) {
        require(times >= 0) { "times must be at least 0, it is $times" }
        if (times == 0 || stages.isEmpty()) return
        when (val driver = Driver.instance) {
            is ComputePipelineExecutor -> driver.executeComputePipeline(this, times)
            else -> {
                // the dispatches one by one: between stages a barrier for what compute shaders read, after the
                // pipeline one for all kinds of memory access
                repeat(times) { time ->
                    for ((index, stage) in stages.withIndex()) {
                        for (dispatch in stage.dispatches) {
                            dispatch.shader().execute(dispatch.width, dispatch.height, dispatch.depth, MemoryBarrier.NONE)
                        }
                        val last = time == times - 1 && index == stages.lastIndex
                        driver.memoryBarrier(if (last) MemoryBarrier.ALL else betweenStages)
                    }
                }
            }
        }
    }
}

/** builds the stages of a [ComputePipeline], see [computePipeline] */
class ComputePipelineBuilder {
    private val stages = mutableListOf<ComputeStage>()

    /** adds a stage of dispatches that don't depend on each other, it runs after the stages added before it */
    fun stage(builder: ComputeStageBuilder.() -> Unit) {
        stages += ComputeStage(ComputeStageBuilder().apply(builder).dispatches.toList())
    }

    internal fun build() = ComputePipeline(stages.toList())
}

/** builds the dispatches of a [ComputeStage] */
class ComputeStageBuilder {
    internal val dispatches = mutableListOf<ComputeDispatch>()

    /** dispatches [style] for [width] by [height] by [depth] work groups */
    fun dispatch(style: ComputeStyle, width: Int = 1, height: Int = 1, depth: Int = 1) {
        dispatches += ComputeDispatch.Style(style, width, height, depth)
    }

    /**
     * Dispatches [style] for [width] by [height] by [depth] work groups with the values of the parameters [parameters]
     * sets instead of those of the style, see [ComputeDispatchParameters]. [parameters] runs each time the pipeline is
     * executed: `parameter("omega", omega)` uses the value of `omega` at that time.
     */
    fun dispatch(
        style: ComputeStyle,
        width: Int = 1,
        height: Int = 1,
        depth: Int = 1,
        parameters: ComputeDispatchParameters.() -> Unit
    ) {
        dispatches += ComputeDispatch.Style(style, width, height, depth, parameters)
    }

    /** dispatches [shader] for [width] by [height] by [depth] work groups */
    fun dispatch(shader: ComputeShader, width: Int = 1, height: Int = 1, depth: Int = 1) {
        dispatches += ComputeDispatch.Shader(shader, width, height, depth)
    }
}

/**
 * Builds a [ComputePipeline] of stages that run one after the other
 * @since 0.5.1
 */
fun computePipeline(builder: ComputePipelineBuilder.() -> Unit): ComputePipeline =
    ComputePipelineBuilder().apply(builder).build()
