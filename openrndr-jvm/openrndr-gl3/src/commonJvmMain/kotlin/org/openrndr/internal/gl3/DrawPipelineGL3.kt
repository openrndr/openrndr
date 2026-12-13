@file:Suppress("DEPRECATION")

package org.openrndr.internal.gl3

import org.openrndr.color.ColorRGBa
import org.openrndr.draw.*
import org.openrndr.internal.glcommon.StyleManagerDispatchBufferBindings
import org.openrndr.internal.glcommon.StyleManagerDispatchImageBindings
import org.openrndr.internal.glcommon.StyleManagerDispatchUniform
import org.openrndr.internal.glcommon.UniformNames
import org.openrndr.math.*
import org.openrndr.math.transforms.normalMatrix
import java.lang.ref.WeakReference
import java.util.IdentityHashMap

/**
 * A parameter of the style of a draw, looked up once in the draw's shader: the location of its uniform and, for
 * textures, the unit they are bound to. Values that are not single values, such as arrays, are set by name.
 */
internal class ResolvedParameterGL3(
    val name: String,
    val type: String,
    val uniformName: String,
    val location: Int,
    val unit: Int
)

/**
 * What was last written to the uniforms of a program by draws of pipelines: only draws of pipelines use the programs
 * of [DrawPipelineGL3], so the uniforms of the draw state and the context need writing only when they change
 */
internal class ProgramStateGL3 {
    var state: DrawStyle? = null
    var contextVersion = -1L
    var model: Matrix44? = null

    /**
     * the baked values the uniforms of the program have, of the draw that wrote them last, and the names of the
     * parameters the blocks of its pass and of the draw wrote over them: a draw of the same baked values whose blocks
     * write the same parameters doesn't write the baked values again, see [DrawPipelineGL3.writeValues]
     */
    var baked: BakedValuesGL3? = null
    val overrides = ArrayList<String>()

    /** the baked values of the styles and groups of the draws of the program, shared by the draws that have them */
    val bakes = HashMap<BakeKeyGL3, BakedValuesGL3>()
}

/** a style and a group, by identity */
internal class BakeKeyGL3(val style: ShadeStyle, val group: ParameterGroup?) {
    override fun hashCode() = System.identityHashCode(style) * 31 + System.identityHashCode(group)
    override fun equals(other: Any?) = other is BakeKeyGL3 && style === other.style && group === other.group
}

/**
 * The values of a style with those of a group over them as they were at [styleVersion] and [groupVersion], one object
 * for all draws of a program that have them: draws in a row compare it by identity
 */
internal class BakedValuesGL3(val styleVersion: Long, val groupVersion: Long)

/**
 * The drawer's context of the draws of a pass, as it was the last time the pass was executed. [version] changes when
 * the view, the projection or the target change, by value.
 */
internal class PassContextGL3 {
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
internal class PreparedKeyGL3(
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

    override fun equals(other: Any?) = other is PreparedKeyGL3 && hash == other.hash && style === other.style &&
            structureVersion == other.structureVersion && group === other.group && vertexFormats == other.vertexFormats &&
            instanceFormats == other.instanceFormats && state == other.state
}

/**
 * What the OpenGL driver keeps of a draw of a [DrawPipeline]: the shader of its style, the locations of its
 * uniforms, and the values of its style with those of its group over them, which are written before each draw as the
 * draws share the program with other draws of the style
 */
internal class PreparedDrawGL3(
    val shader: ShaderGL3,
    val program: ProgramStateGL3,
    val state: DrawStyle,
    val structureVersion: Long,
    val styleVersion: Long,
    var groupVersion: Long
) {
    private fun location(name: String) = shader.uniformIndex(name, true)

    val modelLocation = location("u_modelMatrix")
    val modelNormalLocation = location("u_modelNormalMatrix")
    val viewLocation = location("u_viewMatrix")
    val viewNormalLocation = location("u_viewNormalMatrix")
    val projectionLocation = location("u_projectionMatrix")
    val viewDimensionsLocation = location("u_viewDimensions")
    val contentScaleLocation = location("u_contentScale")
    val scalingFactorLocation = location("u_modelViewScalingFactor")

    /** the model and its normal matrix the draw wrote last */
    var model: Matrix44? = null
    var modelNormal: Matrix44 = Matrix44.IDENTITY

    /** the parameters looked up by name, and the texture units of the style's textures */
    val parameters = HashMap<String, ResolvedParameterGL3>()
    val units = HashMap<String, Int>()
    var nextUnit = 0

    /**
     * the values of the style with those of the group over them, written before the draw unless the draw before
     * wrote the same, and what tells that they are the same, see [ProgramStateGL3.baked]
     */
    var baked = emptyArray<ResolvedParameterGL3>()
    var bakedValues = emptyArray<Any>()
    var bakedShared: BakedValuesGL3? = null

    /** the parameters the blocks of the pass and of the draw set the last time, by position: mostly the same each time */
    val passParameters = ArrayList<ResolvedParameterGL3>()
    val blockParameters = ArrayList<ResolvedParameterGL3>()

    /**
     * what the prepared draw can be reused for, its draw, which doesn't keep it from being collected, and the
     * execution it was last used in, see [DrawPipelineGL3.reuse]
     */
    var key: PreparedKeyGL3? = null
    var owner: WeakReference<PipelineDraw>? = null
    var usedIn = -1L

    /** was it replaced by another prepared draw of its draw? Then it is not reused */
    var retired = false
}

/**
 * Executes [DrawPipeline]s for the OpenGL driver. A draw is prepared once: its shader, the locations of its uniforms
 * and the values of its style and group. Each execution writes those values and those of the blocks at their
 * locations, without resolving the style, putting values on it or looking up names, and writes the draw state and the
 * context only when they changed for the program. Uploads of values a uniform already has are skipped by the
 * shader. Draws have the results they have when drawn one by one, see [DrawPipeline].
 *
 * New draws take the prepared draws of draws of the same [PreparedKeyGL3] that were not used in the execution, those
 * of collected draws first: programs that build their pipelines again keep the uniforms looked up and the values
 * baked. Pipelines that are kept make no new draws, their prepared draws stay theirs.
 */
internal class DrawPipelineGL3(private val driver: DriverGL3) {
    /** the shade style manager of draws of vertex buffers, as the drawer's, its programs are used by pipelines only */
    private val shaderManager by lazy {
        ShadeStyleManager.fromGenerators(
            "draw-pipeline",
            vsGenerator = driver.shaderGenerators::vertexBufferVertexShader,
            fsGenerator = driver.shaderGenerators::vertexBufferFragmentShader
        )
    }

    /** sets values of parameters, buffers and images on shaders as the shade style managers do */
    private val dispatch = object : StyleManagerDispatchUniform, StyleManagerDispatchBufferBindings,
        StyleManagerDispatchImageBindings {
        override var textureIndex: Int = 0
        override var imageIndex: Int = 0
        override val uniformNames = UniformNames()
    }

    private val programs = IdentityHashMap<ShaderGL3, ProgramStateGL3>()

    /** the states of draws, one object for equal states, so that they are compared by identity */
    private val states = HashMap<DrawStyle, DrawStyle>()

    /** counts the changes of the contexts of passes, see [PassContextGL3.version] */
    private var contextVersions = 0L

    /** the prepared draws by what they can be reused for, in the order they were last used or looked at, see [reuse] */
    private val preparedDraws = HashMap<PreparedKeyGL3, ArrayDeque<PreparedDrawGL3>>()
    private var preparedCount = 0

    /** the number of prepared draws at which those of collected draws are let go, see [add] */
    private var pruneAt = MAX_PREPARED

    /** counts the executions of pipelines, see [PreparedDrawGL3.usedIn] */
    private var executions = 0L

    fun execute(pipeline: DrawPipeline, drawer: Drawer?) {
        executions++
        for (pass in pipeline.passes) {
            val passValues = pass.runEach()
            if (!passValues.enabled) continue
            val view = passValues.view ?: drawer?.view ?: Matrix44.IDENTITY
            val projection = passValues.projection ?: drawer?.projection ?: Matrix44.IDENTITY
            val target = pass.target
            val context = passContext(pass, view, projection, target)
            target.bind()
            // the shader in use, draws in a row of the same shader don't start it again
            var current: ShaderGL3? = null
            try {
                pass.clear()
                pass.forEachDraw(passValues) { draw ->
                    val values = draw.runBlock()
                    if (!values.enabled) return@forEachDraw
                    val prepared = prepare(draw)
                    val shader = prepared.shader
                    if (shader !== current) {
                        current?.end()
                        shader.begin()
                        current = shader
                    }
                    val style = draw.style
                    if (style != null) {
                        dispatch.dispatchBufferBindings(style, shader)
                        dispatch.dispatchImageBindings(style, shader)
                    }
                    writeValues(prepared, draw, passValues, values)
                    writeContext(prepared, values.model, context)
                    val program = prepared.program
                    if (program.state !== prepared.state) {
                        prepared.state.applyToShader(shader)
                        program.state = prepared.state
                    }
                    val state = values.cullTestPass?.let { draw.state.copy(cullTestPass = it) } ?: draw.state
                    driver.setState(state)
                    record(draw, values, state, shader)
                }
            } finally {
                current?.end()
                target.unbind()
            }
        }
    }

    /** the context of the draws of [pass], with a new version when the view, projection or target changed by value */
    private fun passContext(pass: DrawPass, view: Matrix44, projection: Matrix44, target: RenderTarget): PassContextGL3 {
        val context = pass.driverState as? PassContextGL3 ?: PassContextGL3().also { pass.driverState = it }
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
     * Writes the uniforms of the drawer's context, as [DrawContext.applyToShader] writes them, when they changed for
     * the program: those of the pass when another context was written last, the model matrix and its normal matrix
     * when another model was
     */
    private fun writeContext(prepared: PreparedDrawGL3, model: Matrix44, context: PassContextGL3) {
        val shader = prepared.shader
        val program = prepared.program
        if (program.contextVersion != context.version) {
            shader.uniformAt(prepared.viewLocation, "u_viewMatrix", context.view!!)
            shader.uniformAt(prepared.projectionLocation, "u_projectionMatrix", context.projection!!)
            shader.uniformAt(prepared.viewNormalLocation, "u_viewNormalMatrix", context.viewNormal)
            shader.uniformAt(prepared.viewDimensionsLocation, "u_viewDimensions", Vector2(context.width.toDouble(), context.height.toDouble()))
            shader.uniformAt(prepared.contentScaleLocation, "u_contentScale", context.contentScale)
            shader.uniformAt(prepared.scalingFactorLocation, "u_modelViewScalingFactor", 1.0)
            program.contextVersion = context.version
        }
        val last = prepared.model
        if (model !== last && model != last) {
            prepared.modelNormal = if (model == Matrix44.IDENTITY) Matrix44.IDENTITY else normalMatrix(model)
            prepared.model = model
        }
        if (program.model !== model) {
            shader.uniformAt(prepared.modelLocation, "u_modelMatrix", model)
            shader.uniformAt(prepared.modelNormalLocation, "u_modelNormalMatrix", prepared.modelNormal)
            program.model = model
        }
    }

    /** draws [draw] with [shader], as the drawer draws vertex buffers */
    private fun record(draw: PipelineDraw, values: DrawValues, state: DrawStyle, shader: ShaderGL3) {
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
     * style manager makes its shader, the textures of the style get their units, in the order the shade style managers
     * give them, and the values of the style and the group are baked
     */
    private fun prepare(draw: PipelineDraw): PreparedDrawGL3 {
        val style = draw.style
        val group = draw.group
        var prepared = draw.driverState as? PreparedDrawGL3
        // a new draw of another pipeline took it, see reuse: the draw is prepared again and doesn't take another's,
        // or pipelines that are executed in turn would take each other's each time
        val taken = prepared != null && prepared.owner?.get() !== draw
        if (taken) prepared = null
        if (prepared != null && isCurrent(prepared, style)) {
            if (group != null && style != null && group.version != prepared.groupVersion) bake(prepared, style, group)
            prepared.usedIn = executions
            return prepared
        }
        val instanced = draw.instanced
        val instanceAttributes = if (instanced) {
            val styleAttributes = style?.attributes
            if (styleAttributes.isNullOrEmpty()) draw.instanceAttributes else draw.instanceAttributes + styleAttributes
        } else emptyList()
        val vertexFormats = draw.vertexBuffers.map { it.vertexFormat }
        val instanceFormats = if (instanced) instanceAttributes.map { it.vertexFormat } else emptyList()
        val key = PreparedKeyGL3(style, style?.structureVersion ?: 0L, vertexFormats, instanceFormats, draw.state, group)
        if (prepared == null && !taken) {
            val reused = reuse(key, style)
            if (reused != null) {
                if (group != null && style != null && group.version != reused.groupVersion) bake(reused, style, group)
                own(draw, reused, key)
                return reused
            }
        }
        // it is let go when reuse comes across it, not looked for now
        if (prepared != null) prepared.retired = true
        val shader = shaderManager.shader(style, vertexFormats, instanceFormats) as ShaderGL3
        val program = programs.getOrPut(shader) { ProgramStateGL3() }
        // the shade style manager set the values of the style, the draw state and context are written again
        program.baked = null
        program.state = null
        program.contextVersion = -1L
        program.model = null
        val state = states.getOrPut(draw.state.copy(shadeStyle = null)) { draw.state.copy(shadeStyle = null) }
        val next = PreparedDrawGL3(shader, program, state, style?.structureVersion ?: 0L, style?.valuesVersion ?: 0L, group?.version ?: 0L)
        if (style != null) {
            next.nextUnit = style.textureBaseIndex
            for ((name, value) in style.parameterValues) {
                if (value is Texture) next.units[name] = next.nextUnit++
            }
            bake(next, style, group)
        }
        own(draw, next, key)
        add(next)
        return next
    }

    /** does [prepared] have the structure and the values of [style]? */
    private fun isCurrent(prepared: PreparedDrawGL3, style: ShadeStyle?) =
        style == null || (prepared.structureVersion == style.structureVersion && prepared.styleVersion == style.valuesVersion)

    /** makes [prepared] the prepared draw of [draw], used in this execution */
    private fun own(draw: PipelineDraw, prepared: PreparedDrawGL3, key: PreparedKeyGL3) {
        prepared.key = key
        prepared.owner = WeakReference(draw)
        prepared.usedIn = executions
        draw.driverState = prepared
    }

    /** keeps [prepared] to be reused, see [reuse], letting go of those of collected draws when there are too many */
    private fun add(prepared: PreparedDrawGL3) {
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
     * A prepared draw of [key] with the values of [style] for a new draw, one that was not used in this execution, null
     * when there is none. At most [REUSE_LOOKS] are looked at, from the front of those of the key, and put at the
     * back: those used longest ago come first, and a new draw doesn't look at all those of its key. Those of collected
     * draws that have older values of the style are let go. Prepared draws keep no values of their own, the values of
     * the context, the pass and the blocks are written for each draw. Its draw, if it is still executed, is prepared
     * again.
     */
    private fun reuse(key: PreparedKeyGL3, style: ShadeStyle?): PreparedDrawGL3? {
        val queue = preparedDraws[key] ?: return null
        var looks = minOf(queue.size, REUSE_LOOKS)
        while (looks-- > 0) {
            val candidate = queue.removeFirst()
            val current = isCurrent(candidate, style)
            if (candidate.retired || (!current && candidate.owner?.get() == null)) {
                preparedCount--
                continue
            }
            queue.addLast(candidate)
            if (current && candidate.usedIn != executions) return candidate
        }
        return null
    }

    /** bakes the values of [style] with those of [group] over them */
    private fun bake(prepared: PreparedDrawGL3, style: ShadeStyle, group: ParameterGroup?) {
        val values = LinkedHashMap<String, Any>(style.parameterValues)
        val types = HashMap<String, String>()
        if (group != null) {
            for ((name, value) in group.parameterValues) {
                values[name] = value
                types[name] = group.parameterTypes.getValue(name)
            }
        }
        val entries = ArrayList<ResolvedParameterGL3>(values.size)
        val bakedValues = ArrayList<Any>(values.size)
        for ((name, value) in values) {
            val type = types[name] ?: style.parameterTypes[name] ?: error("parameter type not found for $name")
            entries += resolve(prepared, style, name, type)
            bakedValues += value
        }
        prepared.baked = entries.toTypedArray()
        prepared.bakedValues = bakedValues.toTypedArray()
        prepared.groupVersion = group?.version ?: 0L
        val key = BakeKeyGL3(style, group)
        val shared = prepared.program.bakes[key]
        prepared.bakedShared = if (shared != null && shared.styleVersion == style.valuesVersion && shared.groupVersion == prepared.groupVersion) {
            shared
        } else {
            // styles and groups that are gone are let go of with all others, draws then write their values once more
            if (prepared.program.bakes.size >= MAX_BAKES) prepared.program.bakes.clear()
            BakedValuesGL3(style.valuesVersion, prepared.groupVersion).also { prepared.program.bakes[key] = it }
        }
    }

    /**
     * Writes the values of the draw at their locations: the baked values of the style and group, then those of the
     * blocks of the pass and the draw over them. The baked values are left out when the draw before of the program
     * wrote the same and the blocks write the same parameters over them as then, as draws in a row of one material do.
     */
    private fun writeValues(prepared: PreparedDrawGL3, draw: PipelineDraw, pass: DrawPassValues, values: DrawValues) {
        val style = draw.style ?: return
        val shader = prepared.shader
        val program = prepared.program
        val overrides = program.overrides
        val passCount = pass.parameterCount
        val blockCount = values.parameterCount
        var same = program.baked === prepared.bakedShared && prepared.bakedShared != null && overrides.size == passCount + blockCount
        if (same) {
            for (i in 0 until passCount) if (overrides[i] != pass.parameterName(i)) { same = false; break }
        }
        if (same) {
            for (i in 0 until blockCount) if (overrides[passCount + i] != values.parameterName(i)) { same = false; break }
        }
        if (!same) {
            val baked = prepared.baked
            val bakedValues = prepared.bakedValues
            for (i in baked.indices) write(shader, baked[i], bakedValues[i])
            program.baked = prepared.bakedShared
            overrides.clear()
            for (i in 0 until passCount) overrides += pass.parameterName(i)
            for (i in 0 until blockCount) overrides += values.parameterName(i)
        }
        for (i in 0 until pass.parameterCount) {
            val parameter = positional(prepared, prepared.passParameters, i, style, pass.parameterName(i), pass.parameterType(i))
            write(shader, parameter, pass.parameterValue(i))
        }
        for (i in 0 until values.parameterCount) {
            val parameter = positional(prepared, prepared.blockParameters, i, style, values.parameterName(i), values.parameterType(i))
            write(shader, parameter, values.parameterValue(i))
        }
    }

    /** the parameter at [index] of a block, looked up when it is another than the last time */
    private fun positional(
        prepared: PreparedDrawGL3, list: ArrayList<ResolvedParameterGL3>, index: Int, style: ShadeStyle, name: String, type: String
    ): ResolvedParameterGL3 {
        if (index < list.size) {
            val parameter = list[index]
            if (parameter.name == name && parameter.type == type) return parameter
            return resolve(prepared, style, name, type).also { list[index] = it }
        }
        return resolve(prepared, style, name, type).also { list.add(it) }
    }

    /** the parameter [name] of [type] of [style] in the draw's shader, looked up the first time */
    private fun resolve(prepared: PreparedDrawGL3, style: ShadeStyle, name: String, type: String): ResolvedParameterGL3 {
        val known = prepared.parameters[name]
        if (known != null && known.type == type) return known
        require(style.parameterTypes[name] == type) {
            "'$name' is set as $type, the style has it as ${style.parameterTypes[name] ?: "no parameter"}: " +
                    "parameters of draw pipelines must be parameters of the style of the same type"
        }
        val uniformName = dispatch.uniformNames.parameter(name)
        val unit = prepared.units.getOrPut(name) { prepared.nextUnit++ }
        return ResolvedParameterGL3(name, type, uniformName, prepared.shader.uniformIndex(uniformName, true), unit)
            .also { prepared.parameters[name] = it }
    }

    /** writes [value] of [parameter] to [shader], textures to the units they have */
    private fun write(shader: ShaderGL3, parameter: ResolvedParameterGL3, value: Any) {
        val location = parameter.location
        val name = parameter.uniformName
        when (value) {
            is Texture -> {
                if (shader.textureBindings.binding[parameter.unit] !== value) shader.textureBindings[parameter.unit] = value
                shader.uniformAt(location, name, parameter.unit)
            }

            is Boolean -> shader.uniformAt(location, name, value)
            is Int -> when (parameter.type) {
                "int" -> shader.uniformAt(location, name, value)
                "float" -> shader.uniformAt(location, name, value.toDouble())
            }

            is Float -> shader.uniformAt(location, name, value)
            is Double -> shader.uniformAt(location, name, value)
            is Matrix44 -> shader.uniformAt(location, name, value)
            is Matrix33 -> shader.uniformAt(location, name, value)
            is Vector4 -> shader.uniformAt(location, name, value)
            is Vector3 -> shader.uniformAt(location, name, value)
            is Vector2 -> shader.uniformAt(location, name, value)
            is ColorRGBa -> shader.uniformAt(location, name, value)
            is IntVector4 -> shader.uniformAt(location, name, value)
            is IntVector3 -> shader.uniformAt(location, name, value)
            is IntVector2 -> shader.uniformAt(location, name, value)
            else -> dispatch.setUniform(shader, shader.textureBindings, name, parameter.type, parameter.name, value)
        }
    }
}

/** the number of prepared draws kept to be reused above which those of collected draws are let go */
private const val MAX_PREPARED = 16384

/** the most prepared draws a new draw looks at to reuse one, see [DrawPipelineGL3.reuse] */
private const val REUSE_LOOKS = 4

/** the most styles and groups a program keeps shared baked values of, see [ProgramStateGL3.bakes] */
private const val MAX_BAKES = 4096
