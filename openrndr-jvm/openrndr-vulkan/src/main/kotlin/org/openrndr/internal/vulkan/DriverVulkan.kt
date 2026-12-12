@file:Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")

package org.openrndr.internal.vulkan

import org.lwjgl.system.MemoryStack.stackPush
import org.lwjgl.vulkan.*
import org.lwjgl.vulkan.VK10.*
import org.lwjgl.vulkan.VK13.*
import org.openrndr.color.ColorRGBa
import org.openrndr.draw.*
import org.openrndr.internal.*
import org.openrndr.internal.glcommon.ComputeStyleManagerGLCommon
import org.openrndr.internal.glcommon.FontImageMapManager
import org.openrndr.internal.glcommon.ShadeStyleManagerGLCommon
import org.openrndr.internal.glcommon.ShaderGeneratorsGLCommon
import java.nio.Buffer
import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

internal fun notImplemented(what: String): Nothing = TODO("Vulkan backend: $what is not implemented yet")

private val nextContextID = java.util.concurrent.atomic.AtomicLong(1L shl 40)

/**
 * The Vulkan backend of openrndr. It draws to render targets headless: draws and transfers are recorded in one command
 * buffer that is submitted when the CPU needs the results, at [finish], when reading a color buffer, or when changing
 * a vertex buffer that recorded draws use.
 *
 * Clip space is mapped to pixels as in OpenGL, y up and the bottom row first in memory, so that images, texture
 * coordinates and `gl_FragCoord` agree with the OpenGL driver. Presenting to a window flips the image. Clip space depth
 * goes from -1 to 1 as in OpenGL, or from 0 to 1 for draw styles with [DepthRange.ZERO_TO_ONE].
 *
 * Implemented so far: shaders with uniforms and textures, color and depth buffers, render targets, vertex and index
 * buffers, plain, indexed and instanced draws of all primitives with blending, depth testing, culling, color masks and
 * clipping.
 * Everything else throws.
 */
class DriverVulkan(val device: VulkanDevice = VulkanDevice()) : Driver, ComputePipelineExecutor, AutoCloseable {
    val compiler = ShaderCompilerVulkan()
    val recorder = CommandRecorderVulkan(device)
    val pipelines = PipelineCacheVulkan(device)
    val samplers = SamplerCacheVulkan(device)

    /** what unbound samplers sample, a texel of (0, 0, 0, 1) as in OpenGL */
    private val unboundTexture by lazy {
        object : SampledTexture {
            override val image = VulkanImage(
                device, 1, 1, VK_FORMAT_R8G8B8A8_UNORM, VK_IMAGE_USAGE_SAMPLED_BIT or VK_IMAGE_USAGE_TRANSFER_DST_BIT
            )
            override val sampledView get() = image.view
            override val samplerKey = SamplerKey()
        }.also { texture ->
            transfer { cmd ->
                texture.image.prepare(cmd, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
                stackPush().use { stack ->
                    val clear = VkClearColorValue.calloc(stack).float32(0, 0f).float32(1, 0f).float32(2, 0f).float32(3, 1f)
                    val range = VkImageSubresourceRange.calloc(stack).aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1)
                    vkCmdClearColorImage(cmd, texture.image.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, clear, range)
                }
            }
        }
    }
    private var unboundTextureMade = false

    private val targets = ArrayDeque<RenderTargetVulkan>()

    /** the target used when none is bound, the application's window when there is one */
    var defaultRenderTarget: RenderTargetVulkan? = null

    /** the target rendering was begun to, null when no rendering is going on */
    private var renderingTarget: RenderTargetVulkan? = null

    private var drawStyle = DrawStyle()

    init {
        recorder.beforeFlush = { endRendering() }
    }

    override fun enableErrorChecking() {
    }

    /**
     * Unique for each driver, values kept per context, like the compute style manager, are not shared with a driver
     * that came before on a device at the same address
     */
    override val contextID: Long = nextContextID.getAndIncrement()

    override val properties: DriverProperties by lazy {
        val limits = device.limits
        // the highest sample count of a bit mask of sample counts, VK_SAMPLE_COUNT_1_BIT is 1 sample
        fun maxSamples(counts: Int) = Integer.highestOneBit(counts or VK_SAMPLE_COUNT_1_BIT)
        DriverProperties(
            maxRenderTargetSamples = maxSamples(limits.framebufferColorSampleCounts),
            maxTextureSamples = maxSamples(limits.sampledImageColorSampleCounts),
            maxTextureSize = limits.maxImageDimension2D,
            hasComputeShaders = true,
            hasCommandBuffers = true,
            hasZeroToOneDepth = true
        )
    }

    override val shaderLanguage: ShaderLanguage = GLSL("450")

    /**
     * The preamble of the shaders of shade styles and filters. The GLSL openrndr generates for desktop OpenGL compiles
     * with the relaxed Vulkan rules, so OR_GL is defined, OR_VULKAN tells Vulkan apart.
     */
    override fun shaderConfiguration(type: ShaderType): String = """
        #version 450
        #define OR_IN_OUT
        #define OR_GL
        #define OR_VULKAN
    """.trimIndent()

    override val shaderGenerators: ShaderGenerators = ShaderGeneratorsGLCommon()

    override fun createShader(
        vsCode: String,
        tcsCode: String?,
        tesCode: String?,
        gsCode: String?,
        fsCode: String,
        name: String,
        session: Session?
    ): Shader {
        require(tcsCode == null && tesCode == null && gsCode == null) {
            "geometry and tessellation shaders are not supported by the Vulkan backend"
        }
        val program = ProgramVulkan.fromCode(device, compiler, vsCode, fsCode, name)
        return ShaderVulkan(this, program, session).also { session?.track(it) }
    }

    /** destroys [program] and its pipelines once the GPU no longer uses them */
    internal fun destroyProgram(program: ProgramVulkan) {
        if (lastPipeline?.program === program) lastPipeline = null
        recorder.afterCompletion {
            pipelines.remove(program) { vkDestroyPipeline(device.device, it, null) }
            program.close()
        }
    }

    override fun createComputeShader(code: String, name: String, session: Session?): ComputeShader {
        val program = ProgramVulkan.fromComputeCode(device, compiler, code, name)
        return ComputeShaderVulkan(this, program, name, session).also { session?.track(it) }
    }

    override fun createShadeStyleManager(
        name: String,
        vsGenerator: (ShadeStructure) -> String,
        tcsGenerator: ((ShadeStructure) -> String)?,
        tesGenerator: ((ShadeStructure) -> String)?,
        gsGenerator: ((ShadeStructure) -> String)?,
        fsGenerator: (ShadeStructure) -> String,
        session: Session?
    ): ShadeStyleManager {
        require(tcsGenerator == null && tesGenerator == null && gsGenerator == null) {
            "geometry and tessellation shaders are not supported by the Vulkan backend"
        }
        return ShadeStyleManagerGLCommon(name, vsGenerator, null, null, null, fsGenerator)
    }

    override fun createComputeStyleManager(session: Session?): ComputeStyleManager = ComputeStyleManagerGLCommon()

    override fun createCommand(vertexCount: UInt, instanceCount: UInt, baseVertex: Int, baseInstance: UInt): Command =
        notImplemented("createCommand")

    override fun createIndexedCommand(
        vertexCount: UInt,
        instanceCount: UInt,
        firstIndex: UInt,
        baseVertex: Int,
        baseInstance: UInt
    ): IndexedCommand = notImplemented("createIndexedCommand")

    override fun createCommandBuffer(size: UInt, session: Session?): CommandBuffer<Command> =
        notImplemented("createCommandBuffer")

    override fun createIndexedCommandBuffer(size: UInt, session: Session?): CommandBuffer<IndexedCommand> =
        notImplemented("createIndexedCommandBuffer")

    override fun drawCommandBuffer(
        shader: Shader,
        commandBuffer: CommandBuffer<Command>,
        vertexBuffers: List<VertexBuffer>,
        instanceAttributes: List<VertexBuffer>,
        primitiveType: DrawPrimitive,
        commandCount: Int,
        commandBufferIndex: Int
    ): Unit = notImplemented("drawCommandBuffer")

    override fun drawIndexedCommandBuffer(
        shader: Shader,
        indexBuffer: IndexBuffer,
        commandBuffer: CommandBuffer<IndexedCommand>,
        vertexBuffers: List<VertexBuffer>,
        instanceAttributes: List<VertexBuffer>,
        primitiveType: DrawPrimitive,
        commandCount: Int,
        commandBufferIndex: Int
    ): Unit = notImplemented("drawIndexedCommandBuffer")

    override fun createRenderTarget(
        width: Int,
        height: Int,
        contentScale: Double,
        multisample: BufferMultisample,
        session: Session?
    ): RenderTarget = RenderTargetVulkan(this, width, height, contentScale, multisample, session).also { session?.track(it) }

    override fun createArrayCubemap(
        width: Int,
        layers: Int,
        format: ColorFormat,
        type: ColorType,
        levels: Int,
        session: Session?
    ): ArrayCubemap = notImplemented("createArrayCubemap")

    override fun createArrayTexture(
        width: Int,
        height: Int,
        layers: Int,
        format: ColorFormat,
        type: ColorType,
        levels: Int,
        session: Session?
    ): ArrayTexture = notImplemented("createArrayTexture")

    override fun createAtomicCounterBuffer(counterCount: Int, session: Session?): AtomicCounterBuffer =
        throw UnsupportedOperationException("atomic counter buffers are not supported by the Vulkan backend")

    override fun createColorBuffer(
        width: Int,
        height: Int,
        contentScale: Double,
        format: ColorFormat,
        type: ColorType,
        multisample: BufferMultisample,
        levels: Int,
        session: Session?
    ): ColorBuffer = ColorBufferVulkan(this, width, height, contentScale, format, type, levels, multisample, session)
        .also { session?.track(it) }

    override fun createDepthBuffer(
        width: Int,
        height: Int,
        format: DepthFormat,
        multisample: BufferMultisample,
        session: Session?
    ): DepthBuffer = DepthBufferVulkan(this, width, height, format, multisample, session).also { session?.track(it) }

    override fun createBufferTexture(
        elementCount: Int,
        format: ColorFormat,
        type: ColorType,
        session: Session?
    ): BufferTexture = throw UnsupportedOperationException("buffer textures are not supported by the Vulkan backend")

    override fun createCubemap(
        width: Int,
        format: ColorFormat,
        type: ColorType,
        levels: Int,
        session: Session?
    ): Cubemap = notImplemented("createCubemap")

    override fun createVolumeTexture(
        width: Int,
        height: Int,
        depth: Int,
        format: ColorFormat,
        type: ColorType,
        levels: Int,
        session: Session?
    ): VolumeTexture = notImplemented("createVolumeTexture")

    override fun createResourceThread(session: Session?, f: () -> Unit): ResourceThread =
        notImplemented("createResourceThread")

    override fun createDrawThread(session: Session?): DrawThread = notImplemented("createDrawThread")

    override fun clear(color: ColorRGBa) {
        val target = activeRenderTarget as RenderTargetVulkan
        clearAttachments(target, null, color.toLinear(), 1.0, 0)
    }

    override fun createDynamicVertexBuffer(format: VertexFormat, vertexCount: Int, session: Session?): VertexBuffer =
        VertexBufferVulkan(this, format, vertexCount, session).also { session?.track(it) }

    override fun createStaticVertexBuffer(format: VertexFormat, buffer: Buffer, session: Session?): VertexBuffer {
        val bytes = buffer as ByteBuffer
        return VertexBufferVulkan(this, format, bytes.remaining() / format.size, session).also {
            it.write(bytes)
            session?.track(it)
        }
    }

    override fun createDynamicIndexBuffer(elementCount: Int, type: IndexType, session: Session?): IndexBuffer =
        IndexBufferVulkan(this, elementCount, type, session).also { session?.track(it) }

    override fun createShaderStorageBuffer(format: ShaderStorageFormat, session: Session?): ShaderStorageBuffer =
        ShaderStorageBufferVulkan(this, format, session).also { session?.track(it) }

    override fun drawVertexBuffer(
        shader: Shader,
        vertexBuffers: List<VertexBuffer>,
        drawPrimitive: DrawPrimitive,
        vertexOffset: Int,
        vertexCount: Int,
        verticesPerPatch: Int
    ): Unit = draw(shader, vertexBuffers, emptyList(), drawPrimitive, vertexOffset, vertexCount, 0, 1)

    override fun drawIndexedVertexBuffer(
        shader: Shader,
        indexBuffer: IndexBuffer,
        vertexBuffers: List<VertexBuffer>,
        drawPrimitive: DrawPrimitive,
        indexOffset: Int,
        indexCount: Int,
        verticesPerPatch: Int
    ): Unit = draw(shader, vertexBuffers, emptyList(), drawPrimitive, 0, indexCount, 0, 1, indexBuffer, indexOffset)

    override fun drawInstances(
        shader: Shader,
        vertexBuffers: List<VertexBuffer>,
        instanceAttributes: List<VertexBuffer>,
        drawPrimitive: DrawPrimitive,
        vertexOffset: Int,
        vertexCount: Int,
        instanceOffset: Int,
        instanceCount: Int,
        verticesPerPatch: Int
    ): Unit = draw(shader, vertexBuffers, instanceAttributes, drawPrimitive, vertexOffset, vertexCount, instanceOffset, instanceCount)

    override fun drawIndexedInstances(
        shader: Shader,
        indexBuffer: IndexBuffer,
        vertexBuffers: List<VertexBuffer>,
        instanceAttributes: List<VertexBuffer>,
        drawPrimitive: DrawPrimitive,
        indexOffset: Int,
        indexCount: Int,
        instanceOffset: Int,
        instanceCount: Int,
        verticesPerPatch: Int
    ): Unit = draw(
        shader, vertexBuffers, instanceAttributes, drawPrimitive, 0, indexCount, instanceOffset, instanceCount,
        indexBuffer, indexOffset
    )

    override fun setState(drawStyle: DrawStyle) {
        this.drawStyle = drawStyle
    }

    override fun destroyContext(context: Long) {
    }

    override val fontImageMapManager: FontMapManager by lazy { FontImageMapManager() }

    override val fontVectorMapManager: FontMapManager
        get() = notImplemented("fontVectorMapManager")

    override val activeRenderTarget: RenderTarget
        get() = targets.lastOrNull() ?: defaultRenderTarget ?: error("no render target is bound")

    override fun finish() = flush()

    /** submits the recorded work and waits for the GPU to finish it */
    fun flush() = recorder.flush()

    internal fun bindTarget(target: RenderTargetVulkan) {
        targets.addLast(target)
    }

    internal fun unbindTarget(target: RenderTargetVulkan) {
        check(targets.lastOrNull() === target) { "the render target that is unbound is not the one that was bound last" }
        targets.removeLast()
        endRendering(target)
    }

    /** records work outside of rendering, such as copies and clears of images, with [record] */
    internal fun transfer(record: (VkCommandBuffer) -> Unit) {
        endRendering()
        record(recorder.commandBuffer)
    }

    /** ends the rendering that is going on, only when it renders to [target] if that is given */
    internal fun endRendering(target: RenderTargetVulkan? = null) {
        val rendering = renderingTarget ?: return
        if (target != null && target !== rendering) return
        vkCmdEndRendering(recorder.commandBuffer)
        renderingTarget = null
    }

    /** begins rendering to [target] unless that is going on already, the contents of its attachments are kept */
    private fun beginRendering(target: RenderTargetVulkan): VkCommandBuffer {
        if (renderingTarget === target) return recorder.commandBuffer
        endRendering()
        val cmd = recorder.commandBuffer
        val colorBuffers = target.colorBuffers
        val depth = target.depthBuffer as DepthBufferVulkan?
        colorBuffers.forEach { it.image.prepare(cmd, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL) }
        depth?.image?.prepare(cmd, VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL)
        stackPush().use { stack ->
            val colors = VkRenderingAttachmentInfo.calloc(colorBuffers.size, stack)
            colorBuffers.forEachIndexed { i, colorBuffer ->
                colors[i]
                    .sType(VK_STRUCTURE_TYPE_RENDERING_ATTACHMENT_INFO)
                    .imageView(colorBuffer.image.view)
                    .imageLayout(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL)
                    .loadOp(VK_ATTACHMENT_LOAD_OP_LOAD)
                    .storeOp(VK_ATTACHMENT_STORE_OP_STORE)
            }
            fun depthAttachment() = VkRenderingAttachmentInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_RENDERING_ATTACHMENT_INFO)
                .imageView(depth!!.image.view)
                .imageLayout(VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL)
                .loadOp(VK_ATTACHMENT_LOAD_OP_LOAD)
                .storeOp(VK_ATTACHMENT_STORE_OP_STORE)

            val info = VkRenderingInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_RENDERING_INFO)
                .renderArea { it.extent().width(target.effectiveWidth).height(target.effectiveHeight) }
                .layerCount(1)
                .pColorAttachments(colors)
            if (depth != null && depth.format.hasDepth) info.pDepthAttachment(depthAttachment())
            if (depth != null && depth.format.hasStencil) info.pStencilAttachment(depthAttachment())
            vkCmdBeginRendering(cmd, info)
        }
        renderingTarget = target
        return cmd
    }

    /**
     * Clears the color attachment [index] of [target] to [color], all of them when [index] is null, and its depth and
     * stencil to [depth] and [stencil] when those are given. Write masks are ignored, as in the OpenGL driver.
     */
    internal fun clearAttachments(target: RenderTargetVulkan, index: Int?, color: ColorRGBa?, depth: Double?, stencil: Int?) {
        val cmd = beginRendering(target)
        val depthBuffer = target.depthBuffer as DepthBufferVulkan?
        val colorIndices = if (color == null) emptyList() else index?.let { listOf(it) } ?: target.colorBuffers.indices.toList()
        val depthAspects = if (depthBuffer == null) 0 else
            (if (depth != null && depthBuffer.format.hasDepth) VK_IMAGE_ASPECT_DEPTH_BIT else 0) or
                    (if (stencil != null && depthBuffer.format.hasStencil) VK_IMAGE_ASPECT_STENCIL_BIT else 0)
        val count = colorIndices.size + if (depthAspects != 0) 1 else 0
        if (count == 0) return
        stackPush().use { stack ->
            val attachments = VkClearAttachment.calloc(count, stack)
            colorIndices.forEachIndexed { i, attachment ->
                attachments[i].aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).colorAttachment(attachment)
                attachments[i].clearValue().color()
                    .float32(0, color!!.r.toFloat()).float32(1, color.g.toFloat())
                    .float32(2, color.b.toFloat()).float32(3, color.alpha.toFloat())
            }
            if (depthAspects != 0) {
                attachments[count - 1].aspectMask(depthAspects)
                attachments[count - 1].clearValue().depthStencil().depth((depth ?: 1.0).toFloat()).stencil(stencil ?: 0)
            }
            val rects = VkClearRect.calloc(1, stack)
            rects[0].layerCount(1).rect().extent().width(target.effectiveWidth).height(target.effectiveHeight)
            vkCmdClearAttachments(cmd, attachments, rects)
        }
    }

    /**
     * Draws [count] vertices from [first], or [count] indices of [indexBuffer] from [indexOffsetInBytes]. Triangle fans,
     * which MoltenVK doesn't have, and line loops, which Vulkan doesn't have, are drawn as triangle lists and line
     * strips of indices made on the CPU.
     */
    private fun draw(
        shader: Shader,
        vertexBuffers: List<VertexBuffer>,
        instanceAttributes: List<VertexBuffer>,
        primitive: DrawPrimitive,
        first: Int,
        count: Int,
        firstInstance: Int,
        instanceCount: Int,
        indexBuffer: IndexBuffer? = null,
        indexOffsetInBytes: Int = 0
    ) {
        if (count == 0 || instanceCount == 0) return
        // indexOffset is in bytes, as the OpenGL driver passes it to glDrawElements
        if (indexBuffer != null) {
            require(indexOffsetInBytes % indexBuffer.type.sizeInBytes == 0) {
                "the index offset of $indexOffsetInBytes bytes is not a multiple of the ${indexBuffer.type.sizeInBytes} bytes of an index"
            }
        }
        when (primitive) {
            DrawPrimitive.TRIANGLE_FAN, DrawPrimitive.LINE_LOOP -> {
                val original = if (indexBuffer == null) IntArray(count) { first + it } else
                    (indexBuffer as IndexBufferVulkan).readIndices(indexOffsetInBytes, count)
                val converted = if (primitive == DrawPrimitive.TRIANGLE_FAN) {
                    if (count < 3) return
                    IntArray((count - 2) * 3) { i ->
                        val triangle = i / 3
                        when (i % 3) {
                            0 -> original[0]
                            1 -> original[triangle + 1]
                            else -> original[triangle + 2]
                        }
                    }
                } else {
                    if (count < 2) return
                    original + original[0]
                }
                val convertedPrimitive = if (primitive == DrawPrimitive.TRIANGLE_FAN) DrawPrimitive.TRIANGLES else DrawPrimitive.LINE_STRIP
                record(shader, vertexBuffers, instanceAttributes, convertedPrimitive, 0, converted.size, firstInstance, instanceCount, null, 0, converted)
            }

            else -> record(shader, vertexBuffers, instanceAttributes, primitive, first, count, firstInstance, instanceCount, indexBuffer as IndexBufferVulkan?, indexOffsetInBytes, null)
        }
    }

    /**
     * Records a draw of [count] vertices from [first], or of [count] indices of [indexBuffer] from
     * [indexOffsetInBytes], or of the [generatedIndices].
     */
    private fun record(
        shader: Shader,
        vertexBuffers: List<VertexBuffer>,
        instanceAttributes: List<VertexBuffer>,
        primitive: DrawPrimitive,
        first: Int,
        count: Int,
        firstInstance: Int,
        instanceCount: Int,
        indexBuffer: IndexBufferVulkan?,
        indexOffsetInBytes: Int,
        generatedIndices: IntArray?
    ) {
        shader as ShaderVulkan
        val program = shader.program
        val target = activeRenderTarget as RenderTargetVulkan
        val style = drawStyle
        val buffers = (vertexBuffers + instanceAttributes).map { it as VertexBufferVulkan }

        if (program.unsupportedBindings.isNotEmpty()) {
            notImplemented("binding ${program.unsupportedBindings.joinToString { it.name }}")
        }

        val textures = textures(shader)
        val storageBuffers = storageBuffers(shader)
        val storageImages = storageImages(shader)
        if (textures.isNotEmpty()) {
            val depthImage = (target.depthBuffer as DepthBufferVulkan?)?.image
            textures.forEach { (binding, sampled) ->
                sampled.forEach { texture ->
                    require(texture.image !== depthImage && target.colorBuffers.none { it.image === texture.image }) {
                        "'${binding.name}' samples a buffer that is attached to the render target that is drawn to"
                    }
                }
            }
        }

        val pipeline = pipeline(program, vertexBuffers, instanceAttributes, primitive, target, style)

        // what the draw allocates fits after this, a flush would reset the allocations and the descriptor sets
        recorder.reserve(
            shader.stageValues.values.sumOf { recorder.uniformSize(it.block.size) },
            (generatedIndices?.size ?: 0) * 4L
        )
        val uniformOffsets = shader.stageValues.mapValues { (_, values) -> recorder.uniforms(values.buffer) }
        val generated = generatedIndices?.let { recorder.indices(it) }

        val set = descriptorSet(shader, textures, storageBuffers, storageImages)

        val cmd = beginRendering(target)
        stackPush().use { stack ->
            vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline)
            val dynamicOffsets = stack.mallocInt(program.dynamicUniformStages.size)
            program.dynamicUniformStages.forEach { dynamicOffsets.put(uniformOffsets.getValue(it).toInt()) }
            dynamicOffsets.flip()
            vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, program.pipelineLayout, 0, stack.longs(set), dynamicOffsets)
            recordDraw(cmd, stack, target, style, buffers, vertexBuffers.size, first, count, firstInstance, instanceCount, indexBuffer, indexOffsetInBytes, generated)
        }
        // what comes after the image atomics of the program sees them only after waiting for the GPU
        if (program.waitsForImageAtomics) flush()
    }

    /** the textures of each sampler binding of [shader], from the units the sampler uniforms chose */
    private fun textures(shader: ProgramShaderVulkan): List<Pair<DescriptorBinding, List<SampledTexture>>> {
        val program = shader.program
        if (program.samplerBindings.isEmpty()) return emptyList()
        return program.samplerBindings.map { binding ->
            binding to List(binding.count) { element ->
                when (val texture = shader.textureBindings.binding[shader.samplerUnit(binding.name, element)]) {
                    null -> unboundTexture.also { unboundTextureMade = true }
                    is SampledTexture -> texture
                    else -> notImplemented("sampling ${texture::class.simpleName}")
                }
            }
        }
    }

    /** the storage buffers bound to the storage buffer bindings of [shader] */
    private fun storageBuffers(shader: ProgramShaderVulkan): List<Pair<DescriptorBinding, ShaderStorageBufferVulkan>> {
        val program = shader.program
        if (program.storageBufferBindings.isEmpty()) return emptyList()
        return program.storageBufferBindings.map { binding ->
            binding to (shader.storageBuffers[binding.binding]
                ?: error("no buffer is bound to the storage buffer block '${binding.name}' of '${program.name}'"))
        }
    }

    /** the color buffers bound to the storage image bindings of [shader] */
    private fun storageImages(shader: ProgramShaderVulkan): List<Pair<DescriptorBinding, List<ColorBufferVulkan>>> {
        val program = shader.program
        if (program.storageImageBindings.isEmpty()) return emptyList()
        return program.storageImageBindings.map { binding ->
            val images = shader.storageImages[binding.binding]
                ?: error("no image is bound to the image '${binding.name}' of '${program.name}'")
            require(images.size == binding.count) { "'${binding.name}' has ${binding.count} images, ${images.size} were bound" }
            binding to images
        }
    }

    /**
     * The descriptor set of a draw or dispatch of [shader]: the uniform memory of the submission, [textures],
     * [storageBuffers] and [storageImages]. The offsets of the uniforms are given when it is bound, draws of a program
     * without textures, buffers and images share a set. Textures are put in the layout for sampling and images in the
     * general layout for reading and writing, outside of rendering.
     */
    private fun descriptorSet(
        shader: ProgramShaderVulkan,
        textures: List<Pair<DescriptorBinding, List<SampledTexture>>>,
        storageBuffers: List<Pair<DescriptorBinding, ShaderStorageBufferVulkan>>,
        storageImages: List<Pair<DescriptorBinding, List<ColorBufferVulkan>>> = emptyList()
    ): Long {
        val texturesToPrepare = textures.any { (_, sampled) -> sampled.any { it.image.layout != VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL } }
        if (texturesToPrepare || storageImages.isNotEmpty()) {
            transfer { cmd ->
                textures.forEach { (_, sampled) -> sampled.forEach { it.image.prepare(cmd, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL) } }
                // images that are read and written are put behind a barrier even when they are in the general layout
                storageImages.forEach { (_, images) -> images.forEach { it.image.prepare(cmd, VK_IMAGE_LAYOUT_GENERAL) } }
            }
        }
        val program = shader.program
        val setKey: Any = if (textures.isEmpty() && storageBuffers.isEmpty() && storageImages.isEmpty()) program else DescriptorSetKey(
            program,
            textures.flatMap { (_, sampled) -> sampled.map { it.sampledView to samplers.sampler(it.samplerKey) } },
            storageBuffers.map { it.second.buffer.buffer },
            storageImages.flatMap { (_, images) -> images.map { it.image.view } }
        )
        return recorder.cachedDescriptorSet(setKey, program.descriptorSetLayout) { set ->
            writeDescriptorSet(set, shader, textures, storageBuffers, storageImages)
        }
    }

    /** what a descriptor set holds besides the uniform memory: the views and samplers of textures, buffers and images */
    private data class DescriptorSetKey(
        val program: ProgramVulkan,
        val textures: List<Pair<Long, Long>>,
        val buffers: List<Long>,
        val images: List<Long>
    )

    /** records a dispatch of [shader] of [x] by [y] by [z] work groups, between barriers with all other work */
    internal fun dispatch(shader: ComputeShaderVulkan, x: Int, y: Int, z: Int, barriers: Boolean = true) {
        val program = shader.program
        if (program.unsupportedBindings.isNotEmpty()) {
            notImplemented("binding ${program.unsupportedBindings.joinToString { it.name }}")
        }
        val textures = textures(shader)
        val storageBuffers = storageBuffers(shader)
        val storageImages = storageImages(shader)
        recorder.reserve(shader.stageValues.values.sumOf { recorder.uniformSize(it.block.size) }, 0)
        val uniformOffsets = shader.stageValues.mapValues { (_, values) -> recorder.uniforms(values.buffer) }
        val set = descriptorSet(shader, textures, storageBuffers, storageImages)
        transfer { cmd ->
            if (barriers) {
                memoryBarrier(
                    cmd, VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT, VK_ACCESS_2_MEMORY_WRITE_BIT,
                    VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_MEMORY_READ_BIT or VK_ACCESS_2_MEMORY_WRITE_BIT
                )
            }
            vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, program.computePipeline)
            stackPush().use { stack ->
                val dynamicOffsets = stack.mallocInt(program.dynamicUniformStages.size)
                program.dynamicUniformStages.forEach { dynamicOffsets.put(uniformOffsets.getValue(it).toInt()) }
                dynamicOffsets.flip()
                vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, program.pipelineLayout, 0, stack.longs(set), dynamicOffsets)
            }
            vkCmdDispatch(cmd, x, y, z)
            if (barriers) {
                memoryBarrier(
                    cmd, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_MEMORY_WRITE_BIT,
                    VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT, VK_ACCESS_2_MEMORY_READ_BIT or VK_ACCESS_2_MEMORY_WRITE_BIT
                )
            }
        }
        // what comes after the image atomics of the program sees them only after waiting for the GPU
        if (program.waitsForImageAtomics) flush()
    }

    /**
     * Records the dispatches of [pipeline] with barriers only where it needs them: one after all work before the
     * pipeline, one between compute shaders before each stage after the first, and one before all work after the
     * pipeline. The dispatches of a stage have none between them.
     */
    override fun executeComputePipeline(pipeline: ComputePipeline, times: Int) {
        var first = true
        repeat(times) {
            for (stage in pipeline.stages) {
                transfer { cmd ->
                    if (first) {
                        memoryBarrier(
                            cmd, VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT, VK_ACCESS_2_MEMORY_WRITE_BIT,
                            VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_MEMORY_READ_BIT or VK_ACCESS_2_MEMORY_WRITE_BIT
                        )
                    } else {
                        memoryBarrier(
                            cmd, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_MEMORY_WRITE_BIT,
                            VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_MEMORY_READ_BIT or VK_ACCESS_2_MEMORY_WRITE_BIT
                        )
                    }
                }
                first = false
                for (dispatch in stage.dispatches) {
                    val shader = dispatch.shader() as? ComputeShaderVulkan
                        ?: error("only compute shaders of the Vulkan backend can be dispatched")
                    dispatch(shader, dispatch.width, dispatch.height, dispatch.depth, barriers = false)
                }
            }
        }
        transfer { cmd ->
            memoryBarrier(
                cmd, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_MEMORY_WRITE_BIT,
                VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT, VK_ACCESS_2_MEMORY_READ_BIT or VK_ACCESS_2_MEMORY_WRITE_BIT
            )
        }
    }

    /** writes the uniform memory of the submission, [textures], [storageBuffers] and [storageImages] to [set] */
    private fun writeDescriptorSet(
        set: Long,
        shader: ProgramShaderVulkan,
        textures: List<Pair<DescriptorBinding, List<SampledTexture>>>,
        storageBuffers: List<Pair<DescriptorBinding, ShaderStorageBufferVulkan>>,
        storageImages: List<Pair<DescriptorBinding, List<ColorBufferVulkan>>>
    ) {
        val program = shader.program
        stackPush().use { stack ->
            val uniformStages = program.dynamicUniformStages
            val writes = VkWriteDescriptorSet.calloc(uniformStages.size + textures.size + storageBuffers.size + storageImages.size, stack)
            uniformStages.forEachIndexed { i, type ->
                val bufferInfo = VkDescriptorBufferInfo.calloc(1, stack)
                bufferInfo[0].buffer(recorder.uniformBuffer).offset(0).range(shader.stageValues.getValue(type).block.size.toLong())
                writes[i]
                    .sType(VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET)
                    .dstSet(set)
                    .dstBinding(program.layout.defaultUniformBlockBinding(type)!!)
                    .descriptorType(VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER_DYNAMIC)
                    .descriptorCount(1)
                    .pBufferInfo(bufferInfo)
            }
            textures.forEachIndexed { i, (binding, sampled) ->
                val imageInfo = VkDescriptorImageInfo.calloc(sampled.size, stack)
                sampled.forEachIndexed { element, texture ->
                    imageInfo[element]
                        .sampler(samplers.sampler(texture.samplerKey))
                        .imageView(texture.sampledView)
                        .imageLayout(VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL)
                }
                writes[uniformStages.size + i]
                    .sType(VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET)
                    .dstSet(set)
                    .dstBinding(binding.binding)
                    .descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                    .descriptorCount(sampled.size)
                    .pImageInfo(imageInfo)
            }
            storageBuffers.forEachIndexed { i, (binding, buffer) ->
                val bufferInfo = VkDescriptorBufferInfo.calloc(1, stack)
                bufferInfo[0].buffer(buffer.buffer.buffer).offset(0).range(VK_WHOLE_SIZE)
                writes[uniformStages.size + textures.size + i]
                    .sType(VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET)
                    .dstSet(set)
                    .dstBinding(binding.binding)
                    .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
                    .descriptorCount(1)
                    .pBufferInfo(bufferInfo)
            }
            storageImages.forEachIndexed { i, (binding, images) ->
                val imageInfo = VkDescriptorImageInfo.calloc(images.size, stack)
                images.forEachIndexed { element, image ->
                    imageInfo[element].imageView(image.image.view).imageLayout(VK_IMAGE_LAYOUT_GENERAL)
                }
                writes[uniformStages.size + textures.size + storageBuffers.size + i]
                    .sType(VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET)
                    .dstSet(set)
                    .dstBinding(binding.binding)
                    .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                    .descriptorCount(images.size)
                    .pImageInfo(imageInfo)
            }
            vkUpdateDescriptorSets(device.device, writes, null)
        }
    }

    /** records the viewport, scissor, buffers and draw call of a draw whose pipeline and descriptor set are bound */
    private fun recordDraw(
        cmd: VkCommandBuffer,
        stack: org.lwjgl.system.MemoryStack,
        target: RenderTargetVulkan,
        style: DrawStyle,
        buffers: List<VertexBufferVulkan>,
        vertexBufferCount: Int,
        first: Int,
        count: Int,
        firstInstance: Int,
        instanceCount: Int,
        indexBuffer: IndexBufferVulkan?,
        indexOffsetInBytes: Int,
        generated: Pair<Long, Long>?
    ) {
        val width = target.effectiveWidth
        val height = target.effectiveHeight
        val viewport = VkViewport.calloc(1, stack)
        viewport[0].x(0f).y(0f).width(width.toFloat()).height(height.toFloat()).minDepth(0f).maxDepth(1f)
        vkCmdSetViewport(cmd, 0, viewport)

        // the pixels whose centers lie inside the clip, counted from the bottom row as in the OpenGL driver
        val scissor = VkRect2D.calloc(1, stack)
        val clip = style.clip
        if (clip != null) {
            val scale = target.contentScale
            val x0 = (min(clip.x, clip.x + clip.width) * scale).roundToInt().coerceIn(0, width)
            val x1 = (max(clip.x, clip.x + clip.width) * scale).roundToInt().coerceIn(0, width)
            val top = (min(clip.y, clip.y + clip.height) * scale).roundToInt()
            val bottom = (max(clip.y, clip.y + clip.height) * scale).roundToInt()
            val y0 = (height - bottom).coerceIn(0, height)
            val y1 = (height - top).coerceIn(0, height)
            scissor[0].offset { it.x(x0).y(y0) }.extent { it.width(x1 - x0).height(y1 - y0) }
        } else {
            scissor[0].extent { it.width(width).height(height) }
        }
        vkCmdSetScissor(cmd, 0, scissor)

        // the ranges the draw reads are made valid in the memory of each buffer, all of it for indexed draws
        val handles = stack.mallocLong(buffers.size)
        val offsets = stack.mallocLong(buffers.size)
        buffers.forEachIndexed { i, buffer ->
            val stride = buffer.vertexFormat.size.toLong()
            val perInstance = i >= vertexBufferCount
            val binding = when {
                perInstance -> buffer.memory.prepare(firstInstance * stride, (firstInstance + instanceCount) * stride)
                indexBuffer != null || generated != null -> buffer.memory.prepare()
                else -> buffer.memory.prepare(first * stride, (first + count) * stride)
            }
            handles.put(binding.buffer)
            offsets.put(binding.offset)
        }
        handles.flip()
        offsets.flip()
        vkCmdBindVertexBuffers(cmd, 0, handles, offsets)
        if (generated != null) {
            vkCmdBindIndexBuffer(cmd, generated.first, generated.second, VK_INDEX_TYPE_UINT32)
            vkCmdDrawIndexed(cmd, count, instanceCount, 0, 0, firstInstance)
        } else if (indexBuffer != null) {
            val indexBytes = indexOffsetInBytes.toLong() + count.toLong() * indexBuffer.type.sizeInBytes
            val binding = indexBuffer.memory.prepare(indexOffsetInBytes.toLong(), indexBytes)
            vkCmdBindIndexBuffer(cmd, binding.buffer, binding.offset + indexOffsetInBytes, indexBuffer.indexType)
            vkCmdDrawIndexed(cmd, count, instanceCount, 0, 0, firstInstance)
        } else {
            vkCmdDraw(cmd, count, instanceCount, first, firstInstance)
        }
    }

    /** the inputs of the last pipeline that was chosen and the pipeline, see [pipeline] */
    private class LastPipeline(
        val program: ProgramVulkan,
        val vertexFormats: List<VertexFormat>,
        val instanceFormats: List<VertexFormat>,
        val primitive: DrawPrimitive,
        val target: RenderTargetVulkan,
        val targetVersion: Int,
        val key: PipelineKey,
        val pipeline: Long
    )

    private var lastPipeline: LastPipeline? = null

    /**
     * The pipeline a draw with these buffers, primitive, target and style needs. Draws in a row are often made with
     * the same: the inputs are compared to those of the last draw first, which costs less than making a key and
     * looking it up.
     */
    private fun pipeline(
        program: ProgramVulkan,
        vertexBuffers: List<VertexBuffer>,
        instanceAttributes: List<VertexBuffer>,
        primitive: DrawPrimitive,
        target: RenderTargetVulkan,
        style: DrawStyle
    ): Long {
        val last = lastPipeline
        if (last != null && last.program === program && last.primitive == primitive && last.target === target &&
            last.targetVersion == target.version && sameFormats(last.vertexFormats, vertexBuffers) &&
            sameFormats(last.instanceFormats, instanceAttributes) && sameStyle(last.key, style, target)
        ) {
            return last.pipeline
        }
        val key = pipelineKey(program, vertexBuffers, instanceAttributes, primitive, target, style)
        val pipeline = pipelines.pipeline(key)
        lastPipeline = LastPipeline(
            program, vertexBuffers.map { it.vertexFormat }, instanceAttributes.map { it.vertexFormat },
            primitive, target, target.version, key, pipeline
        )
        return pipeline
    }

    private fun sameFormats(formats: List<VertexFormat>, buffers: List<VertexBuffer>): Boolean {
        if (formats.size != buffers.size) return false
        for (i in formats.indices) if (formats[i] !== buffers[i].vertexFormat) return false
        return true
    }

    /** does [style] ask for the state of [key]? */
    private fun sameStyle(key: PipelineKey, style: DrawStyle, target: RenderTargetVulkan): Boolean {
        if (key.depthTestPass != style.depthTestPass || key.depthWrite != style.depthWrite ||
            key.cullTestPass != style.cullTestPass || key.depthRange != style.depthRange ||
            key.colorWriteMask != colorWriteMask(style.channelWriteMask)
        ) return false
        for (i in key.blendModes.indices) {
            if (key.blendModes[i] != blendMode(style, target, i)) return false
        }
        val (front, back) = stencilKeys(style)
        return key.frontStencil == front && key.backStencil == back
    }

    private fun blendMode(style: DrawStyle, target: RenderTargetVulkan, attachment: Int): BlendMode =
        if (style.alphaToCoverage) BlendMode.REPLACE else style.blendMode ?: target.blendModes[attachment]

    private fun colorWriteMask(mask: ChannelMask): Int =
        (if (mask.red) VK_COLOR_COMPONENT_R_BIT else 0) or (if (mask.green) VK_COLOR_COMPONENT_G_BIT else 0) or
                (if (mask.blue) VK_COLOR_COMPONENT_B_BIT else 0) or (if (mask.alpha) VK_COLOR_COMPONENT_A_BIT else 0)

    /** the pipeline key of a draw with these buffers, primitive, target and style */
    private fun pipelineKey(
        program: ProgramVulkan,
        vertexBuffers: List<VertexBuffer>,
        instanceAttributes: List<VertexBuffer>,
        primitive: DrawPrimitive,
        target: RenderTargetVulkan,
        style: DrawStyle
    ): PipelineKey {
        val formats = VertexFormatsKey(vertexBuffers.map { it.vertexFormat }, instanceAttributes.map { it.vertexFormat })
        val (bindings, attributes) = program.vertexLayouts.getOrPut(formats) { vertexLayout(program, formats) }
        val colorBuffers = target.colorBuffers
        val depth = target.depthBuffer as DepthBufferVulkan?
        val (front, back) = stencilKeys(style)
        return PipelineKey(
            program = program,
            bindings = bindings,
            attributes = attributes,
            topology = topology(primitive),
            colorFormats = colorBuffers.map { it.image.format },
            depthFormat = depth?.image?.format ?: VK_FORMAT_UNDEFINED,
            hasStencil = depth?.format?.hasStencil == true,
            blendModes = colorBuffers.indices.map { blendMode(style, target, it) },
            colorWriteMask = colorWriteMask(style.channelWriteMask),
            depthTestPass = style.depthTestPass,
            depthWrite = style.depthWrite,
            cullTestPass = style.cullTestPass,
            frontStencil = front,
            backStencil = back,
            depthRange = style.depthRange
        )
    }

    /** the vertex buffer bindings and attributes of [program] for buffers of [formats] */
    private fun vertexLayout(program: ProgramVulkan, formats: VertexFormatsKey): Pair<List<VertexBindingKey>, List<VertexAttributeKey>> {
        val bindings = mutableListOf<VertexBindingKey>()
        val attributes = mutableListOf<VertexAttributeKey>()
        // attributes are named a_ in vertex buffers and i_ in instance attribute buffers, as in the OpenGL driver
        (formats.vertexFormats.map { it to "a" } + formats.instanceFormats.map { it to "i" }).forEachIndexed { binding, (format, prefix) ->
            bindings += VertexBindingKey(binding, format.size, prefix == "i")
            for (item in format.items) {
                val location = program.layout.vertexInputs["${prefix}_${item.attribute}"] ?: continue
                val (columns, columnSize) = vertexColumns(item.type)
                for (element in 0 until item.arraySize) {
                    for (column in 0 until columns) {
                        attributes += VertexAttributeKey(
                            location + element * columns + column, binding, vertexFormat(item.type),
                            item.offset + element * item.type.sizeInBytes + column * columnSize
                        )
                    }
                }
            }
        }
        return bindings to attributes
    }

    /**
     * The stencil of front and back faces as the OpenGL driver sets it: [DrawStyle.stencil] for both when the front
     * and back stencils are the same object, which is off when its test is disabled, else each of them
     */
    private fun stencilKeys(style: DrawStyle): Pair<StencilKey?, StencilKey?> =
        if (style.frontStencil === style.backStencil) {
            if (style.stencil.stencilTest == StencilTest.DISABLED) null to null
            else StencilKey.of(style.stencil).let { it to it }
        } else {
            StencilKey.of(style.frontStencil) to StencilKey.of(style.backStencil)
        }

    override fun close() {
        flush()
        if (unboundTextureMade) unboundTexture.image.close()
        samplers.close()
        pipelines.close()
        recorder.close()
        compiler.close()
        device.close()
    }

    /**
     * Orders all memory writes of the work before after all accesses after. The driver puts barriers where it knows
     * they are needed, this one is for what it doesn't know about, the kinds of [barriers] are not told apart.
     */
    override fun memoryBarrier(barriers: Set<MemoryBarrier>) {
        if (barriers.isEmpty()) return
        transfer { cmd ->
            memoryBarrier(
                cmd, VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT, VK_ACCESS_2_MEMORY_WRITE_BIT,
                VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT, VK_ACCESS_2_MEMORY_READ_BIT or VK_ACCESS_2_MEMORY_WRITE_BIT
            )
        }
    }

    override fun createGpuTimer(): GpuTimer = UnsupportedGpuTimer()

    override fun internalShaderResource(resourceId: String): String = notImplemented("internalShaderResource")
}
