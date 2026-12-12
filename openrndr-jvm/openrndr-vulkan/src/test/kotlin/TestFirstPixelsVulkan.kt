import org.lwjgl.system.MemoryStack.stackPush
import org.lwjgl.vulkan.*
import org.lwjgl.vulkan.VK10.*
import org.lwjgl.vulkan.VK13.*
import org.openrndr.color.ColorRGBa
import org.openrndr.draw.ShaderType
import org.openrndr.internal.vulkan.*
import org.openrndr.math.Vector2
import org.openrndr.math.transforms.transform
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * A triangle drawn headless to an image and read back: a program with uniforms in both stages, a pipeline, a vertex
 * buffer, dynamic rendering and a copy to a buffer the CPU reads
 */
class TestFirstPixelsVulkan {
    private val width = 64
    private val height = 64

    private val vertexShader = """
        #version 450
        in vec2 a_position;
        uniform mat4 u_projection;
        uniform vec2 u_offset;
        void main() {
            gl_Position = u_projection * vec4(a_position + u_offset, 0.0, 1.0);
        }
    """.trimIndent()

    private val fragmentShader = """
        #version 450
        uniform vec4 p_color;
        out vec4 o_color;
        void main() { o_color = p_color; }
    """.trimIndent()

    @Test
    fun `a triangle is drawn and read back`() {
        VulkanDevice().use { device ->
            ShaderCompilerVulkan().use { compiler ->
                val pixels = draw(device, compiler)
                fun pixel(x: Int, y: Int) = IntArray(4) { pixels[(y * width + x) * 4 + it].toInt() and 0xff }

                // the triangle covers the top half of clip space, which is the second half of the rows: as in
                // OpenGL the bottom row comes first
                val top = pixel(width / 2, height * 3 / 4)
                val bottom = pixel(width / 2, height / 4)
                val expected = intArrayOf(255, 128, 64, 255)
                assertTrue(top.indices.all { abs(top[it] - expected[it]) <= 1 }, "top ${top.toList()}")
                assertTrue(bottom.contentEquals(intArrayOf(0, 0, 0, 255)), "bottom ${bottom.toList()}")
            }
        }
    }

    private fun draw(device: VulkanDevice, compiler: ShaderCompilerVulkan): ByteArray {
        val program = ProgramVulkan.fromCode(device, compiler, vertexShader, fragmentShader, "first-pixels")
        val layout = program.layout
        val format = VK_FORMAT_R8G8B8A8_UNORM
        val pipeline = createGraphicsPipeline(
            device, PipelineKey(
                program,
                listOf(VertexBindingKey(0, 8, false)),
                listOf(VertexAttributeKey(layout.vertexInputs.getValue("a_position"), 0, VK_FORMAT_R32G32_SFLOAT, 0)),
                VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST,
                listOf(format)
            )
        )
        val image = VulkanImage(device, width, height, format, VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT or VK_IMAGE_USAGE_TRANSFER_SRC_BIT)

        // a triangle that covers the bottom half, the projection moves it to the top half: a matrix that is uploaded
        // transposed would move w instead
        val vertices = VulkanBuffer(device, 6 * 4L, VK_BUFFER_USAGE_VERTEX_BUFFER_BIT, HostAccess.SEQUENTIAL_WRITE)
        vertices.mapped!!.asFloatBuffer().put(floatArrayOf(-1f, -1f, 3f, -1f, -1f, 1f))
        vertices.flush()

        val vertexValues = UniformBlockValues(layout.defaultUniformBlocks.getValue(ShaderType.VERTEX))
        vertexValues.set("u_projection", transform { translate(0.0, 1.0, 0.0) })
        vertexValues.set("u_offset", Vector2(0.0, 0.0))
        val fragmentValues = UniformBlockValues(layout.defaultUniformBlocks.getValue(ShaderType.FRAGMENT))
        fragmentValues.set("p_color", ColorRGBa(1.0, 0.5, 0.25, 1.0))

        val alignment = device.limits.minUniformBufferOffsetAlignment.toInt().coerceAtLeast(16)
        val fragmentOffset = (vertexValues.block.size + alignment - 1) / alignment * alignment
        val uniforms = VulkanBuffer(
            device, (fragmentOffset + fragmentValues.block.size).toLong(), VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT,
            HostAccess.SEQUENTIAL_WRITE
        )
        vertexValues.copyTo(uniforms.mapped!!, 0)
        fragmentValues.copyTo(uniforms.mapped!!, fragmentOffset)
        uniforms.flush()

        val readback = VulkanBuffer(device, width * height * 4L, VK_BUFFER_USAGE_TRANSFER_DST_BIT, HostAccess.READ)

        stackPush().use { stack ->
            val poolSizes = VkDescriptorPoolSize.calloc(1, stack)
            poolSizes[0].type(VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER_DYNAMIC).descriptorCount(2)
            val poolInfo = VkDescriptorPoolCreateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO)
                .maxSets(1)
                .pPoolSizes(poolSizes)
            val pPool = stack.mallocLong(1)
            check(vkCreateDescriptorPool(device.device, poolInfo, null, pPool) == VK_SUCCESS)
            val pool = pPool.get(0)

            val setInfo = VkDescriptorSetAllocateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO)
                .descriptorPool(pool)
                .pSetLayouts(stack.longs(program.descriptorSetLayout))
            val pSet = stack.mallocLong(1)
            check(vkAllocateDescriptorSets(device.device, setInfo, pSet) == VK_SUCCESS)
            val set = pSet.get(0)

            val writes = VkWriteDescriptorSet.calloc(2, stack)
            // the uniform buffers of programs are dynamic, the offsets are given when the set is bound
            listOf(
                ShaderType.VERTEX to vertexValues.block.size,
                ShaderType.FRAGMENT to fragmentValues.block.size
            ).forEachIndexed { i, (type, size) ->
                val bufferInfo = VkDescriptorBufferInfo.calloc(1, stack)
                bufferInfo[0].buffer(uniforms.buffer).offset(0).range(size.toLong())
                writes[i]
                    .sType(VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET)
                    .dstSet(set)
                    .dstBinding(layout.defaultUniformBlockBinding(type)!!)
                    .descriptorType(VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER_DYNAMIC)
                    .descriptorCount(1)
                    .pBufferInfo(bufferInfo)
            }
            vkUpdateDescriptorSets(device.device, writes, null)

            device.submit { cmd ->
                image.transition(
                    cmd, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
                    VK_PIPELINE_STAGE_2_NONE, VK_ACCESS_2_NONE,
                    VK_PIPELINE_STAGE_2_COLOR_ATTACHMENT_OUTPUT_BIT, VK_ACCESS_2_COLOR_ATTACHMENT_WRITE_BIT
                )
                stackPush().use { s ->
                    val attachments = VkRenderingAttachmentInfo.calloc(1, s)
                    attachments[0]
                        .sType(VK_STRUCTURE_TYPE_RENDERING_ATTACHMENT_INFO)
                        .imageView(image.view)
                        .imageLayout(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL)
                        .loadOp(VK_ATTACHMENT_LOAD_OP_CLEAR)
                        .storeOp(VK_ATTACHMENT_STORE_OP_STORE)
                        .clearValue { it.color().float32(0, 0f).float32(1, 0f).float32(2, 0f).float32(3, 1f) }
                    val renderingInfo = VkRenderingInfo.calloc(s)
                        .sType(VK_STRUCTURE_TYPE_RENDERING_INFO)
                        .renderArea { it.extent().width(width).height(height) }
                        .layerCount(1)
                        .pColorAttachments(attachments)
                    vkCmdBeginRendering(cmd, renderingInfo)

                    vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline)
                    val viewport = VkViewport.calloc(1, s)
                    viewport[0].x(0f).y(0f).width(width.toFloat()).height(height.toFloat())
                        .minDepth(0f).maxDepth(1f)
                    vkCmdSetViewport(cmd, 0, viewport)
                    val scissor = VkRect2D.calloc(1, s)
                    scissor[0].extent().width(width).height(height)
                    vkCmdSetScissor(cmd, 0, scissor)
                    vkCmdBindVertexBuffers(cmd, 0, s.longs(vertices.buffer), s.longs(0L))
                    val offsets = program.uniformBindings.map { if (it.stages.single() == ShaderType.VERTEX) 0 else fragmentOffset }
                    vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, program.pipelineLayout, 0, s.longs(set), s.ints(*offsets.toIntArray()))
                    vkCmdDraw(cmd, 3, 1, 0, 0)
                    vkCmdEndRendering(cmd)

                    image.transition(
                        cmd, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                        VK_PIPELINE_STAGE_2_COLOR_ATTACHMENT_OUTPUT_BIT, VK_ACCESS_2_COLOR_ATTACHMENT_WRITE_BIT,
                        VK_PIPELINE_STAGE_2_COPY_BIT, VK_ACCESS_2_TRANSFER_READ_BIT
                    )
                    val region = VkBufferImageCopy.calloc(1, s)
                    region[0]
                        .imageSubresource { it.aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1) }
                        .imageExtent { it.width(width).height(height).depth(1) }
                    vkCmdCopyImageToBuffer(cmd, image.image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, readback.buffer, region)
                }
            }
            readback.invalidate()
            val pixels = ByteArray(width * height * 4)
            readback.mapped!!.duplicate().get(pixels)

            vkDestroyDescriptorPool(device.device, pool, null)
            vkDestroyPipeline(device.device, pipeline, null)
            listOf(readback, uniforms, vertices, image, program).forEach { it.close() }
            return pixels
        }
    }
}
