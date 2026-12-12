package org.openrndr.internal.vulkan

import org.lwjgl.BufferUtils
import org.openrndr.draw.ShaderType
import java.nio.ByteBuffer

/** the name the relaxed Vulkan rules give the uniform block of the uniforms outside of blocks */
const val DEFAULT_UNIFORM_BLOCK = "gl_DefaultUniformBlock"

enum class DescriptorKind {
    UNIFORM_BUFFER,
    COMBINED_IMAGE_SAMPLER,
    STORAGE_IMAGE,
    STORAGE_BUFFER
}

/** a binding in descriptor set 0 of a program of [count] descriptors, used by [stages] */
data class DescriptorBinding(
    val binding: Int,
    val kind: DescriptorKind,
    val name: String,
    val stages: Set<ShaderType>,
    val count: Int = 1,
    /** the other name of a buffer, of its variable or block */
    val alias: String? = null,
    /** the dimensionality of a sampler or image, null for buffers */
    val imageDim: ImageDim? = null
) {
    /** the names the binding is known by */
    val names: List<String> get() = listOfNotNull(name, alias)
}

/** the SPIR-V of one stage of a program as [ShaderCompilerVulkan.compile] made it, and its reflection */
class StageCode(val type: ShaderType, val spirv: ByteBuffer, val reflection: ShaderReflection = reflect(spirv))

/**
 * The layout of a program: every resource of every stage in descriptor set 0 at a binding that is the same in all
 * stages that use it, and the inputs of each stage at the locations of the outputs of the stage before it.
 *
 * Stages are compiled one by one, each gets its own bindings and locations, which collide between stages. The layout
 * gives
 * - the default uniform block of each stage its own binding, their members differ per stage
 * - uniform blocks, textures and buffers one binding per name, whichever stage uses them
 * - the inputs of a stage the location of the output of the same name of the stage before it
 *
 * and changes the bindings and locations in copies of the SPIR-V, in [stages].
 */
class ProgramLayoutVulkan(code: List<StageCode>) {
    /** the stages with their bindings and locations changed, in the order they were given */
    val stages: List<StageCode>

    /** the bindings of descriptor set 0, ordered by binding */
    val bindings: List<DescriptorBinding>

    /** the default uniform block of each stage that has uniforms outside of blocks */
    val defaultUniformBlocks: Map<ShaderType, UniformBlockReflection>

    /** the uniform blocks declared in the shaders by block name */
    val uniformBlocks: Map<String, UniformBlockReflection>

    /** the locations of the inputs of the vertex shader by name */
    val vertexInputs: Map<String, Int>

    init {
        require(code.map { it.type }.toSet().size == code.size) { "a program has one shader of each type" }
        val ordered = code.sortedBy { it.type.ordinal }

        val assigned = mutableListOf<DescriptorBinding>()
        // the index in assigned by key, the key of a default uniform block includes its stage
        val byKey = mutableMapOf<String, Int>()
        val blocks = mutableMapOf<ShaderType, UniformBlockReflection>()
        val named = mutableMapOf<String, UniformBlockReflection>()

        fun assign(
            key: String, name: String, kind: DescriptorKind, type: ShaderType, count: Int = 1, alias: String? = null,
            imageDim: ImageDim? = null
        ): Int {
            val index = byKey.getOrPut(key) {
                assigned += DescriptorBinding(assigned.size, kind, name, emptySet(), count, alias, imageDim)
                assigned.size - 1
            }
            val existing = assigned[index]
            require(existing.kind == kind) { "'$name' is a ${existing.kind} in one stage and a $kind in another" }
            require(existing.count == count) { "'$name' has ${existing.count} elements in one stage and $count in another" }
            assigned[index] = existing.copy(stages = existing.stages + type)
            return existing.binding
        }

        val patched = mutableMapOf<ShaderType, StageCode>()
        var previousOutputs: Map<String, Int>? = null
        for (stage in ordered) {
            val reflection = stage.reflection
            val words = BufferUtils.createByteBuffer(stage.spirv.remaining()).put(stage.spirv.duplicate()).flip()
            val ints = words.duplicate().order(words.order()).asIntBuffer()

            for (block in reflection.uniformBlocks) {
                require(block.set == 0) { "uniform block '${block.name}' is in descriptor set ${block.set}, only set 0 is used" }
                val binding = if (block.name == DEFAULT_UNIFORM_BLOCK) {
                    blocks[stage.type] = block
                    assign("$DEFAULT_UNIFORM_BLOCK:${stage.type}", DEFAULT_UNIFORM_BLOCK, DescriptorKind.UNIFORM_BUFFER, stage.type)
                } else {
                    named[block.name]?.let {
                        require(it.size == block.size && it.members == block.members) {
                            "uniform block '${block.name}' is declared differently in different stages"
                        }
                    }
                    named[block.name] = block
                    assign("block:${block.name}", block.name, DescriptorKind.UNIFORM_BUFFER, stage.type)
                }
                patch(ints, block.bindingWord, binding, block.name)
            }
            for (resource in reflection.resources) {
                require(resource.set == 0) { "'${resource.name}' is in descriptor set ${resource.set}, only set 0 is used" }
                val kind = when (resource.kind) {
                    ResourceKind.SAMPLED_IMAGE -> DescriptorKind.COMBINED_IMAGE_SAMPLER
                    ResourceKind.STORAGE_IMAGE -> DescriptorKind.STORAGE_IMAGE
                    ResourceKind.STORAGE_BUFFER -> DescriptorKind.STORAGE_BUFFER
                }
                val binding = assign(
                    "resource:${resource.name}", resource.name, kind, stage.type, resource.arraySize, resource.alias,
                    resource.imageDim
                )
                patch(ints, resource.bindingWord, binding, resource.name)
            }
            previousOutputs?.let { outputs ->
                for (input in reflection.inputs) {
                    val location = outputs[input.name]
                        ?: error("the ${stage.type} shader reads '${input.name}', which the stage before it does not write")
                    patch(ints, input.locationWord, location, input.name)
                }
            }
            previousOutputs = reflection.outputs.associate { it.name to it.location }
            patched[stage.type] = StageCode(stage.type, words)
        }

        stages = code.map { patched.getValue(it.type) }
        bindings = assigned.toList()
        defaultUniformBlocks = blocks
        uniformBlocks = named
        vertexInputs = ordered.firstOrNull { it.type == ShaderType.VERTEX }?.reflection?.inputs
            ?.associate { it.name to it.location } ?: emptyMap()
    }

    /** the binding of the default uniform block of [type], null when that stage has no uniforms outside of blocks */
    fun defaultUniformBlockBinding(type: ShaderType): Int? =
        bindings.firstOrNull { it.name == DEFAULT_UNIFORM_BLOCK && type in it.stages }?.binding

    /** the binding of the texture, buffer or uniform block named [name], null when no stage uses it */
    fun binding(name: String): Int? = bindingOf(name)?.binding

    private val byName: Map<String, DescriptorBinding> by lazy {
        bindings.filter { it.name != DEFAULT_UNIFORM_BLOCK }.flatMap { b -> b.names.map { it to b } }.toMap()
    }

    /** the binding of the texture or buffer known by [name], null when no stage uses it */
    fun bindingOf(name: String): DescriptorBinding? = byName[name]
}

/** does [spirv] use image atomics? They take a pointer to a texel, with OpImageTexelPointer */
fun usesImageAtomics(spirv: ByteBuffer): Boolean {
    val words = spirv.duplicate().order(spirv.order()).asIntBuffer()
    // the instructions follow the 5 words of the header, the first word of each holds its length and opcode
    var i = 5
    while (i < words.limit()) {
        val word = words.get(i)
        val length = word ushr 16
        if (word and 0xffff == 60) return true
        if (length == 0) break
        i += length
    }
    return false
}

private fun patch(words: java.nio.IntBuffer, word: Int, value: Int, name: String) {
    require(word >= 0) { "the SPIR-V has no decoration word for '$name'" }
    words.put(word, value)
}
