package org.openrndr.draw

import org.openrndr.internal.ComputePipelineExecutor
import org.openrndr.internal.Driver

/**
 * One dispatch of a [ComputePipeline]: a compute style or a compute shader, run for [width] by [height] by [depth]
 * work groups
 * @since 0.5.1
 */
sealed class ComputeDispatch(val width: Int, val height: Int, val depth: Int) {
    /** a dispatch of [style], its shader is made by the compute style manager of the context */
    class Style(val style: ComputeStyle, width: Int, height: Int, depth: Int) : ComputeDispatch(width, height, depth)

    /** a dispatch of [shader] */
    class Shader(val shader: ComputeShader, width: Int, height: Int, depth: Int) : ComputeDispatch(width, height, depth)

    /** the compute shader of the dispatch, with the parameters and bindings of its style set */
    fun shader(): ComputeShader = when (this) {
        is Style -> computeStyleManager.shader(style, style.name ?: "compute-style")
        is Shader -> shader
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
 *         dispatch(constrain, groups)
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
