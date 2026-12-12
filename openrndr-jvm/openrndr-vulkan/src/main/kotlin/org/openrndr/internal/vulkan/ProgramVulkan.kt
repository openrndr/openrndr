package org.openrndr.internal.vulkan

import org.lwjgl.system.MemoryStack.stackPush
import org.lwjgl.vulkan.*
import org.lwjgl.vulkan.VK10.*
import org.lwjgl.vulkan.VK13.*
import org.openrndr.color.ColorRGBa
import org.openrndr.draw.ShaderType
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
class ProgramVulkan(private val device: VulkanDevice, val layout: ProgramLayoutVulkan, val name: String) : AutoCloseable {
    val modules: Map<ShaderType, Long>
    val descriptorSetLayout: Long
    val pipelineLayout: Long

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
                    .descriptorCount(1)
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
    }

    override fun close() {
        vkDestroyPipelineLayout(device.device, pipelineLayout, null)
        vkDestroyDescriptorSetLayout(device.device, descriptorSetLayout, null)
        modules.values.forEach { vkDestroyShaderModule(device.device, it, null) }
    }

    companion object {
        /** compiles [vertexShader] and [fragmentShader] with [compiler] and makes a program of them */
        fun fromCode(
            device: VulkanDevice,
            compiler: ShaderCompilerVulkan,
            vertexShader: String,
            fragmentShader: String,
            name: String
        ): ProgramVulkan {
            val layout = ProgramLayoutVulkan(
                listOf(
                    StageCode(ShaderType.VERTEX, compiler.compile(vertexShader, ShaderType.VERTEX, "$name:vertex")),
                    StageCode(ShaderType.FRAGMENT, compiler.compile(fragmentShader, ShaderType.FRAGMENT, "$name:fragment"))
                )
            )
            return ProgramVulkan(device, layout, name)
        }
    }
}

internal val DescriptorKind.descriptorType: Int
    get() = when (this) {
        DescriptorKind.UNIFORM_BUFFER -> VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER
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

    /** copies the values to [target] at [offset] */
    fun copyTo(target: ByteBuffer, offset: Int = 0) {
        val source = buffer.duplicate().clear()
        target.duplicate().position(offset).put(source)
    }
}

/** the color format, vertex layout and primitive a graphics pipeline is made for */
class PipelineDescription(
    val colorFormat: Int,
    val vertexStride: Int,
    /** the attributes of binding 0 by location: format and offset */
    val attributes: List<Triple<Int, Int, Int>>,
    val topology: Int = VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST
)

/**
 * Makes a graphics pipeline of [program] for dynamic rendering to one color attachment, with no blending, depth or
 * culling. The viewport and scissor are dynamic.
 */
fun createGraphicsPipeline(device: VulkanDevice, program: ProgramVulkan, description: PipelineDescription): Long {
    stackPush().use { stack ->
        val stages = VkPipelineShaderStageCreateInfo.calloc(program.modules.size, stack)
        program.modules.entries.forEachIndexed { i, (type, module) ->
            stages[i]
                .sType(VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO)
                .stage(type.stageBit)
                .module(module)
                .pName(stack.UTF8("main"))
        }

        val bindings = VkVertexInputBindingDescription.calloc(1, stack)
        bindings[0].binding(0).stride(description.vertexStride).inputRate(VK_VERTEX_INPUT_RATE_VERTEX)
        val attributes = VkVertexInputAttributeDescription.calloc(description.attributes.size, stack)
        description.attributes.forEachIndexed { i, (location, format, offset) ->
            attributes[i].location(location).binding(0).format(format).offset(offset)
        }
        val vertexInput = VkPipelineVertexInputStateCreateInfo.calloc(stack)
            .sType(VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO)
            .pVertexBindingDescriptions(bindings)
            .pVertexAttributeDescriptions(attributes)

        val inputAssembly = VkPipelineInputAssemblyStateCreateInfo.calloc(stack)
            .sType(VK_STRUCTURE_TYPE_PIPELINE_INPUT_ASSEMBLY_STATE_CREATE_INFO)
            .topology(description.topology)

        val viewportState = VkPipelineViewportStateCreateInfo.calloc(stack)
            .sType(VK_STRUCTURE_TYPE_PIPELINE_VIEWPORT_STATE_CREATE_INFO)
            .viewportCount(1)
            .scissorCount(1)

        val rasterization = VkPipelineRasterizationStateCreateInfo.calloc(stack)
            .sType(VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_STATE_CREATE_INFO)
            .polygonMode(VK_POLYGON_MODE_FILL)
            .cullMode(VK_CULL_MODE_NONE)
            .frontFace(VK_FRONT_FACE_COUNTER_CLOCKWISE)
            .lineWidth(1.0f)

        val multisample = VkPipelineMultisampleStateCreateInfo.calloc(stack)
            .sType(VK_STRUCTURE_TYPE_PIPELINE_MULTISAMPLE_STATE_CREATE_INFO)
            .rasterizationSamples(VK_SAMPLE_COUNT_1_BIT)

        val blendAttachments = VkPipelineColorBlendAttachmentState.calloc(1, stack)
        blendAttachments[0].colorWriteMask(
            VK_COLOR_COMPONENT_R_BIT or VK_COLOR_COMPONENT_G_BIT or VK_COLOR_COMPONENT_B_BIT or VK_COLOR_COMPONENT_A_BIT
        )
        val colorBlend = VkPipelineColorBlendStateCreateInfo.calloc(stack)
            .sType(VK_STRUCTURE_TYPE_PIPELINE_COLOR_BLEND_STATE_CREATE_INFO)
            .pAttachments(blendAttachments)

        val dynamicState = VkPipelineDynamicStateCreateInfo.calloc(stack)
            .sType(VK_STRUCTURE_TYPE_PIPELINE_DYNAMIC_STATE_CREATE_INFO)
            .pDynamicStates(stack.ints(VK_DYNAMIC_STATE_VIEWPORT, VK_DYNAMIC_STATE_SCISSOR))

        val rendering = VkPipelineRenderingCreateInfo.calloc(stack)
            .sType(VK_STRUCTURE_TYPE_PIPELINE_RENDERING_CREATE_INFO)
            .colorAttachmentCount(1)
            .pColorAttachmentFormats(stack.ints(description.colorFormat))

        val pipelineInfo = VkGraphicsPipelineCreateInfo.calloc(1, stack)
            .sType(VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO)
            .pNext(rendering.address())
            .pStages(stages)
            .pVertexInputState(vertexInput)
            .pInputAssemblyState(inputAssembly)
            .pViewportState(viewportState)
            .pRasterizationState(rasterization)
            .pMultisampleState(multisample)
            .pColorBlendState(colorBlend)
            .pDynamicState(dynamicState)
            .layout(program.pipelineLayout)
        val pPipeline = stack.mallocLong(1)
        check(vkCreateGraphicsPipelines(device.device, VK_NULL_HANDLE, pipelineInfo, null, pPipeline), "vkCreateGraphicsPipelines")
        return pPipeline.get(0)
    }
}
