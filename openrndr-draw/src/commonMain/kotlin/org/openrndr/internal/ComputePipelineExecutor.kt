package org.openrndr.internal

import org.openrndr.draw.ComputePipeline

/**
 * A driver that runs a [ComputePipeline] better than dispatch by dispatch with a barrier after each stage, which is
 * what drivers without it do
 * @since 0.5.1
 */
interface ComputePipelineExecutor {
    /** runs the stages of [pipeline] in order, [times] times, see [ComputePipeline] */
    fun executeComputePipeline(pipeline: ComputePipeline, times: Int)
}
