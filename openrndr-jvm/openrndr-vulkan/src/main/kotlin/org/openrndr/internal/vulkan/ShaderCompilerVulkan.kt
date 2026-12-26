package org.openrndr.internal.vulkan

import org.lwjgl.BufferUtils
import org.lwjgl.util.shaderc.Shaderc.*
import org.openrndr.draw.ShaderType
import org.lwjgl.Version
import org.lwjgl.system.MemoryStack.stackPush
import java.nio.ByteBuffer
import java.nio.ByteOrder

private const val SPIRV_FOLDER = "spirv"
private const val SPIRV_MAGIC = 0x07230203

/** compiling GLSL to SPIR-V failed */
class ShaderCompilationException(val name: String, val type: ShaderType, message: String) :
    RuntimeException("$type shader '$name' failed to compile:\n$message")

/**
 * Compiles GLSL to SPIR-V for Vulkan 1.2 with shaderc.
 *
 * The relaxed Vulkan rules of GL_EXT_vulkan_glsl_relaxed are on, so the GLSL openrndr generates and users write keeps
 * compiling: uniforms outside of blocks are gathered in a uniform block named `gl_DefaultUniformBlock`, and resources
 * without a binding or a location get one assigned. [reflect] tells where everything ended up.
 *
 * The SPIR-V is kept in [CacheVulkan] by a hash of the source, the type of shader, the options and the versions of
 * shaderc and LWJGL, and read from it instead of compiled in later runs, unless [cached] is false.
 */
class ShaderCompilerVulkan(private val cached: Boolean = true) : AutoCloseable {
    private val compiler = shaderc_compiler_initialize().also {
        require(it != 0L) { "shaderc could not be initialized" }
    }

    private val options = shaderc_compile_options_initialize().also {
        shaderc_compile_options_set_target_env(it, shaderc_target_env_vulkan, shaderc_env_version_vulkan_1_2)
        shaderc_compile_options_set_vulkan_rules_relaxed(it, true)
        shaderc_compile_options_set_auto_bind_uniforms(it, true)
        shaderc_compile_options_set_auto_map_locations(it, true)
    }

    /** what besides the source and the type decides the SPIR-V, it is hashed with them */
    private val compilerKey = stackPush().use { stack ->
        val version = stack.mallocInt(1)
        val revision = stack.mallocInt(1)
        shaderc_get_spv_version(version, revision)
        "spv ${version.get(0)}.${revision.get(0)}, lwjgl ${Version.getVersion()}, vulkan 1.2, relaxed, auto bind, auto map"
    }

    /** how many shaders were read from the cache and how many were compiled */
    var cacheHits = 0
        private set
    var compiles = 0
        private set

    /**
     * Compiles [source] of a shader of [type] to SPIR-V, [name] is used in error messages.
     * @return the SPIR-V words in a direct buffer in native order
     */
    @Synchronized
    fun compile(source: String, type: ShaderType, name: String): ByteBuffer {
        val kind = when (type) {
            ShaderType.VERTEX -> shaderc_vertex_shader
            ShaderType.FRAGMENT -> shaderc_fragment_shader
            ShaderType.COMPUTE -> shaderc_compute_shader
            else -> throw IllegalArgumentException("$type shaders are not supported by the Vulkan backend")
        }
        val key = if (cached && CacheVulkan.directory != null) CacheVulkan.hash(compilerKey, type.name, source) else null
        if (key != null) {
            val bytes = CacheVulkan.read(SPIRV_FOLDER, "$key.spv")
            if (bytes != null && isSpirv(bytes)) {
                cacheHits++
                return BufferUtils.createByteBuffer(bytes.size).put(bytes).flip()
            }
        }
        compiles++
        val result = shaderc_compile_into_spv(compiler, source, kind, name, "main", options)
        require(result != 0L) { "shaderc failed to compile '$name'" }
        try {
            if (shaderc_result_get_compilation_status(result) != shaderc_compilation_status_success) {
                throw ShaderCompilationException(name, type, shaderc_result_get_error_message(result) ?: "")
            }
            val bytes = shaderc_result_get_bytes(result) ?: error("shaderc returned no SPIR-V for '$name'")
            // the result owns its bytes, they are copied before it is released
            val spirv = BufferUtils.createByteBuffer(bytes.remaining()).put(bytes).flip()
            if (key != null) {
                val copy = ByteArray(spirv.remaining())
                spirv.duplicate().get(copy)
                CacheVulkan.write(SPIRV_FOLDER, "$key.spv", copy)
            }
            return spirv
        } finally {
            shaderc_result_release(result)
        }
    }

    /** do [bytes] look like a SPIR-V module in native order, a whole number of words starting with the magic number? */
    private fun isSpirv(bytes: ByteArray): Boolean =
        bytes.size >= 20 && bytes.size % 4 == 0 &&
                ByteBuffer.wrap(bytes).order(ByteOrder.nativeOrder()).getInt(0) == SPIRV_MAGIC

    override fun close() {
        shaderc_compile_options_release(options)
        shaderc_compiler_release(compiler)
    }
}
