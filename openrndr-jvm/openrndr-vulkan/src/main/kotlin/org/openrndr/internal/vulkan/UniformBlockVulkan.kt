package org.openrndr.internal.vulkan

import org.openrndr.color.ColorRGBa
import org.openrndr.draw.UniformBlock
import org.openrndr.draw.UniformBlockLayout
import org.openrndr.draw.UniformDescription
import org.openrndr.draw.UniformType
import org.openrndr.math.*
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** the layout of a named uniform block of a program, in the terms of openrndr's uniform blocks */
internal fun UniformBlockReflection.uniformBlockLayout(): UniformBlockLayout = UniformBlockLayout(
    size,
    members.values.mapNotNull { member ->
        member.type?.let { UniformDescription(member.name, it, member.arraySize, member.offset, member.arrayStride) }
    }.associateBy { it.name }
)

/**
 * A uniform block of the Vulkan backend: its values in std140 layout in [buffer]. Draws and dispatches copy them to the
 * uniform memory of the submission, as they copy the uniforms outside of blocks, so [upload] has nothing to do and a
 * block can be changed between draws.
 */
class UniformBlockVulkan(override val layout: UniformBlockLayout) : UniformBlock {
    val buffer: ByteBuffer = ByteBuffer.allocateDirect(layout.sizeInBytes).order(ByteOrder.nativeOrder())

    override val dirty: Boolean get() = false

    private fun entry(name: String, type: UniformType, size: Int): UniformDescription {
        val entry = layout.entries[name] ?: throw IllegalArgumentException("uniform not found $name")
        require(entry.type == type && entry.size == size) { "uniform mismatch: $name is ${entry.type}[${entry.size}], not $type[$size]" }
        return entry
    }

    private fun floats(offset: Int, vararg values: Double) = values.forEachIndexed { i, v -> buffer.putFloat(offset + i * 4, v.toFloat()) }

    override fun uniform(name: String, value: Float) {
        buffer.putFloat(entry(name, UniformType.FLOAT32, 1).offset, value)
    }

    override fun uniform(name: String, value: Vector2) = floats(entry(name, UniformType.VECTOR2_FLOAT32, 1).offset, value.x, value.y)
    override fun uniform(name: String, value: Vector3) = floats(entry(name, UniformType.VECTOR3_FLOAT32, 1).offset, value.x, value.y, value.z)
    override fun uniform(name: String, value: Vector4) = floats(entry(name, UniformType.VECTOR4_FLOAT32, 1).offset, value.x, value.y, value.z, value.w)

    /** colors are written as linear colors, as the OpenGL driver writes them */
    override fun uniform(name: String, value: ColorRGBa) {
        val linear = value.toLinear()
        floats(entry(name, UniformType.VECTOR4_FLOAT32, 1).offset, linear.r, linear.g, linear.b, linear.alpha)
    }

    /** matrices are written column after column */
    override fun uniform(name: String, value: Matrix44) {
        val entry = entry(name, UniformType.MATRIX44_FLOAT32, 1)
        // toDoubleArray is row after row
        floats(entry.offset, *value.transposed.toDoubleArray())
    }

    /** a [Matrix55] is an array of 25 floats, as in the OpenGL driver */
    override fun uniform(name: String, value: Matrix55) {
        val entry = entry(name, UniformType.FLOAT32, 25)
        value.floatArray.forEachIndexed { i, v -> buffer.putFloat(entry.offset + i * entry.stride, v) }
    }

    override fun uniform(name: String, value: Array<Float>) {
        val entry = entry(name, UniformType.FLOAT32, value.size)
        value.forEachIndexed { i, v -> buffer.putFloat(entry.offset + i * entry.stride, v) }
    }

    override fun uniform(name: String, value: Array<Vector2>) {
        val entry = entry(name, UniformType.VECTOR2_FLOAT32, value.size)
        value.forEachIndexed { i, v -> floats(entry.offset + i * entry.stride, v.x, v.y) }
    }

    override fun uniform(name: String, value: Array<Vector3>) {
        val entry = entry(name, UniformType.VECTOR3_FLOAT32, value.size)
        value.forEachIndexed { i, v -> floats(entry.offset + i * entry.stride, v.x, v.y, v.z) }
    }

    override fun uniform(name: String, value: Array<Vector4>) {
        val entry = entry(name, UniformType.VECTOR4_FLOAT32, value.size)
        value.forEachIndexed { i, v -> floats(entry.offset + i * entry.stride, v.x, v.y, v.z, v.w) }
    }

    override fun upload() {
    }
}
