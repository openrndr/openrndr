@file:Suppress("DEPRECATION")

package org.openrndr.webgpu

import io.github.oshai.kotlinlogging.KotlinLogging
import org.graphiks.webgpu.ArrayBuffer
import org.graphiks.webgpu.GPUBlendFactor
import org.graphiks.webgpu.GPUBlendOperation
import org.graphiks.webgpu.GPUBuffer
import org.graphiks.webgpu.GPUBufferUsage
import org.graphiks.webgpu.GPUColorWrite
import org.graphiks.webgpu.GPUCommandEncoder
import org.graphiks.webgpu.GPUCompareFunction
import org.graphiks.webgpu.GPUComputePassEncoder
import org.graphiks.webgpu.GPUCullMode
import org.graphiks.webgpu.GPUDevice
import org.graphiks.webgpu.GPUFeatureName
import org.graphiks.webgpu.GPUFrontFace
import org.graphiks.webgpu.GPUIndexFormat
import org.graphiks.webgpu.GPULoadOp
import org.graphiks.webgpu.GPUPrimitiveTopology
import org.graphiks.webgpu.GPURenderPassEncoder
import org.graphiks.webgpu.GPURenderPipeline
import org.graphiks.webgpu.GPUStencilOperation
import org.graphiks.webgpu.GPUStoreOp
import org.graphiks.webgpu.GPUTextureFormat
import org.graphiks.webgpu.GPUTextureView
import org.graphiks.webgpu.GPUVertexFormat
import org.graphiks.webgpu.GPUVertexStepMode
import org.graphiks.webgpu.descriptors.BlendComponent
import org.graphiks.webgpu.descriptors.BlendState
import org.graphiks.webgpu.descriptors.BufferDescriptor
import org.graphiks.webgpu.descriptors.Color
import org.graphiks.webgpu.descriptors.ColorTargetState
import org.graphiks.webgpu.descriptors.DepthStencilState
import org.graphiks.webgpu.descriptors.FragmentState
import org.graphiks.webgpu.descriptors.MultisampleState
import org.graphiks.webgpu.descriptors.PrimitiveState
import org.graphiks.webgpu.descriptors.RenderPassColorAttachment
import org.graphiks.webgpu.descriptors.RenderPassDepthStencilAttachment
import org.graphiks.webgpu.descriptors.RenderPassDescriptor
import org.graphiks.webgpu.descriptors.RenderPipelineDescriptor
import org.graphiks.webgpu.descriptors.StencilFaceState
import org.graphiks.webgpu.descriptors.TexelCopyTextureInfo
import org.graphiks.webgpu.descriptors.Extent3D
import org.graphiks.webgpu.descriptors.TextureViewDescriptor
import org.graphiks.webgpu.descriptors.VertexAttribute
import org.graphiks.webgpu.descriptors.VertexBufferLayout
import org.graphiks.webgpu.descriptors.VertexState
import org.openrndr.color.ColorRGBa
import org.openrndr.draw.*
import org.openrndr.internal.*
import org.openrndr.internal.glcommon.ComputeStyleManagerGLCommon
import org.openrndr.internal.glcommon.FontImageMapManager
import org.openrndr.internal.glcommon.ShadeStyleManagerGLCommon
import org.openrndr.internal.glcommon.ShaderGeneratorsGLCommon
import org.openrndr.shape.Rectangle

private val logger = KotlinLogging.logger { }

private var nextContextID = 1L

internal fun unsupported(what: String): Nothing = error("$what: not supported by the WebGPU driver yet")

/**
 * What the driver keeps of one canvas: the bound render targets, and the buffers that are drawn on for the canvas.
 * A page can have several canvases that are drawn on by one driver, with one device; see [DriverWebGPU.makeCurrent].
 */
class CanvasWebGPU internal constructor(
    val surface: SurfaceWebGPU,
    /** the number of samples of a pixel of the canvas: 1, or 4 for a canvas that is multisampled */
    val sampleCount: Int = 1
) {
    init {
        require(sampleCount == 1 || sampleCount == 4) { "WebGPU has 1 or 4 samples for a pixel, not $sampleCount" }
    }

    /** the bound render targets, the last one is drawn on */
    internal val targets = ArrayDeque<RenderTarget>()
    internal var depth: DepthBufferWebGPU? = null
    internal var samples: ColorBufferWebGPU? = null

    /** see [DriverWebGPU.shareGroupID] */
    internal val shareGroupID = nextContextID++

    /** what executes the draw pipelines of the application of the canvas */
    internal var drawPipelines: DrawPipelineWebGPU? = null

    /** the images of the fonts that are drawn on the canvas */
    internal val fontMaps: FontMapManager by lazy { FontImageMapManager() }

    /** set when a canvas without samples was drawn on, and its buffer is not copied to its texture yet */
    internal var dirty = false

    /** the format of what is drawn on the canvas, as the list that pipelines are made for */
    internal val formats = listOf(surface.srgbFormat)

    internal fun destroyBuffers() {
        depth?.destroy()
        depth = null
        samples?.destroy()
        samples = null
    }
}

/**
 * The start of a driver that draws with WebGPU.
 *
 * It draws vertex buffers and instances on the canvas with the shaders of the drawers and of shade styles, which can
 * sample color buffers, and on render targets with color, depth and stencil buffers. Compute shaders read and write
 * shader storage buffers and color buffers. What is not supported fails with a message that says so.
 *
 * Vertices and uniforms that change between the draws of a frame are kept in streams, memory that every draw gets
 * a part of, so that the draws of a frame are recorded together.
 *
 * What is drawn is recorded in render passes and reaches the canvas with [submit], which the application calls at the
 * end of a frame.
 *
 * One driver draws on all canvases of a page, one at a time: on the one that was [made current][makeCurrent]. What
 * is made with the driver can be drawn on each of them.
 *
 * @param surface the first canvas, and the device that draws on it
 * @param translator translates the GLSL of openrndr to WGSL
 * @param canvasSamples the number of samples of a pixel of the first canvas, 1 or 4
 */
class DriverWebGPU(surface: SurfaceWebGPU, val translator: ShaderTranslator, canvasSamples: Int = 1) : Driver,
    IndexBufferWriter, ShareGroups, ComputePipelineExecutor, DrawPipelineExecutor {
    private val canvases = mutableListOf(CanvasWebGPU(surface, canvasSamples))

    /** the canvas that is drawn on when no render target is bound */
    var canvas: CanvasWebGPU = canvases[0]
        private set

    /** the surface of the [canvas] that is drawn on now */
    val surface: SurfaceWebGPU get() = canvas.surface
    val device: GPUDevice = surface.device

    /** set when the device was lost, after which nothing is drawn anymore */
    var deviceLost = false

    /** set when the driver was [closed][close] */
    var closed = false
        private set

    /** the bound render targets of the canvas, the last one is drawn on */
    internal val targets: ArrayDeque<RenderTarget> get() = canvas.targets

    /**
     * Adds a canvas that the driver draws on. Its [surface] is of the device of the driver, see [SurfaceWebGPU.create].
     */
    fun addCanvas(surface: SurfaceWebGPU, sampleCount: Int = 1): CanvasWebGPU =
        CanvasWebGPU(surface, sampleCount).also { canvases.add(it) }

    /**
     * Makes [canvas] the one that is drawn on, after what is recorded for the canvas before it is submitted.
     *
     * @return the canvas that was drawn on until now
     */
    fun makeCurrent(canvas: CanvasWebGPU): CanvasWebGPU {
        val previous = this.canvas
        if (previous !== canvas && canvas in canvases) {
            // what the device rejected is reported when a frame ends, not here: the canvas is drawn on by a program
            // that may have nothing to do with it
            submit(check = false)
            this.canvas = canvas
        }
        return previous
    }

    /**
     * Gives up [canvas] and what the driver holds for it. The driver is [closed][close] with its last canvas.
     */
    fun removeCanvas(canvas: CanvasWebGPU) {
        if (canvas !in canvases) return
        if (canvases.size == 1) {
            close()
            return
        }
        if (this.canvas === canvas) {
            submit()
            this.canvas = canvases.first { it !== canvas }
        }
        canvases.remove(canvas)
        // what openrndr kept for the canvas and no session tracks: the pool of color buffers, the quad of filters
        releaseShareGroup(canvas.shareGroupID)
        canvas.destroyBuffers()
        canvas.surface.close()
    }

    init {
        logger.debug { "Creating WebGPU driver" }
        Driver.driver = this
    }

    /** every driver has a device of its own, with which it shares nothing */
    override val contextID: Long = nextContextID++
    // What openrndr keeps per share group is of the application that made it, and ends with its sessions: the default
    // font, the images of fonts, the shaders of shade style filters. Every canvas is a group of its own for that,
    // though what is made for one canvas can be drawn on every other.
    override val shareGroupID: Long get() = canvas.shareGroupID

    private var errorChecking = false

    /**
     * Makes the driver fail when WebGPU rejected something. WebGPU reports that a moment after the call that asked
     * for it, so the failure comes with a later frame: when the recorded draws are submitted.
     */
    override fun enableErrorChecking() {
        errorChecking = true
    }

    /** Fails when error checking is on and the device rejected something since the last time. */
    private fun checkErrors() {
        if (!errorChecking) return
        val errors = surface.errors.take()
        if (errors.isNotEmpty()) error("WebGPU rejected what was asked of it:\n${errors.joinToString("\n")}")
    }

    override val shaderLanguage: ShaderLanguage = GLSL("450")

    /**
     * The preamble of the shaders of shade styles and filters: the GLSL of desktop OpenGL, which is what the translator
     * to WGSL takes. OR_WEBGPU tells the driver apart.
     */
    override fun shaderConfiguration(type: ShaderType): String = """
        #version 450
        #define OR_IN_OUT
        #define OR_GL
        #define OR_WEBGPU
    """.trimIndent()

    override val shaderGenerators: ShaderGenerators by lazy { ShaderGeneratorsGLCommon() }
    // of the canvas: the images of the fonts are of the application that draws on it, and end with it
    override val fontImageMapManager: FontMapManager get() = canvas.fontMaps
    override val fontVectorMapManager: FontMapManager get() = unsupported("vector font maps")

    override val properties: DriverProperties by lazy {
        DriverProperties(
            maxRenderTargetSamples = 4,
            maxTextureSamples = 4,
            maxTextureSize = 8192,
            hasComputeShaders = true,
            hasCommandBuffers = true,
            hasZeroToOneDepth = true
        )
    }

    // -- resources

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
            "WebGPU has vertex and fragment shaders only"
        }
        logger.debug { "Creating shader: $name" }
        return ShaderWebGPU(this, vsCode, fsCode, name, session).also { shaders.add(it) }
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
            "WebGPU has vertex and fragment shaders only"
        }
        return ShadeStyleManagerGLCommon(name, vsGenerator, tcsGenerator, tesGenerator, gsGenerator, fsGenerator)
    }

    override fun createDynamicVertexBuffer(format: VertexFormat, vertexCount: Int, session: Session?): VertexBuffer =
        VertexBufferWebGPU(this, format, vertexCount, session).also { session?.track(it) }

    override fun createComputeShader(code: String, name: String, session: Session?): ComputeShader =
        ComputeShaderWebGPU(this, code, name, session).also { shaders.add(it) }

    override fun createComputeStyleManager(session: Session?): ComputeStyleManager = ComputeStyleManagerGLCommon()

    override fun createRenderTarget(
        width: Int, height: Int, contentScale: Double, multisample: BufferMultisample, session: Session?
    ): RenderTarget {
        return RenderTargetWebGPU(this, width, height, contentScale, session, multisample).also { session?.track(it) }
    }

    override fun createColorBuffer(
        width: Int, height: Int, contentScale: Double, format: ColorFormat, type: ColorType,
        multisample: BufferMultisample, levels: Int, session: Session?
    ): ColorBuffer {
        return ColorBufferWebGPU(this, width, height, contentScale, format, type, levels, session, multisample)
            .also { session?.track(it) }
    }

    internal val samplers = SamplerCacheWebGPU(this)
    internal val mipmaps = MipmapsWebGPU(this)
    internal val copies = CopiesWebGPU(this)

    /** counts the submissions, see [submit] */
    internal var epoch = 0L
        private set

    /** the vertices that are written while recorded draws read their buffer, see [VertexBufferWebGPU] */
    internal val vertexStream = StreamWebGPU(device, GPUBufferUsage.Vertex, 4 shl 20)

    /** the uniforms of the recorded draws, see [ShaderWebGPU.bind] */
    internal val uniformStream = StreamWebGPU(device, GPUBufferUsage.Uniform or GPUBufferUsage.Storage, 4 shl 20)

    /** the indices that are written while recorded draws read their buffer, see [IndexBufferWebGPU] */
    internal val indexStream = StreamWebGPU(device, GPUBufferUsage.Index, 1 shl 20)

    /** the index buffers of which the indices are only in the index stream yet */
    internal val pendingIndexBuffers = mutableListOf<IndexBufferWebGPU>()

    /** the vertex buffers of which a part is only in the vertex stream yet */
    internal val pendingVertexBuffers = mutableListOf<VertexBufferWebGPU>()

    private val shaders = mutableSetOf<BindingsWebGPU>()

    /** Forgets the bind groups, of which some were made for a texture that is destroyed. */
    internal fun forgetTextures() {
        shaders.forEach { it.clearBindGroups() }
    }

    private val emptyTextures = mutableMapOf<String, SampledWebGPU>()

    /**
     * What a shader samples from a sampler of [samplerType] when no texture is bound: transparent black, as an
     * incomplete texture in OpenGL.
     */
    internal fun emptyTexture(samplerType: String): SampledWebGPU = emptyTextures.getOrPut(samplerType) {
        // of unsigned or signed integers for usampler and isampler types
        val type = when (samplerType.first()) {
            'u' -> ColorType.UINT32_INT
            'i' -> ColorType.SINT32_INT
            else -> ColorType.UINT8
        }
        when (samplerType.trimStart('u', 'i')) {
            "sampler2D" -> ColorBufferWebGPU(this, 1, 1, 1.0, ColorFormat.RGBa, type, 1, null)
            "samplerCube" -> CubemapWebGPU(this, 1, ColorFormat.RGBa, type, 1, null)
            "sampler2DArray" -> ArrayTextureWebGPU(this, 1, 1, 1, ColorFormat.RGBa, type, 1, null)
            "samplerCubeArray" -> ArrayCubemapWebGPU(this, 1, 1, ColorFormat.RGBa, type, 1, null)
            "sampler3D" -> VolumeTextureWebGPU(this, 1, 1, 1, ColorFormat.RGBa, type, 1, null)
            else -> unsupported("$samplerType uniforms")
        }
    }

    override fun createDepthBuffer(
        width: Int, height: Int, format: DepthFormat, multisample: BufferMultisample, session: Session?
    ): DepthBuffer {
        return DepthBufferWebGPU(this, width, height, format, session, multisample).also { session?.track(it) }
    }

    /**
     * The number of samples of a pixel of the canvas. The canvas is multisampled, as the canvas of the WebGL
     * application is by the browser.
     */
    val canvasSampleCount: Int get() = canvas.sampleCount

    private var canvasDepth: DepthBufferWebGPU?
        get() = canvas.depth
        set(value) {
            canvas.depth = value
        }
    private var canvasSamples: ColorBufferWebGPU?
        get() = canvas.samples
        set(value) {
            canvas.samples = value
        }

    /**
     * Makes the buffers of the canvas again when the canvas has another size. What is recorded is submitted first,
     * it was drawn on the buffers of the old size; a clear that waits for the next render pass keeps waiting.
     */
    private fun canvasBuffers() {
        val depth = canvasDepth
        val samples = canvasSamples
        val multisampled = canvasSampleCount > 1
        if (depth != null && samples != null && depth.width == surface.width && depth.height == surface.height) return
        val clear = pendingClear
        val depthClear = pendingDepthClear
        pendingClear = null
        pendingDepthClear = null
        // not for the first buffers, nothing was drawn on the canvas then
        if (depth != null || samples != null) submit()
        canvasDepth = null
        canvasSamples = null
        depth?.destroy()
        samples?.destroy()
        val multisample = if (multisampled) BufferMultisample.SampleCount(canvasSampleCount) else BufferMultisample.Disabled
        canvasDepth = DepthBufferWebGPU(
            this, surface.width, surface.height, DepthFormat.DEPTH24_STENCIL8, null, multisample
        )
        // also without samples: the browser gives a canvas an empty texture for every frame, the buffer keeps what
        // was drawn for the programs that do not draw all of it again
        canvasSamples = ColorBufferWebGPU(
            this, surface.width, surface.height, 1.0, ColorFormat.RGBa, ColorType.UINT8_SRGB, 1, null,
            multisample, surface.srgbFormat
        )
        canvas.dirty = false
        pendingClear = clear
        pendingDepthClear = depthClear
    }

    /** The depth and stencil buffer of the canvas, of the size the canvas has now. */
    internal fun canvasDepthBuffer(): DepthBufferWebGPU {
        canvasBuffers()
        return canvasDepth!!
    }

    /**
     * What is drawn on the canvas, of the size the canvas has now: its samples, which are resolved to the texture of
     * the canvas at the end of every render pass, or without samples a buffer that is copied to the texture of the
     * canvas when what is recorded is submitted.
     */
    private fun canvasSampleBuffer(): ColorBufferWebGPU {
        canvasBuffers()
        return canvasSamples!!
    }

    override fun createArrayCubemap(
        width: Int, layers: Int, format: ColorFormat, type: ColorType, levels: Int, session: Session?
    ): ArrayCubemap = ArrayCubemapWebGPU(this, width, layers, format, type, levels, session)
        .also { session?.track(it) }

    override fun createArrayTexture(
        width: Int, height: Int, layers: Int, format: ColorFormat, type: ColorType, levels: Int, session: Session?
    ): ArrayTexture = ArrayTextureWebGPU(this, width, height, layers, format, type, levels, session)
        .also { session?.track(it) }

    override fun createCubemap(
        width: Int, format: ColorFormat, type: ColorType, levels: Int, session: Session?
    ): Cubemap = CubemapWebGPU(this, width, format, type, levels, session).also { session?.track(it) }

    override fun createVolumeTexture(
        width: Int, height: Int, depth: Int, format: ColorFormat, type: ColorType, levels: Int, session: Session?
    ): VolumeTexture = VolumeTextureWebGPU(this, width, height, depth, format, type, levels, session)
        .also { session?.track(it) }

    override fun createBufferTexture(
        elementCount: Int, format: ColorFormat, type: ColorType, session: Session?
    ): BufferTexture = error("WebGPU has no buffer textures")

    override fun createAtomicCounterBuffer(counterCount: Int, session: Session?): AtomicCounterBuffer =
        error("WebGPU has no atomic counter buffers")

    override fun createDynamicIndexBuffer(elementCount: Int, type: IndexType, session: Session?): IndexBuffer =
        IndexBufferWebGPU(this, elementCount, type, session).also { session?.track(it) }

    override fun writeIndices(buffer: IndexBuffer, indices: IntArray, count: Int) =
        (buffer as IndexBufferWebGPU).write(indices, count)

    override fun createShaderStorageBuffer(format: ShaderStorageFormat, session: Session?): ShaderStorageBuffer =
        ShaderStorageBufferWebGPU(this, format, session).also { session?.track(it) }

    override fun createCommandBuffer(size: UInt, session: Session?): CommandBuffer<Command> =
        CommandBufferWebGPU(this, size, session, Command::class).also { session?.track(it) }

    override fun createIndexedCommandBuffer(size: UInt, session: Session?): CommandBuffer<IndexedCommand> =
        CommandBufferWebGPU(this, size, session, IndexedCommand::class).also { session?.track(it) }

    override fun createCommand(vertexCount: UInt, instanceCount: UInt, baseVertex: Int, baseInstance: UInt): Command =
        CommandWebGPU(vertexCount, instanceCount, baseVertex, baseInstance)

    override fun createIndexedCommand(
        vertexCount: UInt, instanceCount: UInt, firstIndex: UInt, baseVertex: Int, baseInstance: UInt
    ): IndexedCommand = IndexedCommandWebGPU(vertexCount, instanceCount, firstIndex, baseVertex, baseInstance)

    override fun createGpuTimer(): GpuTimer = UnsupportedGpuTimer()

    override fun internalShaderResource(resourceId: String): String = unsupported("the shader resource $resourceId")

    // -- the frame

    private var encoder: GPUCommandEncoder? = null
    private var pass: GPURenderPassEncoder? = null

    /** the views of the render passes that are recorded */
    private val views = mutableListOf<GPUTextureView>()

    /** the color to clear the active render target with when the next render pass starts */
    private var pendingClear: ColorRGBa? = null

    /** the depth to clear the depth buffer of the active render target with when the next render pass starts */
    private var pendingDepthClear: Double? = null
    private var pendingStencilClear = 0

    /** how many times recorded work was sent to the GPU, for measurements */
    var submitCount = 0L
        private set

    /** how many draws were recorded, for measurements */
    var drawCount = 0L
        private set

    /** the buffers of the indices of the recorded draws */
    private val frameBuffers = mutableListOf<GPUBuffer>()

    override val activeRenderTarget: RenderTarget
        get() = targets.lastOrNull() ?: error("no render target is bound")

    /**
     * Set while a program runs on after it closed its own application, until its turn ends: nothing is recorded,
     * cleared or submitted then. The canvas that is current by then is that of another program.
     */
    internal var muted = false

    internal fun bind(target: RenderTarget) {
        if (muted) return
        endPass()
        targets.addLast(target)
    }

    internal fun unbind(target: RenderTarget) {
        if (muted) return
        require(targets.lastOrNull() === target) { "the render target is not the one that was bound last" }
        endPass()
        targets.removeLast()
    }

    /** the formats of what the active render target draws on */
    private fun targetFormats(target: RenderTarget): List<GPUTextureFormat> = when (target) {
        is RenderTargetWebGPU -> target.targetFormats
        else -> canvas.formats
    }

    private val canvasOpaque = listOf(false)

    private fun opaqueTargets(target: RenderTarget): List<Boolean> = when (target) {
        is RenderTargetWebGPU -> target.opaqueTargets
        else -> canvasOpaque
    }

    /** The render pass on the active render target, started when there is none. */
    private fun pass(): GPURenderPassEncoder {
        pass?.let { return it }
        endPipelineComputePass()
        val target = activeRenderTarget
        // before the encoder is taken: buffers of another size submit what is recorded
        if (target !is RenderTargetWebGPU) canvasBuffers()
        val encoder = encoder ?: device.createCommandEncoder().also { encoder = it }
        val targets = (target as? RenderTargetWebGPU)?.targets
        val samples = if (target is RenderTargetWebGPU) null else canvasSampleBuffer()
        val targetViews = targets?.map { it.view() } ?: listOf(samples!!.levelView(0))
        // the samples of a multisampled canvas are resolved to its texture, of which the view encodes linear colors
        // as sRGB
        val resolveView = if (samples != null && canvasSampleCount > 1) {
            surface.currentTexture().createView(TextureViewDescriptor(format = surface.srgbFormat))
        } else null
        // without samples the buffer is copied to the canvas when the recorded draws are submitted
        if (samples != null && canvasSampleCount == 1) canvas.dirty = true
        require(targetViews.isNotEmpty() || target.depthBuffer != null) { "the render target has no attachments" }
        views.addAll(targetViews)
        resolveView?.let { views.add(it) }
        val opaque = opaqueTargets(target)
        // the color is linear, sRGB textures encode it
        val clear = pendingClear?.toLinear()
        val depthClear = pendingDepthClear
        pendingClear = null
        pendingDepthClear = null
        val depthBuffer = target.depthBuffer as DepthBufferWebGPU?
        return encoder.beginRenderPass(
            RenderPassDescriptor(
                targetViews.mapIndexed { index, view ->
                    RenderPassColorAttachment(
                        view = view,
                        loadOp = if (clear != null) GPULoadOp.Clear else GPULoadOp.Load,
                        storeOp = GPUStoreOp.Store,
                        // the layer of a volume texture
                        depthSlice = targets?.get(index)?.depthSlice?.toUInt(),
                        resolveTarget = resolveView,
                        clearValue = clear?.let { Color(it.r, it.g, it.b, if (opaque[index]) 1.0 else it.alpha) }
                    )
                },
                depthBuffer?.let {
                    val loadOp = if (depthClear != null) GPULoadOp.Clear else GPULoadOp.Load
                    RenderPassDepthStencilAttachment(
                        view = it.view,
                        depthClearValue = depthClear?.toFloat(),
                        stencilClearValue = pendingStencilClear.toUInt(),
                        depthLoadOp = loadOp,
                        depthStoreOp = GPUStoreOp.Store,
                        stencilLoadOp = loadOp.takeIf { _ -> it.hasStencil },
                        stencilStoreOp = GPUStoreOp.Store.takeIf { _ -> it.hasStencil }
                    )
                }
            )
        ).also { pass = it }
    }

    /** Executes [pipeline] with what is kept of its draws between executions, see [DrawPipelineWebGPU]. */
    override fun executeDrawPipeline(pipeline: DrawPipeline, drawer: Drawer?) {
        if (muted) return
        val drawPipelines = canvas.drawPipelines ?: DrawPipelineWebGPU(this).also { canvas.drawPipelines = it }
        drawPipelines.execute(pipeline, drawer)
    }

    /**
     * Executes [pipeline] in one compute pass: a dispatch sees what the dispatches before it wrote, in a pass as well
     * as between passes, so the stages need no pass of their own.
     */
    override fun executeComputePipeline(pipeline: ComputePipeline, times: Int) {
        if (muted) return
        try {
            repeat(times) {
                for (stage in pipeline.stages) {
                    for (dispatch in stage.dispatches) {
                        // The parameters of a dispatch are read now, and are on the shader until it is recorded. What
                        // reads them can do anything: write a buffer, run another shader. The pass of the pipeline is
                        // ended by whatever submits or starts a pass, and is opened again here.
                        val shader = dispatch.shader() as? ComputeShaderWebGPU
                            ?: error("only compute shaders of the WebGPU driver can be dispatched")
                        shader.flushStorageBuffers()
                        val open = pipelineComputePass ?: computePass().also { pipelineComputePass = it }
                        shader.record(open, dispatch.width, dispatch.height, dispatch.depth)
                    }
                }
            }
        } finally {
            endPipelineComputePass()
        }
    }

    /** the compute pass that a compute pipeline records its dispatches in, while it is open */
    private var pipelineComputePass: GPUComputePassEncoder? = null

    private fun endPipelineComputePass() {
        pipelineComputePass?.end()
        pipelineComputePass = null
    }

    /** A compute pass that is recorded after the draws so far. The caller ends it. */
    internal fun computePass(): GPUComputePassEncoder {
        endPipelineComputePass()
        endPass()
        val encoder = encoder ?: device.createCommandEncoder().also { encoder = it }
        return encoder.beginComputePass()
    }

    /** Ends the render pass on the active render target, after which another target can be drawn on. */
    internal fun endPass() {
        endPipelineComputePass()
        if (pendingClear != null || pendingDepthClear != null) {
            pass()
        }
        pass?.end()
        pass = null
    }

    /** Clears the depth and stencil buffer of [target]. */
    internal fun clearDepth(target: RenderTarget, depth: Double, stencil: Int) {
        if (muted || target.depthBuffer == null) return
        bind(target)
        pendingDepthClear = depth
        pendingStencilClear = stencil
        unbind(target)
    }

    /** Clears the color of [target], and not its depth and stencil buffer. */
    internal fun clearColor(target: RenderTarget, color: ColorRGBa) {
        if (muted) return
        bind(target)
        pendingClear = color
        unbind(target)
    }

    /**
     * Sends what is recorded to the GPU. The application does this at the end of a frame, the driver before it
     * changes a buffer or a texture that recorded draws read.
     */
    fun submit() = submit(true)

    /**
     * Drops what is recorded without sending it to the GPU: what a program recorded after its application was
     * closed, on the canvas of another one.
     */
    internal fun discard() {
        pendingClear = null
        pendingDepthClear = null
        pass?.end()
        pass = null
        canvas.dirty = false
        // an encoder that is not finished is dropped by the browser
        encoder = null
        submit(check = false)
    }

    private fun submit(check: Boolean) {
        if (muted) return
        if (check) checkErrors()
        endPass()
        if (canvas.dirty) {
            canvas.dirty = false
            val drawn = canvas.samples
            if (drawn != null && drawn.width == surface.width && drawn.height == surface.height) {
                val encoder = encoder ?: device.createCommandEncoder().also { encoder = it }
                encoder.copyTextureToTexture(
                    TexelCopyTextureInfo(drawn.texture), TexelCopyTextureInfo(surface.currentTexture()),
                    Extent3D(drawn.width.toUInt(), drawn.height.toUInt())
                )
            }
        }
        encoder?.let {
            // the uniforms of all that is recorded, in one write for every buffer of the stream
            uniformStream.upload()
            device.queue.submit(listOf(it.finish()))
            submitCount++
        }
        encoder = null
        views.forEach { it.close() }
        views.clear()
        frameBuffers.forEach { it.close() }
        frameBuffers.clear()
        // what the recorded draws read can be written again
        epoch++
        vertexStream.reset()
        uniformStream.reset()
        pendingVertexBuffers.forEach { it.flush() }
        pendingVertexBuffers.clear()
        indexStream.reset()
        pendingIndexBuffers.forEach { it.flush() }
        pendingIndexBuffers.clear()
    }

    override fun finish() = submit()

    override fun clear(color: ColorRGBa) {
        if (muted) return
        // a render pass clears when it starts, what is recorded stays below the clear
        pass?.end()
        pass = null
        pendingClear = color
        // depth and stencil are cleared with the color, as the other drivers do
        pendingDepthClear = 1.0
        pendingStencilClear = 0
    }

    // -- draw state

    private var blendMode = BlendMode.OVER
    private var clip: Rectangle? = null
    private var depthWrite = false
    private var depthTestPass = DepthTestPass.ALWAYS
    private var cullTestPass = CullTestPass.ALWAYS
    private var depthRange = DepthRange.MINUS_ONE_TO_ONE
    private var frontStencil = StencilStyle()
    private var backStencil = StencilStyle()
    private var stencilReference = 0
    private var alphaToCoverage = false
    private var channelWriteMask = ChannelMask(red = true, green = true, blue = true, alpha = true)

    override fun setState(drawStyle: DrawStyle) {
        blendMode = drawStyle.blendMode ?: activeRenderTarget.blendModes.firstOrNull() ?: BlendMode.OVER
        clip = drawStyle.clip
        depthWrite = drawStyle.depthWrite
        depthTestPass = drawStyle.depthTestPass
        cullTestPass = drawStyle.cullTestPass
        depthRange = drawStyle.depthRange
        alphaToCoverage = drawStyle.alphaToCoverage
        channelWriteMask = drawStyle.channelWriteMask
        // the reference is set for a draw, the rest is a part of the pipeline. WebGPU has one reference and one
        // pair of masks for both faces, those of the front face are used
        stencilReference = drawStyle.frontStencil.stencilTestReference
        frontStencil = drawStyle.frontStencil.copy(stencilTestReference = 0)
        backStencil = drawStyle.backStencil.copy(stencilTestReference = 0)
    }

    private fun blendState(blendMode: BlendMode): BlendState? {
        fun state(
            source: GPUBlendFactor, destination: GPUBlendFactor, operation: GPUBlendOperation = GPUBlendOperation.Add
        ) = BlendComponent(operation, source, destination).let { BlendState(it, it) }
        // as the WebGL driver blends
        return when (blendMode) {
            BlendMode.SUBTRACT -> BlendState(
                BlendComponent(GPUBlendOperation.ReverseSubtract, GPUBlendFactor.SrcAlpha, GPUBlendFactor.One),
                BlendComponent(GPUBlendOperation.Add, GPUBlendFactor.One, GPUBlendFactor.One)
            )
            BlendMode.MULTIPLY -> state(GPUBlendFactor.Dst, GPUBlendFactor.OneMinusSrcAlpha)
            BlendMode.REMOVE -> state(GPUBlendFactor.Zero, GPUBlendFactor.OneMinusSrcAlpha)
            BlendMode.OVER -> state(GPUBlendFactor.One, GPUBlendFactor.OneMinusSrcAlpha)
            BlendMode.BLEND -> state(GPUBlendFactor.SrcAlpha, GPUBlendFactor.OneMinusSrcAlpha)
            BlendMode.ADD -> state(GPUBlendFactor.One, GPUBlendFactor.One)
            BlendMode.REPLACE -> null
            BlendMode.MIN -> state(GPUBlendFactor.One, GPUBlendFactor.One, GPUBlendOperation.Min)
            BlendMode.MAX -> state(GPUBlendFactor.One, GPUBlendFactor.One, GPUBlendOperation.Max)
        }
    }

    // -- pipelines

    /** what a render pipeline is made for */
    private data class PipelineKey(
        val shader: ShaderWebGPU,
        val vertexFormats: List<VertexFormat>,
        val instanceFormats: List<VertexFormat>,
        val primitive: DrawPrimitive,
        val blendMode: BlendMode,
        val targetFormats: List<GPUTextureFormat>,
        /** the targets without alpha, of which the alpha of the texture is not written */
        val opaqueTargets: List<Boolean>,
        val depthFormat: GPUTextureFormat?,
        val depthWrite: Boolean,
        val depthTestPass: DepthTestPass,
        val cullTestPass: CullTestPass,
        val frontStencil: StencilStyle,
        val backStencil: StencilStyle,
        val sampleCount: Int,
        val alphaToCoverage: Boolean,
        val channelWriteMask: ChannelMask,
        /** drawn on a texture, where the vertex stage keeps the flip of y */
        val offscreen: Boolean
    )

    private val pipelines = mutableMapOf<PipelineKey, GPURenderPipeline>()
    private val float32Formats = setOf(GPUTextureFormat.RGBA32Float, GPUTextureFormat.RG32Float, GPUTextureFormat.R32Float)
    // the formats of integers, which are not blended
    private val unblendedFormats = GPUTextureFormat.entries.filter { it.name.endsWith("Uint") || it.name.endsWith("Sint") }
        .toSet()
    private val disabledStencil = StencilStyle()

    /** a disabled test passes and keeps the stencil buffer as it is, whatever its operations are */
    private fun stencilStyle(style: StencilStyle) =
        if (style.stencilTest == StencilTest.DISABLED) disabledStencil else style

    /** Closes the pipelines of a shader that is destroyed. */
    internal fun forget(shader: ShaderWebGPU) {
        shaders.remove(shader)
        pipelines.keys.filter { it.shader === shader }.forEach { pipelines.remove(it)?.close() }
    }

    internal fun forget(shader: ComputeShaderWebGPU) {
        shaders.remove(shader)
    }

    private fun stencilState(style: StencilStyle): StencilFaceState {
        fun operation(operation: StencilOperation) = when (operation) {
            StencilOperation.KEEP -> GPUStencilOperation.Keep
            StencilOperation.ZERO -> GPUStencilOperation.Zero
            StencilOperation.REPLACE -> GPUStencilOperation.Replace
            StencilOperation.INCREASE -> GPUStencilOperation.IncrementClamp
            StencilOperation.INCREASE_WRAP -> GPUStencilOperation.IncrementWrap
            StencilOperation.DECREASE -> GPUStencilOperation.DecrementClamp
            StencilOperation.DECREASE_WRAP -> GPUStencilOperation.DecrementWrap
            StencilOperation.INVERT -> GPUStencilOperation.Invert
        }
        return StencilFaceState(
            compare = when (style.stencilTest) {
                StencilTest.NEVER -> GPUCompareFunction.Never
                StencilTest.LESS -> GPUCompareFunction.Less
                StencilTest.LESS_OR_EQUAL -> GPUCompareFunction.LessEqual
                StencilTest.GREATER -> GPUCompareFunction.Greater
                StencilTest.GREATER_OR_EQUAL -> GPUCompareFunction.GreaterEqual
                StencilTest.EQUAL -> GPUCompareFunction.Equal
                StencilTest.NOT_EQUAL -> GPUCompareFunction.NotEqual
                // without a test nothing is written either, see the pipeline key
                StencilTest.ALWAYS, StencilTest.DISABLED -> GPUCompareFunction.Always
            },
            failOp = operation(style.stencilFailOperation),
            depthFailOp = operation(style.depthFailOperation),
            passOp = operation(style.depthPassOperation)
        )
    }

    private fun bufferLayout(shader: ShaderWebGPU, format: VertexFormat, instances: Boolean): VertexBufferLayout {
        val prefix = if (instances) "i" else "a"
        val attributes = format.items.flatMap { item ->
            // padding has no attribute, and neither has what the shader does not declare
            val location = shader.attributeLocations["${prefix}_${item.attribute}"]
            if (item.attribute == "_" || location == null) return@flatMap emptyList()
            require(item.arraySize == 1) { "the attribute ${item.attribute}: arrays are not supported, WebGPU has none" }
            // the format of the attribute, or of a column of it, and its number of columns
            val (vertexFormat, columns) = when (item.type) {
                VertexElementType.FLOAT32 -> GPUVertexFormat.Float32 to 1
                VertexElementType.VECTOR2_FLOAT32 -> GPUVertexFormat.Float32x2 to 1
                VertexElementType.VECTOR3_FLOAT32 -> GPUVertexFormat.Float32x3 to 1
                VertexElementType.VECTOR4_FLOAT32 -> GPUVertexFormat.Float32x4 to 1
                VertexElementType.INT32 -> GPUVertexFormat.Sint32 to 1
                VertexElementType.VECTOR2_INT32 -> GPUVertexFormat.Sint32x2 to 1
                VertexElementType.VECTOR3_INT32 -> GPUVertexFormat.Sint32x3 to 1
                VertexElementType.VECTOR4_INT32 -> GPUVertexFormat.Sint32x4 to 1
                VertexElementType.UINT32 -> GPUVertexFormat.Uint32 to 1
                VertexElementType.VECTOR2_UINT32 -> GPUVertexFormat.Uint32x2 to 1
                VertexElementType.VECTOR3_UINT32 -> GPUVertexFormat.Uint32x3 to 1
                VertexElementType.VECTOR4_UINT32 -> GPUVertexFormat.Uint32x4 to 1
                VertexElementType.MATRIX22_FLOAT32 -> GPUVertexFormat.Float32x2 to 2
                VertexElementType.MATRIX33_FLOAT32 -> GPUVertexFormat.Float32x3 to 3
                VertexElementType.MATRIX44_FLOAT32 -> GPUVertexFormat.Float32x4 to 4
                else -> unsupported("vertex attributes of type ${item.type}")
            }
            // the columns of a matrix are attributes of their own, see GlslRewriter
            (0 until columns).map { column ->
                VertexAttribute(vertexFormat, (item.offset + column * columns * 4).toULong(), (location + column).toUInt())
            }
        }
        return VertexBufferLayout(
            format.size.toULong(), attributes, if (instances) GPUVertexStepMode.Instance else GPUVertexStepMode.Vertex
        )
    }

    private fun pipeline(key: PipelineKey): GPURenderPipeline = pipelines.getOrPut(key) {
        val shader = key.shader
        val topology = when (key.primitive) {
            DrawPrimitive.TRIANGLES -> GPUPrimitiveTopology.TriangleList
            DrawPrimitive.TRIANGLE_STRIP -> GPUPrimitiveTopology.TriangleStrip
            DrawPrimitive.LINES -> GPUPrimitiveTopology.LineList
            DrawPrimitive.LINE_STRIP -> GPUPrimitiveTopology.LineStrip
            DrawPrimitive.POINTS -> GPUPrimitiveTopology.PointList
            else -> unsupported("the primitive ${key.primitive}")
        }
        device.createRenderPipeline(
            RenderPipelineDescriptor(
                vertex = VertexState(
                    module = shader.vertexModule,
                    entryPoint = "main",
                    buffers = key.vertexFormats.map { bufferLayout(shader, it, false) } +
                            key.instanceFormats.map { bufferLayout(shader, it, true) }
                ),
                primitive = PrimitiveState(
                    topology,
                    // for strips that are drawn with indices, which are 32 bit
                    stripIndexFormat = GPUIndexFormat.Uint32.takeIf {
                        topology == GPUPrimitiveTopology.LineStrip || topology == GPUPrimitiveTopology.TriangleStrip
                    },
                    // counter-clockwise faces are front faces as in OpenGL, the flip of y for textures turns them around
                    frontFace = if (key.offscreen) GPUFrontFace.CW else GPUFrontFace.CCW,
                    cullMode = when (key.cullTestPass) {
                        CullTestPass.ALWAYS -> GPUCullMode.None
                        CullTestPass.FRONT -> GPUCullMode.Back
                        CullTestPass.BACK -> GPUCullMode.Front
                        CullTestPass.NEVER -> unsupported("culling of all faces")
                    }
                ),
                depthStencil = key.depthFormat?.let {
                    // the faces are turned around with the flip of y for textures
                    val front = stencilState(if (key.offscreen) key.backStencil else key.frontStencil)
                    val back = stencilState(if (key.offscreen) key.frontStencil else key.backStencil)
                    DepthStencilState(
                        format = it,
                        stencilFront = if (key.offscreen) back else front,
                        stencilBack = if (key.offscreen) front else back,
                        stencilReadMask = key.frontStencil.stencilTestMask.toUInt(),
                        stencilWriteMask = key.frontStencil.stencilWriteMask.toUInt(),
                        depthWriteEnabled = key.depthWrite,
                        depthCompare = when (key.depthTestPass) {
                            DepthTestPass.ALWAYS -> GPUCompareFunction.Always
                            DepthTestPass.LESS -> GPUCompareFunction.Less
                            DepthTestPass.LESS_OR_EQUAL -> GPUCompareFunction.LessEqual
                            DepthTestPass.EQUAL -> GPUCompareFunction.Equal
                            DepthTestPass.GREATER -> GPUCompareFunction.Greater
                            DepthTestPass.GREATER_OR_EQUAL -> GPUCompareFunction.GreaterEqual
                            DepthTestPass.NEVER -> GPUCompareFunction.Never
                        }
                    )
                },
                fragment = FragmentState(
                    targets = key.targetFormats.mapIndexed { index, format ->
                        val mask = key.channelWriteMask
                        var writeMask = GPUColorWrite.None
                        // a target that the shader has no output for is left as it is, WebGPU does not take a
                        // pipeline that could write it
                        if (shader.fragment.attributes.any { it.location == index }) {
                            if (mask.red) writeMask = writeMask or GPUColorWrite.Red
                            if (mask.green) writeMask = writeMask or GPUColorWrite.Green
                            if (mask.blue) writeMask = writeMask or GPUColorWrite.Blue
                            if (mask.alpha && !key.opaqueTargets[index]) writeMask = writeMask or GPUColorWrite.Alpha
                        }
                        // 32 bit floats and integers are not blended, the first without a feature that not every
                        // device has
                        val blends = format !in unblendedFormats &&
                                (format !in float32Formats || GPUFeatureName.Float32Blendable in surface.features)
                        // coverage takes the place of blending, as on the other drivers
                        ColorTargetState(format, if (key.alphaToCoverage || !blends) null else blendState(key.blendMode), writeMask)
                    },
                    module = shader.fragmentModule,
                    entryPoint = "main"
                ),
                multisample = MultisampleState(
                    count = key.sampleCount.toUInt(),
                    alphaToCoverageEnabled = key.alphaToCoverage && key.sampleCount > 1
                ),
                layout = shader.pipelineLayout,
                label = shader.name
            )
        )
    }

    // -- draws

    private fun draw(
        shader: Shader,
        vertexBuffers: List<VertexBuffer>,
        instanceAttributes: List<VertexBuffer>,
        drawPrimitive: DrawPrimitive,
        vertexOffset: Int,
        vertexCount: Int,
        instanceOffset: Int,
        instanceCount: Int,
        indexBuffer: IndexBufferWebGPU? = null,
        firstIndex: Int = 0,
        /** the commands to draw instead of one draw, [commandCount] of them from [commandIndex] on */
        commands: CommandBufferWebGPU<*>? = null,
        commandCount: Int = 0,
        commandIndex: Int = 0
    ) {
        shader as ShaderWebGPU
        if (muted || vertexCount == 0 || instanceCount == 0) return
        if (commands != null) {
            if (commandCount == 0) return
            require(commandIndex >= 0 && commandIndex + commandCount <= commands.size.toInt()) {
                "the commands $commandIndex to ${commandIndex + commandCount} are not all in a buffer of ${commands.size} commands"
            }
            if (drawPrimitive == DrawPrimitive.TRIANGLE_FAN || drawPrimitive == DrawPrimitive.LINE_LOOP) {
                unsupported("$drawPrimitive with a command buffer")
            }
        }
        if (indexBuffer != null && (drawPrimitive == DrawPrimitive.TRIANGLE_FAN || drawPrimitive == DrawPrimitive.LINE_LOOP)) {
            unsupported("$drawPrimitive with an index buffer")
        }
        // WebGPU has no triangle fans or line loops, they are drawn as triangles and line strips with indices
        val (primitive, indices) = when (drawPrimitive) {
            DrawPrimitive.TRIANGLE_FAN -> {
                if (vertexCount < 3) return
                DrawPrimitive.TRIANGLES to IntArray((vertexCount - 2) * 3) {
                    vertexOffset + when (it % 3) {
                        0 -> 0
                        1 -> it / 3 + 1
                        else -> it / 3 + 2
                    }
                }
            }

            DrawPrimitive.LINE_LOOP -> {
                if (vertexCount < 2) return
                DrawPrimitive.LINE_STRIP to IntArray(vertexCount + 1) { vertexOffset + it % vertexCount }
            }

            else -> drawPrimitive to null
        }
        val target = activeRenderTarget
        val offscreen = target is RenderTargetWebGPU
        val depthBuffer = target.depthBuffer as DepthBufferWebGPU?
        val stencil = depthBuffer?.hasStencil == true
        val pipeline = pipeline(
            PipelineKey(
                shader, vertexBuffers.map { it.vertexFormat }, instanceAttributes.map { it.vertexFormat },
                primitive, blendMode, targetFormats(target), opaqueTargets(target),
                depthBuffer?.textureFormat, depthWrite, depthTestPass, cullTestPass,
                // a disabled test keeps the stencil buffer as it is, and so does a depth buffer without stencil
                if (stencil) stencilStyle(frontStencil) else disabledStencil,
                if (stencil) stencilStyle(backStencil) else disabledStencil,
                if (target is RenderTargetWebGPU) target.sampleCount else canvasSampleCount, alphaToCoverage,
                channelWriteMask,
                offscreen
            )
        )
        shader.uniform(GlslRewriter.FLIP_Y_UNIFORM, if (offscreen) 1.0f else -1.0f)
        shader.uniform(
            GlslRewriter.CONVERT_DEPTH_UNIFORM, if (depthRange == DepthRange.MINUS_ONE_TO_ONE) 1.0f else 0.0f
        )
        // textures are drawn on with their bottom row first, as in OpenGL
        if (offscreen) {
            shader.uniform(GlslRewriter.FRAGMENT_Y_UNIFORM, 1.0f, 0.0f)
        } else {
            shader.uniform(GlslRewriter.FRAGMENT_Y_UNIFORM, -1.0f, surface.height.toFloat())
        }
        // a storage buffer that is a view of a vertex buffer is read as the buffer is, not as its stream has it
        shader.flushStorageBuffers()
        // where the vertices and the instances of the draw are read
        fun sources() = vertexBuffers.map {
            it as VertexBufferWebGPU
            if (commands != null) {
                // a command can draw any of the vertices, from the vertex it starts at
                it.source(0, it.vertexCount * it.vertexFormat.size)
            } else if (indexBuffer == null) {
                it.source(vertexOffset * it.vertexFormat.size, (vertexOffset + vertexCount) * it.vertexFormat.size)
            } else {
                // the vertices up to the highest index that is in the index buffer
                it.source(0, minOf(indexBuffer.vertexCount, it.vertexCount) * it.vertexFormat.size)
            }
        } + instanceAttributes.map {
            it as VertexBufferWebGPU
            if (commands != null) {
                it.source(0, it.vertexCount * it.vertexFormat.size)
            } else {
                it.source(instanceOffset * it.vertexFormat.size, (instanceOffset + instanceCount) * it.vertexFormat.size)
            }
        }
        var sources = sources()
        var indexSource = indexBuffer?.source(firstIndex, vertexCount)
        if (sources.any { it == null } || (indexBuffer != null && indexSource == null)) {
            // a part of a buffer is in a stream and another part is not: after the recorded draws are submitted all
            // of it is in the buffer itself
            submit()
            sources = sources()
            indexSource = indexBuffer?.source(firstIndex, vertexCount)
        }

        drawCount += if (commands != null) commandCount else 1
        val pass = pass()
        // again, when what was recorded was submitted since: the buffers the shader reads are read by this draw, which
        // is recorded now, and what is written to them before it is submitted goes to the streams
        shader.flushStorageBuffers()
        pass.setPipeline(pipeline)
        if (stencil) pass.setStencilReference(stencilReference.toUInt())
        shader.bind(pass)
        (vertexBuffers + instanceAttributes).forEachIndexed { index, buffer ->
            val (source, offset) = sources[index]!!
            (buffer as VertexBufferWebGPU).usedEpoch = epoch
            // the first instance is where the buffers of the instances start, and not the first instance of the
            // draw: the index of an instance in a shader starts at 0 then, as gl_InstanceID does in OpenGL
            val first = if (index < vertexBuffers.size) 0 else instanceOffset * buffer.vertexFormat.size
            pass.setVertexBuffer(index.toUInt(), source, (offset + first).toULong())
        }
        val width = if (offscreen) target.effectiveWidth else surface.width
        val height = if (offscreen) target.effectiveHeight else surface.height
        val clip = clip
        if (clip == null) {
            pass.setScissorRect(0u, 0u, width.toUInt(), height.toUInt())
        } else {
            // the clip rectangle has its origin in the top-left corner, as the scissor rectangle of WebGPU
            val scale = target.contentScale
            val x0 = (clip.x * scale).toInt().coerceIn(0, width)
            val x1 = ((clip.x + clip.width) * scale).toInt().coerceIn(x0, width)
            var y0 = (clip.y * scale).toInt().coerceIn(0, height)
            var y1 = ((clip.y + clip.height) * scale).toInt().coerceIn(y0, height)
            if (offscreen) {
                // textures are drawn on with their bottom row first
                y0 = height - y1.also { y1 = height - y0 }
            }
            pass.setScissorRect(x0.toUInt(), y0.toUInt(), (x1 - x0).toUInt(), (y1 - y0).toUInt())
        }
        if (commands != null) {
            // every command is a draw of its own, WebGPU has no draw of several
            if (indexBuffer != null) {
                val (source, offset) = indexSource!!
                indexBuffer.usedEpoch = epoch
                pass.setIndexBuffer(source, GPUIndexFormat.Uint32, offset.toULong())
            }
            for (command in commandIndex until commandIndex + commandCount) {
                val at = (command * commands.stride).toULong()
                if (indexBuffer != null) pass.drawIndexedIndirect(commands.buffer, at) else pass.drawIndirect(commands.buffer, at)
            }
        } else if (indexBuffer != null) {
            val (source, offset) = indexSource!!
            indexBuffer.usedEpoch = epoch
            pass.setIndexBuffer(source, GPUIndexFormat.Uint32, offset.toULong())
            pass.drawIndexed(vertexCount.toUInt(), instanceCount.toUInt(), firstIndex.toUInt(), 0, 0u)
        } else if (indices == null) {
            pass.draw(vertexCount.toUInt(), instanceCount.toUInt(), vertexOffset.toUInt(), 0u)
        } else {
            val indexBuffer = device.createBuffer(
                BufferDescriptor((indices.size * 4).toULong(), GPUBufferUsage.Index or GPUBufferUsage.CopyDst)
            )
            device.queue.writeBuffer(indexBuffer, 0uL, ArrayBuffer.of(indices))
            frameBuffers.add(indexBuffer)
            pass.setIndexBuffer(indexBuffer, GPUIndexFormat.Uint32)
            pass.drawIndexed(indices.size.toUInt(), instanceCount.toUInt(), 0u, 0, 0u)
        }
    }

    override fun drawVertexBuffer(
        shader: Shader, vertexBuffers: List<VertexBuffer>, drawPrimitive: DrawPrimitive, vertexOffset: Int,
        vertexCount: Int, verticesPerPatch: Int
    ) = draw(shader, vertexBuffers, emptyList(), drawPrimitive, vertexOffset, vertexCount, 0, 1)

    override fun drawInstances(
        shader: Shader, vertexBuffers: List<VertexBuffer>, instanceAttributes: List<VertexBuffer>,
        drawPrimitive: DrawPrimitive, vertexOffset: Int, vertexCount: Int, instanceOffset: Int, instanceCount: Int,
        verticesPerPatch: Int
    ) = draw(
        shader, vertexBuffers, instanceAttributes, drawPrimitive, vertexOffset, vertexCount, instanceOffset,
        instanceCount
    )

    // the offset of the first index is in bytes, as the OpenGL driver takes it
    override fun drawIndexedVertexBuffer(
        shader: Shader, indexBuffer: IndexBuffer, vertexBuffers: List<VertexBuffer>, drawPrimitive: DrawPrimitive,
        indexOffset: Int, indexCount: Int, verticesPerPatch: Int
    ) = draw(
        shader, vertexBuffers, emptyList(), drawPrimitive, 0, indexCount, 0, 1,
        indexBuffer as IndexBufferWebGPU, indexOffset
    )

    override fun drawIndexedInstances(
        shader: Shader, indexBuffer: IndexBuffer, vertexBuffers: List<VertexBuffer>,
        instanceAttributes: List<VertexBuffer>, drawPrimitive: DrawPrimitive, indexOffset: Int, indexCount: Int,
        instanceOffset: Int, instanceCount: Int, verticesPerPatch: Int
    ) = draw(
        shader, vertexBuffers, instanceAttributes, drawPrimitive, 0, indexCount, instanceOffset, instanceCount,
        indexBuffer as IndexBufferWebGPU, indexOffset
    )

    // all of the buffers is what the commands can draw
    override fun drawCommandBuffer(
        shader: Shader, commandBuffer: CommandBuffer<Command>, vertexBuffers: List<VertexBuffer>,
        instanceAttributes: List<VertexBuffer>, drawPrimitive: DrawPrimitive, commandCount: Int,
        commandBufferIndex: Int
    ) = draw(
        shader, vertexBuffers, instanceAttributes, drawPrimitive, 0, vertexBuffers.minOfOrNull { it.vertexCount } ?: 1,
        0, instanceAttributes.minOfOrNull { it.vertexCount } ?: 1,
        commands = commandBuffer as CommandBufferWebGPU<*>, commandCount = commandCount, commandIndex = commandBufferIndex
    )

    override fun drawIndexedCommandBuffer(
        shader: Shader, indexBuffer: IndexBuffer, commandBuffer: CommandBuffer<IndexedCommand>,
        vertexBuffers: List<VertexBuffer>, instanceAttributes: List<VertexBuffer>, primitiveType: DrawPrimitive,
        commandCount: Int, commandBufferIndex: Int
    ) = draw(
        shader, vertexBuffers, instanceAttributes, primitiveType, 0, indexBuffer.indexCount,
        0, instanceAttributes.minOfOrNull { it.vertexCount } ?: 1, indexBuffer as IndexBufferWebGPU, 0,
        commandBuffer as CommandBufferWebGPU<*>, commandCount, commandBufferIndex
    )

    /**
     * Submits what is recorded and gives up what the driver holds: its pipelines, streams, the buffers of the canvas,
     * and the device. Nothing can be drawn with it afterwards.
     */
    fun close() {
        if (closed) return
        submit()
        canvases.forEach { releaseShareGroup(it.shareGroupID) }
        closed = true
        shaders.toList().forEach { it.clearBindGroups() }
        pipelines.values.forEach { it.close() }
        pipelines.clear()
        vertexStream.close()
        indexStream.close()
        uniformStream.close()
        canvases.forEach {
            it.destroyBuffers()
            it.surface.close()
        }
        if (Driver.driver === this) Driver.driver = null
    }

    override fun memoryBarrier(barriers: Set<MemoryBarrier>) {
    }

    override fun destroyContext(context: Long) {
    }
}
