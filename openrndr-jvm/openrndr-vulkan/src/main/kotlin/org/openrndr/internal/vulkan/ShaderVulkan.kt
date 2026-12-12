@file:Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")

package org.openrndr.internal.vulkan

import org.openrndr.color.ColorRGBa
import org.openrndr.draw.*
import org.openrndr.math.*

/**
 * A shader of the Vulkan backend. Uniforms are set by name in the default uniform blocks of its stages, the values are
 * copied to the uniform memory of the submission at each draw, so a draw keeps the values it was given.
 *
 * Textures are bound as in OpenGL: [textureBindings] puts textures in units, setting a sampler uniform to an int
 * chooses the unit it samples, unit 0 when it is not set.
 */
class ShaderVulkan(
    private val driver: DriverVulkan,
    val program: ProgramVulkan,
    override val session: Session?
) : Shader {
    /** the uniform values of each stage that has uniforms outside of blocks */
    val stageValues: Map<ShaderType, UniformBlockValues> =
        program.layout.defaultUniformBlocks.mapValues { (_, block) -> UniformBlockValues(block) }

    override val types: Set<ShaderType> = program.layout.stages.map { it.type }.toSet()

    private var destroyed = false

    override var textureBindings = TextureBindings()

    /** the number of elements of each sampler by name */
    private val samplers: Map<String, Int> = program.layout.bindings
        .filter { it.kind == DescriptorKind.COMBINED_IMAGE_SAMPLER }
        .associate { it.name to it.count }

    /** the texture units of the elements of the samplers by name, that sampler uniforms were set to */
    val samplerUnits = mutableMapOf<String, IntArray>()

    /** the unit of element [index] of the sampler [name], unit 0 when it was not set, as in OpenGL */
    fun samplerUnit(name: String, index: Int): Int = samplerUnits[name]?.getOrNull(index) ?: 0

    /**
     * Sets the unit of a sampler when [name] is one, or one element of an array of samplers when [name] is of the
     * form `name[index]`. Returns whether [name] is a sampler.
     */
    private fun setSamplerUnits(name: String, units: IntArray): Boolean {
        val bracket = name.indexOf('[')
        val samplerName = if (bracket == -1) name else name.substring(0, bracket)
        val count = samplers[samplerName] ?: return false
        val first = if (bracket == -1) 0 else name.substring(bracket + 1, name.indexOf(']')).toInt()
        val target = samplerUnits.getOrPut(samplerName) { IntArray(count) }
        units.forEachIndexed { i, unit -> if (first + i < count) target[first + i] = unit }
        return true
    }

    override fun begin() {
    }

    override fun end() {
    }

    override fun hasUniform(name: String): Boolean =
        stageValues.values.any { name in it.block.members } || program.layout.binding(name) != null

    private inline fun each(f: UniformBlockValues.() -> Unit) = stageValues.values.forEach(f)

    override fun uniform(name: String, value: Matrix33) = each { set(name, value) }
    override fun uniform(name: String, value: Matrix44) = each { set(name, value) }
    override fun uniform(name: String, value: ColorRGBa) = each { set(name, value) }
    override fun uniform(name: String, value: Vector4) = each { set(name, value) }
    override fun uniform(name: String, value: Vector3) = each { set(name, value) }
    override fun uniform(name: String, value: Vector2) = each { set(name, value) }
    override fun uniform(name: String, value: IntVector4) = each { set(name, value) }
    override fun uniform(name: String, value: IntVector3) = each { set(name, value) }
    override fun uniform(name: String, value: IntVector2) = each { set(name, value) }
    override fun uniform(name: String, value: BooleanVector4) =
        each { set(name, IntVector4(value.x.toInt(), value.y.toInt(), value.z.toInt(), value.w.toInt())) }

    override fun uniform(name: String, value: BooleanVector3) =
        each { set(name, IntVector3(value.x.toInt(), value.y.toInt(), value.z.toInt())) }

    override fun uniform(name: String, value: BooleanVector2) =
        each { set(name, IntVector2(value.x.toInt(), value.y.toInt())) }

    override fun uniform(name: String, x: Float, y: Float, z: Float, w: Float) =
        uniform(name, Vector4(x.toDouble(), y.toDouble(), z.toDouble(), w.toDouble()))

    override fun uniform(name: String, x: Float, y: Float, z: Float) =
        uniform(name, Vector3(x.toDouble(), y.toDouble(), z.toDouble()))

    override fun uniform(name: String, x: Float, y: Float) = uniform(name, Vector2(x.toDouble(), y.toDouble()))
    override fun uniform(name: String, value: Double) = each { set(name, value) }
    override fun uniform(name: String, value: Float) = each { set(name, value) }
    override fun uniform(name: String, value: Int) {
        if (!setSamplerUnits(name, intArrayOf(value))) each { set(name, value) }
    }
    override fun uniform(name: String, value: Boolean) = each { set(name, if (value) 1 else 0) }

    // arrays in std140 have elements of at least 16 bytes
    override fun uniform(name: String, value: Array<Matrix33>) = each {
        setArray(name, value.size, 48) { offset, i -> writeMatrix33(this, offset, value[i]) }
    }

    override fun uniform(name: String, value: Array<Matrix44>) = each {
        setArray(name, value.size, 64) { offset, i -> writeMatrix44(this, offset, value[i]) }
    }

    override fun uniform(name: String, value: Array<Double>) = each {
        setArray(name, value.size, 16) { offset, i -> buffer.putFloat(offset, value[i].toFloat()) }
    }

    override fun uniform(name: String, value: FloatArray) = each {
        setArray(name, value.size, 16) { offset, i -> buffer.putFloat(offset, value[i]) }
    }

    override fun uniform(name: String, value: IntArray) {
        if (setSamplerUnits(name, value)) return
        each { setArray(name, value.size, 16) { offset, i -> buffer.putInt(offset, value[i]) } }
    }

    override fun uniform(name: String, value: Array<ColorRGBa>) =
        uniform(name, Array(value.size) { Vector4(value[it].r, value[it].g, value[it].b, value[it].alpha) })

    override fun uniform(name: String, value: Array<Vector4>) = each {
        setArray(name, value.size, 16) { offset, i ->
            val v = value[i]
            buffer.putFloat(offset, v.x.toFloat()).putFloat(offset + 4, v.y.toFloat())
                .putFloat(offset + 8, v.z.toFloat()).putFloat(offset + 12, v.w.toFloat())
        }
    }

    override fun uniform(name: String, value: Array<Vector3>) = each {
        setArray(name, value.size, 16) { offset, i ->
            val v = value[i]
            buffer.putFloat(offset, v.x.toFloat()).putFloat(offset + 4, v.y.toFloat()).putFloat(offset + 8, v.z.toFloat())
        }
    }

    override fun uniform(name: String, value: Array<Vector2>) = each {
        setArray(name, value.size, 16) { offset, i ->
            buffer.putFloat(offset, value[i].x.toFloat()).putFloat(offset + 4, value[i].y.toFloat())
        }
    }

    override fun uniform(name: String, value: Array<IntVector4>) = each {
        setArray(name, value.size, 16) { offset, i ->
            val v = value[i]
            buffer.putInt(offset, v.x).putInt(offset + 4, v.y).putInt(offset + 8, v.z).putInt(offset + 12, v.w)
        }
    }

    override fun uniform(name: String, value: Array<IntVector3>) = each {
        setArray(name, value.size, 16) { offset, i ->
            val v = value[i]
            buffer.putInt(offset, v.x).putInt(offset + 4, v.y).putInt(offset + 8, v.z)
        }
    }

    override fun uniform(name: String, value: Array<IntVector2>) = each {
        setArray(name, value.size, 16) { offset, i -> buffer.putInt(offset, value[i].x).putInt(offset + 4, value[i].y) }
    }

    override fun createBlock(blockName: String): UniformBlock? = notImplemented("uniform blocks")
    override fun blockLayout(blockName: String): UniformBlockLayout? = notImplemented("uniform blocks")
    override fun block(blockName: String, block: UniformBlock): Unit = notImplemented("uniform blocks")

    override fun buffer(name: String, vertexBuffer: VertexBuffer): Unit = notImplemented("shader buffers")
    override fun buffer(name: String, indexBuffer: IndexBuffer): Unit = notImplemented("shader buffers")
    override fun buffer(name: String, shaderStorageBuffer: ShaderStorageBuffer): Unit = notImplemented("shader buffers")
    override fun buffer(name: String, counterBuffer: AtomicCounterBuffer): Unit =
        throw UnsupportedOperationException("atomic counter buffers are not supported by the Vulkan backend")

    override fun image(name: String, image: Int, imageBinding: ImageBinding): Unit = notImplemented("image bindings")
    override fun image(name: String, image: Int, imageBinding: Array<out ImageBinding>): Unit =
        notImplemented("image bindings")

    override fun destroy() {
        if (destroyed) return
        destroyed = true
        session?.untrack(this)
        driver.destroyProgram(program)
    }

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
