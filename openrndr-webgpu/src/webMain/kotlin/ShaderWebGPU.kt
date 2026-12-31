@file:Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")

package org.openrndr.webgpu

import js.numbers.JsNumbers.toJsFloat
import js.numbers.JsNumbers.toJsInt
import js.typedarrays.Float32Array
import js.typedarrays.Int32Array
import org.graphiks.webgpu.ArrayBuffer
import org.graphiks.webgpu.GPUBindGroup
import org.graphiks.webgpu.GPUBufferBindingType
import org.graphiks.webgpu.GPURenderPassEncoder
import org.graphiks.webgpu.GPUShaderStage
import org.graphiks.webgpu.GPUTextureViewDimension
import org.graphiks.webgpu.descriptors.BindGroupDescriptor
import org.graphiks.webgpu.descriptors.BindGroupEntry
import org.graphiks.webgpu.descriptors.BindGroupLayoutDescriptor
import org.graphiks.webgpu.descriptors.BindGroupLayoutEntry
import org.graphiks.webgpu.descriptors.BufferBinding
import org.graphiks.webgpu.descriptors.BufferBindingLayout
import org.graphiks.webgpu.descriptors.PipelineLayoutDescriptor
import org.graphiks.webgpu.descriptors.SamplerBindingLayout
import org.graphiks.webgpu.descriptors.ShaderModuleDescriptor
import org.graphiks.webgpu.descriptors.TextureBindingLayout
import org.openrndr.color.ColorRGBa
import org.openrndr.draw.*
import org.openrndr.math.*

/**
 * A vertex and a fragment shader that are written in GLSL and translated to WGSL.
 *
 * The uniforms of each stage are the members of one uniform block. Their values are kept here, and copied to the
 * uniform stream of the driver for every draw.
 */
class ShaderWebGPU(
    private val driver: DriverWebGPU,
    vertexSource: String,
    fragmentSource: String,
    val name: String,
    override val session: Session?
) : Shader {

    /** the uniform block of a stage, or its storage block of arrays, and the values of its uniforms */
    private class Block(val binding: Int, val stage: GPUShaderStage, uniforms: List<GlslUniform>, val storage: Boolean) {
        val layout = UniformBlockLayoutWebGPU(uniforms, storage)
        private val bytes = js.buffer.ArrayBuffer(layout.size)

        // the values are written through these, which is much faster than through the buffer of the WebGPU library
        val floats = Float32Array<js.buffer.ArrayBuffer>(bytes)
        val ints = Int32Array<js.buffer.ArrayBuffer>(bytes)
        val data = ArrayBuffer.wrap(bytes)
        val slots = uniforms.map {
            Slot(this, layout.offsets.getValue(it.name) / 4, (layout.strides[it.name] ?: 0) / 4, it)
        }
    }

    /**
     * where a uniform is in a block, and how far the elements of an array are apart, both in numbers of 4 bytes
     */
    private class Slot(val block: Block, val offset: Int, val stride: Int, val uniform: GlslUniform)

    private val device = driver.device
    val vertex: RewrittenGlsl
    val fragment: RewrittenGlsl
    private val blocks: List<Block>
    private val slots: Map<String, List<Slot>>

    init {
        val (vertex, fragment) = GlslRewriter().rewriteProgram(vertexSource, fragmentSource)
        this.vertex = vertex
        this.fragment = fragment
        blocks = listOf(vertex to GPUShaderStage.Vertex, fragment to GPUShaderStage.Fragment).flatMap { (shader, stage) ->
            listOfNotNull(
                shader.blockBinding?.let { Block(it, stage, shader.uniforms, false) },
                shader.arraysBinding?.let { Block(it, stage, shader.arrays, true) }
            )
        }
        slots = blocks.flatMap { it.slots }.groupBy { it.uniform.name }
    }

    val vertexModule = device.createShaderModule(
        ShaderModuleDescriptor(driver.translator.translate(vertex.source, ShaderStageWebGPU.VERTEX), label = "$name vertex")
    )
    val fragmentModule = device.createShaderModule(
        ShaderModuleDescriptor(driver.translator.translate(fragment.source, ShaderStageWebGPU.FRAGMENT), label = "$name fragment")
    )

    /** the locations of the inputs of the vertex shader by name */
    val attributeLocations: Map<String, Int> = vertex.attributes.associate { it.name to it.location }

    /** the textures of the stages, with the stage they are in */
    private val textures = vertex.textures.map { it to GPUShaderStage.Vertex } +
            fragment.textures.map { it to GPUShaderStage.Fragment }

    /** the storage blocks of the stages, with the stage they are in */
    private val storageBlocks = vertex.storageBlocks.map { it to GPUShaderStage.Vertex } +
            fragment.storageBlocks.map { it to GPUShaderStage.Fragment }

    /** the buffers that are bound to the storage blocks, by the name of the block or of its instance */
    private val storageBuffers = mutableMapOf<String, ShaderStorageBufferWebGPU>()

    /** the texture units the sampler uniforms are set to, by name */
    private val textureUnits = mutableMapOf<String, Int>()

    private val bindGroupLayout = device.createBindGroupLayout(
        BindGroupLayoutDescriptor(blocks.map {
            val type = if (it.storage) GPUBufferBindingType.ReadOnlyStorage else GPUBufferBindingType.Uniform
            // the blocks of a draw are parts of the uniform stream of the driver
            BindGroupLayoutEntry(it.binding.toUInt(), it.stage, buffer = BufferBindingLayout(type, hasDynamicOffset = true))
        } + storageBlocks.map { (block, stage) ->
            BindGroupLayoutEntry(
                block.binding.toUInt(), stage, buffer = BufferBindingLayout(GPUBufferBindingType.ReadOnlyStorage)
            )
        } + textures.flatMap { (texture, stage) ->
            listOf(
                BindGroupLayoutEntry(
                    texture.textureBinding.toUInt(), stage,
                    texture = TextureBindingLayout(viewDimension = viewDimension(texture.type))
                ),
                BindGroupLayoutEntry(texture.samplerBinding.toUInt(), stage, sampler = SamplerBindingLayout())
            )
        })
    )
    val pipelineLayout = device.createPipelineLayout(PipelineLayoutDescriptor(listOf(bindGroupLayout)))

    /** what a bind group is made for: a buffer of the uniform stream and the textures that are sampled */
    private data class BindGroupKey(
        val chunk: Int,
        val textures: List<Pair<SampledWebGPU, SamplerKey>>,
        val buffers: List<ShaderStorageBufferWebGPU>
    )

    private fun viewDimension(samplerType: String) = when (samplerType) {
        "sampler2D" -> GPUTextureViewDimension.TwoD
        "samplerCube" -> GPUTextureViewDimension.Cube
        "sampler2DArray" -> GPUTextureViewDimension.TwoDArray
        else -> unsupported("$samplerType uniforms")
    }

    private val bindGroups = mutableMapOf<BindGroupKey, GPUBindGroup>()

    /** Forgets the bind groups, which hold on to the textures they were made for. */
    internal fun clearBindGroups() {
        bindGroups.values.forEach { it.close() }
        bindGroups.clear()
    }

    /**
     * Binds the uniforms as they are now, and the textures, for the next draw of [pass]. The uniforms are copied to
     * the uniform stream of the driver, so what a later draw sets does not change them.
     */
    fun bind(pass: GPURenderPassEncoder) {
        // dynamic offsets are multiples of 256 bytes
        val sizes = blocks.map { (it.layout.size + 255) / 256 * 256 }
        val (chunk, start) = driver.uniformStream.allocate(maxOf(256, sizes.sum()), 256)
        var offset = start
        val offsets = blocks.mapIndexed { index, block ->
            device.queue.writeBuffer(chunk.buffer, offset.toULong(), block.data)
            offset.toUInt().also { offset += sizes[index] }
        }
        val sampled = textures.map { (texture, _) ->
            // a sampler uniform holds a texture unit, as in OpenGL
            val sampled = when (val bound = textureBindings.binding[textureUnits[texture.name] ?: 0]) {
                is SampledWebGPU -> bound
                null -> driver.emptyTexture(texture.type)
                else -> unsupported("${bound::class.simpleName} textures in shaders")
            }
            sampled to sampled.samplerKey
        }
        val buffers = storageBlocks.map { (block, _) ->
            storageBuffers[block.blockName] ?: storageBuffers[block.instanceName]
            ?: error("no buffer is bound to the storage block ${block.blockName} of the shader $name")
        }
        if (bindGroups.size > 256) clearBindGroups()
        val bindGroup = bindGroups.getOrPut(BindGroupKey(chunk.id, sampled, buffers)) {
            device.createBindGroup(
                BindGroupDescriptor(bindGroupLayout, blocks.map { block ->
                    BindGroupEntry(
                        block.binding.toUInt(), BufferBinding(chunk.buffer, 0uL, block.layout.size.toULong())
                    )
                } + storageBlocks.zip(buffers).map { (block, buffer) ->
                    BindGroupEntry(block.first.binding.toUInt(), BufferBinding(buffer.buffer))
                } + textures.zip(sampled).flatMap { (texture, bound) ->
                    listOf(
                        BindGroupEntry(texture.first.textureBinding.toUInt(), bound.first.sampledView),
                        BindGroupEntry(texture.first.samplerBinding.toUInt(), driver.samplers[bound.second])
                    )
                })
            )
        }
        // in the order of the bindings, which is the order of the blocks
        pass.setBindGroup(0u, bindGroup, offsets)
    }

    override var textureBindings: TextureBindings = TextureBindings()
    override val types: Set<ShaderType> = setOf(ShaderType.VERTEX, ShaderType.FRAGMENT)

    override fun begin() {
    }

    override fun end() {
    }

    override fun hasUniform(name: String): Boolean =
        name in slots || vertex.textures.any { it.name == name } || fragment.textures.any { it.name == name }

    override fun createBlock(blockName: String): UniformBlock? = null
    override fun blockLayout(blockName: String): UniformBlockLayout? = null

    override fun block(blockName: String, block: UniformBlock) {
        unsupported("uniform blocks of shade styles")
    }

    private fun floats(name: String, vararg values: Float) {
        slots[name]?.forEach { slot ->
            for (i in values.indices) slot.block.floats[slot.offset + i] = values[i].toJsFloat()
        }
    }

    private fun ints(name: String, vararg values: Int) {
        slots[name]?.forEach { slot ->
            for (i in values.indices) slot.block.ints[slot.offset + i] = values[i].toJsInt()
        }
    }

    /** Writes the elements of an array uniform, [floats] gives the floats of an element. */
    private fun floatArray(name: String, count: Int, floats: (Int) -> FloatArray) {
        slots[name]?.forEach { slot ->
            for (i in 0 until minOf(count, slot.uniform.arraySize ?: 0)) {
                val values = floats(i)
                for (j in values.indices) {
                    slot.block.floats[slot.offset + i * slot.stride + j] = values[j].toJsFloat()
                }
            }
        }
    }

    private fun intArray(name: String, count: Int, ints: (Int) -> IntArray) {
        slots[name]?.forEach { slot ->
            for (i in 0 until minOf(count, slot.uniform.arraySize ?: 0)) {
                val values = ints(i)
                for (j in values.indices) {
                    slot.block.ints[slot.offset + i * slot.stride + j] = values[j].toJsInt()
                }
            }
        }
    }

    private fun Matrix33.floats() = floatArrayOf(
        // the columns of a mat3 are aligned as a vec4
        c0r0.toFloat(), c0r1.toFloat(), c0r2.toFloat(), 0f,
        c1r0.toFloat(), c1r1.toFloat(), c1r2.toFloat(), 0f,
        c2r0.toFloat(), c2r1.toFloat(), c2r2.toFloat(), 0f
    )

    private fun Matrix44.floats() = floatArrayOf(
        c0r0.toFloat(), c0r1.toFloat(), c0r2.toFloat(), c0r3.toFloat(),
        c1r0.toFloat(), c1r1.toFloat(), c1r2.toFloat(), c1r3.toFloat(),
        c2r0.toFloat(), c2r1.toFloat(), c2r2.toFloat(), c2r3.toFloat(),
        c3r0.toFloat(), c3r1.toFloat(), c3r2.toFloat(), c3r3.toFloat()
    )

    override fun uniform(name: String, value: Matrix33) = floats(name, *value.floats())
    override fun uniform(name: String, value: Matrix44) = floats(name, *value.floats())

    // shaders work with linear colors, as on the other drivers
    override fun uniform(name: String, value: ColorRGBa) = value.toLinear().let {
        floats(name, it.r.toFloat(), it.g.toFloat(), it.b.toFloat(), it.alpha.toFloat())
    }

    override fun uniform(name: String, value: Vector4) =
        floats(name, value.x.toFloat(), value.y.toFloat(), value.z.toFloat(), value.w.toFloat())

    override fun uniform(name: String, value: Vector3) =
        floats(name, value.x.toFloat(), value.y.toFloat(), value.z.toFloat())

    override fun uniform(name: String, value: Vector2) = floats(name, value.x.toFloat(), value.y.toFloat())
    override fun uniform(name: String, value: IntVector4) = ints(name, value.x, value.y, value.z, value.w)
    override fun uniform(name: String, value: IntVector3) = ints(name, value.x, value.y, value.z)
    override fun uniform(name: String, value: IntVector2) = ints(name, value.x, value.y)

    private fun Boolean.int() = if (this) 1 else 0
    override fun uniform(name: String, value: BooleanVector4) =
        ints(name, value.x.int(), value.y.int(), value.z.int(), value.w.int())

    override fun uniform(name: String, value: BooleanVector3) = ints(name, value.x.int(), value.y.int(), value.z.int())
    override fun uniform(name: String, value: BooleanVector2) = ints(name, value.x.int(), value.y.int())
    override fun uniform(name: String, x: Float, y: Float, z: Float, w: Float) = floats(name, x, y, z, w)
    override fun uniform(name: String, x: Float, y: Float, z: Float) = floats(name, x, y, z)
    override fun uniform(name: String, x: Float, y: Float) = floats(name, x, y)
    override fun uniform(name: String, value: Float) = floats(name, value)
    override fun uniform(name: String, value: Double) = floats(name, value.toFloat())

    override fun uniform(name: String, value: Int) {
        if (textures.any { it.first.name == name }) {
            textureUnits[name] = value
        } else {
            ints(name, value)
        }
    }
    override fun uniform(name: String, value: Boolean) = ints(name, value.int())

    override fun uniform(name: String, value: Array<Matrix33>) = floatArray(name, value.size) { value[it].floats() }
    override fun uniform(name: String, value: Array<Matrix44>) = floatArray(name, value.size) { value[it].floats() }

    override fun uniform(name: String, value: Array<Vector4>) = floatArray(name, value.size) {
        value[it].let { v -> floatArrayOf(v.x.toFloat(), v.y.toFloat(), v.z.toFloat(), v.w.toFloat()) }
    }

    override fun uniform(name: String, value: Array<Vector3>) = floatArray(name, value.size) {
        value[it].let { v -> floatArrayOf(v.x.toFloat(), v.y.toFloat(), v.z.toFloat()) }
    }

    override fun uniform(name: String, value: Array<Vector2>) = floatArray(name, value.size) {
        value[it].let { v -> floatArrayOf(v.x.toFloat(), v.y.toFloat()) }
    }

    override fun uniform(name: String, value: Array<IntVector4>) = intArray(name, value.size) {
        value[it].let { v -> intArrayOf(v.x, v.y, v.z, v.w) }
    }

    override fun uniform(name: String, value: Array<IntVector3>) = intArray(name, value.size) {
        value[it].let { v -> intArrayOf(v.x, v.y, v.z) }
    }

    override fun uniform(name: String, value: Array<IntVector2>) = intArray(name, value.size) {
        value[it].let { v -> intArrayOf(v.x, v.y) }
    }

    override fun uniform(name: String, value: Array<ColorRGBa>) = floatArray(name, value.size) {
        value[it].toLinear().let { c -> floatArrayOf(c.r.toFloat(), c.g.toFloat(), c.b.toFloat(), c.alpha.toFloat()) }
    }

    override fun uniform(name: String, value: Array<Double>) =
        floatArray(name, value.size) { floatArrayOf(value[it].toFloat()) }

    override fun uniform(name: String, value: FloatArray) = floatArray(name, value.size) { floatArrayOf(value[it]) }
    override fun uniform(name: String, value: IntArray) = intArray(name, value.size) { intArrayOf(value[it]) }

    override fun buffer(name: String, indexBuffer: IndexBuffer) = unsupported("buffers in shaders")
    override fun buffer(name: String, vertexBuffer: VertexBuffer) = unsupported("buffers in shaders")
    override fun buffer(name: String, shaderStorageBuffer: ShaderStorageBuffer) {
        storageBuffers[name] = shaderStorageBuffer as ShaderStorageBufferWebGPU
    }
    override fun buffer(name: String, counterBuffer: AtomicCounterBuffer) = unsupported("atomic counter buffers")
    override fun image(name: String, image: Int, imageBinding: ImageBinding) = unsupported("image bindings")
    override fun image(name: String, image: Int, imageBinding: Array<out ImageBinding>) = unsupported("image bindings")

    override fun destroy() {
        driver.forget(this)
        clearBindGroups()
        vertexModule.close()
        fragmentModule.close()
        session?.untrack(this)
    }
}
