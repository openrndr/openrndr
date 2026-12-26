package org.openrndr.internal.vulkan

import org.openrndr.draw.DrawStyle
import org.openrndr.draw.Filter

/**
 * What a thread that records with the Vulkan driver has of its own, as the state of a context of the OpenGL driver: its
 * recorder, the render targets it bound, the rendering it began and its draw style. The thread that made the driver
 * has the first context, draw threads and resource threads each have their own, see [DriverVulkan.context].
 */
internal class ContextVulkan(private val driver: DriverVulkan) : AutoCloseable {
    /** what openrndr keeps per context is kept by this number, see [DriverVulkan.contextID] */
    val contextID: Long = nextContextID.getAndIncrement()
    val recorder = CommandRecorderVulkan(driver.device)
    val timestamps = TimestampsVulkan(driver.device, recorder)

    /** the render targets that are bound, the last is drawn to */
    val targets = ArrayDeque<RenderTargetVulkan>()

    /** the target rendering was begun to, null when no rendering is going on */
    var renderingTarget: RenderTargetVulkan? = null

    /** is the depth buffer of the rendering that is going on only read? See [DriverVulkan] */
    var renderingReadsDepth = false
    var drawStyle = DrawStyle()
    var lastPipeline: DriverVulkan.LastPipeline? = null
    val counts = DriverVulkan.Counts()

    /** the draws of draw pipelines hold descriptor sets and memory of the recorder */
    val drawPipelines by lazy { DrawPipelineVulkan(driver) }

    /** the target of one pixel that is bound first in the contexts of threads, see [DriverVulkan.enterContext] */
    var ownTarget: org.openrndr.draw.RenderTarget? = null

    /** the filter that copies by drawing, see [drawCopy] */
    var copyRectangleFilter: Filter? = null

    private var closed = false

    init {
        recorder.beforeFlush = { driver.endRendering(this) }
    }

    /** waits for the work of the context and frees what its recorder holds */
    override fun close() {
        if (closed) return
        closed = true
        recorder.close()
        timestamps.close()
    }
}
