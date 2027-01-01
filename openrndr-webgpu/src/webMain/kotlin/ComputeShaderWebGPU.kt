@file:Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")

package org.openrndr.webgpu

import org.graphiks.webgpu.GPUComputePassEncoder
import org.graphiks.webgpu.GPUShaderStage
import org.graphiks.webgpu.descriptors.ComputePipelineDescriptor
import org.graphiks.webgpu.descriptors.ProgrammableStage
import org.graphiks.webgpu.descriptors.ShaderModuleDescriptor
import org.openrndr.draw.ComputeShader
import org.openrndr.draw.MemoryBarrier
import org.openrndr.draw.Session

/**
 * A compute shader that is written in GLSL and translated to WGSL.
 *
 * What it computes is recorded with the draws of the driver, in the order in which both are asked for.
 */
class ComputeShaderWebGPU private constructor(
    driver: DriverWebGPU,
    val compute: RewrittenGlsl,
    name: String,
    val session: Session?
) : BindingsWebGPU(driver, name, listOf(compute to GPUShaderStage.Compute)), ComputeShader {

    constructor(driver: DriverWebGPU, source: String, name: String, session: Session?) :
            this(driver, GlslRewriter().rewriteCompute(source), name, session)

    private val module = device.createShaderModule(
        ShaderModuleDescriptor(driver.translator.translate(compute.source, ShaderStageWebGPU.COMPUTE), label = "$name compute")
    )
    private val pipeline = device.createComputePipeline(
        ComputePipelineDescriptor(ProgrammableStage(module, "main"), pipelineLayout, name)
    )

    // the passes of an encoder are executed in order, there is nothing to wait for
    override fun execute(width: Int, height: Int, depth: Int, barrier: Set<MemoryBarrier>) {
        if (driver.muted) return
        flushStorageBuffers()
        val pass = driver.computePass()
        try {
            record(pass, width, height, depth)
        } finally {
            // also when the shader has something missing: a pass that stays open spoils all that is recorded
            pass.end()
        }
    }

    /** Records a dispatch in [pass], with the uniforms, buffers and images as they are now. */
    internal fun record(pass: GPUComputePassEncoder, width: Int, height: Int, depth: Int) {
        val (bindGroup, offsets) = bindGroup()
        pass.setPipeline(pipeline)
        pass.setBindGroup(0u, bindGroup, offsets)
        pass.dispatchWorkgroups(width.toUInt(), height.toUInt(), depth.toUInt())
    }

    private var destroyed = false
    override fun destroy() {
        if (!destroyed) {
            destroyed = true
            driver.submit()
            driver.forget(this)
            destroyBindings()
            pipeline.close()
            module.close()
        }
        session?.untrack(this)
    }

    override fun close() = destroy()
}
