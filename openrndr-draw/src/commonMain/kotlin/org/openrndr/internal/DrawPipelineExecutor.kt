package org.openrndr.internal

import org.openrndr.draw.DrawPipeline
import org.openrndr.draw.Drawer

/**
 * A driver that executes [DrawPipeline]s its own way, keeping what it resolved of the draws in their
 * [org.openrndr.draw.PipelineDraw.driverState]. Without it the draws are drawn one by one as the drawer draws them.
 * @since 0.5.1
 */
interface DrawPipelineExecutor {
    fun executeDrawPipeline(pipeline: DrawPipeline, drawer: Drawer?)
}
