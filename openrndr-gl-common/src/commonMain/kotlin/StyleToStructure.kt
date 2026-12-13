@file:Suppress("DEPRECATION")

package org.openrndr.internal.glcommon

import org.openrndr.draw.*
import org.openrndr.draw.font.BufferAccess

fun <T> T.structDefinitions(): String where T : StyleParameters, T : StyleBufferBindings {
    val structs = parameterTypes.filterValues {
        it.startsWith("struct")
    } + bufferTypes.filterValues { it.startsWith("struct") }

    val hasCommandBuffer = buffers.any { it.value == "CommandBuffer" }
    val hasIndexedCommandBuffer = buffers.any { it.value == "IndexedCommandBuffer" }

    val commandStruct = """struct Command { uint vertexCount; uint instanceCount; int baseVertex; uint baseInstance; };"""
    val indexedCommandStruct = """struct IndexedCommand { uint vertexCount; uint instanceCount; uint firstIndex; int baseVertex; uint baseInstance; };"""

    val commandBufferStructs = listOf(if (hasCommandBuffer) commandStruct else null, if (hasIndexedCommandBuffer) indexedCommandStruct else null).filterNotNull().joinToString("\n")

    val bufferStructs = bufferValues.values.mapNotNull { it as? ShaderStorageBuffer }.flatMap {
        it.format.elements.filter { it is ShaderStorageStruct }.map { it as ShaderStorageStruct }.distinctBy { it.structName }
    }

    val structValues = structs.keys.map {
        if ((parameterValues[it] ?: bufferValues[it]) is Array<*>) {
            @Suppress("UNCHECKED_CAST") val array = (parameterValues[it] ?: bufferValues[it]) as Array<Struct<*>>
            Pair(it, array.first())
        } else {
            Pair(
                it, (parameterValues[it] ?: ((bufferValues[it] as? StructuredBuffer<*>)?.struct))!! as Struct<*>
            )
        }
    }
    val structProtoValues = structValues.distinctBy {
        it.second::class.simpleName
    }
    // each on lines of its own: the definitions of the structs of buffers begin with a preprocessor directive
    return listOf(commandBufferStructs, structProtoValues.joinToString("\n") {
        it.second.typeDef(
            (parameterTypes[it.first]
                ?: bufferTypes[it.first])!!.split(" ")[1].split(",")[0]
        )
    }, bufferStructs.joinToString("\n") { it.glslDefinition }).filter { it.isNotEmpty() }.joinToString("\n")
}

fun StyleParameters.uniforms(): String {
    return parameterTypes.map { mapTypeToUniform(it.value, it.key ) }.joinToString("\n")
}

fun StyleImageBindings.images(): String {
    return imageTypes.map {
        val tokens = it.value.split(",")
        val subtokens = tokens[0].split(" ")
        when (subtokens[0]) {
            "Image2D", "Image3D", "ImageCube", "Image2DArray", "ImageBuffer", "ImageCubeArray" -> {
                val sampler = tokens[0].take(1).lowercase() + tokens[0].drop(1)
                val colorFormat = ColorFormat.valueOf(tokens[1])
                val colorType = ColorType.valueOf(tokens[2])

                val layout = imageLayout(colorFormat, colorType)
                val samplerType = when (colorType.colorSampling) {
                    ColorSampling.SIGNED_INTEGER -> "i"
                    ColorSampling.UNSIGNED_INTEGER -> "u"
                    else -> ""
                }
                val arraySpec = when(val length = imageArrayLength[it.key]) {
                    -1 -> ""
                    0 -> error("zero-sized arrays are not supported")
                    else -> "[$length]"
                }

                listOf("layout($layout, binding = ${imageBindings[it.key]})",
                    (imageFlags[it.key] ?: emptySet()).joinToString(" ") { flag -> flag.glsl },
                    (imageAccess[it.key] ?: ImageAccess.READ_WRITE).glsl,
                    "uniform $samplerType$sampler p_${it.key}${arraySpec};").joinToString(" ")
            }

            else -> {
                error("unknown image type '${subtokens[0]}")
            }
        }
    }.joinToString("\n")
}

fun StyleBufferBindings.buffers(): String {
    var bufferIndex = 2

    return bufferValues.map {
        val r = when (val v = it.value) {
            is StructuredBuffer<*> -> {
                listOf(
                    "layout(std430, binding = $bufferIndex)",
                    (bufferFlags[it.key] ?: emptySet()).joinToString(" ") { flag -> flag.glsl },
                    (bufferAccess[it.key] ?: BufferAccess.READ_WRITE).glsl,
                    "buffer B_${it.key} { ${v.struct.typeDef("", true)} } b_${it.key};"
                ).joinToString(" ")
            }

            is ShaderStorageBuffer -> "layout(std430, binding = $bufferIndex) buffer B_${it.key} { ${v.format.glslLayout} } b_${it.key};"
            is AtomicCounterBuffer -> "layout(binding = $bufferIndex, offset = 0) uniform atomic_uint b_${it.key}[${(it.value as AtomicCounterBuffer).size}];"
            is IndexBuffer -> "layout(std430, binding = $bufferIndex) buffer B_${it.key} { int indices[${v.indexCount}]; } b_${it.key};"
            is CommandBuffer<*> -> "layout(std430, binding = $bufferIndex) buffer B_${it.key} { ${v.glslLayout()} } b_${it.key};"

            else -> error("unsupported buffer type: $v")
        }
        bufferIndex++
        r
    }.joinToString("\n")
}

/**
 * The commands of the buffer in GLSL, an array without a size: the structure of a style names command buffers without
 * their sizes, buffers of all sizes share its shader
 */
fun CommandBuffer<*>.glslLayout(): String {
    return when (type) {
        Command::class -> "Command commands[];"
        IndexedCommand::class -> "IndexedCommand commands[];"
        else -> error("unknown command type $type")
    }
}