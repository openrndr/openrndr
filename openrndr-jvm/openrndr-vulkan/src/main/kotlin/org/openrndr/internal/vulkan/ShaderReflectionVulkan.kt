package org.openrndr.internal.vulkan

import org.lwjgl.system.MemoryStack.stackPush
import org.lwjgl.util.spvc.Spv.*
import org.lwjgl.util.spvc.Spvc.*
import org.lwjgl.util.spvc.SpvcReflectedResource
import java.nio.ByteBuffer

/** a member of a uniform block, at [offset] bytes from its start */
data class UniformMember(val name: String, val offset: Int, val size: Int)

/** a uniform block at descriptor [set] and [binding], its members by name */
data class UniformBlockReflection(
    val name: String,
    val set: Int,
    val binding: Int,
    val size: Int,
    val members: Map<String, UniformMember>
)

enum class ResourceKind {
    SAMPLED_IMAGE,
    STORAGE_IMAGE,
    STORAGE_BUFFER
}

/** a texture or buffer the shader reads or writes, at descriptor [set] and [binding] */
data class ResourceReflection(val name: String, val kind: ResourceKind, val set: Int, val binding: Int)

/** an input of a vertex shader at [location] */
data class InputReflection(val name: String, val location: Int)

/** where the uniforms, resources and inputs of a SPIR-V module are, as SPIRV-Cross reports them */
data class ShaderReflection(
    val uniformBlocks: List<UniformBlockReflection>,
    val resources: List<ResourceReflection>,
    val inputs: List<InputReflection>
)

/** reflects [spirv], a SPIR-V module in native order such as [ShaderCompilerVulkan.compile] returns */
fun reflect(spirv: ByteBuffer): ShaderReflection {
    stackPush().use { stack ->
        val pContext = stack.mallocPointer(1)
        checkSpvc(spvc_context_create(pContext), 0L, "spvc_context_create")
        val context = pContext.get(0)
        try {
            val words = spirv.duplicate().order(spirv.order()).asIntBuffer()
            val pIr = stack.mallocPointer(1)
            checkSpvc(spvc_context_parse_spirv(context, words, words.remaining().toLong(), pIr), context, "parse")
            val pCompiler = stack.mallocPointer(1)
            checkSpvc(
                spvc_context_create_compiler(context, SPVC_BACKEND_NONE, pIr.get(0), SPVC_CAPTURE_MODE_TAKE_OWNERSHIP, pCompiler),
                context, "create compiler"
            )
            val compiler = pCompiler.get(0)
            val pResources = stack.mallocPointer(1)
            checkSpvc(spvc_compiler_create_shader_resources(compiler, pResources), context, "create resources")
            val resources = pResources.get(0)

            fun list(type: Int): List<SpvcReflectedResource> {
                val pList = stack.mallocPointer(1)
                val pCount = stack.mallocPointer(1)
                checkSpvc(spvc_resources_get_resource_list_for_type(resources, type, pList, pCount), context, "resources")
                val count = pCount.get(0).toInt()
                if (count == 0) return emptyList()
                val list = SpvcReflectedResource.create(pList.get(0), count)
                return (0 until count).map { list[it] }
            }

            fun set(id: Int) = spvc_compiler_get_decoration(compiler, id, SpvDecorationDescriptorSet)
            fun binding(id: Int) = spvc_compiler_get_decoration(compiler, id, SpvDecorationBinding)

            val uniformBlocks = list(SPVC_RESOURCE_TYPE_UNIFORM_BUFFER).map { r ->
                val type = spvc_compiler_get_type_handle(compiler, r.base_type_id())
                val size = stack.mallocPointer(1)
                checkSpvc(spvc_compiler_get_declared_struct_size(compiler, type, size), context, "struct size")
                val members = (0 until spvc_type_get_num_member_types(type)).associate { i ->
                    val name = spvc_compiler_get_member_name(compiler, r.base_type_id(), i) ?: ""
                    val offset = stack.mallocInt(1)
                    checkSpvc(spvc_compiler_type_struct_member_offset(compiler, type, i, offset), context, "member offset")
                    val memberSize = stack.mallocPointer(1)
                    checkSpvc(
                        spvc_compiler_get_declared_struct_member_size(compiler, type, i, memberSize),
                        context, "member size"
                    )
                    name to UniformMember(name, offset.get(0), memberSize.get(0).toInt())
                }
                UniformBlockReflection(
                    spvc_compiler_get_name(compiler, r.base_type_id()) ?: "",
                    set(r.id()), binding(r.id()), size.get(0).toInt(), members
                )
            }

            val resourceList = listOf(
                SPVC_RESOURCE_TYPE_SAMPLED_IMAGE to ResourceKind.SAMPLED_IMAGE,
                SPVC_RESOURCE_TYPE_STORAGE_IMAGE to ResourceKind.STORAGE_IMAGE,
                SPVC_RESOURCE_TYPE_STORAGE_BUFFER to ResourceKind.STORAGE_BUFFER
            ).flatMap { (type, kind) ->
                list(type).map { r -> ResourceReflection(r.nameString(), kind, set(r.id()), binding(r.id())) }
            }

            val inputs = list(SPVC_RESOURCE_TYPE_STAGE_INPUT).map { r ->
                InputReflection(r.nameString(), spvc_compiler_get_decoration(compiler, r.id(), SpvDecorationLocation))
            }
            return ShaderReflection(uniformBlocks, resourceList, inputs)
        } finally {
            spvc_context_destroy(context)
        }
    }
}

private fun checkSpvc(result: Int, context: Long, what: String) {
    if (result != SPVC_SUCCESS) {
        val detail = if (context != 0L) spvc_context_get_last_error_string(context) else ""
        error("SPIRV-Cross $what failed ($result): $detail")
    }
}
