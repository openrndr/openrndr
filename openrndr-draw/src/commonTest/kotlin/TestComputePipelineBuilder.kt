package org.openrndr.draw

import kotlin.test.Test
import kotlin.test.assertEquals

/** [computePipeline] builds the stages in the order they were added, with the dispatches of each */
class TestComputePipelineBuilder {
    @Test
    fun `stages hold their dispatches in order`() {
        val a = ComputeStyle()
        val b = ComputeStyle()
        val c = ComputeStyle()
        val pipeline = computePipeline {
            stage {
                dispatch(a, 4)
                dispatch(b, 2, 3)
            }
            stage { dispatch(c, 1, 1, 7) }
        }
        assertEquals(2, pipeline.stages.size)
        val first = pipeline.stages[0].dispatches.map { (it as ComputeDispatch.Style).style }
        assertEquals(listOf(a, b), first)
        val second = pipeline.stages[1].dispatches.single()
        assertEquals(listOf(1, 1, 7), listOf(second.width, second.height, second.depth))
    }
}
