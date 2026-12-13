    package org.openrndr.internal.vulkan

import org.lwjgl.system.MemoryStack.stackPush
import org.lwjgl.vulkan.*
import org.lwjgl.vulkan.VK10.*
import org.lwjgl.vulkan.VK13.*
import org.openrndr.color.ColorRGBa
import org.openrndr.draw.ShaderType
import org.openrndr.math.IntVector2
import org.openrndr.math.IntVector3
import org.openrndr.math.IntVector4
import org.openrndr.math.Matrix33
import org.openrndr.math.Matrix44
import org.openrndr.math.Vector2
import org.openrndr.math.Vector3
import org.openrndr.math.Vector4
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * A program on the device: the shader modules of the stages of [layout], the descriptor set layout of its bindings and
 * the pipeline layout made of it.
 */
class ProgramVulkan(
    private val device: VulkanDevice,
    val layout: ProgramLayoutVulkan,
    val name: String,
    /** does the vertex shader convert depth from -1..1 to 0..1 when [DEPTH_CONVERSION_CONSTANT_ID] is true? */
    val convertsDepth: Boolean = false
) : AutoCloseable {
    val modules: Map<ShaderType, Long>
    val descriptorSetLayout: Long
    val pipelineLayout: Long

    /**
     * Does the driver wait for the GPU after each dispatch and draw of the program? It does for programs that use image
     * atomics on devices that don't order them, see [VulkanDevice.orderedImageAtomics]
     */
    val waitsForImageAtomics: Boolean = !device.orderedImageAtomics && layout.stages.any { usesImageAtomics(it.spirv) }

    /** the bindings of samplers, in the order of [ProgramLayoutVulkan.bindings] */
    val samplerBindings = layout.bindings.filter { it.kind == DescriptorKind.COMBINED_IMAGE_SAMPLER }

    /** the bindings of storage buffers, in the order of [ProgramLayoutVulkan.bindings] */
    val storageBufferBindings = layout.bindings.filter { it.kind == DescriptorKind.STORAGE_BUFFER }

    /** the bindings of storage images, in the order of [ProgramLayoutVulkan.bindings] */
    val storageImageBindings = layout.bindings.filter { it.kind == DescriptorKind.STORAGE_IMAGE }


    /** the pipeline of a compute program, made once */
    val computePipeline: Long by lazy {
        val module = modules[ShaderType.COMPUTE] ?: error("'$name' is not a compute program")
        stackPush().use { stack ->
            val stage = VkPipelineShaderStageCreateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO)
                .stage(VK_SHADER_STAGE_COMPUTE_BIT)
                .module(module)
                .pName(stack.UTF8("main"))
            val info = VkComputePipelineCreateInfo.calloc(1, stack)
                .sType(VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO)
                .stage(stage)
                .layout(pipelineLayout)
            val pPipeline = stack.mallocLong(1)
            check(vkCreateComputePipelines(device.device, device.pipelineCache, info, null, pPipeline), "vkCreateComputePipelines")
            device.pipelineMade()
            computePipelineMade = true
            pPipeline.get(0)
        }
    }
    private var computePipelineMade = false

    /**
     * The uniform blocks, the default blocks of the stages and the named blocks, which are bound with dynamic offsets,
     * in the order of their bindings
     */
    val uniformBindings: List<DescriptorBinding> = layout.bindings
        .filter { it.kind == DescriptorKind.UNIFORM_BUFFER }
        .sortedBy { it.binding }

    /**
     * The descriptor set of the last draw or dispatch of the program and what it was written for, see
     * [DriverVulkan.descriptorSet]: draws in a row that bind the same resources in the same submission use it without
     * making a key, also when they are draws of different shaders of the program, as those of draw pipelines
     */
    internal var lastSet = 0L
    internal var lastSetSubmission = -1L
    internal var lastSetResources: Array<Any?> = emptyArray()

    /** the vertex layouts of the program by the formats of the vertex and instance buffers it is drawn with */
    internal val vertexLayouts = HashMap<VertexFormatsKey, Pair<List<VertexBindingKey>, List<VertexAttributeKey>>>()

    init {
        stackPush().use { stack ->
            modules = layout.stages.associate { stage ->
                val moduleInfo = VkShaderModuleCreateInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO)
                    .pCode(stage.spirv)
                val pModule = stack.mallocLong(1)
                check(vkCreateShaderModule(device.device, moduleInfo, null, pModule), "vkCreateShaderModule")
                stage.type to pModule.get(0)
            }

            val bindings = VkDescriptorSetLayoutBinding.calloc(layout.bindings.size, stack)
            layout.bindings.forEachIndexed { i, binding ->
                bindings[i]
                    .binding(binding.binding)
                    .descriptorType(binding.kind.descriptorType)
                    .descriptorCount(binding.count)
                    .stageFlags(binding.stages.fold(0) { flags, type -> flags or type.stageBit })
            }
            val setLayoutInfo = VkDescriptorSetLayoutCreateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO)
                .pBindings(bindings)
            val pSetLayout = stack.mallocLong(1)
            check(vkCreateDescriptorSetLayout(device.device, setLayoutInfo, null, pSetLayout), "vkCreateDescriptorSetLayout")
            descriptorSetLayout = pSetLayout.get(0)

            val pipelineLayoutInfo = VkPipelineLayoutCreateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO)
                .pSetLayouts(stack.longs(descriptorSetLayout))
            val pPipelineLayout = stack.mallocLong(1)
            check(vkCreatePipelineLayout(device.device, pipelineLayoutInfo, null, pPipelineLayout), "vkCreatePipelineLayout")
            pipelineLayout = pPipelineLayout.get(0)
        }
        device.own(this)
    }

    override fun close() {
        if (!device.disown(this)) return
        if (computePipelineMade) vkDestroyPipeline(device.device, computePipeline, null)
        vkDestroyPipelineLayout(device.device, pipelineLayout, null)
        vkDestroyDescriptorSetLayout(device.device, descriptorSetLayout, null)
        modules.values.forEach { vkDestroyShaderModule(device.device, it, null) }
    }

    companion object {
        /**
         * Compiles [vertexShader] and [fragmentShader] with [compiler] and makes a program of them. Without depth clip
         * control the vertex shader is wrapped to convert depth, see [convertDepth].
         */
        fun fromCode(
            device: VulkanDevice,
            compiler: ShaderCompilerVulkan,
            vertexShader: String,
            fragmentShader: String,
            name: String
        ): ProgramVulkan {
            val convertsDepth = !device.hasDepthClipControl
            val vertexSource = if (convertsDepth) convertDepth(vertexShader) else vertexShader
            val layout = ProgramLayoutVulkan(
                listOf(
                    StageCode(ShaderType.VERTEX, compiler.compile(vertexSource, ShaderType.VERTEX, "$name:vertex")),
                    StageCode(ShaderType.FRAGMENT, compiler.compile(fragmentShader, ShaderType.FRAGMENT, "$name:fragment"))
                )
            )
            return ProgramVulkan(device, layout, name, convertsDepth)
        }

        /** compiles the compute shader [code] with [compiler] and makes a program of it */
        fun fromComputeCode(device: VulkanDevice, compiler: ShaderCompilerVulkan, code: String, name: String): ProgramVulkan {
            val layout = ProgramLayoutVulkan(listOf(StageCode(ShaderType.COMPUTE, compiler.compile(code, ShaderType.COMPUTE, name))))
            return ProgramVulkan(device, layout, name)
        }
    }
}

/** the id of the specialization constant that tells a wrapped vertex shader to convert depth */
const val DEPTH_CONVERSION_CONSTANT_ID = 0

/**
 * Wraps the `main` of [vertexShader] in one that maps clip space depth from -1..1 to 0..1 when the specialization
 * constant [DEPTH_CONVERSION_CONSTANT_ID] is true, for devices without VK_EXT_depth_clip_control. The original `main`
 * is renamed with a define after the first line, which is the `#version` line.
 */
fun convertDepth(vertexShader: String): String {
    val firstLine = vertexShader.indexOf('\n').let { if (it == -1) vertexShader.length else it }
    val versionLine = vertexShader.substring(0, firstLine)
    require(versionLine.trimStart().startsWith("#version")) { "the vertex shader does not start with a #version line" }
    return versionLine + "\n#define main or_vertexMain\n" + vertexShader.substring(firstLine) + """

#undef main
layout(constant_id = $DEPTH_CONVERSION_CONSTANT_ID) const bool or_minusOneToOne = true;
void main() {
    or_vertexMain();
    if (or_minusOneToOne) {
        gl_Position.z = (gl_Position.z + gl_Position.w) * 0.5;
    }
}
"""
}


/**
 * The Vulkan descriptor type of a binding. Uniform buffers are dynamic: the offset of the values of a draw is given
 * when the descriptor set is bound, so one set serves all draws of a program in a submission.
 */
internal val DescriptorKind.descriptorType: Int
    get() = when (this) {
        DescriptorKind.UNIFORM_BUFFER -> VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER_DYNAMIC
        DescriptorKind.COMBINED_IMAGE_SAMPLER -> VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER
        DescriptorKind.STORAGE_IMAGE -> VK_DESCRIPTOR_TYPE_STORAGE_IMAGE
        DescriptorKind.STORAGE_BUFFER -> VK_DESCRIPTOR_TYPE_STORAGE_BUFFER
    }

internal val ShaderType.stageBit: Int
    get() = when (this) {
        ShaderType.VERTEX -> VK_SHADER_STAGE_VERTEX_BIT
        ShaderType.FRAGMENT -> VK_SHADER_STAGE_FRAGMENT_BIT
        ShaderType.COMPUTE -> VK_SHADER_STAGE_COMPUTE_BIT
        else -> throw IllegalArgumentException("$this shaders are not supported by the Vulkan backend")
    }

/**
 * The values of the members of a uniform [block], by name, in std140 layout in [buffer]. Names the block doesn't have
 * are ignored, as OpenGL ignores uniforms a program doesn't use.
 */
class UniformBlockValues(val block: UniformBlockReflection) {
    val buffer: ByteBuffer = ByteBuffer.allocateDirect(block.size).order(ByteOrder.nativeOrder())

    private fun offset(name: String): Int? = block.members[name]?.offset

    fun set(name: String, value: Float) {
        offset(name)?.let { buffer.putFloat(it, value) }
    }

    fun set(name: String, value: Double) = set(name, value.toFloat())

    fun set(name: String, value: Int) {
        offset(name)?.let { buffer.putInt(it, value) }
    }

    fun set(name: String, value: Vector2) {
        offset(name)?.let { buffer.putFloat(it, value.x.toFloat()).putFloat(it + 4, value.y.toFloat()) }
    }

    fun set(name: String, value: Vector3) {
        offset(name)?.let {
            buffer.putFloat(it, value.x.toFloat()).putFloat(it + 4, value.y.toFloat()).putFloat(it + 8, value.z.toFloat())
        }
    }

    fun set(name: String, value: Vector4) {
        offset(name)?.let {
            buffer.putFloat(it, value.x.toFloat()).putFloat(it + 4, value.y.toFloat())
                .putFloat(it + 8, value.z.toFloat()).putFloat(it + 12, value.w.toFloat())
        }
    }

    fun set(name: String, value: ColorRGBa) = set(name, Vector4(value.r, value.g, value.b, value.alpha))

    /** a mat4 is 4 columns of vec4 */
    fun set(name: String, value: Matrix44) {
        offset(name)?.let {
            // column-major, as GLSL reads it
            val values = with(value) {
                doubleArrayOf(
                    c0r0, c0r1, c0r2, c0r3, c1r0, c1r1, c1r2, c1r3,
                    c2r0, c2r1, c2r2, c2r3, c3r0, c3r1, c3r2, c3r3
                )
            }
            for (i in values.indices) {
                buffer.putFloat(it + i * 4, values[i].toFloat())
            }
        }
    }

    fun set(name: String, value: IntVector2) {
        offset(name)?.let { buffer.putInt(it, value.x).putInt(it + 4, value.y) }
    }

    fun set(name: String, value: IntVector3) {
        offset(name)?.let { buffer.putInt(it, value.x).putInt(it + 4, value.y).putInt(it + 8, value.z) }
    }

    fun set(name: String, value: IntVector4) {
        offset(name)?.let { buffer.putInt(it, value.x).putInt(it + 4, value.y).putInt(it + 8, value.z).putInt(it + 12, value.w) }
    }

    /** a mat3 is 3 columns of vec3, each padded to a vec4 */
    fun set(name: String, value: Matrix33) {
        offset(name)?.let {
            with(value) {
                val columns = arrayOf(
                    doubleArrayOf(c0r0, c0r1, c0r2), doubleArrayOf(c1r0, c1r1, c1r2), doubleArrayOf(c2r0, c2r1, c2r2)
                )
                for (c in 0 until 3) for (r in 0 until 3) buffer.putFloat(it + c * 16 + r * 4, columns[c][r].toFloat())
            }
        }
    }

    /**
     * Writes [count] elements of an array, each [stride] bytes from the one before, with [write] that is given the
     * offset and index of the element. Elements that don't fit in the member are skipped, as OpenGL ignores them.
     */
    inline fun setArray(name: String, count: Int, stride: Int, write: (offset: Int, index: Int) -> Unit) {
        val member = block.members[name] ?: return
        for (i in 0 until count) {
            val offset = member.offset + i * stride
            if (offset + 4 > member.offset + member.size) break
            write(offset, i)
        }
    }

    /** copies the values to [target] at [offset] */
    fun copyTo(target: ByteBuffer, offset: Int = 0) {
        val source = buffer.duplicate().clear()
        target.duplicate().position(offset).put(source)
    }
}

/** the formats of the vertex buffers and of the instance buffers of a draw */
internal data class VertexFormatsKey(val vertexFormats: List<org.openrndr.draw.VertexFormat>, val instanceFormats: List<org.openrndr.draw.VertexFormat>)
