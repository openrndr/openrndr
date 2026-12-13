package org.openrndr.draw

import org.openrndr.draw.VertexElementType.*
import kotlin.contracts.ExperimentalContracts
import kotlin.contracts.InvocationKind
import kotlin.contracts.contract
import kotlin.jvm.JvmRecord

/**
 * An enumeration representing the memory alignment strategies for buffers.
 *
 * NONE: No specific memory alignment is applied.
 * STD430: Alignment rules as defined by the std430 storage layout in GLSL.
 */
enum class BufferAlignment {
    NONE,
    STD430
}

/**
 * Represents a single element within a vertex, describing the structure of vertex data in a graphics pipeline.
 *
 * @property attribute The name of the attribute this element corresponds to (e.g., position, color, normal).
 * @property offset The byte offset of this element within a vertex structure.
 * @property type The data type of this vertex element, represented by [VertexElementType].
 * @property arraySize The number of elements in this vertex attribute array; typically 1 for non-array attributes.
 */
@JvmRecord
data class VertexElement(val attribute: String, val offset: Int, val type: VertexElementType, val arraySize: Int)

/**
 * VertexBuffer Layout describes how data is organized in the VertexBuffer
 */
class VertexFormat(val alignment: BufferAlignment = BufferAlignment.NONE) {

    var items: MutableList<VertexElement> = mutableListOf()
    private var vertexSizeInBytes = 0

    /**
     * The size of the [VertexFormat] in bytes
     */
    val size: Int get() {
        return if (alignment == BufferAlignment.STD430) {
            val maxAlign = items.maxOfOrNull { it.type.std430AlignmentInBytes } ?: 0
            if (vertexSizeInBytes.mod(maxAlign) != 0) {
                vertexSizeInBytes + (maxAlign - vertexSizeInBytes.mod(maxAlign))
            } else {
                vertexSizeInBytes
            }
        } else {
            vertexSizeInBytes
        }
    }

    /**
     * Appends a position component to the layout
     * @param dimensions
     */
    fun position(dimensions: Int) = attribute("position", floatTypeFromDimensions(dimensions))

    /**
     * Insert padding in the layout
     * @param paddingInBytes the amount of padding in bytes
     */
    fun padding(paddingInBytes: Int) = attribute("_", UINT8, paddingInBytes)


    fun paddingFloat(sizeInFloats: Int) = attribute("_", FLOAT32, sizeInFloats)


    private fun floatTypeFromDimensions(dimensions: Int): VertexElementType {
        return when (dimensions) {
            1 -> FLOAT32
            2 -> VECTOR2_FLOAT32
            3 -> VECTOR3_FLOAT32
            4 -> VECTOR4_FLOAT32
            else -> throw IllegalArgumentException("dimensions can only be 1, 2, 3 or 4 (got $dimensions)")
        }
    }

    /**
     * Appends a normal component to the layout
     * @param dimensions the number of dimensions of the normal vector
     */
    fun normal(dimensions: Int) = attribute("normal", floatTypeFromDimensions(dimensions))

    /**
     * Appends a color attribute to the layout
     * @param dimensions
     */
    fun color(dimensions: Int) = attribute("color", floatTypeFromDimensions(dimensions))

    fun textureCoordinate(dimensions: Int = 2, index: Int = 0) =
        attribute("texCoord$index", floatTypeFromDimensions(dimensions))


    /**
     * Adds a custom attribute to the [VertexFormat]
     */
    fun attribute(name: String, type: VertexElementType, arraySize: Int = 1) {
        var offset = vertexSizeInBytes
        if (alignment == BufferAlignment.STD430) {
            val alignmentInBytes = when (type) {
                VECTOR3_FLOAT32, VECTOR3_UINT32, VECTOR3_INT32 -> 16
                MATRIX33_FLOAT32 -> 16
                else -> type.sizeInBytes
            }
            if (offset.mod(alignmentInBytes) != 0) {
                offset += (alignmentInBytes - offset.mod(alignmentInBytes))
            }
        }
        val item = VertexElement(name, offset, type, arraySize)
        items.add(item)
        vertexSizeInBytes = offset + type.sizeInBytes * arraySize
    }

    override fun toString(): String {
        return "VertexFormat{" +
                "items=" + items +
                ", vertexSize=" + vertexSizeInBytes +
                '}'
    }

    fun hasAttribute(name: String): Boolean = items.any { it.attribute == name }
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is VertexFormat) return false


        return items == other.items
    }

    /** the hash of [items] and the list and size it was computed for, formats are hashed on every draw */
    private var hash = 0
    private var hashedItems: List<VertexElement>? = null
    private var hashedSize = -1

    override fun hashCode(): Int {
        val items = items
        if (items !== hashedItems || items.size != hashedSize) {
            hash = items.hashCode()
            hashedItems = items
            hashedSize = items.size
        }
        return hash
    }

    /**
     * Evaluates if the vertex format adheres to the `std430` memory layout rules, see [std430LayoutViolation] for
     * the rules and for why a format does not.
     *
     * @return `true` if the vertex format satisfies the alignment constraints of the `std430` layout, otherwise `false`.
     */
    val isInStd430Layout: Boolean
        get() = std430LayoutViolation() == null

    /**
     * Describes why the vertex format does not adhere to the `std430` memory layout rules, null when it does.
     *
     * Every item must lie at an offset that is a multiple of its alignment, and the vertex size must be a multiple of
     * the largest alignment of its items. The alignments are:
     * - Matrices (`MATRIX33_FLOAT32`, `MATRIX44_FLOAT32`, `MATRIX22_FLOAT32`) and 4-component vector types
     *   (`VECTOR4_UINT32`, `VECTOR4_FLOAT32`, `VECTOR4_INT32`): 16 bytes.
     * - 3-component vectors (`VECTOR3_UINT32`, `VECTOR3_FLOAT32`, `VECTOR3_INT32`): 16 bytes.
     * - 2-component vectors (`VECTOR2_UINT32`, `VECTOR2_FLOAT32`, `VECTOR2_INT32`): 8 bytes.
     * - Scalars (`FLOAT32`, `UINT32`, `INT32`): 4 bytes.
     * - Padding added with [padding]: 1 byte.
     *
     * Other types have no `std430` equivalent. A format created with [BufferAlignment.STD430] is padded to follow
     * these rules.
     */
    fun std430LayoutViolation(): String? {
        var maxAlign = 4
        for (item in items) {
            val alignSize = when (item.type) {
                MATRIX33_FLOAT32,
                MATRIX44_FLOAT32,
                MATRIX22_FLOAT32,
                VECTOR4_UINT32, VECTOR4_FLOAT32, VECTOR4_INT32,
                VECTOR3_UINT32, VECTOR3_FLOAT32, VECTOR3_INT32 -> 16
                VECTOR2_UINT32, VECTOR2_FLOAT32, VECTOR2_INT32 -> 8
                FLOAT32, UINT32, INT32 -> 4
                UINT8 -> if (item.attribute == "_") 1 else return "${item.attribute} (${item.type}) has no std430 equivalent"
                else -> return "${item.attribute} (${item.type}) has no std430 equivalent"
            }
            maxAlign = maxOf(maxAlign, alignSize)
            if (item.offset.mod(alignSize) != 0) {
                val padding = alignSize - item.offset.mod(alignSize)
                return "${item.attribute} (${item.type}) lies at offset ${item.offset}, std430 aligns it to " +
                        "$alignSize bytes: add ${paddingSuggestion(padding)} before it"
            }
        }
        if (size.mod(maxAlign) != 0) {
            val padding = maxAlign - size.mod(maxAlign)
            return "the vertex size of $size bytes is not a multiple of $maxAlign, the largest alignment of its " +
                    "items: add ${paddingSuggestion(padding)} at the end"
        }
        return null
    }

    private fun paddingSuggestion(bytes: Int) =
        if (bytes.mod(4) == 0) "paddingFloat(${bytes / 4})" else "padding($bytes)"

}


/**
 * Creates a new instance of `VertexFormat` using a specified alignment and a builder block to configure its attributes.
 *
 * @param alignment Specifies how the data should be aligned in the vertex buffer. Defaults to `BufferAlignment.NONE`.
 * @param builder A lambda block to configure the vertex format by defining its attributes.
 * @return A fully constructed `VertexFormat` object with the specified alignment and attributes.
 */
@OptIn(ExperimentalContracts::class)
fun vertexFormat(alignment: BufferAlignment = BufferAlignment.NONE, builder: VertexFormat.() -> Unit): VertexFormat {
    contract {
        callsInPlace(builder, InvocationKind.EXACTLY_ONCE)
    }

    return VertexFormat(alignment).apply { builder() }
}

/**
 * The format of a shader storage buffer that holds [vertexCount] vertices of this format, as a struct `vertex` with a
 * member for each attribute, padding attributes left out. The vertex format must follow the std430 layout.
 * @since 0.5.1
 */
fun VertexFormat.shaderStorageFormat(vertexCount: Int): ShaderStorageFormat {
    val vertexFormat = this
    std430LayoutViolation()?.let { violation ->
        throw IllegalArgumentException(
            "the vertex format is not in std430 layout: $violation. Formats created with " +
                    "vertexFormat(BufferAlignment.STD430) { } are padded automatically."
        )
    }
    return shaderStorageFormat {
        struct("Vertex_${vertexFormat.hashCode().toUInt()}", "vertex", vertexCount) {
            for (item in vertexFormat.items) {
                if (item.attribute == "_") {
                    continue
                }
                val bpt = when (item.type) {
                    VertexElementType.INT32 -> BufferPrimitiveType.INT32
                    VertexElementType.UINT32 -> BufferPrimitiveType.UINT32
                    VertexElementType.VECTOR2_INT32 -> BufferPrimitiveType.VECTOR2_INT32
                    VertexElementType.VECTOR3_INT32 -> BufferPrimitiveType.VECTOR3_INT32
                    VertexElementType.VECTOR4_INT32 -> BufferPrimitiveType.VECTOR4_INT32
                    VertexElementType.VECTOR2_UINT32 -> BufferPrimitiveType.VECTOR2_UINT32
                    VertexElementType.VECTOR3_UINT32 -> BufferPrimitiveType.VECTOR3_UINT32
                    VertexElementType.VECTOR4_UINT32 -> BufferPrimitiveType.VECTOR4_UINT32
                    VertexElementType.FLOAT32 -> BufferPrimitiveType.FLOAT32
                    VertexElementType.VECTOR2_FLOAT32 -> BufferPrimitiveType.VECTOR2_FLOAT32
                    VertexElementType.VECTOR3_FLOAT32 -> BufferPrimitiveType.VECTOR3_FLOAT32
                    VertexElementType.VECTOR4_FLOAT32 -> BufferPrimitiveType.VECTOR4_FLOAT32
                    VertexElementType.MATRIX22_FLOAT32 -> BufferPrimitiveType.MATRIX22_FLOAT32
                    VertexElementType.MATRIX33_FLOAT32 -> BufferPrimitiveType.MATRIX33_FLOAT32
                    VertexElementType.MATRIX44_FLOAT32 -> BufferPrimitiveType.MATRIX44_FLOAT32
                    else -> error("Unsupported vertex element type: ${item.type}, it is not compatible with the STD430 layout rules.")
                }
                // an attribute that is not an array has a size of 1, a primitive that is not has 0
                primitive(item.attribute, bpt, if (item.arraySize == 1) 0 else item.arraySize)
            }
        }
    }
}
