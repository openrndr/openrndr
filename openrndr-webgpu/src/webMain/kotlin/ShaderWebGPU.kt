@file:Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")

package org.openrndr.webgpu

import org.graphiks.webgpu.ArrayBuffer
import org.graphiks.webgpu.GPUBindGroup
import org.graphiks.webgpu.GPUBuffer
import org.graphiks.webgpu.GPUBufferUsage
import org.graphiks.webgpu.GPUShaderStage
import org.graphiks.webgpu.descriptors.BindGroupDescriptor
import org.graphiks.webgpu.descriptors.BindGroupEntry
import org.graphiks.webgpu.descriptors.BindGroupLayoutDescriptor
import org.graphiks.webgpu.descriptors.BindGroupLayoutEntry
import org.graphiks.webgpu.descriptors.BufferBinding
import org.graphiks.webgpu.descriptors.BufferBindingLayout
import org.graphiks.webgpu.descriptors.BufferDescriptor
import org.graphiks.webgpu.descriptors.PipelineLayoutDescriptor
import org.graphiks.webgpu.descriptors.ShaderModuleDescriptor
import org.openrndr.color.ColorRGBa
import org.openrndr.draw.*
import org.openrndr.math.*

/**
 * A vertex and a fragment shader that are written in GLSL and translated to WGSL.
 *
 * The uniforms of each stage are the members of one uniform block. Their values are kept here, and written to a
 * buffer for every draw.
 */
class ShaderWebGPU(
    private val driver: DriverWebGPU,
    vertexSource: String,
    fragmentSource: String,
    val name: String,
    override val session: Session?
) : Shader {

    /** the uniform block of a stage and the values of its uniforms */
    private class Block(val binding: Int, val stage: GPUShaderStage, uniforms: List<GlslUniform>) {
        val layout = UniformBlockLayoutWebGPU(uniforms)
        val data = ArrayBuffer.allocate(layout.size.toULong())
    }

    /** where a uniform is in the block of a stage */
    private class Slot(val block: Block, val offset: ULong, val uniform: GlslUniform)

    private val device = driver.device
    val vertex: RewrittenGlsl
    val fragment: RewrittenGlsl
    private val blocks: List<Block>
    private val slots: Map<String, List<Slot>>

    init {
        val (vertex, fragment) = GlslRewriter().rewriteProgram(vertexSource, fragmentSource)
        this.vertex = vertex
        this.fragment = fragment
        blocks = listOfNotNull(
            vertex.blockBinding?.let { Block(it, GPUShaderStage.Vertex, vertex.uniforms) },
            fragment.blockBinding?.let { Block(it, GPUShaderStage.Fragment, fragment.uniforms) }
        )
        slots = blocks.zip(listOf(vertex, fragment).filter { it.blockBinding != null }).flatMap { (block, shader) ->
            shader.uniforms.map { Slot(block, block.layout.offsets.getValue(it.name).toULong(), it) }
        }.groupBy { it.uniform.name }
    }

    val vertexModule = device.createShaderModule(
        ShaderModuleDescriptor(driver.translator.translate(vertex.source, ShaderStageWebGPU.VERTEX), label = "$name vertex")
    )
    val fragmentModule = device.createShaderModule(
        ShaderModuleDescriptor(driver.translator.translate(fragment.source, ShaderStageWebGPU.FRAGMENT), label = "$name fragment")
    )

    /** the locations of the inputs of the vertex shader by name */
    val attributeLocations: Map<String, Int> = vertex.attributes.associate { it.name to it.location }

    val hasTextures: Boolean get() = vertex.textures.isNotEmpty() || fragment.textures.isNotEmpty()

    private val bindGroupLayout = device.createBindGroupLayout(
        BindGroupLayoutDescriptor(blocks.map {
            BindGroupLayoutEntry(it.binding.toUInt(), it.stage, buffer = BufferBindingLayout())
        })
    )
    val pipelineLayout = device.createPipelineLayout(PipelineLayoutDescriptor(listOf(bindGroupLayout)))

    /**
     * The uniforms as they are now, in buffers of their own.
     *
     * @return the bind group to draw with and the buffers to close once the draw is submitted
     */
    fun createBindGroup(): Pair<GPUBindGroup, List<GPUBuffer>> {
        val buffers = blocks.map { block ->
            device.createBuffer(
                BufferDescriptor(block.layout.size.toULong(), GPUBufferUsage.Uniform or GPUBufferUsage.CopyDst)
            ).also { device.queue.writeBuffer(it, 0uL, block.data) }
        }
        val bindGroup = device.createBindGroup(
            BindGroupDescriptor(bindGroupLayout, blocks.zip(buffers).map { (block, buffer) ->
                BindGroupEntry(block.binding.toUInt(), BufferBinding(buffer))
            })
        )
        return bindGroup to buffers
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
            for (i in values.indices) slot.block.data.setFloat(slot.offset + (i * 4).toULong(), values[i])
        }
    }

    private fun ints(name: String, vararg values: Int) {
        slots[name]?.forEach { slot ->
            for (i in values.indices) slot.block.data.setInt(slot.offset + (i * 4).toULong(), values[i])
        }
    }

    private fun array(name: String) {
        if (name in slots) unsupported("the array uniform $name")
    }

    override fun uniform(name: String, value: Matrix33) = floats(
        name,
        // the columns of a mat3 are aligned as a vec4
        value.c0r0.toFloat(), value.c0r1.toFloat(), value.c0r2.toFloat(), 0f,
        value.c1r0.toFloat(), value.c1r1.toFloat(), value.c1r2.toFloat(), 0f,
        value.c2r0.toFloat(), value.c2r1.toFloat(), value.c2r2.toFloat(), 0f
    )

    override fun uniform(name: String, value: Matrix44) = floats(
        name,
        value.c0r0.toFloat(), value.c0r1.toFloat(), value.c0r2.toFloat(), value.c0r3.toFloat(),
        value.c1r0.toFloat(), value.c1r1.toFloat(), value.c1r2.toFloat(), value.c1r3.toFloat(),
        value.c2r0.toFloat(), value.c2r1.toFloat(), value.c2r2.toFloat(), value.c2r3.toFloat(),
        value.c3r0.toFloat(), value.c3r1.toFloat(), value.c3r2.toFloat(), value.c3r3.toFloat()
    )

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

    // also the texture unit of a sampler, which is not a uniform here
    override fun uniform(name: String, value: Int) = ints(name, value)
    override fun uniform(name: String, value: Boolean) = ints(name, value.int())

    override fun uniform(name: String, value: Array<Matrix33>) = array(name)
    override fun uniform(name: String, value: Array<Matrix44>) = array(name)
    override fun uniform(name: String, value: Array<Vector4>) = array(name)
    override fun uniform(name: String, value: Array<Vector3>) = array(name)
    override fun uniform(name: String, value: Array<Vector2>) = array(name)
    override fun uniform(name: String, value: Array<IntVector4>) = array(name)
    override fun uniform(name: String, value: Array<IntVector3>) = array(name)
    override fun uniform(name: String, value: Array<IntVector2>) = array(name)
    override fun uniform(name: String, value: Array<ColorRGBa>) = array(name)
    override fun uniform(name: String, value: Array<Double>) = array(name)
    override fun uniform(name: String, value: FloatArray) = array(name)
    override fun uniform(name: String, value: IntArray) = array(name)

    override fun buffer(name: String, indexBuffer: IndexBuffer) = unsupported("buffers in shaders")
    override fun buffer(name: String, vertexBuffer: VertexBuffer) = unsupported("buffers in shaders")
    override fun buffer(name: String, shaderStorageBuffer: ShaderStorageBuffer) = unsupported("buffers in shaders")
    override fun buffer(name: String, counterBuffer: AtomicCounterBuffer) = unsupported("atomic counter buffers")
    override fun image(name: String, image: Int, imageBinding: ImageBinding) = unsupported("image bindings")
    override fun image(name: String, image: Int, imageBinding: Array<out ImageBinding>) = unsupported("image bindings")

    override fun destroy() {
        driver.forget(this)
        vertexModule.close()
        fragmentModule.close()
        session?.untrack(this)
    }
}
