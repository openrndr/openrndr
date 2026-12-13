package org.openrndr.draw

import org.openrndr.color.ColorRGBa
import org.openrndr.internal.Driver
import org.openrndr.internal.DrawPipelineExecutor
import org.openrndr.internal.VertexBufferDrawer
import org.openrndr.math.Matrix44

/**
 * Values of shade style parameters that draws of a [DrawPipeline] share, such as the values of a material. [version]
 * changes when a value changes: drivers that keep the values of draws write those of a group again only then. The
 * parameters must be parameters of the styles of the draws that use the group, of the same types.
 * @since 0.5.1
 */
class ParameterGroup : StyleParameters {
    /** counts the changes of the values and types of the parameters */
    var version = 0L
        private set

    override var parameterValues: MutableMap<String, Any> = ObservableHashmap(mutableMapOf()) { version++ }
    override var parameterTypes: ObservableHashmap<String, String> = ObservableHashmap(mutableMapOf()) { version++ }
    override var textureBaseIndex: Int = 2
}

/**
 * Makes a [ParameterGroup] with the parameters [builder] sets
 * @since 0.5.1
 */
fun parameterGroup(builder: ParameterGroup.() -> Unit = {}): ParameterGroup = ParameterGroup().apply(builder)

/**
 * Parameters a block of a [DrawPipeline] sets, recorded in the order they are set. They are used instead of the
 * values of the style and of the draw's [ParameterGroup], and must be parameters of the style of the same types.
 */
sealed class BlockParameters : StyleParameters {
    internal val recordedValues = RecordedParameters<Any>()
    internal val recordedTypes = RecordedParameters<String>()
    override var parameterValues: MutableMap<String, Any> = recordedValues
    override var parameterTypes: ObservableHashmap<String, String> = ObservableHashmap(recordedTypes) {}
    override var textureBaseIndex: Int = 2

    /** the number of parameters set, see [parameterName], [parameterType] and [parameterValue] */
    val parameterCount: Int get() = recordedValues.size
    fun parameterName(index: Int): String = recordedValues.names[index]!!
    fun parameterType(index: Int): String = recordedTypes.items[index] as String
    fun parameterValue(index: Int): Any = recordedValues.items[index]!!

    internal fun clearParameters() {
        recordedValues.clear()
        recordedTypes.clear()
    }
}

/** what the block of a pass of a [DrawPipeline] sets each time the pipeline is executed, see [DrawPassBuilder.each] */
class DrawPassValues : BlockParameters() {
    /** the view matrix of the draws of the pass, that of the drawer the pipeline is executed with when null */
    var view: Matrix44? = null

    /** the projection matrix of the draws of the pass, that of the drawer the pipeline is executed with when null */
    var projection: Matrix44? = null

    /** is the pass rendered? A pass that isn't is skipped, its target is not cleared */
    var enabled = true

    /** the indices of the draws that are drawn this time, see [drawOnly]; all draws are drawn when null */
    var drawIndices: IntArray? = null
        private set

    /** the number of indices of [drawIndices] that are used */
    var drawIndexCount = 0
        private set

    /**
     * Draws only the draws of the first [count] of [indices] this time, in that order, instead of all draws of the pass.
     * Indices are those [DrawPassBuilder.draw] returned. The draws that are left out cost nothing, their blocks don't
     * run, which suits draws culled per view. [indices] is read as the pass is drawn, it is not copied.
     */
    fun drawOnly(indices: IntArray, count: Int = indices.size) {
        require(count in 0..indices.size) { "$count indices of ${indices.size}" }
        drawIndices = indices
        drawIndexCount = count
    }

    internal fun reset() {
        clearParameters()
        view = null
        projection = null
        enabled = true
        drawIndices = null
        drawIndexCount = 0
    }
}

/** what the block of a draw of a [DrawPipeline] sets each time the pipeline is executed, see [DrawPassBuilder.draw] */
class DrawValues : BlockParameters() {
    /** the model matrix of the draw */
    var model: Matrix44 = Matrix44.IDENTITY

    /** is the draw drawn? */
    var enabled = true

    /** the number of instances of an instanced draw, that of the draw when null */
    var instanceCount: Int? = null

    /** the first vertex or index and the number of vertices or indices, those of the draw when null */
    var first: Int? = null
    var count: Int? = null

    /** the cull test of the draw, that of the state of the pass when null */
    var cullTestPass: CullTestPass? = null

    /**
     * the instance attributes of the draw, of the formats of those it was recorded with, its own when null. Buffers
     * that stay the same objects from one execution to the next cost less than buffers taken from a pool each time.
     */
    var instanceAttributes: List<VertexBuffer>? = null

    internal fun reset() {
        clearParameters()
        model = Matrix44.IDENTITY
        enabled = true
        instanceCount = null
        first = null
        count = null
        cullTestPass = null
        instanceAttributes = null
    }
}

/**
 * One draw of a [DrawPass]: [vertexBuffers] drawn as [primitive] with [style], indexed by [indexBuffer] when it is
 * given, instanced with [instanceAttributes] when [instanceCount] is more than 0. The values of [group] and those
 * [block] sets are used instead of those of the style.
 *
 * A draw of [commands] draws [count] commands of the buffer from [first], with the instance attributes; the commands
 * say how many vertices and instances each draws. They are commands of [IndexedCommand] when [indexBuffer] is given,
 * of [Command] otherwise.
 * @since 0.5.1
 */
class PipelineDraw(
    val vertexBuffers: List<VertexBuffer>,
    val primitive: DrawPrimitive,
    val style: ShadeStyle?,
    val state: DrawStyle,
    val indexBuffer: IndexBuffer?,
    val instanceAttributes: List<VertexBuffer>,
    val instanceCount: Int,
    val first: Int,
    val count: Int,
    val group: ParameterGroup?,
    val block: (DrawValues.() -> Unit)?,
    val commands: CommandBuffer<*>? = null
) {
    init {
        require(style != null || (group == null)) { "draws with parameter groups have a shade style" }
    }

    /** are the instance attributes used, by instances or by the commands? */
    val instanced: Boolean get() = instanceCount > 0 || commands != null

    /** the values the block set when the pipeline was executed last, reused from one execution to the next */
    val values = DrawValues()

    /** what a driver keeps of the draw, see [DrawPipelineExecutor] */
    var driverState: Any? = null

    /** runs [block] for this execution, returns [values] */
    fun runBlock(): DrawValues {
        values.reset()
        block?.invoke(values)
        return values
    }
}

/**
 * One pass of a [DrawPipeline]: [draws] into [target] in one rendering, after the clears of its attachments
 * @since 0.5.1
 */
class DrawPass(
    val target: RenderTarget,
    val clearColor: ColorRGBa?,
    val clearDepth: Double?,
    val clearStencil: Int?,
    val each: (DrawPassValues.() -> Unit)?,
    val draws: List<PipelineDraw>
) {
    /** the values the block of the pass set when the pipeline was executed last */
    val values = DrawPassValues()

    /** what a driver keeps of the pass, see [DrawPipelineExecutor] */
    var driverState: Any? = null

    /** runs the block of the pass for this execution, returns [values] */
    fun runEach(): DrawPassValues {
        values.reset()
        each?.invoke(values)
        return values
    }

    /** runs [action] for the draws [values] selects for this execution, see [DrawPassValues.drawOnly] */
    inline fun forEachDraw(values: DrawPassValues, action: (PipelineDraw) -> Unit) {
        val indices = values.drawIndices
        if (indices == null) {
            for (i in draws.indices) action(draws[i])
        } else {
            for (i in 0 until values.drawIndexCount) action(draws[indices[i]])
        }
    }

    /** clears the attachments of [target] as the pass asks for */
    fun clear() {
        if (clearColor != null) {
            for (i in target.colorAttachments.indices) target.clearColor(i, clearColor)
        }
        if (clearDepth != null || clearStencil != null) {
            target.clearDepth(clearDepth ?: 1.0, clearStencil ?: 0)
        }
    }
}

/**
 * Draws recorded once and executed each frame: [passes] that render into their targets one after the other. What is
 * the same each frame is resolved once by drivers that can, such as the Vulkan driver: the shaders, pipelines and
 * bindings of the draws. What changes comes from the blocks of the passes and draws, which run each time the pipeline
 * is executed, and from [ParameterGroup]s. The OpenGL driver draws the draws one by one as the drawer does, with the
 * same results.
 *
 * ```
 * val material = parameterGroup { parameter("baseColor", ColorRGBa.RED) }
 * val gbuffer = drawPipeline {
 *     pass(target) {
 *         clear(color = ColorRGBa.TRANSPARENT, depth = 1.0)
 *         state { depthWrite = true; depthTestPass = DepthTestPass.LESS_OR_EQUAL }
 *         each { view = camera.view; projection = camera.projection }
 *         draw(mesh, DrawPrimitive.TRIANGLES, style = style, group = material) { model = transform }
 *     }
 * }
 * gbuffer.execute()
 * ```
 *
 * The values of a draw's style are those of the style when it is executed, overridden by those of its group, then by
 * those of the block of its pass, then by those of its own block. A pass draws all of its draws whose blocks leave them
 * enabled, or only those the block of the pass selects with [DrawPassValues.drawOnly]. The work after the pipeline sees what it drew, the
 * attachments of the targets are ready to be sampled. Buffers are written before the pipeline is executed, not in its
 * blocks.
 * @since 0.5.1
 */
class DrawPipeline(val passes: List<DrawPass>) {
    private var drawer: VertexBufferDrawer? = null
    private var drawerDriver: Driver? = null

    /**
     * Executes the passes. [drawer] gives the view and projection of passes that don't set their own, the identity
     * when it is null.
     */
    fun execute(drawer: Drawer? = null) {
        when (val driver = Driver.instance) {
            is DrawPipelineExecutor -> driver.executeDrawPipeline(this, drawer)
            else -> executeDraws(drawer)
        }
    }

    /** draws the draws one by one through the drawer's code, for drivers that have no [DrawPipelineExecutor] */
    private fun executeDraws(drawer: Drawer?) {
        val vertexBufferDrawer = this.drawer.takeIf { drawerDriver === Driver.instance }
            ?: VertexBufferDrawer().also { this.drawer = it; drawerDriver = Driver.instance }
        for (pass in passes) {
            val passValues = pass.runEach()
            if (!passValues.enabled) continue
            val view = passValues.view ?: drawer?.view ?: Matrix44.IDENTITY
            val projection = passValues.projection ?: drawer?.projection ?: Matrix44.IDENTITY
            val target = pass.target
            target.bind()
            try {
                pass.clear()
                pass.forEachDraw(passValues) { draw ->
                    val values = draw.runBlock()
                    if (!values.enabled) return@forEachDraw
                    val context = DrawContext(values.model, view, projection, target.width, target.height, target.contentScale, 1.0)
                    val style = values.cullTestPass?.let { draw.state.copy(cullTestPass = it) } ?: draw.state
                    withParameters(draw.style, draw.group, passValues, values) {
                        val first = values.first ?: draw.first
                        val count = values.count ?: draw.count
                        val instances = values.instanceCount ?: draw.instanceCount
                        val instanceAttributes = values.instanceAttributes ?: draw.instanceAttributes
                        val indexBuffer = draw.indexBuffer
                        val commands = draw.commands
                        @Suppress("UNCHECKED_CAST")
                        when {
                            commands != null && indexBuffer != null -> vertexBufferDrawer.drawVertexBufferCommands(
                                context, style, draw.primitive, indexBuffer, draw.vertexBuffers, instanceAttributes,
                                commands as CommandBuffer<IndexedCommand>, count, first
                            )

                            commands != null -> vertexBufferDrawer.drawVertexBufferCommands(
                                context, style, draw.primitive, draw.vertexBuffers, instanceAttributes,
                                commands as CommandBuffer<Command>, count, first
                            )

                            instances > 0 && indexBuffer != null -> vertexBufferDrawer.drawVertexBufferInstances(
                                context, style, draw.primitive, indexBuffer, draw.vertexBuffers, instanceAttributes, first, count, instances
                            )

                            instances > 0 -> vertexBufferDrawer.drawVertexBufferInstances(
                                context, style, draw.primitive, draw.vertexBuffers, instanceAttributes, first, count, instances
                            )

                            indexBuffer != null -> vertexBufferDrawer.drawVertexBuffer(
                                context, style, draw.primitive, indexBuffer, draw.vertexBuffers, first, count
                            )

                            else -> vertexBufferDrawer.drawVertexBuffer(context, style, draw.primitive, draw.vertexBuffers, first, count)
                        }
                    }
                }
            } finally {
                target.unbind()
            }
        }
    }

    /**
     * Puts the values of [group], [pass] and [draw] on [style] while [block] runs, in that order so that the later
     * win, and puts the values of the style back after
     */
    private inline fun withParameters(style: ShadeStyle?, group: ParameterGroup?, pass: DrawPassValues, draw: DrawValues, block: () -> Unit) {
        if (style == null || (group == null && pass.parameterCount == 0 && draw.parameterCount == 0)) {
            block()
            return
        }
        val previous = ArrayList<Pair<String, Any?>>()
        if (group != null) {
            for ((name, value) in group.parameterValues) previous += putParameter(style, name, group.parameterTypes.getValue(name), value)
        }
        for (i in 0 until pass.parameterCount) previous += putParameter(style, pass.parameterName(i), pass.parameterType(i), pass.parameterValue(i))
        for (i in 0 until draw.parameterCount) previous += putParameter(style, draw.parameterName(i), draw.parameterType(i), draw.parameterValue(i))
        try {
            block()
        } finally {
            for (i in previous.indices.reversed()) {
                val (name, value) = previous[i]
                if (value == null) style.parameterValues.remove(name) else style.parameterValues[name] = value
            }
        }
    }
}

/**
 * Puts [value] of the parameter [name] of [type] on [style], which must have the parameter with that type. Returns the
 * name and the value it had.
 */
private fun putParameter(style: ShadeStyle, name: String, type: String, value: Any): Pair<String, Any?> {
    require(style.parameterTypes[name] == type) {
        "'$name' is set as $type, the style has it as ${style.parameterTypes[name] ?: "no parameter"}: " +
                "parameters of draw pipelines must be parameters of the style of the same type"
    }
    return name to style.parameterValues.put(name, value)
}

/** builds the passes of a [DrawPipeline], see [drawPipeline] */
class DrawPipelineBuilder {
    private val passes = mutableListOf<DrawPass>()

    /** adds a pass that renders into [target], it runs after the passes added before it */
    fun pass(target: RenderTarget, builder: DrawPassBuilder.() -> Unit) {
        passes += DrawPassBuilder(target).apply(builder).build()
    }

    internal fun build() = DrawPipeline(passes.toList())
}

/** builds the draws of a [DrawPass] */
class DrawPassBuilder(private val target: RenderTarget) {
    private var clearColor: ColorRGBa? = null
    private var clearDepth: Double? = null
    private var clearStencil: Int? = null
    private var each: (DrawPassValues.() -> Unit)? = null
    private var state = DrawStyle()
    private val draws = mutableListOf<PipelineDraw>()

    /** clears the color attachments to [color] and the depth and stencil to [depth] and [stencil] before the draws */
    fun clear(color: ColorRGBa? = null, depth: Double? = null, stencil: Int? = null) {
        clearColor = color
        clearDepth = depth
        clearStencil = stencil
    }

    /** changes the state of the draws added after this, such as blending, depth testing and culling */
    fun state(builder: DrawStyle.() -> Unit) {
        state = state.copy().apply(builder)
    }

    /** sets [block] to run each time the pipeline is executed, before the draws of the pass */
    fun each(block: DrawPassValues.() -> Unit) {
        each = block
    }

    /**
     * Adds a draw of [vertexBuffer] as [primitive] with [style], indexed by [indexBuffer] when it is given and
     * instanced [instanceCount] times with [instanceAttributes] when that is more than 0. [count] vertices or indices
     * from [first] are drawn, all of them by default: [first] counts vertices, or indices of the index buffer. [block] runs each time the pipeline is executed. Returns the
     * index of the draw in the pass, see [DrawPassValues.drawOnly].
     */
    fun draw(
        vertexBuffer: VertexBuffer,
        primitive: DrawPrimitive,
        style: ShadeStyle? = null,
        indexBuffer: IndexBuffer? = null,
        instanceAttributes: List<VertexBuffer> = emptyList(),
        instanceCount: Int = 0,
        first: Int = 0,
        count: Int = indexBuffer?.indexCount ?: vertexBuffer.vertexCount,
        group: ParameterGroup? = null,
        block: (DrawValues.() -> Unit)? = null
    ): Int = draw(listOf(vertexBuffer), primitive, style, indexBuffer, instanceAttributes, instanceCount, first, count, group, block)

    /** adds a draw of several [vertexBuffers], see [draw], returns its index in the pass */
    fun draw(
        vertexBuffers: List<VertexBuffer>,
        primitive: DrawPrimitive,
        style: ShadeStyle? = null,
        indexBuffer: IndexBuffer? = null,
        instanceAttributes: List<VertexBuffer> = emptyList(),
        instanceCount: Int = 0,
        first: Int = 0,
        count: Int = indexBuffer?.indexCount ?: vertexBuffers.first().vertexCount,
        group: ParameterGroup? = null,
        block: (DrawValues.() -> Unit)? = null
    ): Int {
        draws += PipelineDraw(
            vertexBuffers, primitive, style, state.copy(shadeStyle = style), indexBuffer, instanceAttributes,
            instanceCount, first, count, group, block
        )
        return draws.size - 1
    }

    /**
     * Adds a draw of [commandCount] commands of [commands] from [commandOffset], which draw [vertexBuffers] as
     * [primitive] with [style] and [instanceAttributes]. The commands can be written by compute styles, which bind the
     * buffer with `buffer(name, commands)`: a culling pass that sets the instance count of the commands of what is not
     * seen to 0 leaves the CPU out. A command finds its own data through its base instance, which offsets the instance
     * attributes. [block] runs each time the pipeline is executed, its first and count are the command offset and
     * count. Returns the index of the draw in the pass.
     */
    fun drawCommands(
        vertexBuffers: List<VertexBuffer>,
        primitive: DrawPrimitive,
        commands: CommandBuffer<Command>,
        commandCount: Int = commands.size.toInt(),
        commandOffset: Int = 0,
        style: ShadeStyle? = null,
        instanceAttributes: List<VertexBuffer> = emptyList(),
        group: ParameterGroup? = null,
        block: (DrawValues.() -> Unit)? = null
    ): Int = addCommands(vertexBuffers, primitive, null, commands, commandCount, commandOffset, style, instanceAttributes, group, block)

    /** adds a draw of indexed [commands], which draw indices of [indexBuffer], see [drawCommands] */
    fun drawCommands(
        vertexBuffers: List<VertexBuffer>,
        primitive: DrawPrimitive,
        indexBuffer: IndexBuffer,
        commands: CommandBuffer<IndexedCommand>,
        commandCount: Int = commands.size.toInt(),
        commandOffset: Int = 0,
        style: ShadeStyle? = null,
        instanceAttributes: List<VertexBuffer> = emptyList(),
        group: ParameterGroup? = null,
        block: (DrawValues.() -> Unit)? = null
    ): Int = addCommands(vertexBuffers, primitive, indexBuffer, commands, commandCount, commandOffset, style, instanceAttributes, group, block)

    private fun addCommands(
        vertexBuffers: List<VertexBuffer>,
        primitive: DrawPrimitive,
        indexBuffer: IndexBuffer?,
        commands: CommandBuffer<*>,
        commandCount: Int,
        commandOffset: Int,
        style: ShadeStyle?,
        instanceAttributes: List<VertexBuffer>,
        group: ParameterGroup?,
        block: (DrawValues.() -> Unit)?
    ): Int {
        draws += PipelineDraw(
            vertexBuffers, primitive, style, state.copy(shadeStyle = style), indexBuffer, instanceAttributes,
            0, commandOffset, commandCount, group, block, commands
        )
        return draws.size - 1
    }

    internal fun build() = DrawPass(target, clearColor, clearDepth, clearStencil, each, draws.toList())
}

/**
 * Builds a [DrawPipeline] of passes that render one after the other
 * @since 0.5.1
 */
fun drawPipeline(builder: DrawPipelineBuilder.() -> Unit): DrawPipeline = DrawPipelineBuilder().apply(builder).build()
