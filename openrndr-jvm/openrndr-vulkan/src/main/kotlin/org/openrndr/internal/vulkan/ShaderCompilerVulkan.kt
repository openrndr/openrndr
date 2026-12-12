package org.openrndr.internal.vulkan

import org.lwjgl.BufferUtils
import org.lwjgl.util.shaderc.Shaderc.*
import org.openrndr.draw.ShaderType
import java.nio.ByteBuffer

/** compiling GLSL to SPIR-V failed */
class ShaderCompilationException(val name: String, val type: ShaderType, message: String) :
    RuntimeException("$type shader '$name' failed to compile:\n$message")

/**
 * Compiles GLSL to SPIR-V for Vulkan 1.2 with shaderc.
 *
 * The relaxed Vulkan rules of GL_EXT_vulkan_glsl_relaxed are on, so the GLSL openrndr generates and users write keeps
 * compiling: uniforms outside of blocks are gathered in a uniform block named `gl_DefaultUniformBlock`, and resources
 * without a binding or a location get one assigned. [reflect] tells where everything ended up.
 */
class ShaderCompilerVulkan : AutoCloseable {
    private val compiler = shaderc_compiler_initialize().also {
        require(it != 0L) { "shaderc could not be initialized" }
    }

    private val options = shaderc_compile_options_initialize().also {
        shaderc_compile_options_set_target_env(it, shaderc_target_env_vulkan, shaderc_env_version_vulkan_1_2)
        shaderc_compile_options_set_vulkan_rules_relaxed(it, true)
        shaderc_compile_options_set_auto_bind_uniforms(it, true)
        shaderc_compile_options_set_auto_map_locations(it, true)
    }

    /**
     * Compiles [source] of a shader of [type] to SPIR-V, [name] is used in error messages.
     * @return the SPIR-V words in a direct buffer in native order
     */
    fun compile(source: String, type: ShaderType, name: String): ByteBuffer {
        val kind = when (type) {
            ShaderType.VERTEX -> shaderc_vertex_shader
            ShaderType.FRAGMENT -> shaderc_fragment_shader
            ShaderType.COMPUTE -> shaderc_compute_shader
            else -> throw IllegalArgumentException("$type shaders are not supported by the Vulkan backend")
        }
        val result = shaderc_compile_into_spv(compiler, source, kind, name, "main", options)
        require(result != 0L) { "shaderc failed to compile '$name'" }
        try {
            if (shaderc_result_get_compilation_status(result) != shaderc_compilation_status_success) {
                throw ShaderCompilationException(name, type, shaderc_result_get_error_message(result) ?: "")
            }
            val bytes = shaderc_result_get_bytes(result) ?: error("shaderc returned no SPIR-V for '$name'")
            // the result owns its bytes, they are copied before it is released
            return BufferUtils.createByteBuffer(bytes.remaining()).put(bytes).flip()
        } finally {
            shaderc_result_release(result)
        }
    }

    override fun close() {
        shaderc_compile_options_release(options)
        shaderc_compiler_release(compiler)
    }
}
