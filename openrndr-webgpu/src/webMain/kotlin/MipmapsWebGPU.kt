package org.openrndr.webgpu

import org.graphiks.webgpu.ArrayBuffer
import org.graphiks.webgpu.GPUBufferUsage
import org.graphiks.webgpu.GPUColorWrite
import org.graphiks.webgpu.GPUFeatureName
import org.graphiks.webgpu.GPUFilterMode
import org.graphiks.webgpu.GPULoadOp
import org.graphiks.webgpu.GPURenderPipeline
import org.graphiks.webgpu.GPUStoreOp
import org.graphiks.webgpu.GPUTexture
import org.graphiks.webgpu.GPUTextureFormat
import org.graphiks.webgpu.descriptors.MultisampleState
import org.graphiks.webgpu.GPUTextureView
import org.graphiks.webgpu.GPUTextureViewDimension
import org.graphiks.webgpu.descriptors.BindGroupDescriptor
import org.graphiks.webgpu.descriptors.BindGroupEntry
import org.graphiks.webgpu.descriptors.BufferBinding
import org.graphiks.webgpu.descriptors.BufferDescriptor
import org.graphiks.webgpu.descriptors.ColorTargetState
import org.graphiks.webgpu.descriptors.FragmentState
import org.graphiks.webgpu.descriptors.RenderPassColorAttachment
import org.graphiks.webgpu.descriptors.RenderPassDescriptor
import org.graphiks.webgpu.descriptors.RenderPipelineDescriptor
import org.graphiks.webgpu.descriptors.SamplerDescriptor
import org.graphiks.webgpu.descriptors.ShaderModuleDescriptor
import org.graphiks.webgpu.descriptors.TextureViewDescriptor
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

private const val volumeMipmapShader = """
@group(0) @binding(0) var source: texture_3d<f32>;
@group(0) @binding(1) var sourceSampler: sampler;

struct VertexOutput {
    @builtin(position) position: vec4f,
    @location(0) coordinate: vec2f,
    @location(1) @interpolate(flat) layer: u32,
}

// a triangle that covers a layer of the level; the index of the instance is the layer that is drawn on
@vertex
fn vertexMain(@builtin(vertex_index) index: u32, @builtin(instance_index) layer: u32) -> VertexOutput {
    let x = f32((index << 1u) & 2u);
    let y = f32(index & 2u);
    var output: VertexOutput;
    output.position = vec4f(x * 2.0 - 1.0, 1.0 - y * 2.0, 0.0, 1.0);
    output.coordinate = vec2f(x, y);
    output.layer = layer;
    return output;
}

// the source is the level above, which has twice the layers: the middle of a layer is between two of them
@fragment
fn fragmentMain(input: VertexOutput) -> @location(0) vec4f {
    let layers = max(1u, textureDimensions(source).z / 2u);
    return textureSample(source, sourceSampler, vec3f(input.coordinate, (f32(input.layer) + 0.5) / f32(layers)));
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
    private val volumeModule by lazy {
        device.createShaderModule(ShaderModuleDescriptor(volumeMipmapShader, label = "volume mipmaps"))
    }
    private val volumePipelines = mutableMapOf<GPUTextureFormat, GPURenderPipeline>()

    /**
     * Makes the levels after the first of [texture], a texture of three dimensions of [depth] layers, each from the
     * level above it: a level has half the layers of that one, and every layer of it is drawn.
     */
    fun generateVolume(texture: GPUTexture, format: GPUTextureFormat, levels: Int, depth: Int) {
        if (levels < 2) return
        requireFilterable(format)
        // the first level is as the recorded draws and writes leave it
        driver.submit()
        val pipeline = volumePipelines.getOrPut(format) {
            device.createRenderPipeline(
                RenderPipelineDescriptor(
                    vertex = VertexState(volumeModule, entryPoint = "vertexMain"),
                    fragment = FragmentState(listOf(ColorTargetState(format)), volumeModule, "fragmentMain"),
                    label = "volume mipmaps"
                )
            )
        }
        val encoder = device.createCommandEncoder()
        val levelViews = (0 until levels).map {
            texture.createView(
                TextureViewDescriptor(
                    dimension = GPUTextureViewDimension.ThreeD, baseMipLevel = it.toUInt(), mipLevelCount = 1u
                )
            )
        }
        for (level in 1 until levels) {
            val bindGroup = device.createBindGroup(
                BindGroupDescriptor(
                    pipeline.getBindGroupLayout(0u),
                    listOf(BindGroupEntry(0u, levelViews[level - 1]), BindGroupEntry(1u, sampler))
                )
            )
            for (layer in 0 until maxOf(1, depth shr level)) {
                val pass = encoder.beginRenderPass(
                    RenderPassDescriptor(
                        listOf(
                            RenderPassColorAttachment(
                                levelViews[level], GPULoadOp.Clear, GPUStoreOp.Store, depthSlice = layer.toUInt()
                            )
                        )
                    )
                )
                pass.setPipeline(pipeline)
                pass.setBindGroup(0u, bindGroup)
                pass.draw(3u, 1u, 0u, layer.toUInt())
                pass.end()
            }
        }
        device.queue.submit(listOf(encoder.finish()))
        levelViews.forEach { it.close() }
    }

    /** Fails for the formats of which a level can not be made by averaging the level above it. */
    private fun requireFilterable(format: GPUTextureFormat) {
        if (format.name.endsWith("Uint") || format.name.endsWith("Sint")) unsupported("mipmaps of textures of integers")
        if (format.name.endsWith("32Float") && GPUFeatureName.Float32Filterable !in driver.surface.features) {
            unsupported("mipmaps of 32 bit float textures in a browser without the float32-filterable feature of WebGPU")
        }
    }

    /** Makes the levels after the first of every layer of [texture] from the level above it. */
    fun generate(texture: GPUTexture, format: GPUTextureFormat, levels: Int, layers: Int = 1) {
        if (levels < 2) return
        requireFilterable(format)
        // the first level is as the recorded draws and writes leave it
        driver.submit()
        val pipeline = pipelines.getOrPut(format) {
            device.createRenderPipeline(
                RenderPipelineDescriptor(
                    vertex = VertexState(module, entryPoint = "vertexMain"),
                    fragment = FragmentState(listOf(ColorTargetState(format)), module, "fragmentMain"),
                    label = "mipmaps"
                )
            )
        }
        val encoder = device.createCommandEncoder()
        val views = mutableListOf<GPUTextureView>()
        for (layer in 0 until layers) {
            val levelViews = (0 until levels).map {
                texture.createView(
                    TextureViewDescriptor(
                        dimension = GPUTextureViewDimension.TwoD, baseMipLevel = it.toUInt(), mipLevelCount = 1u,
                        baseArrayLayer = layer.toUInt(), arrayLayerCount = 1u
                    )
                )
            }
            views.addAll(levelViews)
            for (level in 1 until levels) {
                val bindGroup = device.createBindGroup(
                    BindGroupDescriptor(
                        pipeline.getBindGroupLayout(0u),
                        listOf(BindGroupEntry(0u, levelViews[level - 1]), BindGroupEntry(1u, sampler))
                    )
                )
                val pass = encoder.beginRenderPass(
                    RenderPassDescriptor(
                        listOf(RenderPassColorAttachment(levelViews[level], GPULoadOp.Clear, GPUStoreOp.Store))
                    )
                )
                pass.setPipeline(pipeline)
                pass.setBindGroup(0u, bindGroup)
                pass.draw(3u)
                pass.end()
            }
        }
        device.queue.submit(listOf(encoder.finish()))
        views.forEach { it.close() }
    }
}

private const val copyShader = """
@group(0) @binding(0) var source: texture_2d<f32>;
@group(0) @binding(1) var sourceSampler: sampler;
// the part of the source that is copied: where it starts and its size, as fractions of the source
@group(0) @binding(2) var<uniform> part: vec4f;

struct VertexOutput {
    @builtin(position) position: vec4f,
    @location(0) coordinate: vec2f,
}

// a triangle that covers the viewport, with the first row of the part in the first row
@vertex
fn vertexMain(@builtin(vertex_index) index: u32) -> VertexOutput {
    let x = f32((index << 1u) & 2u);
    let y = f32(index & 2u);
    var output: VertexOutput;
    output.position = vec4f(x * 2.0 - 1.0, 1.0 - y * 2.0, 0.0, 1.0);
    output.coordinate = part.xy + vec2f(x, y) * part.zw;
    return output;
}

@fragment
fn fragmentMain(input: VertexOutput) -> @location(0) vec4f {
    return textureSample(source, sourceSampler, input.coordinate);
}
"""

/**
 * Copies a part of a texture to a part of another one, of any size and format, by drawing it. WebGPU only copies
 * between textures of one format without scaling.
 */
internal class CopiesWebGPU(private val driver: DriverWebGPU) {
    private val device = driver.device
    private val module by lazy { device.createShaderModule(ShaderModuleDescriptor(copyShader, label = "copies")) }
    private val nearest by lazy { device.createSampler(SamplerDescriptor()) }
    private val linear by lazy {
        device.createSampler(SamplerDescriptor(magFilter = GPUFilterMode.Linear, minFilter = GPUFilterMode.Linear))
    }
    private val pipelines = mutableMapOf<Triple<GPUTextureFormat, Int, Boolean>, GPURenderPipeline>()

    /**
     * @param part where the part of the source starts and its size, as fractions of the source
     * @param x the left of the part of the target that is written, in pixels, with [y], [width] and [height]
     * @param samples the number of samples of the target, the source has one
     * @param opaque the alpha of the target is not written
     */
    fun copy(
        source: GPUTextureView, target: GPUTextureView, targetFormat: GPUTextureFormat, part: FloatArray,
        x: Int, y: Int, width: Int, height: Int, filter: Boolean, samples: Int = 1, opaque: Boolean = false
    ) {
        driver.submit()
        val pipeline = pipelines.getOrPut(Triple(targetFormat, samples, opaque)) {
            device.createRenderPipeline(
                RenderPipelineDescriptor(
                    vertex = VertexState(module, entryPoint = "vertexMain"),
                    fragment = FragmentState(
                        listOf(
                            ColorTargetState(
                                targetFormat,
                                writeMask = if (opaque) GPUColorWrite.Red or GPUColorWrite.Green or GPUColorWrite.Blue
                                else GPUColorWrite.All
                            )
                        ), module, "fragmentMain"
                    ),
                    multisample = MultisampleState(count = samples.toUInt()),
                    label = "copies"
                )
            )
        }
        val uniforms = device.createBuffer(BufferDescriptor(16uL, GPUBufferUsage.Uniform or GPUBufferUsage.CopyDst))
        device.queue.writeBuffer(uniforms, 0uL, ArrayBuffer.of(part))
        val bindGroup = device.createBindGroup(
            BindGroupDescriptor(
                pipeline.getBindGroupLayout(0u),
                listOf(
                    BindGroupEntry(0u, source), BindGroupEntry(1u, if (filter) linear else nearest),
                    BindGroupEntry(2u, BufferBinding(uniforms))
                )
            )
        )
        val encoder = device.createCommandEncoder()
        // what is around the part of the target stays
        val pass = encoder.beginRenderPass(
            RenderPassDescriptor(listOf(RenderPassColorAttachment(target, GPULoadOp.Load, GPUStoreOp.Store)))
        )
        pass.setPipeline(pipeline)
        pass.setBindGroup(0u, bindGroup)
        pass.setViewport(x.toFloat(), y.toFloat(), width.toFloat(), height.toFloat(), 0f, 1f)
        pass.draw(3u)
        pass.end()
        device.queue.submit(listOf(encoder.finish()))
        uniforms.close()
        bindGroup.close()
    }
}
