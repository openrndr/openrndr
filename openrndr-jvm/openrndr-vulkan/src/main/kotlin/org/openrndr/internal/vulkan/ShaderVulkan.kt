@file:Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")

package org.openrndr.internal.vulkan

import org.lwjgl.vulkan.VK10.VK_SAMPLE_COUNT_1_BIT
import org.openrndr.color.ColorRGBa
import org.openrndr.draw.*
import org.openrndr.math.*
import java.nio.ByteBuffer

/**
 * What the shaders and compute shaders of the Vulkan backend have in common: uniforms, textures and buffers, set by
 * name. Uniforms are set in the default uniform blocks of the stages, the values are copied to the uniform memory of
 * the submission at each draw or dispatch, so it keeps the values it was given.
 *
 * Textures are bound as in OpenGL: [textureBindings] puts textures in units, setting a sampler uniform to an int
 * chooses the unit it samples, unit 0 when it is not set. Buffers are bound by the name of their block.
 */
abstract class ProgramShaderVulkan(
    protected val driver: DriverVulkan,
    val program: ProgramVulkan
) : ShaderUniforms, ShaderTextureBindings, ShaderBufferBindings, ShaderImageBindings {
    /** the uniform values of each stage that has uniforms outside of blocks */
    val stageValues: Map<ShaderType, UniformBlockValues> =
        program.layout.defaultUniformBlocks.mapValues { (_, block) -> UniformBlockValues(block) }

    /** the storage buffers bound to the bindings of the program, by binding */
    val storageBuffers = HashMap<Int, ShaderStorageBufferVulkan>()


    /** the offsets of the uniform blocks in the uniform memory of the submission, written for each draw or dispatch */
    internal val uniformOffsets = IntArray(program.uniformBindings.size)

    /** the textures of the sampler bindings of the last draw or dispatch, see [DriverVulkan.textures] */
    internal var lastTextures: List<Pair<DescriptorBinding, List<SampledTexture>>>? = null

    /** the [textureVersion] of [lastTextures] */
    internal var lastTexturesVersion = -1L

    /** the pipeline of the last draw of the shader and its inputs, see [DriverVulkan.pipeline] */
    internal var lastPipeline: DriverVulkan.LastPipeline? = null

    /** the key of the descriptor set of the last draw or dispatch and what it holds, see [DriverVulkan.descriptorSet] */
    internal var lastSetKey: Any? = null
    internal var lastSetKeyResources: Array<Any?> = emptyArray()

    /** the uniform blocks bound to the named blocks of the program, by block name */
    val blocks = HashMap<String, UniformBlockVulkan>()

    /**
     * Copies the uniform values, texture and sampler units, buffers, images and blocks of [other], a shader of the same
     * program, see [DrawPipelineVulkan]
     */
    internal fun copyStateFrom(other: ProgramShaderVulkan) {
        require(other.program === program) { "the state of shaders of the same program is copied" }
        for (places in slots.values) places[0].last = null
        for ((type, values) in stageValues) {
            values.buffer.duplicate().clear().put(other.stageValues.getValue(type).buffer.duplicate().clear())
        }
        textureBindings = TextureBindings(other.textureBindings.binding.toMutableMap())
        units.clear()
        for ((name, units) in other.units) this.units[name] = units.copyOf()
        unitsByBinding = null
        textureVersion++
        storageBuffers.clear()
        storageBuffers.putAll(other.storageBuffers)
        storageImages.clear()
        storageImages.putAll(other.storageImages)
        blocks.clear()
        blocks.putAll(other.blocks)
    }

    /** the values of the uniform block of [binding], of the default block of its stage or of the block bound to it */
    fun uniformData(binding: DescriptorBinding): ByteBuffer =
        if (binding.name == DEFAULT_UNIFORM_BLOCK) stageValues.getValue(binding.stages.single()).buffer
        else blocks[binding.name]?.buffer ?: error("no uniform block is bound to '${binding.name}' of '${program.name}'")

    /** the values of the default uniform blocks, by the index of their binding in [ProgramVulkan.uniformBindings] */
    private val defaultUniformData: Array<ByteBuffer?> = Array(program.uniformBindings.size) { i ->
        val binding = program.uniformBindings[i]
        if (binding.name == DEFAULT_UNIFORM_BLOCK) stageValues.getValue(binding.stages.single()).buffer else null
    }

    /** the values of the uniform block of binding [index] of [ProgramVulkan.uniformBindings], for each draw */
    internal fun uniformData(index: Int): ByteBuffer = defaultUniformData[index] ?: uniformData(program.uniformBindings[index])

    /** the counts of the dispatches and draws of the program while [GpuProfile.enabled] */
    val profileCounters by lazy(LazyThreadSafetyMode.NONE) { GpuProfile.counters(program.name) }

    /**
     * counts the changes of the textures bound to units and of the units of samplers: the textures of the last draw
     * are used again without looking them up while it is the same, see [DriverVulkan.textures]
     */
    internal var textureVersion = 0L

    override var textureBindings = TextureBindings(ObservableHashmap(mutableMapOf()) { textureVersion++ })
        set(value) {
            field = TextureBindings(ObservableHashmap(value.binding) { textureVersion++ })
            textureVersion++
        }

    /** the number of elements of each sampler by name */
    private val samplers: Map<String, Int> = program.layout.bindings
        .filter { it.kind == DescriptorKind.COMBINED_IMAGE_SAMPLER }
        .associate { it.name to it.count }

    /** the texture units of the elements of the samplers by name, that sampler uniforms were set to */
    private val units = mutableMapOf<String, IntArray>()

    /** the texture units of the elements of the samplers by name, that sampler uniforms were set to */
    val samplerUnits: Map<String, IntArray> get() = units

    /** the units of each binding of [ProgramVulkan.samplerBindings], made again when a sampler gets its first units */
    private var unitsByBinding: Array<IntArray?>? = null

    /** the unit of element [index] of the sampler [name], unit 0 when it was not set, as in OpenGL */
    fun samplerUnit(name: String, index: Int): Int = units[name]?.getOrNull(index) ?: 0

    /** the unit of element [element] of binding [bindingIndex] of [ProgramVulkan.samplerBindings], for each draw */
    internal fun samplerUnit(bindingIndex: Int, element: Int): Int {
        val byBinding = unitsByBinding
            ?: Array(program.samplerBindings.size) { units[program.samplerBindings[it].name] }.also { unitsByBinding = it }
        return byBinding[bindingIndex]?.getOrNull(element) ?: 0
    }

    /**
     * Sets the unit of a sampler when [name] is one, or one element of an array of samplers when [name] is of the
     * form `name[index]`. Returns whether [name] is a sampler.
     */
    private fun setSamplerUnits(name: String, units: IntArray): Boolean {
        val bracket = name.indexOf('[')
        val samplerName = if (bracket == -1) name else name.substring(0, bracket)
        val count = samplers[samplerName] ?: return false
        val first = if (bracket == -1) 0 else name.substring(bracket + 1, name.indexOf(']')).toInt()
        val target = this.units.getOrPut(samplerName) { IntArray(count).also { unitsByBinding = null; textureVersion++ } }
        units.forEachIndexed { i, unit ->
            if (first + i < count && target[first + i] != unit) {
                target[first + i] = unit
                textureVersion++
            }
        }
        return true
    }

    /** the names of the uniforms and of the textures and buffers the shader uses */
    private val names: Set<String> =
        stageValues.values.flatMap { it.block.members.keys }.toSet() + program.layout.bindings.flatMap { it.names }

    /** does the shader use a uniform, texture or buffer named [name]? */
    fun has(name: String): Boolean = placesOf(name) != null || name in names

    /** the name that [placesOf] was last asked for and its places */
    private var lastName: String? = null
    private var lastPlaces: Array<Slot>? = null

    /**
     * The places of the uniform [name], null when the shader has no uniform of that name. The Drawer asks whether a
     * shader has a uniform and then sets it, at every draw: the places of the name that was asked for last are not
     * looked up again.
     */
    private fun placesOf(name: String): Array<Slot>? {
        if (name === lastName) return lastPlaces
        val places = slots[name]
        lastName = name
        lastPlaces = places
        return places
    }

    /** where a uniform is in the values of one stage */
    internal class Slot(val buffer: java.nio.ByteBuffer, val offset: Int) {
        /**
         * In the first place of a uniform: the matrix, vector or color that was last written to its places, null when
         * something else was. Values of these types don't change, the Drawer sets the same matrices and colors at
         * every draw: a value that is set again is not written again.
         */
        var last: Any? = null
    }

    /** the places of each uniform in the values of the stages that have it, looked up once per value that is set */
    private val slots: Map<String, Array<Slot>> = stageValues.values
        .flatMap { values -> values.block.members.values.map { it.name to Slot(values.buffer, it.offset) } }
        .groupBy({ it.first }, { it.second })
        .mapValues { it.value.toTypedArray() }

    /**
     * The places of the uniform [name], null when the shader has no uniform of that name. Draws that write the same
     * uniforms each time look them up once and write them with [writeValue], see [DrawPipelineVulkan].
     */
    internal fun uniformSlots(name: String): Array<Slot>? = slots[name]

    private inline fun each(f: UniformBlockValues.() -> Unit) = stageValues.values.forEach(f)

    /** [each] for the uniform [name], whose places are written by it */
    private inline fun each(name: String, f: UniformBlockValues.() -> Unit) {
        placesOf(name)?.get(0)?.last = null
        stageValues.values.forEach(f)
    }

    /** writes to the places of [name], if the shader has it */
    private inline fun slots(name: String, write: (java.nio.ByteBuffer, Int) -> Unit) {
        val places = placesOf(name) ?: return
        places[0].last = null
        for (slot in places) write(slot.buffer, slot.offset)
    }

    /** writes [value], which doesn't change, to the places of [name], unless it was the last that was written to them */
    private inline fun slots(name: String, value: Any, write: (java.nio.ByteBuffer, Int) -> Unit) {
        val places = placesOf(name) ?: return
        if (places[0].last === value) return
        places[0].last = value
        for (slot in places) write(slot.buffer, slot.offset)
    }

    /** writes to [places] */
    private inline fun places(places: Array<Slot>, write: (java.nio.ByteBuffer, Int) -> Unit) {
        places[0].last = null
        for (slot in places) write(slot.buffer, slot.offset)
    }

    /**
     * Writes [value] of a parameter of [type] to [places], as [uniform] writes it. Returns false for values that are
     * not single values, such as arrays, which are set by name.
     */
    internal fun writeValue(places: Array<Slot>, type: String, value: Any): Boolean {
        when (value) {
            is Boolean -> places(places) { b, o -> b.putInt(o, if (value) 1 else 0) }
            is Int -> when (type) {
                "int" -> places(places) { b, o -> b.putInt(o, value) }
                "float" -> places(places) { b, o -> b.putFloat(o, value.toFloat()) }
                else -> return false
            }
            is Float -> places(places) { b, o -> b.putFloat(o, value) }
            is Double -> places(places) { b, o -> b.putFloat(o, value.toFloat()) }
            is Matrix44 -> places(places) { b, o -> putMatrix44(b, o, value) }
            is Matrix33 -> places(places) { b, o -> putMatrix33(b, o, value) }
            is Vector4 -> places(places) { b, o -> putVector4(b, o, value) }
            is Vector3 -> places(places) { b, o -> putVector3(b, o, value) }
            is Vector2 -> places(places) { b, o -> b.putFloat(o, value.x.toFloat()).putFloat(o + 4, value.y.toFloat()) }
            is ColorRGBa -> places(places) { b, o -> putColor(b, o, value) }
            is IntVector4 -> places(places) { b, o -> b.putInt(o, value.x).putInt(o + 4, value.y).putInt(o + 8, value.z).putInt(o + 12, value.w) }
            is IntVector3 -> places(places) { b, o -> b.putInt(o, value.x).putInt(o + 4, value.y).putInt(o + 8, value.z) }
            is IntVector2 -> places(places) { b, o -> b.putInt(o, value.x).putInt(o + 4, value.y) }
            else -> return false
        }
        return true
    }

    private fun putMatrix33(b: ByteBuffer, o: Int, value: Matrix33) {
        b.putFloat(o, value.c0r0.toFloat()).putFloat(o + 4, value.c0r1.toFloat()).putFloat(o + 8, value.c0r2.toFloat())
        b.putFloat(o + 16, value.c1r0.toFloat()).putFloat(o + 20, value.c1r1.toFloat()).putFloat(o + 24, value.c1r2.toFloat())
        b.putFloat(o + 32, value.c2r0.toFloat()).putFloat(o + 36, value.c2r1.toFloat()).putFloat(o + 40, value.c2r2.toFloat())
    }

    private fun putMatrix44(b: ByteBuffer, o: Int, value: Matrix44) {
        b.putFloat(o, value.c0r0.toFloat()).putFloat(o + 4, value.c0r1.toFloat())
            .putFloat(o + 8, value.c0r2.toFloat()).putFloat(o + 12, value.c0r3.toFloat())
        b.putFloat(o + 16, value.c1r0.toFloat()).putFloat(o + 20, value.c1r1.toFloat())
            .putFloat(o + 24, value.c1r2.toFloat()).putFloat(o + 28, value.c1r3.toFloat())
        b.putFloat(o + 32, value.c2r0.toFloat()).putFloat(o + 36, value.c2r1.toFloat())
            .putFloat(o + 40, value.c2r2.toFloat()).putFloat(o + 44, value.c2r3.toFloat())
        b.putFloat(o + 48, value.c3r0.toFloat()).putFloat(o + 52, value.c3r1.toFloat())
            .putFloat(o + 56, value.c3r2.toFloat()).putFloat(o + 60, value.c3r3.toFloat())
    }

    /** colors are written as linear colors, as the OpenGL driver writes them */
    private fun putColor(b: ByteBuffer, o: Int, value: ColorRGBa) {
        val linear = value.toLinear()
        b.putFloat(o, linear.r.toFloat()).putFloat(o + 4, linear.g.toFloat())
            .putFloat(o + 8, linear.b.toFloat()).putFloat(o + 12, linear.alpha.toFloat())
    }

    private fun putVector4(b: ByteBuffer, o: Int, value: Vector4) {
        b.putFloat(o, value.x.toFloat()).putFloat(o + 4, value.y.toFloat())
            .putFloat(o + 8, value.z.toFloat()).putFloat(o + 12, value.w.toFloat())
    }

    private fun putVector3(b: ByteBuffer, o: Int, value: Vector3) {
        b.putFloat(o, value.x.toFloat()).putFloat(o + 4, value.y.toFloat()).putFloat(o + 8, value.z.toFloat())
    }

    override fun uniform(name: String, value: Matrix33) = slots(name, value) { b, o -> putMatrix33(b, o, value) }
    override fun uniform(name: String, value: Matrix44) = slots(name, value) { b, o -> putMatrix44(b, o, value) }
    override fun uniform(name: String, value: ColorRGBa) = slots(name, value) { b, o -> putColor(b, o, value) }
    override fun uniform(name: String, value: Vector4) = slots(name, value) { b, o -> putVector4(b, o, value) }
    override fun uniform(name: String, value: Vector3) = slots(name, value) { b, o -> putVector3(b, o, value) }

    override fun uniform(name: String, value: Vector2) = slots(name, value) { b, o ->
        b.putFloat(o, value.x.toFloat()).putFloat(o + 4, value.y.toFloat())
    }

    override fun uniform(name: String, value: IntVector4) = slots(name) { b, o ->
        b.putInt(o, value.x).putInt(o + 4, value.y).putInt(o + 8, value.z).putInt(o + 12, value.w)
    }

    override fun uniform(name: String, value: IntVector3) = slots(name) { b, o ->
        b.putInt(o, value.x).putInt(o + 4, value.y).putInt(o + 8, value.z)
    }

    override fun uniform(name: String, value: IntVector2) = slots(name) { b, o -> b.putInt(o, value.x).putInt(o + 4, value.y) }
    override fun uniform(name: String, value: BooleanVector4) =
        each(name) { set(name, IntVector4(value.x.toInt(), value.y.toInt(), value.z.toInt(), value.w.toInt())) }

    override fun uniform(name: String, value: BooleanVector3) =
        each(name) { set(name, IntVector3(value.x.toInt(), value.y.toInt(), value.z.toInt())) }

    override fun uniform(name: String, value: BooleanVector2) =
        each(name) { set(name, IntVector2(value.x.toInt(), value.y.toInt())) }

    override fun uniform(name: String, x: Float, y: Float, z: Float, w: Float) =
        uniform(name, Vector4(x.toDouble(), y.toDouble(), z.toDouble(), w.toDouble()))

    override fun uniform(name: String, x: Float, y: Float, z: Float) =
        uniform(name, Vector3(x.toDouble(), y.toDouble(), z.toDouble()))

    override fun uniform(name: String, x: Float, y: Float) = uniform(name, Vector2(x.toDouble(), y.toDouble()))
    override fun uniform(name: String, value: Double) = slots(name) { b, o -> b.putFloat(o, value.toFloat()) }
    override fun uniform(name: String, value: Float) = slots(name) { b, o -> b.putFloat(o, value) }
    override fun uniform(name: String, value: Int) {
        if (samplers.isNotEmpty() && setSamplerUnits(name, intArrayOf(value))) return
        slots(name) { b, o -> b.putInt(o, value) }
    }

    override fun uniform(name: String, value: Boolean) = slots(name) { b, o -> b.putInt(o, if (value) 1 else 0) }

    // arrays in std140 have elements of at least 16 bytes
    override fun uniform(name: String, value: Array<Matrix33>) = each(name) {
        setArray(name, value.size, 48) { offset, i -> writeMatrix33(this, offset, value[i]) }
    }

    override fun uniform(name: String, value: Array<Matrix44>) = each(name) {
        setArray(name, value.size, 64) { offset, i -> writeMatrix44(this, offset, value[i]) }
    }

    override fun uniform(name: String, value: Array<Double>) = each(name) {
        setArray(name, value.size, 16) { offset, i -> buffer.putFloat(offset, value[i].toFloat()) }
    }

    /** the 25 floats of [value] as a `float[25]`, in the order of [Matrix55.floatArray], without making the array */
    override fun uniform(name: String, value: Matrix55) {
        // the color matrix of the Drawer is set at every draw
        val places = placesOf(name)
        if (places != null && places[0].last === value) return
        writeMatrix55(name, value)
        places?.get(0)?.last = value
    }

    private fun writeMatrix55(name: String, value: Matrix55) = each(name) {
        setArray(name, 25, 16) { offset, i ->
            val column = i / 5
            val row = i % 5
            val v = when (column) {
                0 -> when (row) { 0 -> value.c0r0; 1 -> value.c0r1; 2 -> value.c0r2; 3 -> value.c0r3; else -> value.c0r4 }
                1 -> when (row) { 0 -> value.c1r0; 1 -> value.c1r1; 2 -> value.c1r2; 3 -> value.c1r3; else -> value.c1r4 }
                2 -> when (row) { 0 -> value.c2r0; 1 -> value.c2r1; 2 -> value.c2r2; 3 -> value.c2r3; else -> value.c2r4 }
                3 -> when (row) { 0 -> value.c3r0; 1 -> value.c3r1; 2 -> value.c3r2; 3 -> value.c3r3; else -> value.c3r4 }
                else -> when (row) { 0 -> value.c4r0; 1 -> value.c4r1; 2 -> value.c4r2; 3 -> value.c4r3; else -> value.c4r4 }
            }
            buffer.putFloat(offset, v.toFloat())
        }
    }

    override fun uniform(name: String, value: FloatArray) = each(name) {
        setArray(name, value.size, 16) { offset, i -> buffer.putFloat(offset, value[i]) }
    }

    override fun uniform(name: String, value: IntArray) {
        if (setSamplerUnits(name, value)) return
        each(name) { setArray(name, value.size, 16) { offset, i -> buffer.putInt(offset, value[i]) } }
    }

    override fun uniform(name: String, value: Array<ColorRGBa>) = uniform(name, Array(value.size) {
        val linear = value[it].toLinear()
        Vector4(linear.r, linear.g, linear.b, linear.alpha)
    })

    override fun uniform(name: String, value: Array<Vector4>) = each(name) {
        setArray(name, value.size, 16) { offset, i ->
            val v = value[i]
            buffer.putFloat(offset, v.x.toFloat()).putFloat(offset + 4, v.y.toFloat())
                .putFloat(offset + 8, v.z.toFloat()).putFloat(offset + 12, v.w.toFloat())
        }
    }

    override fun uniform(name: String, value: Array<Vector3>) = each(name) {
        setArray(name, value.size, 16) { offset, i ->
            val v = value[i]
            buffer.putFloat(offset, v.x.toFloat()).putFloat(offset + 4, v.y.toFloat()).putFloat(offset + 8, v.z.toFloat())
        }
    }

    override fun uniform(name: String, value: Array<Vector2>) = each(name) {
        setArray(name, value.size, 16) { offset, i ->
            buffer.putFloat(offset, value[i].x.toFloat()).putFloat(offset + 4, value[i].y.toFloat())
        }
    }

    override fun uniform(name: String, value: Array<IntVector4>) = each(name) {
        setArray(name, value.size, 16) { offset, i ->
            val v = value[i]
            buffer.putInt(offset, v.x).putInt(offset + 4, v.y).putInt(offset + 8, v.z).putInt(offset + 12, v.w)
        }
    }

    override fun uniform(name: String, value: Array<IntVector3>) = each(name) {
        setArray(name, value.size, 16) { offset, i ->
            val v = value[i]
            buffer.putInt(offset, v.x).putInt(offset + 4, v.y).putInt(offset + 8, v.z)
        }
    }

    override fun uniform(name: String, value: Array<IntVector2>) = each(name) {
        setArray(name, value.size, 16) { offset, i -> buffer.putInt(offset, value[i].x).putInt(offset + 4, value[i].y) }
    }

    /**
     * Binds the memory of [vertexBuffer] to the storage buffer block [name], the GPU owns the buffer after this. Blocks
     * the program doesn't use are ignored, the buffer stays as it is.
     */
    override fun buffer(name: String, vertexBuffer: VertexBuffer) {
        if (program.layout.bindingOf(name) == null) return
        buffer(name, vertexBuffer.shaderStorageBufferView())
    }

    /** binds the memory of [indexBuffer] to the storage buffer block [name], see the vertex buffer variant */
    override fun buffer(name: String, indexBuffer: IndexBuffer) {
        if (program.layout.bindingOf(name) == null) return
        buffer(name, indexBuffer.shaderStorageBufferView())
    }

    /** binds [shaderStorageBuffer] to the storage buffer block [name], blocks the program doesn't use are ignored */
    override fun buffer(name: String, shaderStorageBuffer: ShaderStorageBuffer) {
        val binding = program.layout.bindingOf(name) ?: return
        require(binding.kind == DescriptorKind.STORAGE_BUFFER) { "'$name' is not a storage buffer block" }
        storageBuffers[binding.binding] = shaderStorageBuffer as ShaderStorageBufferVulkan
    }

    override fun buffer(name: String, counterBuffer: AtomicCounterBuffer): Unit =
        throw UnsupportedOperationException("atomic counter buffers are not supported by the Vulkan backend")

    /** the images bound to the storage image bindings of the program, by binding */
    val storageImages = HashMap<Int, List<ImageTarget>>()

    /**
     * Binds [imageBinding] to the image uniform [name]. The image unit of OpenGL is not needed, images are bound by
     * name. Images the program doesn't use are ignored.
     */
    override fun image(name: String, image: Int, imageBinding: ImageBinding) = image(name, image, arrayOf(imageBinding))

    override fun image(name: String, image: Int, imageBinding: Array<out ImageBinding>) {
        val binding = program.layout.bindingOf(name) ?: return
        require(binding.kind == DescriptorKind.STORAGE_IMAGE) { "'$name' is not an image" }
        storageImages[binding.binding] = imageBinding.map { storageImage(name, it, binding.imageDim ?: ImageDim.D2) }
    }

    /**
     * The view of the image of [imageBinding] that is bound to the image uniform [name]: a level of a color buffer, or a
     * level of all layers of other textures, seen as [dim], the dimensionality the shader declares
     */
    private fun storageImage(name: String, imageBinding: ImageBinding, dim: ImageDim): ImageTarget {
        // single sides of cubemaps and slices of volumes as 2D images
        val single: Pair<Any, Int>? = when (imageBinding) {
            is CubemapLayerImageBinding -> imageBinding.cubemap to imageBinding.side.ordinal
            is VolumeTextureLayerImageBinding -> imageBinding.volumeTexture to imageBinding.layer
            else -> null
        }
        if (single != null) {
            val texture = single.first as SampledTexture
            require(driver.device.supportsStorageImage(texture.image.format)) {
                "the texture bound to '$name' can't be an image, its format can't be written by shaders"
            }
            // textures get the usage images need when they are first bound as one
            texture.useAsStorageImage()
            val image = texture.image
            val level = imageBinding.level
            require(level in 0 until image.levels) { "level $level of a texture of ${image.levels} levels is bound to '$name'" }
            require(dim == ImageDim.D2) { "'$name' is a $dim image, a side or slice is bound to it" }
            require(image.kind != ImageKind.TEXTURE_3D || driver.device.has2DImagesOf3DImages) {
                "the Vulkan device can't bind slices of volume textures as images, a slice is bound to '$name'"
            }
            return ImageTarget(image, image.subresourceView(level, single.second), image.levelWidth(level), image.levelHeight(level))
        }
        val texture: Any = when (imageBinding) {
            is ColorBufferImageBinding -> imageBinding.colorBuffer
            is ArrayTextureImageBinding -> imageBinding.arrayTexture
            is CubemapImageBinding -> imageBinding.cubemap
            is ArrayCubemapImageBinding -> imageBinding.arrayCubemap
            is VolumeTextureImageBinding -> imageBinding.volumeTexture
            else -> notImplemented("binding ${imageBinding::class.simpleName} to images")
        }
        (texture as SampledTexture).image.let {
            require(it.samples == VK_SAMPLE_COUNT_1_BIT && driver.device.supportsStorageImage(it.format)) {
                "the texture bound to '$name' can't be an image, its format can't be written by shaders"
            }
        }
        // textures get the usage images need when they are first bound as one
        texture.useAsStorageImage()
        val image = texture.image
        val level = imageBinding.level
        require(level in 0 until image.levels) { "level $level of a texture of ${image.levels} levels is bound to '$name'" }
        val view = when {
            dim == ImageDim.D2 && image.kind == ImageKind.TEXTURE_2D -> image.subresourceView(level, 0)
            dim.viewType == image.kind.viewType -> image.levelView(level)
            // cubes and slices of volumes as arrays of 2D images
            dim == ImageDim.D2_ARRAY -> image.levelView(level, layered = true)
            else -> error("'$name' is a $dim image, a ${image.kind} texture is bound to it")
        }
        return ImageTarget(image, view, image.levelWidth(level), image.levelHeight(level))
    }

}

/** a shader of the Vulkan backend, see [ProgramShaderVulkan] */
class ShaderVulkan(
    driver: DriverVulkan,
    program: ProgramVulkan,
    override val session: Session?
) : ProgramShaderVulkan(driver, program), Shader {
    override val types: Set<ShaderType> = program.layout.stages.map { it.type }.toSet()

    private var destroyed = false

    override fun begin() {
    }

    override fun end() {
    }

    override fun hasUniform(name: String): Boolean = has(name)

    override fun createBlock(blockName: String): UniformBlock? = blockLayout(blockName)?.let { UniformBlockVulkan(it) }
    override fun blockLayout(blockName: String): UniformBlockLayout? = program.layout.uniformBlocks[blockName]?.uniformBlockLayout()

    /** binds [block] to the named block [blockName], blocks the program doesn't have are ignored */
    override fun block(blockName: String, block: UniformBlock) {
        require(block is UniformBlockVulkan) { "only uniform blocks of the Vulkan backend can be bound" }
        if (blockName in program.layout.uniformBlocks) blocks[blockName] = block
    }

    override fun destroy() {
        if (destroyed) return
        destroyed = true
        session?.untrack(this)
        driver.destroyProgram(program)
    }
}

/**
 * A compute shader of the Vulkan backend, see [ProgramShaderVulkan]. Its dispatches are recorded between barriers that
 * order them after all work before and before all work after, so the barriers it is given are not needed.
 */
class ComputeShaderVulkan(
    driver: DriverVulkan,
    program: ProgramVulkan,
    val name: String,
    val session: Session?
) : ProgramShaderVulkan(driver, program), ComputeShader {
    private var destroyed = false

    override fun execute(width: Int, height: Int, depth: Int, barrier: Set<MemoryBarrier>) {
        check(!destroyed) { "compute shader '$name' is destroyed" }
        driver.dispatch(this, width, height, depth)
    }

    override fun destroy() {
        if (destroyed) return
        destroyed = true
        session?.untrack(this)
        driver.destroyProgram(program)
    }

    override fun close() = destroy()
}

private fun Boolean.toInt() = if (this) 1 else 0

private fun writeMatrix33(values: UniformBlockValues, offset: Int, m: Matrix33) {
    val columns = arrayOf(doubleArrayOf(m.c0r0, m.c0r1, m.c0r2), doubleArrayOf(m.c1r0, m.c1r1, m.c1r2), doubleArrayOf(m.c2r0, m.c2r1, m.c2r2))
    for (c in 0 until 3) for (r in 0 until 3) values.buffer.putFloat(offset + c * 16 + r * 4, columns[c][r].toFloat())
}

private fun writeMatrix44(values: UniformBlockValues, offset: Int, m: Matrix44) {
    val columns = doubleArrayOf(
        m.c0r0, m.c0r1, m.c0r2, m.c0r3, m.c1r0, m.c1r1, m.c1r2, m.c1r3,
        m.c2r0, m.c2r1, m.c2r2, m.c2r3, m.c3r0, m.c3r1, m.c3r2, m.c3r3
    )
    for (i in columns.indices) values.buffer.putFloat(offset + i * 4, columns[i].toFloat())
}
