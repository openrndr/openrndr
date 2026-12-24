package org.openrndr.draw

import org.openrndr.color.ColorRGBa
import org.openrndr.draw.font.BufferAccess
import org.openrndr.draw.font.BufferFlag
import org.openrndr.math.*
import kotlin.contracts.ExperimentalContracts
import kotlin.contracts.InvocationKind
import kotlin.contracts.contract
import kotlin.jvm.JvmRecord

inline fun <reified F> shadeStyleTypeOrNull(): String? {
    return when (F::class) {
        Boolean::class -> "boolean"
        Int::class -> "int"
        Float::class -> "float"
        Double::class -> "float"
        Vector2::class -> "Vector2"
        IntVector2::class -> "IntVector2"
        BooleanVector2::class -> "BooleanVector2"
        Vector3::class -> "Vector3"
        IntVector3::class -> "IntVector3"
        BooleanVector3::class -> "BooleanVector3"
        Vector4::class -> "Vector4"
        IntVector4::class -> "IntVector4"
        BooleanVector4::class -> "BooleanVector4"
        Matrix33::class -> "Matrix33"
        Matrix44::class -> "Matrix44"
        ColorRGBa::class -> "ColorRGBa"
        DepthBuffer::class -> "DepthBuffer"
        else -> "struct ${F::class.simpleName}"
    }
}

inline fun <reified F> shadeStyleType(): String {
    return shadeStyleTypeOrNull<F>() ?: error("shade style type not supported: ${F::class.simpleName}")
}

private fun shadeStyleTypeToGLSLOrNull(type: String): String? {
    return when (type) {
        shadeStyleType<Boolean>() -> "bool"
        shadeStyleType<Int>() -> "int"
        shadeStyleType<Matrix33>() -> "mat3"
        shadeStyleType<Matrix44>() -> "mat4"
        shadeStyleType<Float>(), shadeStyleType<Double>() -> "float"
        shadeStyleType<Vector2>() -> "vec2"
        shadeStyleType<Vector3>() -> "vec3"
        shadeStyleType<Vector4>(), shadeStyleType<ColorRGBa>() -> "vec4"
        shadeStyleType<IntVector2>() -> "ivec2"
        shadeStyleType<IntVector3>() -> "ivec3"
        shadeStyleType<IntVector4>() -> "ivec4"
        "BufferTexture" -> "samplerBuffer"
        "BufferTexture_UINT" -> "usamplerBuffer"
        "BufferTexture_SINT" -> "isamplerBuffer"
        "ColorBuffer" -> "sampler2D"
        "ColorBuffer_UINT" -> "usampler2D"
        "ColorBuffer_SINT" -> "isampler2D"
        "DepthBuffer" -> "sampler2D"
        "Cubemap" -> "samplerCube"
        "Cubemap_UINT" -> "usamplerCube"
        "Cubemap_SINT" -> "isamplerCube"
        "ArrayCubemap" -> "samplerCubeArray"
        "ArrayCubemap_UINT" -> "usamplerCubeArray"
        "ArrayCubemap_SINT" -> "isamplerCubeArray"
        "ArrayTexture" -> "sampler2DArray"
        "ArrayTexture_UINT" -> "usampler2DArray"
        "ArrayTexture_SINT" -> "isampler2DArray"
        "VolumeTexture" -> "sampler3D"
        "VolumeTexture_UINT" -> "usampler3D"
        "VolumeTexture_SINT" -> "isampler3D"
        else -> if (type.startsWith("struct")) {
            type.drop(7)
        } else {
            null
        }
    }
}

fun shadeStyleTypeToGLSL(type: String): String {
    return shadeStyleTypeToGLSLOrNull(type) ?: error("unsupported type $type")
}

/**
 * Represents the output configuration for a shading style.
 *
 * @property attachment The attachment index for the output.
 * @property format The color format of the output, which determines how color components (e.g., red, green, blue, alpha) are represented.
 * Defaults to `ColorFormat.RGBa`.
 * @property type The color type of the output, which specifies the data type or encoding used for handling the colors.
 * Defaults to `ColorType.FLOAT32`.
 */
@JvmRecord
data class ShadeStyleOutput(
    val attachment: Int,
    val format: ColorFormat = ColorFormat.RGBa,
    val type: ColorType = ColorType.FLOAT32
)


class ObservableHashmap<K, V>(val b: MutableMap<K, V>, val onChange: () -> Unit) : MutableMap<K, V> by b {
    override fun put(key: K, value: V): V? {
        // a null value can't tell a new key from a present one by the previous value
        val isNew = value == null && !b.containsKey(key)
        val previous = b.put(key, value)
        if (isNew || previous != value) {
            onChange()
        }
        return previous
    }

    override fun remove(key: K): V? {
        if (!b.containsKey(key)) return null
        onChange()
        return b.remove(key)
    }
}


/**
 * Represents a customizable and composable style for shaders and rendering pipelines.
 * This class allows defining transformations, preambles, and shader outputs
 * as well as binding buffers and images for use in rendering.
 *
 * ShadeStyle provides mechanisms for combining different styles and managing
 * parameters for complex rendering effects.
 *
 * Primary Features:
 *
 * - Shader Transformations: Define custom vertex, geometry, and fragment transformations.
 * - Shader Preambles: Specify custom preamble code blocks for vertex, geometry, and fragment shaders.
 * - Parameter Management: Facilitate management of shader parameters and types.
 * - Outputs: Manage shader outputs such as fragment colors.
 * - Buffer and Image Bindings: Enable configuration and binding of buffers and images.
 *
 * ShadeStyle is designed for flexibility and modularity in shader-based rendering pipelines,
 * enabling advanced rendering techniques and reusable styles.
 */
@Suppress("unused")
open class ShadeStyle(
    parameterValues: MutableMap<String, Any> = mutableMapOf(),
    override var textureBaseIndex: Int = 2
) : StyleParameters, StyleBufferBindings, StyleImageBindings {
    /**
     * Counts the changes of the values of the parameters and buffers of this shade style. Drivers that keep the values
     * of a style, such as for the draws of a [DrawPipeline], compare it to know when to read them again.
     * @since 0.5.1
     */
    var valuesVersion = 0L
        private set

    override var parameterValues: MutableMap<String, Any> = ObservableHashmap(parameterValues) { valuesVersion++ }
        set(value) {
            field = ObservableHashmap(value) { valuesVersion++ }
            valuesVersion++
        }

    /**
     * Is the structure of this shade style changed since its shaders were generated?
     */
    open var dirty = true
        set(value) {
            if (value) version++
            field = value
        }

    private var version = 0L

    /**
     * The name of this shade style, given to the shaders it makes. Profiles and GPU traces tell shaders apart by it,
     * see [GpuProfile]. It is not part of the structure, styles with the same code share shaders.
     * @since 0.5.1
     */
    open var name: String? = null

    /**
     * Counts the changes of the structure of this shade style: its code, parameter types and outputs. Shade style
     * managers key the structures and shaders of a style on it.
     */
    open val structureVersion: Long get() = version

    /** this shade style with its dynamic parameters resolved, see [resolveDynamicParameters] */
    internal var resolvedStyle: ShadeStyle? = null

    /** the structure version for which [hasDynamicParameters] was determined */
    internal var dynamicCheckVersion = -1L
    internal var hasDynamicParameters = false

    override var parameterTypes: ObservableHashmap<String, String> = ObservableHashmap(mutableMapOf()) { dirty = true }

    /**
     * Represents the preamble for vertex shading code in the shade style.
     * This property is used to define custom vertex processing logic and,
     * when modified, marks the state as dirty to trigger a necessary update.
     *
     * A null value indicates that no custom preamble is defined.
     */
    var vertexPreamble: String? = null
        set(value) {
            if (field != value) {
                dirty = true
                field = value
            }
        }

    var geometryPreamble: String? = null
        set(value) {
            if (field != value) {
                dirty = true
                field = value
            }
        }

    fun parameterType(name: String): String {
        return parameterTypes[name] ?: "unknown"
    }

    /**
     * Represents an optional preamble string for a shader's fragment stage.
     * This property allows customization of the initial setup or definitions
     * that precede main shader code for the fragment stage.
     *
     * When modified, it automatically marks the containing ShadeStyle as dirty,
     * indicating that the shader configuration has been updated and may require
     * recompilation or reprocessing.
     */
    var fragmentPreamble: String? = null
        set(value) {
            if (field != value) {
                dirty = true
                field = value
            }
        }

    /**
     * Specifies a transformation applied to the vertex shader in the form of a string.
     *
     * When the value of this property is changed, the containing shader style is marked as dirty
     * to indicate that it requires reprocessing or recompilation.
     *
     * A null value indicates that no additional vertex transformation is applied.
     */
    var vertexTransform: String? = null
        set(value) {
            if (field != value) {
                dirty = true
                field = value
            }
        }

    var geometryTransform: String? = null
        set(value) {
            if (field != value) {
                dirty = true
                field = value
            }
        }

    /**
     * Specifies the transformation applied to the fragment shader stage.
     * This property holds an optional string value which represents the GLSL code or expressions
     * defining the transformation logic. When the value of this property is changed, the `dirty`
     * flag is set to true, indicating that the shader needs to be recompiled or updated.
     */
    var fragmentTransform: String? = null
        set(value) {
            if (field != value) {
                dirty = true
                field = value
            }
        }

    /**
     * The GLSL libraries the code of this shade style uses, their code is emitted before the preambles of the stages
     * that read their names
     * @see GlslLibrary
     */
    var libraries: List<GlslLibrary> = emptyList()
        set(value) {
            if (field != value) {
                dirty = true
                field = value
            }
        }

    /**
     * The names of the GLSL extensions the code of this shade style uses, such as `GL_EXT_conservative_depth`. Every
     * stage enables them straight after its `#version` line, the only place where GLSL ES takes `#extension`
     * directives: the preambles come after declarations. An extension the driver doesn't know is not an error, so the
     * names of the same extension for OpenGL and for OpenGL ES can both be listed.
     * @since openrndr 0.5.1
     */
    var extensions: List<String> = emptyList()
        set(value) {
            if (field != value) {
                for (extension in value) {
                    require(extension.isNotEmpty() && extension.all { it.isLetterOrDigit() || it == '_' }) {
                        "'$extension' is not the name of a GLSL extension"
                    }
                }
                dirty = true
                field = value
            }
        }

    override var bufferValues: MutableMap<String, Any> = ObservableHashmap(mutableMapOf()) { valuesVersion++ }
        set(value) {
            field = ObservableHashmap(value) { valuesVersion++ }
            valuesVersion++
        }
    override val buffers = mutableMapOf<String, String>()
    override val bufferTypes = mutableMapOf<String, String>()
    override val bufferFlags = mutableMapOf<String, Set<BufferFlag>>()
    override val bufferAccess = mutableMapOf<String, BufferAccess>()

    override val imageTypes: MutableMap<String, String> = mutableMapOf()
    override val imageValues: MutableMap<String, Array<out ImageBinding>> = mutableMapOf()
    override val imageAccess: MutableMap<String, ImageAccess> = mutableMapOf()
    override val imageFlags: MutableMap<String, Set<ImageFlag>> = mutableMapOf()
    override val imageArrayLength: MutableMap<String, Int> = mutableMapOf()
    override val imageBindings: MutableMap<String, Int> = mutableMapOf()


    var outputs = ObservableHashmap(HashMap<String, ShadeStyleOutput>()) { dirty = true }
    var attributes = mutableListOf<VertexBuffer>()

    var suppressDefaultOutput = false
        set(value) {
            if (field != value) {
                dirty = true
                field = value
            }
        }

    fun output(name: String, output: ShadeStyleOutput) {
        outputs[name] = output
    }

    fun attributes(attributesBuffer: VertexBuffer) {
        attributes.add(attributesBuffer)
    }


    /**
     * Composes this shade style with [other]: this shade style is applied first, then [other], each in its own
     * namespace, so they can use the same names for parameters, functions and varyings
     * @see ComposedShadeStyle
     */
    operator fun plus(other: ShadeStyle): ShadeStyle = ComposedShadeStyle(listOf(this, other))
}

/**
 * Creates and returns a new instance of `ShadeStyle`, configured using the provided builder function.
 *
 * @param builder A lambda function that applies custom configurations to the `ShadeStyle` instance.
 *                This lambda is called exactly once within the scope of this function.
 * @return A configured `ShadeStyle` instance. The modifications applied in the `builder` lambda
 *         are incorporated into the returned object.
 */
@OptIn(ExperimentalContracts::class)
fun shadeStyle(builder: ShadeStyle.() -> Unit): ShadeStyle {
    contract {
        callsInPlace(builder, InvocationKind.EXACTLY_ONCE)
    }
    return ShadeStyle().apply(builder)
}
