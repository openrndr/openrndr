package org.openrndr.webgpu

import org.graphiks.webgpu.GPUFilterMode
import org.graphiks.webgpu.GPULoadOp
import org.graphiks.webgpu.GPURenderPipeline
import org.graphiks.webgpu.GPUStoreOp
import org.graphiks.webgpu.GPUTextureFormat
import org.graphiks.webgpu.descriptors.BindGroupDescriptor
import org.graphiks.webgpu.descriptors.BindGroupEntry
import org.graphiks.webgpu.descriptors.ColorTargetState
import org.graphiks.webgpu.descriptors.FragmentState
import org.graphiks.webgpu.descriptors.RenderPassColorAttachment
import org.graphiks.webgpu.descriptors.RenderPassDescriptor
import org.graphiks.webgpu.descriptors.RenderPipelineDescriptor
import org.graphiks.webgpu.descriptors.SamplerDescriptor
import org.graphiks.webgpu.descriptors.ShaderModuleDescriptor
import org.graphiks.webgpu.descriptors.VertexState

private const val mipmapShader = """
@group(0) @binding(0) var source: texture_2d<f32>;
@group(0) @binding(1) var sourceSampler: sampler;

struct VertexOutput {
    @builtin(position) position: vec4f,
    @location(0) coordinate: vec2f,
}

// a triangle that covers the level, with the first row of the source in the first row
@vertex
fn vertexMain(@builtin(vertex_index) index: u32) -> VertexOutput {
    let x = f32((index << 1u) & 2u);
    let y = f32(index & 2u);
    var output: VertexOutput;
    output.position = vec4f(x * 2.0 - 1.0, 1.0 - y * 2.0, 0.0, 1.0);
    output.coordinate = vec2f(x, y);
    return output;
}

@fragment
fn fragmentMain(input: VertexOutput) -> @location(0) vec4f {
    return textureSample(source, sourceSampler, input.coordinate);
}
"""

/**
 * Makes the mipmaps of color buffers. WebGPU has nothing for that, so every level is drawn from the level above it,
 * with a linear filter: of sRGB textures the linear values are averaged.
 */
internal class MipmapsWebGPU(private val driver: DriverWebGPU) {
    private val device = driver.device
    private val module by lazy { device.createShaderModule(ShaderModuleDescriptor(mipmapShader, label = "mipmaps")) }
    private val sampler by lazy {
        device.createSampler(SamplerDescriptor(magFilter = GPUFilterMode.Linear, minFilter = GPUFilterMode.Linear))
    }
    private val pipelines = mutableMapOf<GPUTextureFormat, GPURenderPipeline>()

    fun generate(colorBuffer: ColorBufferWebGPU) {
        if (colorBuffer.levels < 2) return
        // the first level is as the recorded draws and writes leave it
        driver.submit()
        val pipeline = pipelines.getOrPut(colorBuffer.textureFormat) {
            device.createRenderPipeline(
                RenderPipelineDescriptor(
                    vertex = VertexState(module, entryPoint = "vertexMain"),
                    fragment = FragmentState(listOf(ColorTargetState(colorBuffer.textureFormat)), module, "fragmentMain"),
                    label = "mipmaps"
                )
            )
        }
        val encoder = device.createCommandEncoder()
        val views = (0 until colorBuffer.levels).map { colorBuffer.levelView(it) }
        for (level in 1 until colorBuffer.levels) {
            val bindGroup = device.createBindGroup(
                BindGroupDescriptor(
                    pipeline.getBindGroupLayout(0u),
                    listOf(BindGroupEntry(0u, views[level - 1]), BindGroupEntry(1u, sampler))
                )
            )
            val pass = encoder.beginRenderPass(
                RenderPassDescriptor(listOf(RenderPassColorAttachment(views[level], GPULoadOp.Clear, GPUStoreOp.Store)))
            )
            pass.setPipeline(pipeline)
            pass.setBindGroup(0u, bindGroup)
            pass.draw(3u)
            pass.end()
        }
        device.queue.submit(listOf(encoder.finish()))
        views.forEach { it.close() }
    }
}
