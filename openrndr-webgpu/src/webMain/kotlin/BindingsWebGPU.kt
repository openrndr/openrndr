@file:Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")

package org.openrndr.webgpu

import io.github.oshai.kotlinlogging.KotlinLogging
import js.numbers.JsNumbers.toJsFloat
import js.numbers.JsNumbers.toJsInt
import js.typedarrays.Float32Array
import js.typedarrays.Int32Array
import js.typedarrays.Uint8Array
import org.graphiks.webgpu.ArrayBuffer
import org.graphiks.webgpu.GPUBindGroup
import org.graphiks.webgpu.GPUBufferBindingType
import org.graphiks.webgpu.GPUShaderStage
import org.graphiks.webgpu.GPUStorageTextureAccess
import org.graphiks.webgpu.GPUTextureFormat
import org.graphiks.webgpu.GPUTextureSampleType
import org.graphiks.webgpu.GPUTextureView
import org.graphiks.webgpu.GPUTextureViewDimension
import org.graphiks.webgpu.descriptors.BindGroupDescriptor
import org.graphiks.webgpu.descriptors.BindGroupEntry
import org.graphiks.webgpu.descriptors.BindGroupLayoutDescriptor
import org.graphiks.webgpu.descriptors.BindGroupLayoutEntry
import org.graphiks.webgpu.descriptors.BufferBinding
import org.graphiks.webgpu.descriptors.BufferBindingLayout
import org.graphiks.webgpu.descriptors.PipelineLayoutDescriptor
import org.graphiks.webgpu.descriptors.SamplerBindingLayout
import org.graphiks.webgpu.descriptors.StorageTextureBindingLayout
import org.graphiks.webgpu.descriptors.TextureBindingLayout
import org.openrndr.color.ColorRGBa
import org.openrndr.draw.*
import org.openrndr.math.*

private val logger = KotlinLogging.logger { }

/**
 * What a shader reads besides its vertices: uniforms, textures and buffers, and the bind group they are in.
 *
 * The uniforms of each stage are the members of one uniform block. Their values are kept here, and copied to the
 * uniform stream of the driver for every draw or dispatch.
 *
 * @param stages the rewritten shaders of the stages, with the stage they are for
 */
abstract class BindingsWebGPU internal constructor(
    protected val driver: DriverWebGPU,
    val name: String,
    stages: List<Pair<RewrittenGlsl, GPUShaderStage>>
) : ShaderUniforms, ShaderBufferBindings, ShaderTextureBindings, ShaderImageBindings {

    /** the uniform block of a stage, or its storage block of arrays, and the values of its uniforms */
    private class Block(
        val binding: Int, val stage: GPUShaderStage, uniforms: List<GlslUniform>, val storage: Boolean,
        structs: Map<String, List<GlslUniform>>
    ) {
        val layout = UniformBlockLayoutWebGPU(uniforms, storage, structs)
        private val bytes = js.buffer.ArrayBuffer(layout.size)

        // the values are written through these, which is much faster than through the buffer of the WebGPU library
        val floats = Float32Array<js.buffer.ArrayBuffer>(bytes)
        val ints = Int32Array<js.buffer.ArrayBuffer>(bytes)
        val data = ArrayBuffer.wrap(bytes)

        /** the bytes of the block, as the uniform stream of the driver takes them */
        val staged = Uint8Array<js.buffer.ArrayBuffer>(bytes)
        // the members of the uniforms that are structs have slots of their own
        val slots = layout.leaves.map { Slot(this, it.offset / 4, it.stride / 4, it.uniform) }

        init {
            // the values the uniforms are declared with
            for (slot in slots) {
                val uniform = slot.uniform
                val initial = uniform.initial ?: continue
                val numbers = glslConstantNumbers(uniform.type, initial, uniform.arraySize)
                if (numbers == null) {
                    logger.warn { "the initial value of the uniform ${uniform.name} is not understood and left out, the uniform starts at zero: $initial" }
                    continue
                }
                val components = numbers.size / (uniform.arraySize ?: 1)
                // the columns of a matrix are a vec4 apart in a uniform block, and those of a mat3 everywhere
                val rows = if (uniform.type.startsWith("mat")) uniform.type.last().digitToInt() else components
                val columnStride = if (rows == 3 || (rows == 2 && !storage && uniform.type == "mat2")) 4 else rows
                val integers = uniform.type.first() in "iub"
                for ((index, number) in numbers.withIndex()) {
                    val element = index / components
                    val component = index % components
                    val at = slot.offset + element * slot.stride + component / rows * columnStride + component % rows
                    // through a long: an unsigned integer above the largest signed one keeps its bits
                    if (integers) ints[at] = number.toLong().toInt().toJsInt() else floats[at] = number.toFloat().toJsFloat()
                }
            }
        }
    }

    /**
     * where a uniform is in a block, and how far the elements of an array are apart, both in numbers of 4 bytes
     */
    private class Slot(val block: Block, val offset: Int, val stride: Int, val uniform: GlslUniform) {
        /** is the uniform of integers or booleans, and not of floats? */
        val integer = uniform.type.first() in "iub"
    }

    protected val device = driver.device

    private val blocks: List<Block> = stages.flatMap { (shader, stage) ->
        listOfNotNull(
            shader.blockBinding?.let { Block(it, stage, shader.uniforms, false, shader.structs) },
            shader.arraysBinding?.let { Block(it, stage, shader.arrays, true, shader.structs) }
        )
    }
    private val slots: Map<String, List<Slot>> = blocks.flatMap { it.slots }.groupBy { it.uniform.name }

    /** the textures of the stages, with the stage they are in */
    private val textures = stages.flatMap { (shader, stage) -> shader.textures.map { it to stage } }

    /** the storage blocks of the stages, with the stage they are in */
    private val storageBlocks = stages.flatMap { (shader, stage) -> shader.storageBlocks.map { it to stage } }

    /** the images of the stages, with the stage they are in */
    private val images = stages.flatMap { (shader, stage) -> shader.images.map { it to stage } }

    /**
     * What is bound to an image: a level of a color buffer or of a side of a cubemap, which are images of two
     * dimensions, a level of an array texture, or a level of a volume texture.
     *
     * @property layer the side of a cubemap or -1 for all its sides, 0 for the others
     */
    private data class BoundImage(val texture: Any, val layer: Int, val level: Int) {
        val textureFormat: GPUTextureFormat
            get() = when (texture) {
                is ColorBufferWebGPU -> texture.textureFormat
                is CubemapWebGPU -> texture.layers.textureFormat
                is ArrayTextureWebGPU -> texture.texture.textureFormat
                is ArrayCubemapWebGPU -> texture.texture.textureFormat
                else -> (texture as VolumeTextureWebGPU).textureFormat
            }

        /** the type of image in GLSL that this is */
        val type: String
            get() = when (texture) {
                is ArrayTextureWebGPU -> "image2DArray"
                is ArrayCubemapWebGPU -> "imageCubeArray"
                is CubemapWebGPU -> if (layer < 0) "imageCube" else "image2D"
                is VolumeTextureWebGPU -> "image3D"
                else -> "image2D"
            }

        fun view(): GPUTextureView = when (texture) {
            is ColorBufferWebGPU -> texture.levelView(level)
            // all sides of a cubemap, and of the cubemaps of an array, are an image of layers
            is CubemapWebGPU -> if (layer < 0) texture.layers.levelView(level) else texture.layers.layerView(layer, level)
            is ArrayTextureWebGPU -> texture.texture.levelView(level)
            is ArrayCubemapWebGPU -> texture.texture.levelView(level)
            else -> (texture as VolumeTextureWebGPU).levelView(level)
        }
    }

    /** what is bound to the images, by name */
    private val boundImages = mutableMapOf<String, BoundImage>()

    private fun imageFormat(image: GlslImage) = when (image.format) {
        "rgba8" -> GPUTextureFormat.RGBA8Unorm
        "rgba16f" -> GPUTextureFormat.RGBA16Float
        "rgba32f" -> GPUTextureFormat.RGBA32Float
        "r32f" -> GPUTextureFormat.R32Float
        else -> unsupported("images of format ${image.format}")
    }

    private fun imageAccess(image: GlslImage) = when (image.access) {
        "writeonly" -> GPUStorageTextureAccess.WriteOnly
        "readonly" -> GPUStorageTextureAccess.ReadOnly
        // WebGPU reads and writes images of a few formats only
        else -> if (image.format == "r32f") GPUStorageTextureAccess.ReadWrite else
            error("the image ${image.name} of the shader $name is read and written, which WebGPU can only do for r32f, r32i and r32ui images: declare it readonly or writeonly")
    }

    /** the buffers that are bound to the storage blocks, by the name of the block or of its instance */
    private val storageBuffers = mutableMapOf<String, ShaderStorageBufferWebGPU>()

    /** the texture units the sampler uniforms are set to, by name */
    private val textureUnits = mutableMapOf<String, Int>()

    val bindGroupLayout = device.createBindGroupLayout(
        BindGroupLayoutDescriptor(blocks.map {
            val type = if (it.storage) GPUBufferBindingType.ReadOnlyStorage else GPUBufferBindingType.Uniform
            // the blocks of a draw are parts of the uniform stream of the driver
            BindGroupLayoutEntry(it.binding.toUInt(), it.stage, buffer = BufferBindingLayout(type, hasDynamicOffset = true))
        } + storageBlocks.map { (block, stage) ->
            val type = if (block.readOnly) GPUBufferBindingType.ReadOnlyStorage else GPUBufferBindingType.Storage
            BindGroupLayoutEntry(block.binding.toUInt(), stage, buffer = BufferBindingLayout(type))
        } + images.map { (image, stage) ->
            BindGroupLayoutEntry(
                image.binding.toUInt(), stage,
                storageTexture = StorageTextureBindingLayout(
                    imageFormat(image), imageAccess(image),
                    viewDimension = when (image.type) {
                        "image2DArray", "imageCube", "imageCubeArray" -> GPUTextureViewDimension.TwoDArray
                        "image3D" -> GPUTextureViewDimension.ThreeD
                        else -> GPUTextureViewDimension.TwoD
                    }
                )
            )
        } + textures.flatMap { (texture, stage) ->
            listOf(
                BindGroupLayoutEntry(
                    texture.textureBinding.toUInt(), stage,
                    texture = TextureBindingLayout(sampleType(texture.type), viewDimension(texture.type))
                ),
                BindGroupLayoutEntry(texture.samplerBinding.toUInt(), stage, sampler = SamplerBindingLayout())
            )
        })
    )
    val pipelineLayout = device.createPipelineLayout(PipelineLayoutDescriptor(listOf(bindGroupLayout)))

    /**
     * Submits what is recorded when a storage buffer that is bound is a view of a vertex buffer of which vertices are
     * only in the vertex stream of the driver yet: the shader reads and writes the buffer itself. Called before a draw
     * or a dispatch is recorded.
     */
    /** does [flushStorageBuffers] submit what is recorded? */
    internal fun storageBuffersNeedSubmit(): Boolean =
        storageBuffers.values.any { it.owner?.hasPending == true || it.indexOwner?.hasPending == true }

    internal fun flushStorageBuffers() {
        if (storageBuffersNeedSubmit()) driver.submit()
        // what is recorded now reads the vertex buffers of the views: vertices that are written before it is submitted
        // go to the stream of the driver, as for the draws that draw the buffer
        for (buffer in storageBuffers.values) {
            buffer.owner?.let { it.usedEpoch = driver.epoch }
            buffer.indexOwner?.let { it.usedEpoch = driver.epoch }
        }
    }

    /** what a bind group is made for: a buffer of the uniform stream and the textures that are sampled */
    private data class BindGroupKey(
        val chunk: Int,
        val textures: List<Pair<SampledWebGPU, SamplerKey>>,
        val buffers: List<ShaderStorageBufferWebGPU>,
        val images: List<BoundImage>
    )

    private fun sampleType(samplerType: String) = when {
        samplerType.startsWith("usampler") -> GPUTextureSampleType.Uint
        samplerType.startsWith("isampler") -> GPUTextureSampleType.Sint
        else -> GPUTextureSampleType.Float
    }

    private fun viewDimension(samplerType: String) = when (samplerType.trimStart('u', 'i')) {
        "sampler2D" -> GPUTextureViewDimension.TwoD
        "samplerCube" -> GPUTextureViewDimension.Cube
        "sampler2DArray" -> GPUTextureViewDimension.TwoDArray
        "samplerCubeArray" -> GPUTextureViewDimension.CubeArray
        "sampler3D" -> GPUTextureViewDimension.ThreeD
        else -> unsupported("$samplerType uniforms")
    }

    private val bindGroups = mutableMapOf<BindGroupKey, GPUBindGroup>()

    /** the views of the levels of the images that the bind groups were made with */
    private val imageViews = mutableListOf<GPUTextureView>()

    /** Forgets the bind groups, which hold on to the textures they were made for. */
    internal fun clearBindGroups() {
        bindGroups.values.forEach { it.close() }
        bindGroups.clear()
        imageViews.forEach { it.close() }
        imageViews.clear()
    }

    /**
     * The uniforms as they are now, the textures and the buffers, for the next draw or dispatch. The uniforms are
     * copied to the uniform stream of the driver, so what is set later does not change them.
     *
     * @return the bind group and the offsets of the uniform blocks in it, to set on a pass
     */
    fun bindGroup(): Pair<GPUBindGroup, List<UInt>> {
        val sampled = textures.map { (texture, _) ->
            // a sampler uniform holds a texture unit, as in OpenGL
            val sampled = when (val bound = textureBindings.binding[textureUnits[texture.name] ?: 0]) {
                is SampledWebGPU -> bound
                null -> driver.emptyTexture(texture.type)
                else -> unsupported("${bound::class.simpleName} textures in shaders")
            }
            sampled to sampled.samplerKey
        }
        // the number of layers of the array textures, for the shaders that ask for their size
        for ((index, texture) in textures.withIndex()) {
            if (texture.first.type.endsWith("2DArray")) {
                ints(GlslRewriter.layersUniform(texture.first.name), sampled[index].first.sampledLayers)
            }
        }
        // dynamic offsets are multiples of 256 bytes
        val sizes = blocks.map { (it.layout.size + 255) / 256 * 256 }
        val (chunk, start) = driver.uniformStream.allocate(maxOf(256, sizes.sum()), 256)
        var offset = start
        val offsets = blocks.mapIndexed { index, block ->
            // written with those of the other draws, when what is recorded is submitted
            driver.uniformStream.stage(chunk, offset, block.staged)
            offset.toUInt().also { offset += sizes[index] }
        }
        val buffers = storageBlocks.map { (block, _) ->
            storageBuffers[block.blockName] ?: storageBuffers[block.instanceName]
            ?: error("no buffer is bound to the storage block ${block.blockName} of the shader $name")
        }
        val bound = images.map { (image, _) ->
            val target = boundImages[image.name]
                ?: error("no image is bound to ${image.name} of the shader $name")
            require(target.type == image.type) {
                "the image ${image.name} of the shader $name is declared as ${image.type}, what is bound to it is ${target.texture}"
            }
            require(target.textureFormat == imageFormat(image)) {
                "the image ${image.name} of the shader $name is declared as ${image.format}, what is bound to it is ${target.texture}"
            }
            target
        }
        if (bindGroups.size > 256) clearBindGroups()
        val bindGroup = bindGroups.getOrPut(BindGroupKey(chunk.id, sampled, buffers, bound)) {
            device.createBindGroup(
                BindGroupDescriptor(bindGroupLayout, blocks.map { block ->
                    BindGroupEntry(
                        block.binding.toUInt(), BufferBinding(chunk.buffer, 0uL, block.layout.size.toULong())
                    )
                } + storageBlocks.zip(buffers).map { (block, buffer) ->
                    BindGroupEntry(block.first.binding.toUInt(), BufferBinding(buffer.buffer))
                } + images.zip(bound).map { (image, target) ->
                    BindGroupEntry(
                        image.first.binding.toUInt(), target.view().also { imageViews.add(it) }
                    )
                } + textures.zip(sampled).flatMap { (texture, bound) ->
                    listOf(
                        BindGroupEntry(texture.first.textureBinding.toUInt(), bound.first.sampledView),
                        BindGroupEntry(texture.first.samplerBinding.toUInt(), driver.samplers[bound.second])
                    )
                })
            )
        }
        // the offsets are in the order of the bindings, which is the order of the blocks
        return bindGroup to offsets
    }

    override var textureBindings: TextureBindings = TextureBindings()

    fun hasUniform(name: String): Boolean = name in slots || textures.any { it.first.name == name }

    // A value is written as the type of the uniform has it, whatever it is given as: in JavaScript a whole number is
    // an Int and a Double at once, so that a filter hands the value of an int parameter over as a Double.
    private fun floats(name: String, vararg values: Float) {
        slots[name]?.forEach { slot ->
            if (slot.integer) {
                for (i in values.indices) slot.block.ints[slot.offset + i] = values[i].toInt().toJsInt()
            } else {
                for (i in values.indices) slot.block.floats[slot.offset + i] = values[i].toJsFloat()
            }
        }
    }

    private fun ints(name: String, vararg values: Int) {
        slots[name]?.forEach { slot ->
            if (slot.integer) {
                for (i in values.indices) slot.block.ints[slot.offset + i] = values[i].toJsInt()
            } else {
                for (i in values.indices) slot.block.floats[slot.offset + i] = values[i].toFloat().toJsFloat()
            }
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

    // as the view of the indices: an array of uint
    override fun buffer(name: String, indexBuffer: IndexBuffer) =
        buffer(name, (indexBuffer as IndexBufferWebGPU).shaderStorageBufferView())

    // as the view of the vertices that a compute style gets
    override fun buffer(name: String, vertexBuffer: VertexBuffer) =
        buffer(name, vertexBuffer.shaderStorageBufferView())
    override fun buffer(name: String, shaderStorageBuffer: ShaderStorageBuffer) {
        storageBuffers[name] = shaderStorageBuffer as ShaderStorageBufferWebGPU
    }
    override fun buffer(name: String, counterBuffer: AtomicCounterBuffer) = unsupported("atomic counter buffers")
    override fun image(name: String, image: Int, imageBinding: ImageBinding) {
        boundImages[name] = when (imageBinding) {
            is ColorBufferImageBinding -> BoundImage(imageBinding.colorBuffer as ColorBufferWebGPU, 0, imageBinding.level)
            // a side of a cubemap is an image of two dimensions, as a color buffer
            is CubemapLayerImageBinding -> BoundImage(
                imageBinding.cubemap as CubemapWebGPU, imageBinding.side.ordinal, imageBinding.level
            )
            // all layers of an array texture, and all of a volume texture
            is ArrayTextureImageBinding -> BoundImage(imageBinding.arrayTexture as ArrayTextureWebGPU, 0, imageBinding.level)
            is VolumeTextureImageBinding -> BoundImage(imageBinding.volumeTexture as VolumeTextureWebGPU, 0, imageBinding.level)
            // all sides of a cubemap, and of the cubemaps of an array
            is CubemapImageBinding -> BoundImage(imageBinding.cubemap as CubemapWebGPU, -1, imageBinding.level)
            is ArrayCubemapImageBinding -> BoundImage(imageBinding.arrayCubemap as ArrayCubemapWebGPU, 0, imageBinding.level)
            // WebGPU has no view of one layer of a volume texture for a shader to write
            is VolumeTextureLayerImageBinding ->
                unsupported("an image of one layer of a volume texture: bind the volume texture as an image3D")
            else -> unsupported("${imageBinding::class.simpleName}")
        }
    }

    override fun image(name: String, image: Int, imageBinding: Array<out ImageBinding>) = unsupported("arrays of images")

    protected fun destroyBindings() {
        clearBindGroups()
    }
}
