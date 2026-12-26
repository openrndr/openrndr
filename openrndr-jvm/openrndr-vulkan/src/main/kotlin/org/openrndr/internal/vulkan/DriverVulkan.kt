@file:Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")

package org.openrndr.internal.vulkan

import org.lwjgl.system.MemoryStack.stackPush
import org.lwjgl.vulkan.*
import org.lwjgl.vulkan.VK10.*
import org.lwjgl.vulkan.VK13.*
import io.github.oshai.kotlinlogging.KotlinLogging
import org.openrndr.internal.DrawPipelineExecutor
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

private val logger = KotlinLogging.logger { }

internal fun notImplemented(what: String): Nothing = TODO("Vulkan backend: $what is not implemented yet")

internal val nextContextID = java.util.concurrent.atomic.AtomicLong(1L shl 40)

/**
 * The Vulkan backend of openrndr. It draws to render targets headless: draws and transfers are recorded in one command
 * buffer that is submitted when the CPU needs the results, at [finish], when reading a color buffer, or when changing
 * a vertex buffer that recorded draws use.
 *
 * Clip space is mapped to pixels as in OpenGL, y up and the bottom row first in memory, so that images, texture
 * coordinates and `gl_FragCoord` agree with the OpenGL driver. Presenting to a window flips the image. Clip space depth
 * goes from -1 to 1 as in OpenGL, or from 0 to 1 for draw styles with [DepthRange.ZERO_TO_ONE].
 *
 * Geometry and tessellation shaders, atomic counter buffers and buffer textures are not supported, they are
 * deprecated. Vector font maps throw, as they do with the OpenGL driver.
 *
 * Draw threads and resource threads record on threads of their own, each with a context: a recorder with its command
 * pool and memory, its bound render targets and draw style, and its own [contextID], so that sessions, compute style
 * managers and what else is kept per context are its own, as with the contexts of the OpenGL driver. Their submissions
 * go to the one queue of the device in the order they are submitted. Buffers, textures and shaders are shared, with the
 * rule of the OpenGL driver: a thread calls [finish] before another thread uses what it wrote, drew to or drew with,
 * and a resource is used by one thread at a time. Threads without a context of their own, as the thread that made the
 * driver, share the first context.
 */
class DriverVulkan(val device: VulkanDevice = VulkanDevice()) : Driver, ComputePipelineExecutor, DrawPipelineExecutor,
    DmaBufImporterFactory, IOSurfaceImporterFactory, VulkanImageImporterFactory, AutoCloseable {
    val compiler = ShaderCompilerVulkan()
    val pipelines = PipelineCacheVulkan(device)
    val samplers = SamplerCacheVulkan(device)

    /** the thread that made the driver, its context is found without looking it up */
    private val mainThread = Thread.currentThread()
    private val mainContext = ContextVulkan(this)
    private val threadContexts = ThreadLocal<ContextVulkan?>()

    /** the contexts of threads, to close those that are left when the driver is closed */
    private val contexts = java.util.concurrent.CopyOnWriteArrayList<ContextVulkan>()

    /** the resource threads that run, interrupted when the driver is closed */
    internal val resourceThreads = java.util.concurrent.CopyOnWriteArrayList<ResourceThreadVulkan>()

    /** the draw threads that run, stopped when the driver is closed */
    internal val drawThreads = java.util.concurrent.CopyOnWriteArrayList<DrawThreadVulkan>()

    /** the context of the calling thread: its own when it was given one with [enterContext], else the first */
    internal val context: ContextVulkan
        get() = if (Thread.currentThread() === mainThread) mainContext else threadContexts.get() ?: mainContext

    /** gives the calling thread a context of its own, until [leaveContext] */
    internal fun enterContext(): ContextVulkan {
        check(threadContexts.get() == null) { "the thread has a context already" }
        return ContextVulkan(this).also {
            threadContexts.set(it)
            contexts += it
            // what asks for the active target without having bound one, as render targets made without a content
            // scale do, finds a target of one pixel, as the threads of the OpenGL driver find their hidden window
            val target = createRenderTarget(1, 1, 1.0, BufferMultisample.Disabled, null)
            target.attach(createColorBuffer(1, 1, 1.0, ColorFormat.RGBa, ColorType.UINT8, BufferMultisample.Disabled, 1, null))
            target.bind()
            it.ownTarget = target
        }
    }

    /** waits for the work of the context of the calling thread and closes it, what it made stays */
    internal fun leaveContext() {
        val context = threadContexts.get() ?: return
        context.ownTarget?.let { target ->
            context.ownTarget = null
            // targets the thread left bound are above it
            if (context.targets.lastOrNull() === target) target.unbind()
            val colorBuffer = target.colorBuffer(0)
            target.detachColorAttachments()
            target.destroy()
            colorBuffer.destroy()
        }
        threadContexts.remove()
        contexts -= context
        context.close()
    }

    /** the recorder of the calling thread */
    val recorder: CommandRecorderVulkan get() = context.recorder
    internal val timestamps: TimestampsVulkan get() = context.timestamps

    /**
     * What unbound samplers sample, a texel of (0, 0, 0, 1) as in OpenGL, by the dimensionality of the sampler: one
     * texture of each is made when a sampler of it is unbound
     */
    private val unboundTextures = HashMap<ImageDim, SampledTexture>()

    private fun unboundTexture(dim: ImageDim): SampledTexture = synchronized(unboundTextures) { unboundTextures.getOrPut(dim) {
        val (kind, layers) = when (dim) {
            ImageDim.D2 -> ImageKind.TEXTURE_2D to 1
            ImageDim.D2_ARRAY -> ImageKind.TEXTURE_2D_ARRAY to 1
            ImageDim.CUBE -> ImageKind.CUBE to 6
            ImageDim.CUBE_ARRAY -> ImageKind.CUBE_ARRAY to 6
            ImageDim.D3 -> ImageKind.TEXTURE_3D to 1
        }
        object : SampledTexture {
            override val image = VulkanImage(
                device, 1, 1, VK_FORMAT_R8G8B8A8_UNORM, VK_IMAGE_USAGE_SAMPLED_BIT or VK_IMAGE_USAGE_TRANSFER_DST_BIT,
                kind = kind, layers = layers
            )
            override val sampledView get() = image.view
            override val samplerKey = SamplerKey()
        }.also { texture ->
            // cleared by a submission of its own that is waited for: the texture is sampled by all threads, whose
            // submissions don't wait for what another thread has recorded
            device.submit { cmd ->
                val image = texture.image
                image.prepare(cmd, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
                stackPush().use { stack ->
                    val clear = VkClearColorValue.calloc(stack).float32(3, 1f)
                    val range = VkImageSubresourceRange.calloc(stack)
                        .aspectMask(image.aspect).baseMipLevel(0).levelCount(1).baseArrayLayer(0).layerCount(layers)
                    vkCmdClearColorImage(cmd, image.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, clear, range)
                }
                image.prepare(cmd, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL)
            }
        }
    } }

    private val targets: ArrayDeque<RenderTargetVulkan> get() = context.targets

    /** the target used when none is bound, the application's window when there is one */
    var defaultRenderTarget: RenderTargetVulkan? = null

    /** the target rendering was begun to by the calling thread, null when no rendering is going on */
    private var renderingTarget: RenderTargetVulkan?
        get() = context.renderingTarget
        set(value) {
            context.renderingTarget = value
        }

    /**
     * Is the depth buffer of the rendering that is going on only read? Then draws that don't write depth or stencil
     * sample it while they test against it, see [beginRendering]
     */
    private var renderingReadsDepth: Boolean
        get() = context.renderingReadsDepth
        set(value) {
            context.renderingReadsDepth = value
        }

    private var drawStyle: DrawStyle
        get() = context.drawStyle
        set(value) {
            context.drawStyle = value
        }

    override fun enableErrorChecking() {
    }

    /**
     * Unique for each driver, values kept per context, like the compute style manager, are not shared with a driver
     * that came before on a device at the same address
     */
    override val contextID: Long get() = context.contextID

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
    /** vertex shaders can choose the layer of layered attachments with gl_Layer when the device can */
    override fun shaderConfiguration(type: ShaderType): String = """
        #version 450
        ${if (type == ShaderType.VERTEX && device.hasVertexLayer) "#extension GL_ARB_shader_viewport_layer_array : enable" else ""}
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
        CommandVulkan(vertexCount, instanceCount, baseVertex, baseInstance)

    override fun createIndexedCommand(
        vertexCount: UInt,
        instanceCount: UInt,
        firstIndex: UInt,
        baseVertex: Int,
        baseInstance: UInt
    ): IndexedCommand = IndexedCommandVulkan(vertexCount, instanceCount, firstIndex, baseVertex, baseInstance)

    override fun createCommandBuffer(size: UInt, session: Session?): CommandBuffer<Command> =
        CommandBufferVulkan(this, size, session, Command::class).also { session?.track(it) }

    override fun createIndexedCommandBuffer(size: UInt, session: Session?): CommandBuffer<IndexedCommand> =
        CommandBufferVulkan(this, size, session, IndexedCommand::class).also { session?.track(it) }

    override fun drawCommandBuffer(
        shader: Shader,
        commandBuffer: CommandBuffer<Command>,
        vertexBuffers: List<VertexBuffer>,
        instanceAttributes: List<VertexBuffer>,
        primitiveType: DrawPrimitive,
        commandCount: Int,
        commandBufferIndex: Int
    ) = drawIndirect(shader, commandBuffer, vertexBuffers, instanceAttributes, primitiveType, commandCount, commandBufferIndex, null)

    override fun drawIndexedCommandBuffer(
        shader: Shader,
        indexBuffer: IndexBuffer,
        commandBuffer: CommandBuffer<IndexedCommand>,
        vertexBuffers: List<VertexBuffer>,
        instanceAttributes: List<VertexBuffer>,
        primitiveType: DrawPrimitive,
        commandCount: Int,
        commandBufferIndex: Int
    ) = drawIndirect(shader, commandBuffer, vertexBuffers, instanceAttributes, primitiveType, commandCount, commandBufferIndex, indexBuffer)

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
    ): ArrayCubemap = ArrayCubemapVulkan(this, width, layers, format, type, levels, session).also { session?.track(it) }

    override fun createArrayTexture(
        width: Int,
        height: Int,
        layers: Int,
        format: ColorFormat,
        type: ColorType,
        levels: Int,
        session: Session?
    ): ArrayTexture = ArrayTextureVulkan(this, width, height, layers, format, type, levels, session).also { session?.track(it) }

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
    ): Cubemap = CubemapVulkan(this, width, format, type, levels, session).also { session?.track(it) }

    override fun createVolumeTexture(
        width: Int,
        height: Int,
        depth: Int,
        format: ColorFormat,
        type: ColorType,
        levels: Int,
        session: Session?
    ): VolumeTexture = VolumeTextureVulkan(this, width, height, depth, format, type, levels, session).also { session?.track(it) }

    /** runs [f] on a thread of its own with a context of its own, see [ResourceThreadVulkan] */
    override fun createResourceThread(session: Session?, f: () -> Unit): ResourceThread =
        ResourceThreadVulkan(this, f)

    /** starts a thread with a context and a drawer of its own, see [DrawThreadVulkan] */
    override fun createDrawThread(session: Session?): DrawThread = DrawThreadVulkan(this)

    override fun createDmaBufImporter(): DmaBufImporter? = DmaBufImporterVulkan.createOrNull(this)

    override fun createIOSurfaceImporter(): IOSurfaceImporter? = IOSurfaceImporterVulkan.createOrNull(this)

    override fun createVulkanImageImporter(): VulkanImageImporter = VulkanImageImporterVulkan(this)

    /** the work threads left for the main thread, see [runOnMainThread] */
    private val mainThreadWork = java.util.concurrent.ConcurrentLinkedQueue<() -> Unit>()

    /** wakes the loop of the application when work is left for the main thread, null without an application */
    var onMainThreadWork: (() -> Unit)? = null

    /**
     * Leaves [f] for the main thread, which runs it between frames in [processMainThreadWork]. Without an application
     * the owner of the driver calls [processMainThreadWork].
     */
    fun runOnMainThread(f: () -> Unit) {
        mainThreadWork.add(f)
        onMainThreadWork?.invoke()
    }

    /** runs the work other threads left for the main thread, on the main thread, and what that work leaves */
    fun processMainThreadWork() {
        while (true) {
            val f = mainThreadWork.poll() ?: return
            f()
        }
    }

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
    ): Unit = draw(
        shader, vertexBuffers, emptyList(), drawPrimitive, 0, indexCount, 0, 1,
        indexBuffer, indexOffset * indexBuffer.type.sizeInBytes
    )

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
        indexBuffer, indexOffset * indexBuffer.type.sizeInBytes
    )

    override fun setState(drawStyle: DrawStyle) {
        this.drawStyle = drawStyle
    }

    override fun destroyContext(context: Long) {
    }

    override val fontImageMapManager: FontMapManager by lazy { FontImageMapManager() }

    /** vector font maps aren't implemented by the OpenGL driver either */
    override val fontVectorMapManager: FontMapManager
        get() = notImplemented("fontVectorMapManager")

    /**
     * The target the calling thread bound last. Without one the first context draws to [defaultRenderTarget]; draw
     * threads and resource threads have a target of one pixel of their own, they have no window.
     */
    override val activeRenderTarget: RenderTarget
        get() {
            val context = context
            return context.targets.lastOrNull() ?: (if (context === mainContext) defaultRenderTarget else null)
            ?: error("no render target is bound")
        }

    override fun finish() = flush()

    /** submits the recorded work and waits for the GPU to finish it */
    fun flush() {
        counts.flushes++
        recorder.flush()
    }

    /** counts of what the driver recorded, for finding out where time goes; they only increase */
    class Counts {
        /** renderings begun, each loads and stores the attachments of its target */
        var renderings = 0L

        /** renderings ended by work outside of rendering, such as layout transitions of textures, copies and clears */
        var renderingsBrokenByTransfers = 0L

        /** clears recorded inside of rendering, after the attachments were loaded */
        var clearsInRendering = 0L

        /** clears applied as the load operations of the rendering that follows them */
        var clearsDeferred = 0L

        /** draws and dispatches */
        var draws = 0L
        var dispatches = 0L

        /** waits of the CPU for the GPU */
        var flushes = 0L

        /** descriptor sets written, sets of the same resources are written once a submission */
        var descriptorSetsWritten = 0L

        /** transitions of textures and images before draws and dispatches, outside of rendering */
        var resourceTransitions = 0L

        /**
         * draws of draw pipelines prepared again, after the values or the structure of their styles changed, see
         * [DrawPipelineVulkan]
         */
        var drawsPreparedAgain = 0L

        /**
         * draws of draw pipelines prepared for the first time, and those of them that took the prepared draw of a draw
         * of a pipeline that is gone, see [DrawPipelineVulkan]
         */
        var drawsPreparedNew = 0L
        var drawsPreparedReused = 0L

        /** the counts since [before], per frame of [frames] frames */
        fun perFrame(before: Counts, frames: Int): String {
            fun f(now: Long, then: Long) = "%.1f".format((now - then) / frames.toDouble())
            return "renderings=${f(renderings, before.renderings)} broken=${f(renderingsBrokenByTransfers, before.renderingsBrokenByTransfers)} " +
                    "clears=${f(clearsInRendering, before.clearsInRendering)} deferred=${f(clearsDeferred, before.clearsDeferred)} " +
                    "draws=${f(draws, before.draws)} dispatches=${f(dispatches, before.dispatches)} flushes=${f(flushes, before.flushes)} " +
                    "prepared=${f(drawsPreparedAgain, before.drawsPreparedAgain)} new=${f(drawsPreparedNew, before.drawsPreparedNew)} " +
                    "reused=${f(drawsPreparedReused, before.drawsPreparedReused)}"
        }

        fun copy() = Counts().also {
            it.renderings = renderings; it.renderingsBrokenByTransfers = renderingsBrokenByTransfers
            it.clearsInRendering = clearsInRendering; it.clearsDeferred = clearsDeferred
            it.draws = draws; it.dispatches = dispatches; it.flushes = flushes
            it.drawsPreparedAgain = drawsPreparedAgain
            it.drawsPreparedNew = drawsPreparedNew; it.drawsPreparedReused = drawsPreparedReused
        }

        override fun toString() = "renderings=$renderings broken=$renderingsBrokenByTransfers clears=$clearsInRendering deferred=$clearsDeferred draws=$draws dispatches=$dispatches flushes=$flushes sets=$descriptorSetsWritten transitions=$resourceTransitions prepared=$drawsPreparedAgain new=$drawsPreparedNew reused=$drawsPreparedReused"
    }

    /** the counts of the calling thread's context */
    val counts: Counts get() = context.counts

    internal fun bindTarget(target: RenderTargetVulkan) {
        targets.addLast(target)
    }

    /**
     * Unbinds [target], which ends its rendering. Its attachments are put in the layout for sampling right away: passes
     * that sample them then don't end their own rendering to transition them.
     */
    internal fun unbindTarget(target: RenderTargetVulkan) {
        check(targets.lastOrNull() === target) { "the render target that is unbound is not the one that was bound last" }
        targets.removeLast()
        endRendering(target)
        val depth = target.depthBuffer as DepthBufferVulkan?
        val images = target.attachmentViews.map { it.image } + listOfNotNull(depth?.image)
        if (images.any { it.layout != it.sampledLayout && it.layout != VK_IMAGE_LAYOUT_UNDEFINED }) {
            transfer { cmd -> images.forEach { if (it.layout != VK_IMAGE_LAYOUT_UNDEFINED) it.prepare(cmd, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL) } }
        }
    }

    /** records work outside of rendering, such as copies and clears of images, with [record] */
    internal fun transfer(record: (VkCommandBuffer) -> Unit) {
        if (renderingTarget != null) counts.renderingsBrokenByTransfers++
        endRendering()
        record(recorder.commandBuffer)
    }

    /**
     * Ends the rendering that is going on, only when it renders to [target] if that is given. The clears of [target]
     * that are deferred are applied, its attachments are about to change or be used otherwise.
     */
    internal fun endRendering(target: RenderTargetVulkan? = null) {
        if (target != null && target.hasPendingClears) applyPendingClears(target)
        val context = context
        val rendering = context.renderingTarget ?: return
        if (target != null && target !== rendering) return
        endRendering(context)
    }

    /** ends the rendering that is going on in [context], which is the calling thread's or one whose thread has ended */
    internal fun endRendering(context: ContextVulkan) {
        if (context.renderingTarget == null) return
        vkCmdEndRendering(context.recorder.commandBuffer)
        context.renderingTarget = null
    }

    /** applies the deferred clears of [target] with a rendering that does nothing but clear */
    private fun applyPendingClears(target: RenderTargetVulkan) {
        if (!target.hasPendingClears) return
        beginRendering(target)
        endRendering()
    }

    /**
     * Begins rendering to [target] unless that is going on already, the contents of its attachments are kept.
     *
     * The depth buffer is written by the rendering unless a draw samples it, [samplesDepth]: then the rendering only
     * reads it, in the layout it is sampled in, until a draw that writes depth or stencil, [writesDepth], comes. Draws
     * that do neither go on in the rendering there is.
     */
    private fun beginRendering(target: RenderTargetVulkan, samplesDepth: Boolean = false, writesDepth: Boolean = true): VkCommandBuffer {
        if (renderingTarget === target && !(samplesDepth && !renderingReadsDepth) && !(writesDepth && renderingReadsDepth)) {
            return recorder.commandBuffer
        }
        endRendering()
        val readsDepth = samplesDepth
        // clears of the depth buffer are written by a rendering of their own
        if (readsDepth && (target.pendingDepth != null || target.pendingStencil != null)) applyPendingClears(target)
        counts.renderings++
        val cmd = recorder.commandBuffer
        val attachments = target.attachmentViews
        val depth = target.depthBuffer as DepthBufferVulkan?
        // the deferred clears are the load operations of this rendering
        val clearColors = HashMap(target.pendingColors)
        val clearDepth = target.pendingDepth
        val clearStencil = target.pendingStencil
        target.pendingColors.clear()
        target.pendingDepth = null
        target.pendingStencil = null
        attachments.forEach { it.image.pendingClear = null }
        depth?.image?.pendingClear = null
        attachments.forEach { it.image.prepare(cmd, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL) }
        val depthLayout = if (readsDepth) VK_IMAGE_LAYOUT_DEPTH_STENCIL_READ_ONLY_OPTIMAL else VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL
        depth?.image?.prepare(cmd, depthLayout)
        stackPush().use { stack ->
            val colors = VkRenderingAttachmentInfo.calloc(attachments.size, stack)
            attachments.forEachIndexed { i, attachment ->
                val clear = clearColors[i]
                colors[i]
                    .sType(VK_STRUCTURE_TYPE_RENDERING_ATTACHMENT_INFO)
                    .imageView(attachment.view)
                    .imageLayout(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL)
                    .loadOp(if (clear != null) VK_ATTACHMENT_LOAD_OP_CLEAR else VK_ATTACHMENT_LOAD_OP_LOAD)
                    .storeOp(VK_ATTACHMENT_STORE_OP_STORE)
                if (clear != null) {
                    colors[i].clearValue().color()
                        .float32(0, clear.r.toFloat()).float32(1, clear.g.toFloat())
                        .float32(2, clear.b.toFloat()).float32(3, clear.alpha.toFloat())
                }
            }
            fun depthAttachment(clear: Boolean) = VkRenderingAttachmentInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_RENDERING_ATTACHMENT_INFO)
                .imageView(depth!!.image.view)
                .imageLayout(depthLayout)
                .loadOp(if (clear) VK_ATTACHMENT_LOAD_OP_CLEAR else VK_ATTACHMENT_LOAD_OP_LOAD)
                .storeOp(if (readsDepth) VK13.VK_ATTACHMENT_STORE_OP_NONE else VK_ATTACHMENT_STORE_OP_STORE)
                .also { it.clearValue().depthStencil().depth((clearDepth ?: 1.0).toFloat()).stencil(clearStencil ?: 0) }

            val info = VkRenderingInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_RENDERING_INFO)
                .renderArea { it.extent().width(target.effectiveWidth).height(target.effectiveHeight) }
                .layerCount(target.layerCount)
                .pColorAttachments(colors)
            if (depth != null && depth.format.hasDepth) info.pDepthAttachment(depthAttachment(clearDepth != null))
            if (depth != null && depth.format.hasStencil) info.pStencilAttachment(depthAttachment(clearStencil != null))
            vkCmdBeginRendering(cmd, info)
        }
        renderingTarget = target
        renderingReadsDepth = readsDepth
        return cmd
    }

    /**
     * Resolves the samples of [source] to [target] with an empty rendering that resolves its depth and stencil
     * attachments, taking the first sample, Vulkan has no command that resolves depth
     */
    internal fun resolveDepth(source: DepthBufferVulkan, target: DepthBufferVulkan) {
        endRendering()
        val cmd = recorder.commandBuffer
        source.image.prepare(cmd, VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL)
        target.image.prepare(cmd, VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL)
        stackPush().use { stack ->
            fun attachment() = VkRenderingAttachmentInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_RENDERING_ATTACHMENT_INFO)
                .imageView(source.image.view)
                .imageLayout(VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL)
                .resolveMode(VK12.VK_RESOLVE_MODE_SAMPLE_ZERO_BIT)
                .resolveImageView(target.image.view)
                .resolveImageLayout(VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL)
                .loadOp(VK_ATTACHMENT_LOAD_OP_LOAD)
                .storeOp(VK_ATTACHMENT_STORE_OP_STORE)
            val info = VkRenderingInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_RENDERING_INFO)
                .renderArea { it.extent().width(source.width).height(source.height) }
                .layerCount(1)
            if (source.format.hasDepth) info.pDepthAttachment(attachment())
            if (source.format.hasStencil) info.pStencilAttachment(attachment())
            vkCmdBeginRendering(cmd, info)
            vkCmdEndRendering(cmd)
        }
    }

    /**
     * Clears the color attachment [index] of [target] to [color], all of them when [index] is null, and its depth and
     * stencil to [depth] and [stencil] when those are given. Write masks are ignored, as in the OpenGL driver.
     */
    internal fun clearAttachments(target: RenderTargetVulkan, index: Int?, color: ColorRGBa?, depth: Double?, stencil: Int?) {
        val depthBuffer = target.depthBuffer as DepthBufferVulkan?
        val colorIndices = if (color == null) emptyList() else index?.let { listOf(it) } ?: target.attachmentViews.indices.toList()
        val depthAspects = if (depthBuffer == null) 0 else
            (if (depth != null && depthBuffer.format.hasDepth) VK_IMAGE_ASPECT_DEPTH_BIT else 0) or
                    (if (stencil != null && depthBuffer.format.hasStencil) VK_IMAGE_ASPECT_STENCIL_BIT else 0)
        val count = colorIndices.size + if (depthAspects != 0) 1 else 0
        if (count == 0) return
        // a rendering that only reads the depth buffer can't clear it
        if (renderingTarget === target && renderingReadsDepth && depthAspects != 0) endRendering()
        if (renderingTarget !== target) {
            // the clear waits for the rendering of the target, whose attachments it clears as they are loaded
            counts.clearsDeferred++
            val apply = { applyPendingClears(target) }
            colorIndices.forEach { i ->
                target.pendingColors[i] = color!!
                target.attachmentViews[i].image.pendingClear = apply
            }
            if (depthAspects and VK_IMAGE_ASPECT_DEPTH_BIT != 0) target.pendingDepth = depth
            if (depthAspects and VK_IMAGE_ASPECT_STENCIL_BIT != 0) target.pendingStencil = stencil
            if (depthAspects != 0) depthBuffer!!.image.pendingClear = apply
            return
        }
        counts.clearsInRendering++
        val cmd = recorder.commandBuffer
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
            rects[0].layerCount(target.layerCount).rect().extent().width(target.effectiveWidth).height(target.effectiveHeight)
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
     * Draws [commandCount] commands from [commandBufferIndex] of [commandBuffer], indexed when [indexBuffer] is given.
     * The commands are read by the GPU, which draws the triangle fans and line loops MoltenVK and Vulkan don't have
     * only when the CPU makes their indices: those can't be drawn from command buffers.
     */
    private fun drawIndirect(
        shader: Shader,
        commandBuffer: CommandBuffer<*>,
        vertexBuffers: List<VertexBuffer>,
        instanceAttributes: List<VertexBuffer>,
        primitive: DrawPrimitive,
        commandCount: Int,
        commandBufferIndex: Int,
        indexBuffer: IndexBuffer?
    ) {
        require(commandBuffer is CommandBufferVulkan<*>) { "only command buffers of the Vulkan backend can be drawn" }
        require(primitive != DrawPrimitive.TRIANGLE_FAN && primitive != DrawPrimitive.LINE_LOOP) {
            "triangle fans and line loops can't be drawn from command buffers by the Vulkan backend"
        }
        require(commandBufferIndex >= 0 && commandBufferIndex + commandCount <= commandBuffer.size.toInt()) {
            "commands $commandBufferIndex until ${commandBufferIndex + commandCount} of a buffer of ${commandBuffer.size} commands"
        }
        if (commandCount == 0) return
        val stride = commandBuffer.commandInts * 4
        val indirect = IndirectDraw(commandBuffer.storage.buffer.buffer, commandBufferIndex.toLong() * stride, commandCount, stride)
        record(shader, vertexBuffers, instanceAttributes, primitive, 0, 0, 0, 1, indexBuffer as IndexBufferVulkan?, 0, null, indirect)
    }

    /** draws of [count] commands from [offset] of [buffer], each [stride] bytes */
    private class IndirectDraw(val buffer: Long, val offset: Long, val count: Int, val stride: Int)

    /**
     * Records a draw of [count] vertices from [first], or of [count] indices of [indexBuffer] from
     * [indexOffsetInBytes], or of the [generatedIndices], or of the commands of [indirect].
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
        generatedIndices: IntArray?,
        indirect: IndirectDraw? = null
    ) {
        shader as ShaderVulkan
        val program = shader.program
        val target = activeRenderTarget as RenderTargetVulkan
        val style = drawStyle
        val buffers = ArrayList<VertexBufferVulkan>(vertexBuffers.size + instanceAttributes.size)
        for (i in vertexBuffers.indices) buffers.add(vertexBuffers[i] as VertexBufferVulkan)
        for (i in instanceAttributes.indices) buffers.add(instanceAttributes[i] as VertexBufferVulkan)


        val textures = textures(shader)
        val storageBuffers = storageBuffers(shader)
        val storageImages = storageImages(shader)
        // draws that write depth or stencil need a depth buffer that is written, the others take it as it is
        val writesDepth = style.depthWrite || style.stencil.stencilTest != StencilTest.DISABLED ||
                style.backStencil.stencilTest != StencilTest.DISABLED
        var samplesDepth = false
        if (textures.isNotEmpty()) {
            val depthImage = (target.depthBuffer as DepthBufferVulkan?)?.image
            textures.forEach { (binding, sampled) ->
                sampled.forEach { texture ->
                    require(target.attachmentViews.none { it.image === texture.image }) {
                        "'${binding.name}' samples a buffer that is attached to the render target that is drawn to"
                    }
                    if (texture.image === depthImage) {
                        // the depth buffer is tested against and sampled by draws that don't write it
                        require(!writesDepth) {
                            "'${binding.name}' samples the depth buffer of the render target that is drawn to, by a draw that writes depth or stencil"
                        }
                        samplesDepth = true
                    }
                }
            }
        }

        val pipeline = pipeline(shader, vertexBuffers, instanceAttributes, primitive, target, style)

        // what the draw allocates fits after this, a flush would reset the allocations and the descriptor sets
        val uniformOffsets = copyUniforms(shader, (generatedIndices?.size ?: 0) * 4L)
        val generated = generatedIndices?.let { recorder.indices(it) }

        val set = descriptorSet(shader, textures, storageBuffers, storageImages)

        val cmd = beginRendering(target, samplesDepth, writesDepth)
        stackPush().use { stack ->
            vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline)
            val dynamicOffsets = stack.mallocInt(uniformOffsets.size)
            for (offset in uniformOffsets) dynamicOffsets.put(offset)
            dynamicOffsets.flip()
            vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, program.pipelineLayout, 0, stack.longs(set), dynamicOffsets)
            counts.draws++
            val profiled = beginProfiled(cmd, shader, dispatch = false)
            recordDraw(cmd, stack, target, style, buffers, vertexBuffers.size, first, count, firstInstance, instanceCount, indexBuffer, indexOffsetInBytes, generated, indirect)
            endProfiled(cmd, profiled)
        }
        // what comes after the image atomics of the program sees them only after waiting for the GPU
        if (program.waitsForImageAtomics) flush()
    }

    /**
     * Copies the values of the uniform blocks of [shader] to the uniform memory of the submission, after reserving that
     * and [indexBytes] of indices. Returns the offsets of the blocks in the order of their bindings, in an array of
     * the shader that the next draw writes again.
     */
    private fun copyUniforms(shader: ProgramShaderVulkan, indexBytes: Long): IntArray {
        val bindings = shader.program.uniformBindings
        var bytes = 0L
        for (i in bindings.indices) bytes += recorder.uniformSize(shader.uniformData(i).capacity())
        recorder.reserve(bytes, indexBytes)
        val offsets = shader.uniformOffsets
        for (i in bindings.indices) offsets[i] = recorder.uniforms(shader.uniformData(i)).toInt()
        return offsets
    }

    /** the textures of each sampler binding of [shader], from the units the sampler uniforms chose */
    private fun textures(shader: ProgramShaderVulkan): List<Pair<DescriptorBinding, List<SampledTexture>>> {
        val program = shader.program
        if (program.samplerBindings.isEmpty()) return emptyList()
        // the textures of the last draw, used again when they are the same, as they mostly are
        val last = shader.lastTextures
        if (last != null && shader.lastTexturesVersion == shader.textureVersion) return last
        if (last != null) {
            var same = true
            for (i in last.indices) {
                val (binding, sampled) = last[i]
                for (element in sampled.indices) {
                    if (texture(shader, i, binding, element) !== sampled[element]) {
                        same = false
                        break
                    }
                }
                if (!same) break
            }
            if (same) {
                shader.lastTexturesVersion = shader.textureVersion
                return last
            }
        }
        return program.samplerBindings.mapIndexed { i, binding ->
            binding to List(binding.count) { element -> texture(shader, i, binding, element) }
        }.also {
            shader.lastTextures = it
            shader.lastTexturesVersion = shader.textureVersion
        }
    }

    /**
     * The texture at [element] of the sampler [binding], at [bindingIndex] of the sampler bindings of [shader], from the
     * unit its uniform chose
     */
    private fun texture(shader: ProgramShaderVulkan, bindingIndex: Int, binding: DescriptorBinding, element: Int): SampledTexture =
        when (val texture = shader.textureBindings.binding[shader.samplerUnit(bindingIndex, element)]) {
            null -> unboundTexture(binding.imageDim ?: ImageDim.D2)
            is SampledTexture -> texture
            else -> notImplemented("sampling ${texture::class.simpleName}")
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
    private fun storageImages(shader: ProgramShaderVulkan): List<Pair<DescriptorBinding, List<ImageTarget>>> {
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
        storageImages: List<Pair<DescriptorBinding, List<ImageTarget>>> = emptyList()
    ): Long {
        // index loops, this runs for every draw
        var texturesToPrepare = false
        for (t in textures.indices) {
            val sampled = textures[t].second
            for (e in sampled.indices) {
                val image = sampled[e].image
                if (image.layout != image.sampledLayout || image.pendingClear != null) texturesToPrepare = true
            }
        }
        if (texturesToPrepare || storageImages.isNotEmpty()) {
            counts.resourceTransitions++
            transfer { cmd ->
                textures.forEach { (_, sampled) -> sampled.forEach { it.image.prepare(cmd, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL) } }
                // images that are read and written are put behind a barrier even when they are in the general layout
                storageImages.forEach { (_, images) -> images.forEach { it.image.prepare(cmd, VK_IMAGE_LAYOUT_GENERAL) } }
            }
        }
        val program = shader.program
        if (textures.isEmpty() && storageBuffers.isEmpty() && storageImages.isEmpty()) {
            return recorder.cachedDescriptorSet(program, program.descriptorSetLayout) { set ->
                counts.descriptorSetsWritten++
                writeDescriptorSet(set, shader, textures, storageBuffers, storageImages)
            }
        }
        // the set of the program's last draw, used again in the same submission when it holds the same resources
        if (program.lastSetSubmission == recorder.setsEpoch &&
            sameResources(program.lastSetResources, textures, storageBuffers, storageImages)
        ) return program.lastSet
        // the key of the shader's last set, used again in later submissions: draws of pipelines are drawn once a frame
        // with the same resources, a key that is the same object is found without comparing or hashing its contents
        val setKey: DescriptorSetKey
        val resources: Array<Any?>
        val lastKey = shader.lastSetKey
        if (lastKey != null && sameResources(shader.lastSetKeyResources, textures, storageBuffers, storageImages)) {
            setKey = lastKey as DescriptorSetKey
            resources = shader.lastSetKeyResources
        } else {
            resources = resources(textures, storageBuffers, storageImages)
            setKey = DescriptorSetKey(
                program,
                textures.flatMap { (_, sampled) -> sampled.map { it.sampledView to samplers.sampler(it.samplerKey) } },
                storageBuffers.map { it.second.buffer.buffer },
                storageImages.flatMap { (_, images) -> images.map { it.view } }
            )
            shader.lastSetKey = setKey
            shader.lastSetKeyResources = resources
        }
        val set = recorder.cachedDescriptorSet(setKey, program.descriptorSetLayout) { set ->
            counts.descriptorSetsWritten++
            writeDescriptorSet(set, shader, textures, storageBuffers, storageImages)
        }
        program.lastSet = set
        program.lastSetSubmission = recorder.setsEpoch
        program.lastSetResources = resources
        return set
    }

    /**
     * What a descriptor set holds, to compare with that of another draw without making a key: each texture with its
     * sampler key and view, each buffer with its memory and each image
     */
    private fun resources(
        textures: List<Pair<DescriptorBinding, List<SampledTexture>>>,
        storageBuffers: List<Pair<DescriptorBinding, ShaderStorageBufferVulkan>>,
        storageImages: List<Pair<DescriptorBinding, List<ImageTarget>>>
    ): Array<Any?> {
        val resources = arrayOfNulls<Any>(resourceCount(textures, storageBuffers, storageImages))
        var i = 0
        for ((_, sampled) in textures) for (texture in sampled) {
            resources[i++] = texture
            resources[i++] = texture.samplerKey
            resources[i++] = texture.sampledView
        }
        for ((_, buffer) in storageBuffers) {
            resources[i++] = buffer
            resources[i++] = buffer.buffer.buffer
        }
        for ((_, images) in storageImages) for (image in images) resources[i++] = image
        return resources
    }

    private fun resourceCount(
        textures: List<Pair<DescriptorBinding, List<SampledTexture>>>,
        storageBuffers: List<Pair<DescriptorBinding, ShaderStorageBufferVulkan>>,
        storageImages: List<Pair<DescriptorBinding, List<ImageTarget>>>
    ): Int {
        var size = storageBuffers.size * 2
        for (t in textures.indices) size += textures[t].second.size * 3
        for (m in storageImages.indices) size += storageImages[m].second.size
        return size
    }

    /** does [last], made by [resources], hold the resources of [textures], [storageBuffers] and [storageImages]? */
    private fun sameResources(
        last: Array<Any?>,
        textures: List<Pair<DescriptorBinding, List<SampledTexture>>>,
        storageBuffers: List<Pair<DescriptorBinding, ShaderStorageBufferVulkan>>,
        storageImages: List<Pair<DescriptorBinding, List<ImageTarget>>>
    ): Boolean {
        if (last.size != resourceCount(textures, storageBuffers, storageImages)) return false
        var i = 0
        for (t in textures.indices) {
            val sampled = textures[t].second
            for (e in sampled.indices) {
                val texture = sampled[e]
                val key = texture.samplerKey
                if (last[i] !== texture || (last[i + 1] !== key && last[i + 1] != key) || (last[i + 2] as Long) != texture.sampledView) return false
                i += 3
            }
        }
        for (b in storageBuffers.indices) {
            val buffer = storageBuffers[b].second
            if (last[i] !== buffer || (last[i + 1] as Long) != buffer.buffer.buffer) return false
            i += 2
        }
        for (m in storageImages.indices) {
            val images = storageImages[m].second
            for (e in images.indices) if (last[i++] != images[e]) return false
        }
        return true
    }

    /** what a descriptor set holds besides the uniform memory: the views and samplers of textures, buffers and images */
    private data class DescriptorSetKey(
        val program: ProgramVulkan,
        val textures: List<Pair<Long, Long>>,
        val buffers: List<Long>,
        val images: List<Long>
    ) {
        /** worked out once, keys of draws that are the same each frame are used again */
        private val hash = java.util.Objects.hash(program, textures, buffers, images)
        override fun hashCode() = hash
    }

    /** records a dispatch of [shader] of [x] by [y] by [z] work groups, between barriers with all other work */
    internal fun dispatch(shader: ComputeShaderVulkan, x: Int, y: Int, z: Int, barriers: Boolean = true) {
        counts.dispatches++
        val program = shader.program
        // on Apple GPUs a timed dispatch is a part of a submission of its own, between timestamps at the ends of the
        // part before it and of its own part, see [TimestampsVulkan.split]
        val timed = GpuProfile.enabled && GpuProfile.gpuTime && device.submissionTimestamps
        var timedPair = -1
        if (timed) {
            endRendering()
            // the label is in the submission of the dispatch, labels don't cross submissions
            timedPair = beginProfiled(recorder.commandBuffer, shader, dispatch = true, label = false)
            timestamps.split()
        }
        val textures = textures(shader)
        val storageBuffers = storageBuffers(shader)
        val storageImages = storageImages(shader)
        val uniformOffsets = copyUniforms(shader, 0)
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
                val dynamicOffsets = stack.mallocInt(uniformOffsets.size)
                for (offset in uniformOffsets) dynamicOffsets.put(offset)
                dynamicOffsets.flip()
                vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, program.pipelineLayout, 0, stack.longs(set), dynamicOffsets)
            }
            val profiled = if (timed) -1 else beginProfiled(cmd, shader, dispatch = true)
            if (timed) beginLabel(device, cmd, program.name)
            vkCmdDispatch(cmd, x, y, z)
            if (timed) endLabel(device, cmd) else endProfiled(cmd, profiled)
            if (barriers) {
                memoryBarrier(
                    cmd, VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT, VK_ACCESS_2_MEMORY_WRITE_BIT,
                    VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT, VK_ACCESS_2_MEMORY_READ_BIT or VK_ACCESS_2_MEMORY_WRITE_BIT
                )
            }
        }
        // what comes after the image atomics of the program sees them only after waiting for the GPU
        if (timed) {
            endProfiled(recorder.commandBuffer, timedPair, label = false)
            timestamps.split()
        }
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
        storageImages: List<Pair<DescriptorBinding, List<ImageTarget>>>
    ) {
        val program = shader.program
        stackPush().use { stack ->
            val uniformStages = program.uniformBindings
            val writes = VkWriteDescriptorSet.calloc(uniformStages.size + textures.size + storageBuffers.size + storageImages.size, stack)
            uniformStages.forEachIndexed { i, binding ->
                val bufferInfo = VkDescriptorBufferInfo.calloc(1, stack)
                bufferInfo[0].buffer(recorder.uniformBuffer).offset(0).range(shader.uniformData(i).capacity().toLong())
                writes[i]
                    .sType(VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET)
                    .dstSet(set)
                    .dstBinding(binding.binding)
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
                        .imageLayout(texture.image.sampledLayout)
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
                    imageInfo[element].imageView(image.view).imageLayout(VK_IMAGE_LAYOUT_GENERAL)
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
        generated: Pair<Long, Long>?,
        indirect: IndirectDraw? = null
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
        for (i in buffers.indices) {
            val buffer = buffers[i]
            val stride = buffer.vertexFormat.size.toLong()
            val perInstance = i >= vertexBufferCount
            val binding = when {
                // the commands the GPU reads may draw any part of the buffers
                indirect != null -> buffer.memory.prepare()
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
        if (indirect != null) {
            // without multiple draws per call the commands are drawn one by one
            val calls = if (device.hasMultiDrawIndirect) 1 else indirect.count
            val perCall = if (device.hasMultiDrawIndirect) indirect.count else 1
            if (indexBuffer != null) {
                val binding = indexBuffer.memory.prepare()
                vkCmdBindIndexBuffer(cmd, binding.buffer, binding.offset, indexBuffer.indexType)
            }
            for (call in 0 until calls) {
                val offset = indirect.offset + call.toLong() * indirect.stride
                if (indexBuffer != null) vkCmdDrawIndexedIndirect(cmd, indirect.buffer, offset, perCall, indirect.stride)
                else vkCmdDrawIndirect(cmd, indirect.buffer, offset, perCall, indirect.stride)
            }
        } else if (generated != null) {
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
    internal class LastPipeline(
        val program: ProgramVulkan,
        val vertexFormats: List<VertexFormat>,
        val instanceFormats: List<VertexFormat>,
        val primitive: DrawPrimitive,
        val target: RenderTargetVulkan,
        val targetVersion: Int,
        val key: PipelineKey,
        val pipeline: Long
    )

    private var lastPipeline: LastPipeline?
        get() = context.lastPipeline
        set(value) {
            context.lastPipeline = value
        }

    /**
     * The pipeline a draw with these buffers, primitive, target and style needs. Draws in a row are often made with
     * the same: the inputs are compared to those of the last draw first, which costs less than making a key and
     * looking it up.
     */
    /**
     * The pipeline of a draw of [shader]: that of the last draw when it has the same inputs, as draws in a row mostly
     * do, otherwise that of the last draw of the shader when it does. Draws of draw pipelines have shaders of their own,
     * so each finds its pipeline without a key, also when the draws before it had other pipelines.
     */
    private fun pipeline(
        shader: ProgramShaderVulkan,
        vertexBuffers: List<VertexBuffer>,
        instanceAttributes: List<VertexBuffer>,
        primitive: DrawPrimitive,
        target: RenderTargetVulkan,
        style: DrawStyle
    ): Long {
        val program = shader.program
        val last = lastPipeline
        if (last != null && same(last, program, vertexBuffers, instanceAttributes, primitive, target, style)) return last.pipeline
        val shaderLast = shader.lastPipeline
        if (shaderLast != null && shaderLast !== last && same(shaderLast, program, vertexBuffers, instanceAttributes, primitive, target, style)) {
            lastPipeline = shaderLast
            return shaderLast.pipeline
        }
        val key = pipelineKey(program, vertexBuffers, instanceAttributes, primitive, target, style)
        val pipeline = pipelines.pipeline(key)
        val chosen = LastPipeline(
            program, vertexBuffers.map { it.vertexFormat }, instanceAttributes.map { it.vertexFormat },
            primitive, target, target.version, key, pipeline
        )
        lastPipeline = chosen
        shader.lastPipeline = chosen
        return pipeline
    }

    /** does [last] have the inputs of a draw of [program]? */
    private fun same(
        last: LastPipeline,
        program: ProgramVulkan,
        vertexBuffers: List<VertexBuffer>,
        instanceAttributes: List<VertexBuffer>,
        primitive: DrawPrimitive,
        target: RenderTargetVulkan,
        style: DrawStyle
    ): Boolean = last.program === program && last.primitive == primitive && last.target === target &&
            last.targetVersion == target.version && sameFormats(last.vertexFormats, vertexBuffers) &&
            sameFormats(last.instanceFormats, instanceAttributes) && sameStyle(last.key, style, target)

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
        val attachments = target.attachmentViews
        val depth = target.depthBuffer as DepthBufferVulkan?
        val (front, back) = stencilKeys(style)
        return PipelineKey(
            program = program,
            bindings = bindings,
            attributes = attributes,
            topology = topology(primitive),
            colorFormats = attachments.map { it.image.format },
            depthFormat = depth?.image?.format ?: VK_FORMAT_UNDEFINED,
            hasStencil = depth?.format?.hasStencil == true,
            blendModes = attachments.indices.map { blendMode(style, target, it) },
            colorWriteMask = colorWriteMask(style.channelWriteMask),
            depthTestPass = style.depthTestPass,
            depthWrite = style.depthWrite,
            cullTestPass = style.cullTestPass,
            frontStencil = front,
            backStencil = back,
            depthRange = style.depthRange,
            samples = target.samples,
            alphaToCoverage = style.alphaToCoverage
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
        // draw threads end after the work they are at, resource threads when they are interrupted; the contexts of
        // threads that go on regardless are closed as they are, they must not use the driver after this
        drawThreads.toList().forEach { it.stop() }
        resourceThreads.toList().forEach {
            if (!it.stop()) logger.warn { "a resource thread still runs while the Vulkan driver closes" }
        }
        contexts.toList().forEach { it.close() }
        contexts.clear()
        mainContext.recorder.flush()
        unboundTextures.values.forEach { it.image.close() }
        samplers.close()
        pipelines.close()
        mainContext.close()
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

    /** executes [pipeline] keeping what is the same each time in its draws, see [DrawPipelineVulkan] */
    override fun executeDrawPipeline(pipeline: DrawPipeline, drawer: Drawer?) = context.drawPipelines.execute(pipeline, drawer)

        override fun createGpuTimer(): GpuTimer = GpuTimerVulkan(this, timestamps)

    /**
     * Counts a dispatch or draw of [shader] in its counters, opens a debug label named after it and starts timing it,
     * while profiling; returns the timestamps to end with [endProfiled], -1 when it isn't timed
     */
    private fun beginProfiled(cmd: VkCommandBuffer, shader: ProgramShaderVulkan, dispatch: Boolean, label: Boolean = true): Int {
        if (!GpuProfile.enabled) return -1
        val counters = shader.profileCounters
        if (dispatch) counters.dispatches++ else counters.draws++
        if (label) beginLabel(device, cmd, shader.program.name)
        if (!GpuProfile.gpuTime) return -1
        if (!dispatch && device.submissionTimestamps) {
            // a draw can't be a submission of its own without ending the rendering it is part of
            if (!drawTimesWarned) {
                drawTimesWarned = true
                logger.warn { "GPU times of draws are not measured on this device, its timestamps are taken where submissions start and end. Dispatches are timed." }
            }
            return -1
        }
        return timestamps.beginProfiled(cmd, counters)
    }

    private var drawTimesWarned = false

    /** ends what [beginProfiled] started */
    private fun endProfiled(cmd: VkCommandBuffer, pair: Int, label: Boolean = true) {
        if (!GpuProfile.enabled) return
        timestamps.end(cmd, pair)
        if (label) endLabel(device, cmd)
    }

    /** the shader resource [resourceId] next to the driver, in shaders/, as the OpenGL driver finds its own */
    override fun internalShaderResource(resourceId: String): String =
        javaClass.getResource("shaders/$resourceId")?.readText() ?: throw RuntimeException("could not find internal shader resource $resourceId")
}
