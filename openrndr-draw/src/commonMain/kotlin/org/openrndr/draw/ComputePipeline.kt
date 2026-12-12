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
            if (set == null) {
                computeStyleManager.shader(style, style.name ?: "compute-style")
            } else {
                values.parameterValues.clear()
                values.parameterTypes.clear()
                values.set()
                val overrides = values.parameterValues
                val previous = HashMap<String, Any?>(overrides.size)
                for ((name, value) in overrides) {
                    val type = values.parameterTypes[name]
                    require(style.parameterTypes[name] == type) {
                        "the dispatch sets '$name' as $type, the style has it as ${style.parameterTypes[name] ?: "no parameter"}: " +
                                "parameters of dispatches must be parameters of the style of the same type"
                    }
                    previous[name] = style.parameterValues.put(name, value)
                }
                try {
                    computeStyleManager.shader(style, style.name ?: "compute-style")
                } finally {
                    for ((name, value) in previous) {
                        if (value == null) style.parameterValues.remove(name) else style.parameterValues[name] = value
                    }
                }
            }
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
    override var parameterValues: MutableMap<String, Any> = mutableMapOf()
    override var parameterTypes: ObservableHashmap<String, String> = ObservableHashmap(mutableMapOf()) {}
    override var textureBaseIndex: Int = 2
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
