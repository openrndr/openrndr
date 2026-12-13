package org.openrndr.internal.vulkan

import io.github.oshai.kotlinlogging.KotlinLogging
import org.openrndr.draw.*
import org.openrndr.internal.glcommon.StyleManagerDispatchUniform
import org.openrndr.internal.glcommon.UniformNames
import org.openrndr.math.Matrix44
import org.openrndr.math.Vector2
import org.openrndr.math.transforms.normalMatrix
import java.lang.ref.WeakReference

private val logger = KotlinLogging.logger {}

/**
 * A parameter of the style of a draw, looked up once in the draw's shader: the places of its uniform, or the texture
 * unit of its sampler. Values that are not single values, such as arrays, are set by name.
 */
internal class ResolvedParameter(
    val name: String,
    val type: String,
    val uniformName: String,
    val slots: Array<ProgramShaderVulkan.Slot>?,
    val unit: Int
)

/**
 * The drawer's context of the draws of a pass and the parameters its block set, as they were the last time the pass
 * was executed. [version] changes when the view, the projection or the target change, [parametersVersion] when the
 * parameters change, by value.
 */
internal class PassContext {
    var names = arrayOfNulls<String>(0)
    var types = arrayOfNulls<String>(0)
    var values = arrayOfNulls<Any>(0)
    var parametersVersion = 0L

    /**
     * the [parametersVersion] before the last change and which parameters changed then, by index: draws that have the
     * values of that version write only those, [NO_VERSION] when the names or types of the parameters changed
     */
    var previousParametersVersion = NO_VERSION
    var changed = BooleanArray(0)

    var view: Matrix44? = null
    var projection: Matrix44? = null
    var viewNormal: Matrix44 = Matrix44.IDENTITY
    var width = -1
    var height = -1
    var contentScale = 0.0
    var version = 0L
}

/**
 * What a prepared draw can be reused for by draws of other pipelines: draws of the same style and structure, of vertex
 * buffers and instance attributes of the same formats, with the same state and group. Styles and groups are compared
 * by identity.
 */
internal class PreparedKey(
    val style: ShadeStyle?,
    val structureVersion: Long,
    val vertexFormats: List<VertexFormat>,
    val instanceFormats: List<VertexFormat>,
    val state: DrawStyle,
    val group: ParameterGroup?
) {
    private val hash = (((System.identityHashCode(style) * 31 + structureVersion.hashCode()) * 31 + vertexFormats.hashCode()) * 31 +
            instanceFormats.hashCode()) * 31 + state.hashCode() * 31 + System.identityHashCode(group)

    override fun hashCode() = hash

    override fun equals(other: Any?) = other is PreparedKey && hash == other.hash && style === other.style &&
            structureVersion == other.structureVersion && group === other.group && vertexFormats == other.vertexFormats &&
            instanceFormats == other.instanceFormats && state == other.state
}

/**
 * What the Vulkan driver keeps of a draw of a [DrawPipeline]: a shader of its own, of the program of its style, which
 * holds the values of its uniforms, its textures and buffers from one execution to the next. Only the values that
 * changed are written again: those of the style when its [ShadeStyle.valuesVersion] changed, those of the group when
 * its [ParameterGroup.version] changed, those of the context when it changed and those the blocks of the pass and the
 * draw set. Their uniforms are looked up once.
 */
internal class PreparedDraw(
    val shader: ShaderVulkan,
    val structureVersion: Long,
    var styleVersion: Long,
    var groupVersion: Long
) {
    /**
     * what the prepared draw can be reused for, its draw, which doesn't keep it from being collected, and the
     * submission it was last used in, see [DrawPipelineVulkan.reuse]
     */
    var key: PreparedKey? = null
    var owner: WeakReference<PipelineDraw>? = null
    var usedIn = -1L

    /** was it replaced by another prepared draw of its draw? Then it is not reused */
    var retired = false

    /** the [PassContext.version] the draw's shader has the context uniforms of, see [DrawPipelineVulkan.writeContext] */
    var contextVersion = -1L

    /** the [PassContext.parametersVersion] the draw's shader has the values of the pass's parameters of */
    var passVersion = -1L
    var model: Matrix44? = null

    val modelSlots = shader.uniformSlots("u_modelMatrix")
    val modelNormalSlots = shader.uniformSlots("u_modelNormalMatrix")
    val viewSlots = shader.uniformSlots("u_viewMatrix")
    val viewNormalSlots = shader.uniformSlots("u_viewNormalMatrix")
    val projectionSlots = shader.uniformSlots("u_projectionMatrix")
    val viewDimensionsSlots = shader.uniformSlots("u_viewDimensions")
    val contentScaleSlots = shader.uniformSlots("u_contentScale")
    val scalingFactorSlots = shader.uniformSlots("u_modelViewScalingFactor")

    /** the values of the style it was prepared with, kept while counts are logged, see [DrawPipelineVulkan.logPrepare] */
    var preparedValues: Map<String, Any>? = null

    /** the parameters looked up by name, those of the group and those that get their values back */
    val parameters = HashMap<String, ResolvedParameter>()

    /** the parameters the blocks of the pass and of the draw set the last time, by position: mostly the same each time */
    val passParameters = ArrayList<ResolvedParameter>()
    val blockParameters = ArrayList<ResolvedParameter>()

    /**
     * the parameters the block of the pass and of the draw set when they were written last, their values come from
     * the pass, group or style otherwise
     */
    var passOverridden = ArrayList<ResolvedParameter>()
    var passOverriddenNow = ArrayList<ResolvedParameter>()
    var blockOverridden = ArrayList<ResolvedParameter>()
    var blockOverriddenNow = ArrayList<ResolvedParameter>()
}

/**
 * Executes [DrawPipeline]s for the Vulkan driver. A draw is prepared once: the shade style manager makes the shader of
 * its style and sets its values, and the draw keeps a shader of its own with a copy of them. Each execution then only
 * writes what changed and records the draw, without resolving the style and setting all of its parameters again.
 * Draws have the results they have when drawn one by one, see [DrawPipeline].
 *
 * New draws take the prepared draws of draws of the same [PreparedKey] that were not used in the submission, those of
 * collected draws first: programs that build their pipelines again keep their shaders and the uniforms looked up.
 * Pipelines that are kept make no new draws, their prepared draws stay theirs.
 */
internal class DrawPipelineVulkan(private val driver: DriverVulkan) {
    /** the shade style manager of draws of vertex buffers, as the drawer's */
    private val shaderManager by lazy(LazyThreadSafetyMode.NONE) {
        ShadeStyleManager.fromGenerators(
            "draw-pipeline",
            vsGenerator = driver.shaderGenerators::vertexBufferVertexShader,
            fsGenerator = driver.shaderGenerators::vertexBufferFragmentShader
        )
    }

    /** sets values of parameters on shaders as the shade style managers do */
    private val dispatch = object : StyleManagerDispatchUniform {
        override var textureIndex: Int = 0
        override val uniformNames = UniformNames()
    }

    /** counts the changes of the contexts of passes, see [PassContext.version] */
    private var contextVersions = 0L

    /** are draws prepared again logged? With `-Dorg.openrndr.vulkan.counts=true`, as the counts are */
    private val logPrepares = System.getProperty("org.openrndr.vulkan.counts") == "true"

    /** the number of draws prepared again that were logged, the first [MAX_LOGGED_PREPARES] are */
    private var loggedPrepares = 0

    /** the prepared draws by what they can be reused for, in the order they were last used or looked at, see [reuse] */
    private val preparedDraws = HashMap<PreparedKey, ArrayDeque<PreparedDraw>>()
    private var preparedCount = 0

    /** the number of prepared draws at which those of collected draws are let go, see [add] */
    private var pruneAt = MAX_PREPARED

    fun execute(pipeline: DrawPipeline, drawer: Drawer?) {
        for (pass in pipeline.passes) {
            val passValues = pass.runEach()
            if (!passValues.enabled) continue
            val view = passValues.view ?: drawer?.view ?: Matrix44.IDENTITY
            val projection = passValues.projection ?: drawer?.projection ?: Matrix44.IDENTITY
            val target = pass.target
            val context = passContext(pass, passValues, view, projection, target)
            target.bind()
            try {
                // deferred clears, they are the load operations of the pass's rendering
                pass.clear()
                pass.forEachDraw(passValues) { draw ->
                    val values = draw.runBlock()
                    if (!values.enabled) return@forEachDraw
                    val prepared = prepare(draw)
                    val shader = prepared.shader
                    writeValues(prepared, draw, passValues, context, values)
                    val state = values.cullTestPass?.let { draw.state.copy(cullTestPass = it) } ?: draw.state
                    writeContext(prepared, values.model, context)
                    driver.setState(state)
                    record(draw, values, state, shader)
                }
            } finally {
                target.unbind()
            }
        }
    }

    /**
     * The context of the draws of [pass], with a new version when the view, projection or target changed by value,
     * and a new version of the parameters when those [values] sets changed by value
     */
    private fun passContext(pass: DrawPass, values: DrawPassValues, view: Matrix44, projection: Matrix44, target: RenderTarget): PassContext {
        val context = pass.driverState as? PassContext ?: PassContext().also { pass.driverState = it }
        val count = values.parameterCount
        // the same names and types in the same order, as each mostly sets them, then only values may have changed
        var sameNames = context.parametersVersion != 0L && context.names.size == count
        if (sameNames) {
            for (i in 0 until count) {
                if (context.names[i] != values.parameterName(i) || context.types[i] != values.parameterType(i)) {
                    sameNames = false
                    break
                }
            }
        }
        if (sameNames) {
            var anyChanged = false
            for (i in 0 until count) if (context.values[i] != values.parameterValue(i)) anyChanged = true
            if (anyChanged) {
                val changed = if (context.changed.size == count) context.changed else BooleanArray(count).also { context.changed = it }
                for (i in 0 until count) {
                    val value = values.parameterValue(i)
                    changed[i] = context.values[i] != value
                    context.values[i] = value
                }
                context.previousParametersVersion = context.parametersVersion
                context.parametersVersion = ++contextVersions
            }
        } else {
            context.names = Array(count) { values.parameterName(it) }
            context.types = Array(count) { values.parameterType(it) }
            context.values = Array(count) { values.parameterValue(it) }
            context.previousParametersVersion = NO_VERSION
            context.parametersVersion = ++contextVersions
        }
        if (context.version == 0L || view != context.view || projection != context.projection ||
            target.width != context.width || target.height != context.height || target.contentScale != context.contentScale
        ) {
            if (view != context.view) context.viewNormal = if (view == Matrix44.IDENTITY) Matrix44.IDENTITY else normalMatrix(view)
            context.view = view
            context.projection = projection
            context.width = target.width
            context.height = target.height
            context.contentScale = target.contentScale
            context.version = ++contextVersions
        }
        return context
    }

    /**
     * Writes the uniforms of the drawer's context that changed to the draw's shader, as [DrawContext.applyToShader]
     * writes them: those of the pass when its context changed, the model matrix and its normal matrix when the model
     * changed by value
     */
    private fun writeContext(prepared: PreparedDraw, model: Matrix44, context: PassContext) {
        val shader = prepared.shader
        if (prepared.contextVersion != context.version) {
            prepared.viewSlots?.let { shader.writeValue(it, "", context.view!!) }
            prepared.projectionSlots?.let { shader.writeValue(it, "", context.projection!!) }
            prepared.viewNormalSlots?.let { shader.writeValue(it, "", context.viewNormal) }
            prepared.viewDimensionsSlots?.let { shader.writeValue(it, "", Vector2(context.width.toDouble(), context.height.toDouble())) }
            prepared.contentScaleSlots?.let { shader.writeValue(it, "", context.contentScale) }
            prepared.scalingFactorSlots?.let { shader.writeValue(it, "", 1.0) }
            prepared.contextVersion = context.version
        }
        val last = prepared.model
        if (model !== last && model != last) {
            prepared.modelSlots?.let { shader.writeValue(it, "", model) }
            prepared.modelNormalSlots?.let {
                shader.writeValue(it, "", if (model == Matrix44.IDENTITY) Matrix44.IDENTITY else normalMatrix(model))
            }
            prepared.model = model
        }
    }

    /** records [draw] with [shader], as the drawer draws vertex buffers */
    private fun record(draw: PipelineDraw, values: DrawValues, state: DrawStyle, shader: ShaderVulkan) {
        val first = values.first ?: draw.first
        val count = values.count ?: draw.count
        val instances = values.instanceCount ?: draw.instanceCount
        val indexBuffer = draw.indexBuffer
        val commands = draw.commands
        if (commands != null) {
            val attributes = values.instanceAttributes ?: draw.instanceAttributes
            val styleAttributes = state.shadeStyle?.attributes
            val instanceAttributes = if (styleAttributes.isNullOrEmpty()) attributes else attributes + styleAttributes
            @Suppress("UNCHECKED_CAST")
            if (indexBuffer != null) {
                driver.drawIndexedCommandBuffer(
                    shader, indexBuffer, commands as CommandBuffer<IndexedCommand>, draw.vertexBuffers, instanceAttributes, draw.primitive, count, first
                )
            } else {
                driver.drawCommandBuffer(shader, commands as CommandBuffer<Command>, draw.vertexBuffers, instanceAttributes, draw.primitive, count, first)
            }
        } else if (instances > 0) {
            val attributes = values.instanceAttributes ?: draw.instanceAttributes
            val styleAttributes = state.shadeStyle?.attributes
            val instanceAttributes = if (styleAttributes.isNullOrEmpty()) attributes else attributes + styleAttributes
            if (indexBuffer != null) {
                driver.drawIndexedInstances(shader, indexBuffer, draw.vertexBuffers, instanceAttributes, draw.primitive, first, count, 0, instances)
            } else {
                driver.drawInstances(shader, draw.vertexBuffers, instanceAttributes, draw.primitive, first, count, 0, instances)
            }
        } else if (indexBuffer != null) {
            driver.drawIndexedVertexBuffer(shader, indexBuffer, draw.vertexBuffers, draw.primitive, first, count)
        } else {
            driver.drawVertexBuffer(shader, draw.vertexBuffers, draw.primitive, first, count)
        }
    }

    /**
     * The prepared draw of [draw], prepared again when the structure or the values of its style changed: the shade
     * style manager makes its shader and sets the values of the style, which the draw's own shader copies, then the
     * values of the group are written to it
     */
    private fun prepare(draw: PipelineDraw): PreparedDraw {
        val style = draw.style
        var prepared = draw.driverState as? PreparedDraw
        // a new draw of another pipeline took it, see reuse: the draw is prepared again and doesn't take another's,
        // or pipelines that are executed in turn would take each other's each time
        val taken = prepared != null && prepared.owner?.get() !== draw
        if (taken) prepared = null
        if (prepared != null && isCurrent(prepared, style)) {
            prepared.usedIn = driver.recorder.submission
            return prepared
        }

        val group = draw.group
        val instanced = draw.instanced
        val instanceAttributes = if (instanced) {
            val styleAttributes = style?.attributes
            if (styleAttributes.isNullOrEmpty()) draw.instanceAttributes else draw.instanceAttributes + styleAttributes
        } else emptyList()
        val vertexFormats = draw.vertexBuffers.map { it.vertexFormat }
        val instanceFormats = if (instanced) instanceAttributes.map { it.vertexFormat } else emptyList()
        val key = PreparedKey(style, style?.structureVersion ?: 0L, vertexFormats, instanceFormats, draw.state, group)

        if (prepared == null) {
            driver.counts.drawsPreparedNew++
            prepared = if (taken) null else reuse(key, style)
            if (prepared != null) {
                driver.counts.drawsPreparedReused++
                own(draw, prepared, key)
                if (isCurrent(prepared, style)) return prepared
            }
        } else {
            driver.counts.drawsPreparedAgain++
            if (logPrepares) logPrepare(prepared, style!!)
        }
        // the style has all parameters of the group, its textures get units from the style's: the group's values are
        // written to the draw's shader after, the style itself is not changed
        val shared = shaderManager.shader(style, vertexFormats, instanceFormats) as ShaderVulkan
        val own = (prepared?.shader?.takeIf { it.program === shared.program } ?: ShaderVulkan(driver, shared.program, null))
        own.copyStateFrom(shared)
        // the state of a draw is fixed, its uniforms, such as the fill and stroke, are written once
        draw.state.applyToShader(own)
        val next = PreparedDraw(own, style?.structureVersion ?: 0L, style?.valuesVersion ?: 0L, group?.version ?: 0L)
        if (logPrepares && style != null) next.preparedValues = style.parameterValues.toMap() + style.bufferValues.mapKeys { "buffer ${it.key}" }
        if (style != null && group != null) writeGroup(next, style, group)
        // the prepared draw it replaces may share its shader, it is not reused
        // it is let go when reuse comes across it, not looked for now
        if (prepared != null) prepared.retired = true
        own(draw, next, key)
        add(next)
        return next
    }

    /** does [prepared] have the structure and the values of [style]? */
    private fun isCurrent(prepared: PreparedDraw, style: ShadeStyle?) =
        style == null || (prepared.structureVersion == style.structureVersion && prepared.styleVersion == style.valuesVersion)

    /** makes [prepared] the prepared draw of [draw], used in this submission */
    private fun own(draw: PipelineDraw, prepared: PreparedDraw, key: PreparedKey) {
        prepared.key = key
        prepared.owner = WeakReference(draw)
        prepared.usedIn = driver.recorder.submission
        draw.driverState = prepared
    }

    /** keeps [prepared] to be reused, see [reuse], letting go of those of collected draws when there are too many */
    private fun add(prepared: PreparedDraw) {
        preparedDraws.getOrPut(prepared.key!!) { ArrayDeque(1) }.addLast(prepared)
        if (++preparedCount > pruneAt) {
            val keys = preparedDraws.entries.iterator()
            while (keys.hasNext()) {
                val list = keys.next().value
                list.removeAll { it.retired || it.owner?.get() == null }
                if (list.isEmpty()) keys.remove()
            }
            preparedCount = preparedDraws.values.sumOf { it.size }
            // when most draws are alive, letting go is tried again only after as many more
            pruneAt = maxOf(MAX_PREPARED, preparedCount * 2)
        }
    }

    /**
     * A prepared draw of [key] for a new draw, one that was not used in this submission, null when there is none. At
     * most [REUSE_LOOKS] are looked at, from the front of those of the key, and put at the back: those used longest ago
     * come first, and a new draw doesn't look at all those of its key. One with the values of [style] is taken first,
     * one with older values keeps its shader when it is prepared again. What it remembers of the values it wrote is
     * forgotten, its new draw writes its context and the values of its pass again. The values the blocks of its draw
     * set are still known, those the blocks of the new draw don't set get their values back. Its draw, if it is still
     * executed, is prepared again.
     */
    private fun reuse(key: PreparedKey, style: ShadeStyle?): PreparedDraw? {
        val queue = preparedDraws[key] ?: return null
        val submission = driver.recorder.submission
        var older: PreparedDraw? = null
        var reused: PreparedDraw? = null
        var looks = minOf(queue.size, REUSE_LOOKS)
        while (looks-- > 0) {
            val candidate = queue.removeFirst()
            if (candidate.retired) {
                preparedCount--
                continue
            }
            queue.addLast(candidate)
            if (candidate.usedIn == submission) continue
            if (isCurrent(candidate, style)) {
                reused = candidate
                break
            }
            if (older == null) older = candidate
        }
        reused = reused ?: older ?: return null
        reused.contextVersion = -1L
        reused.passVersion = -1L
        reused.model = null
        return reused
    }

    /**
     * Logs why a draw is prepared again: the structure of its style changed, or the values of the parameters and
     * buffers it names changed. Draws that are prepared again each frame cost much more than draws that aren't.
     */
    private fun logPrepare(prepared: PreparedDraw, style: ShadeStyle) {
        if (loggedPrepares >= MAX_LOGGED_PREPARES) return
        loggedPrepares++
        val name = style.name ?: "unnamed style"
        if (prepared.structureVersion != style.structureVersion) {
            logger.info { "draw of '$name' prepared again: the structure of its style changed" }
            return
        }
        val before = prepared.preparedValues ?: return
        val now = style.parameterValues.toMap() + style.bufferValues.mapKeys { "buffer ${it.key}" }
        val changed = (before.keys + now.keys).filter { before[it] != now[it] }.map { key ->
            val value = now[key]
            val same = value != null && before[key] != null && value::class == before[key]!!::class
            "$key (${value?.let { it::class.simpleName } ?: "removed"}${if (same && value is Array<*>) ", a new array of equal contents: ${(before[key] as Array<*>).contentEquals(value)}" else ""})"
        }
        logger.info { "draw of '$name' prepared again, its style's values changed: ${changed.ifEmpty { listOf("none, set again or set to the same values") }}" }
    }

    /** writes the values of [group] to the draw's shader */
    private fun writeGroup(prepared: PreparedDraw, style: ShadeStyle, group: ParameterGroup) {
        for ((name, value) in group.parameterValues) {
            write(prepared.shader, resolve(prepared, style, name, group.parameterTypes.getValue(name)), value)
        }
        prepared.groupVersion = group.version
    }

    /**
     * Writes the values that changed since the last execution to the draw's shader: the group's when its version
     * changed, the pass's when they changed or the group's were written, those of the block of the draw, and those of
     * the pass, group or style for parameters that the blocks set the last time but not this time
     */
    private fun writeValues(prepared: PreparedDraw, draw: PipelineDraw, pass: DrawPassValues, context: PassContext, values: DrawValues) {
        val style = draw.style ?: return
        val group = draw.group
        val shader = prepared.shader
        if (group != null && group.version != prepared.groupVersion) {
            writeGroup(prepared, style, group)
            // the group's values may be of parameters the blocks set, those are written again over them
            prepared.passVersion = -1L
        }
        // the parameters of the pass are mostly the same for all draws of the pass and from one execution to the next,
        // when some changed, such as a time, draws that have the values of the version before write only those
        if (prepared.passVersion != context.parametersVersion && prepared.passVersion == context.previousParametersVersion) {
            val changed = context.changed
            for (i in 0 until pass.parameterCount) {
                if (!changed[i]) continue
                val parameter = positional(prepared, prepared.passParameters, i, style, pass.parameterName(i), pass.parameterType(i))
                write(shader, parameter, pass.parameterValue(i))
            }
            prepared.passVersion = context.parametersVersion
        } else if (prepared.passVersion != context.parametersVersion) {
            val now = prepared.passOverriddenNow
            now.clear()
            for (i in 0 until pass.parameterCount) {
                val parameter = positional(prepared, prepared.passParameters, i, style, pass.parameterName(i), pass.parameterType(i))
                write(shader, parameter, pass.parameterValue(i))
                now += parameter
            }
            for (parameter in prepared.passOverridden) {
                if (now.any { it.name == parameter.name }) continue
                val value = group?.parameterValues?.get(parameter.name) ?: style.parameterValues[parameter.name] ?: continue
                write(shader, parameter, value)
            }
            prepared.passOverriddenNow = prepared.passOverridden
            prepared.passOverridden = now
            prepared.passVersion = context.parametersVersion
        }
        // mostly blocks of draws set no parameters, such as those of shadow passes that set the model only
        if (values.parameterCount == 0 && prepared.blockOverridden.isEmpty()) return
        val now = prepared.blockOverriddenNow
        now.clear()
        for (i in 0 until values.parameterCount) {
            val parameter = positional(prepared, prepared.blockParameters, i, style, values.parameterName(i), values.parameterType(i))
            write(shader, parameter, values.parameterValue(i))
            now += parameter
        }
        for (parameter in prepared.blockOverridden) {
            if (now.any { it.name == parameter.name }) continue
            val value = passValue(pass, parameter.name) ?: group?.parameterValues?.get(parameter.name)
                ?: style.parameterValues[parameter.name] ?: continue
            write(shader, parameter, value)
        }
        prepared.blockOverriddenNow = prepared.blockOverridden
        prepared.blockOverridden = now
    }

    /** the value the block of the pass set for [name], null when it set none */
    private fun passValue(pass: DrawPassValues, name: String): Any? {
        for (i in 0 until pass.parameterCount) if (pass.parameterName(i) == name) return pass.parameterValue(i)
        return null
    }

    /** the parameter at [index] of a block, looked up when it is another than the last time */
    private fun positional(
        prepared: PreparedDraw, list: ArrayList<ResolvedParameter>, index: Int, style: ShadeStyle, name: String, type: String
    ): ResolvedParameter {
        if (index < list.size) {
            val parameter = list[index]
            if (parameter.name == name && parameter.type == type) return parameter
            return resolve(prepared, style, name, type).also { list[index] = it }
        }
        return resolve(prepared, style, name, type).also { list.add(it) }
    }

    /** the parameter [name] of [type] of [style] in the draw's shader, looked up the first time */
    private fun resolve(prepared: PreparedDraw, style: ShadeStyle, name: String, type: String): ResolvedParameter {
        val known = prepared.parameters[name]
        if (known != null && known.type == type) return known
        require(style.parameterTypes[name] == type) {
            "'$name' is set as $type, the style has it as ${style.parameterTypes[name] ?: "no parameter"}: " +
                    "parameters of draw pipelines must be parameters of the style of the same type"
        }
        val shader = prepared.shader
        val uniformName = dispatch.uniformNames.parameter(name)
        return ResolvedParameter(name, type, uniformName, shader.uniformSlots(uniformName), shader.samplerUnit(uniformName, 0))
            .also { prepared.parameters[name] = it }
    }

    /** writes [value] of [parameter] to [shader], textures to the units they have */
    private fun write(shader: ShaderVulkan, parameter: ResolvedParameter, value: Any) {
        when (value) {
            is ColorBuffer, is DepthBuffer, is Cubemap, is ArrayTexture, is ArrayCubemap, is VolumeTexture ->
                shader.textureBindings[parameter.unit] = value as Texture

            else -> {
                val slots = parameter.slots
                if (slots != null && shader.writeValue(slots, parameter.type, value)) return
                // a single value of a uniform the shader doesn't have, such as one the compiler left out
                if (slots == null && isSingleValue(value)) return
                dispatch.setUniform(shader, shader.textureBindings, parameter.uniformName, parameter.type, parameter.name, value)
            }
        }
    }
}

/** is [value] the value of one uniform, not of an array or a struct of uniforms? */
private fun isSingleValue(value: Any): Boolean = when (value) {
    is Boolean, is Int, is Float, is Double, is Matrix44, is org.openrndr.math.Matrix33, is org.openrndr.math.Vector4,
    is org.openrndr.math.Vector3, is Vector2, is org.openrndr.color.ColorRGBa, is org.openrndr.math.IntVector4,
    is org.openrndr.math.IntVector3, is org.openrndr.math.IntVector2 -> true
    else -> false
}

/** the number of draws prepared again that are logged */
private const val MAX_LOGGED_PREPARES = 50

/** the number of prepared draws kept to be reused above which those of collected draws are let go */
private const val MAX_PREPARED = 16384

/** no version of the parameters of a pass: draws never have it, see [PassContext.previousParametersVersion] */
private const val NO_VERSION = Long.MIN_VALUE

/** the most prepared draws a new draw looks at to reuse one, see [DrawPipelineVulkan.reuse] */
private const val REUSE_LOOKS = 4
