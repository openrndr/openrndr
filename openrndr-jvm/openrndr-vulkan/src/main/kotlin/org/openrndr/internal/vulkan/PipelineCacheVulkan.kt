package org.openrndr.internal.vulkan

import org.lwjgl.system.MemoryStack.stackPush
import org.lwjgl.vulkan.*
import org.lwjgl.vulkan.VK10.*
import org.lwjgl.vulkan.VK13.*
import org.openrndr.draw.BlendMode
import org.openrndr.draw.CullTestPass
import org.openrndr.draw.DepthRange
import org.openrndr.draw.DepthTestPass
import org.openrndr.draw.StencilOperation
import org.openrndr.draw.StencilStyle
import org.openrndr.draw.StencilTest

/** a vertex buffer binding: the bytes from one vertex or instance to the next */
data class VertexBindingKey(val binding: Int, val stride: Int, val perInstance: Boolean)

/** the stencil test and operations of one face, a copy of a [org.openrndr.draw.StencilStyle] */
data class StencilKey(
    val test: StencilTest,
    val reference: Int,
    val testMask: Int,
    val writeMask: Int,
    val stencilFail: StencilOperation,
    val depthFail: StencilOperation,
    val depthPass: StencilOperation
) {
    companion object {
        fun of(style: StencilStyle) = StencilKey(
            style.stencilTest, style.stencilTestReference, style.stencilTestMask, style.stencilWriteMask,
            style.stencilFailOperation, style.depthFailOperation, style.depthPassOperation
        )
    }
}

/** a vertex attribute location read from [binding] at [offset] in [format] */
data class VertexAttributeKey(val location: Int, val binding: Int, val format: Int, val offset: Int)

/**
 * Everything a graphics pipeline is made of. Equal keys share a pipeline, programs are compared by identity.
 */
data class PipelineKey(
    val program: ProgramVulkan,
    val bindings: List<VertexBindingKey>,
    val attributes: List<VertexAttributeKey>,
    val topology: Int,
    val colorFormats: List<Int>,
    /** [VK_FORMAT_UNDEFINED] without a depth buffer */
    val depthFormat: Int = VK_FORMAT_UNDEFINED,
    val hasStencil: Boolean = false,
    /** the blend mode of each color attachment */
    val blendModes: List<BlendMode> = colorFormats.map { BlendMode.REPLACE },
    /** the color components written, a mask of `VK_COLOR_COMPONENT_*_BIT` */
    val colorWriteMask: Int = VK_COLOR_COMPONENT_R_BIT or VK_COLOR_COMPONENT_G_BIT or VK_COLOR_COMPONENT_B_BIT or VK_COLOR_COMPONENT_A_BIT,
    val depthTestPass: DepthTestPass = DepthTestPass.ALWAYS,
    val depthWrite: Boolean = false,
    val cullTestPass: CullTestPass = CullTestPass.ALWAYS,
    /** the stencil of front and back faces, null when the stencil test is off */
    val frontStencil: StencilKey? = null,
    val backStencil: StencilKey? = null,
    /** the range of clip space depth, OpenGL's -1 to 1 by default */
    val depthRange: DepthRange = DepthRange.MINUS_ONE_TO_ONE,
    /** the `VK_SAMPLE_COUNT_*_BIT` of the attachments */
    val samples: Int = VK_SAMPLE_COUNT_1_BIT,
    val alphaToCoverage: Boolean = false
)

/** the graphics pipelines made so far by [PipelineKey], for the threads of the driver: one at a time looks one up */
class PipelineCacheVulkan(private val device: VulkanDevice) : AutoCloseable {
    private val pipelines = HashMap<PipelineKey, Long>()

    val size: Int get() = synchronized(pipelines) { pipelines.size }

    fun pipeline(key: PipelineKey): Long = synchronized(pipelines) {
        pipelines.getOrPut(key) { createGraphicsPipeline(device, key) }
    }

    /** removes the pipelines of [program], [destroy] is called with each */
    fun remove(program: ProgramVulkan, destroy: (Long) -> Unit) = synchronized(pipelines) {
        val keys = pipelines.keys.filter { it.program === program }
        keys.forEach { destroy(pipelines.remove(it)!!) }
    }

    override fun close() = synchronized(pipelines) {
        pipelines.values.forEach { vkDestroyPipeline(device.device, it, null) }
        pipelines.clear()
    }
}

/**
 * Makes the graphics pipeline of [key] for dynamic rendering. The viewport and scissor are dynamic. Depth is tested
 * whenever there is a depth buffer, as the OpenGL driver does, [PipelineKey.depthTestPass] chooses the comparison.
 */
fun createGraphicsPipeline(device: VulkanDevice, key: PipelineKey): Long {
    stackPush().use { stack ->
        val program = key.program
        val negativeOneToOne = key.depthRange == DepthRange.MINUS_ONE_TO_ONE
        // without depth clip control the vertex shader converts the depth when its constant says so
        val depthSpecialization = if (program.convertsDepth) {
            val entries = VkSpecializationMapEntry.calloc(1, stack)
            entries[0].constantID(DEPTH_CONVERSION_CONSTANT_ID).offset(0).size(4)
            VkSpecializationInfo.calloc(stack)
                .pMapEntries(entries)
                .pData(stack.malloc(4).putInt(0, if (negativeOneToOne) VK_TRUE else VK_FALSE))
        } else null
        val stages = VkPipelineShaderStageCreateInfo.calloc(program.modules.size, stack)
        program.modules.entries.forEachIndexed { i, (type, module) ->
            stages[i]
                .sType(VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO)
                .stage(type.stageBit)
                .module(module)
                .pName(stack.UTF8("main"))
            if (type == org.openrndr.draw.ShaderType.VERTEX) stages[i].pSpecializationInfo(depthSpecialization)
        }

        val bindings = VkVertexInputBindingDescription.calloc(key.bindings.size, stack)
        key.bindings.forEachIndexed { i, binding ->
            bindings[i].binding(binding.binding).stride(binding.stride)
                .inputRate(if (binding.perInstance) VK_VERTEX_INPUT_RATE_INSTANCE else VK_VERTEX_INPUT_RATE_VERTEX)
        }
        val attributes = VkVertexInputAttributeDescription.calloc(key.attributes.size, stack)
        key.attributes.forEachIndexed { i, attribute ->
            attributes[i].location(attribute.location).binding(attribute.binding).format(attribute.format).offset(attribute.offset)
        }
        val vertexInput = VkPipelineVertexInputStateCreateInfo.calloc(stack)
            .sType(VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO)
            .pVertexBindingDescriptions(bindings)
            .pVertexAttributeDescriptions(attributes)

        val inputAssembly = VkPipelineInputAssemblyStateCreateInfo.calloc(stack)
            .sType(VK_STRUCTURE_TYPE_PIPELINE_INPUT_ASSEMBLY_STATE_CREATE_INFO)
            .topology(key.topology)

        val viewportState = VkPipelineViewportStateCreateInfo.calloc(stack)
            .sType(VK_STRUCTURE_TYPE_PIPELINE_VIEWPORT_STATE_CREATE_INFO)
            .viewportCount(1)
            .scissorCount(1)
        if (device.hasDepthClipControl) {
            viewportState.pNext(
                VkPipelineViewportDepthClipControlCreateInfoEXT.calloc(stack)
                    .sType(EXTDepthClipControl.VK_STRUCTURE_TYPE_PIPELINE_VIEWPORT_DEPTH_CLIP_CONTROL_CREATE_INFO_EXT)
                    .negativeOneToOne(negativeOneToOne)
                    .address()
            )
        }

        val rasterization = VkPipelineRasterizationStateCreateInfo.calloc(stack)
            .sType(VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_STATE_CREATE_INFO)
            .polygonMode(VK_POLYGON_MODE_FILL)
            .cullMode(cullMode(key.cullTestPass))
            // the area of triangles has the opposite sign in Vulkan, whose framebuffer y points down: with clip space
            // mapped to pixels as in OpenGL, the counter-clockwise front faces of OpenGL are clockwise in Vulkan
            .frontFace(VK_FRONT_FACE_CLOCKWISE)
            .lineWidth(1.0f)

        val multisample = VkPipelineMultisampleStateCreateInfo.calloc(stack)
            .sType(VK_STRUCTURE_TYPE_PIPELINE_MULTISAMPLE_STATE_CREATE_INFO)
            .rasterizationSamples(key.samples)
            .alphaToCoverageEnable(key.alphaToCoverage && key.samples != VK_SAMPLE_COUNT_1_BIT)

        val blendAttachments = VkPipelineColorBlendAttachmentState.calloc(key.colorFormats.size, stack)
        key.colorFormats.indices.forEach { i ->
            val attachment = blendAttachments[i].colorWriteMask(key.colorWriteMask)
            val factors = blendFactors(key.blendModes[i])
            if (factors != null) {
                attachment.blendEnable(true)
                    .colorBlendOp(factors[0]).alphaBlendOp(factors[1])
                    .srcColorBlendFactor(factors[2]).dstColorBlendFactor(factors[3])
                    .srcAlphaBlendFactor(factors[4]).dstAlphaBlendFactor(factors[5])
            }
        }
        val colorBlend = VkPipelineColorBlendStateCreateInfo.calloc(stack)
            .sType(VK_STRUCTURE_TYPE_PIPELINE_COLOR_BLEND_STATE_CREATE_INFO)
            .pAttachments(blendAttachments)

        val hasDepth = key.depthFormat != VK_FORMAT_UNDEFINED
        val depthStencil = if (hasDepth) {
            val state = VkPipelineDepthStencilStateCreateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_PIPELINE_DEPTH_STENCIL_STATE_CREATE_INFO)
                .depthTestEnable(true)
                .depthWriteEnable(key.depthWrite)
                .depthCompareOp(compareOp(key.depthTestPass))
            if (key.hasStencil && key.frontStencil != null && key.backStencil != null) {
                state.stencilTestEnable(true)
                stencilOpState(state.front(), key.frontStencil)
                stencilOpState(state.back(), key.backStencil)
            }
            state
        } else null

        val dynamicState = VkPipelineDynamicStateCreateInfo.calloc(stack)
            .sType(VK_STRUCTURE_TYPE_PIPELINE_DYNAMIC_STATE_CREATE_INFO)
            .pDynamicStates(stack.ints(VK_DYNAMIC_STATE_VIEWPORT, VK_DYNAMIC_STATE_SCISSOR))

        val colorFormats = stack.mallocInt(key.colorFormats.size)
        key.colorFormats.forEach { colorFormats.put(it) }
        colorFormats.flip()
        val rendering = VkPipelineRenderingCreateInfo.calloc(stack)
            .sType(VK_STRUCTURE_TYPE_PIPELINE_RENDERING_CREATE_INFO)
            .colorAttachmentCount(key.colorFormats.size)
            .pColorAttachmentFormats(colorFormats)
            .depthAttachmentFormat(key.depthFormat)
            .stencilAttachmentFormat(if (key.hasStencil) key.depthFormat else VK_FORMAT_UNDEFINED)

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
            .pDepthStencilState(depthStencil)
            .pDynamicState(dynamicState)
            .layout(program.pipelineLayout)
        val pPipeline = stack.mallocLong(1)
        check(vkCreateGraphicsPipelines(device.device, device.pipelineCache, pipelineInfo, null, pPipeline), "vkCreateGraphicsPipelines")
        device.pipelineMade()
        return pPipeline.get(0)
    }
}

private fun stencilOpState(state: VkStencilOpState, key: StencilKey) {
    state.failOp(stencilOp(key.stencilFail))
        .depthFailOp(stencilOp(key.depthFail))
        .passOp(stencilOp(key.depthPass))
        .compareOp(stencilCompareOp(key.test))
        .compareMask(key.testMask)
        .writeMask(key.writeMask)
        .reference(key.reference)
}

private fun stencilOp(operation: StencilOperation): Int = when (operation) {
    StencilOperation.KEEP -> VK_STENCIL_OP_KEEP
    StencilOperation.ZERO -> VK_STENCIL_OP_ZERO
    StencilOperation.REPLACE -> VK_STENCIL_OP_REPLACE
    StencilOperation.INCREASE -> VK_STENCIL_OP_INCREMENT_AND_CLAMP
    StencilOperation.INCREASE_WRAP -> VK_STENCIL_OP_INCREMENT_AND_WRAP
    StencilOperation.DECREASE -> VK_STENCIL_OP_DECREMENT_AND_CLAMP
    StencilOperation.DECREASE_WRAP -> VK_STENCIL_OP_DECREMENT_AND_WRAP
    StencilOperation.INVERT -> VK_STENCIL_OP_INVERT
}

private fun stencilCompareOp(test: StencilTest): Int = when (test) {
    StencilTest.NEVER -> VK_COMPARE_OP_NEVER
    StencilTest.LESS -> VK_COMPARE_OP_LESS
    StencilTest.LESS_OR_EQUAL -> VK_COMPARE_OP_LESS_OR_EQUAL
    StencilTest.GREATER -> VK_COMPARE_OP_GREATER
    StencilTest.GREATER_OR_EQUAL -> VK_COMPARE_OP_GREATER_OR_EQUAL
    StencilTest.EQUAL -> VK_COMPARE_OP_EQUAL
    StencilTest.NOT_EQUAL -> VK_COMPARE_OP_NOT_EQUAL
    StencilTest.ALWAYS, StencilTest.DISABLED -> VK_COMPARE_OP_ALWAYS
}
