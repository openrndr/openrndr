@file:Suppress("DEPRECATION")

package org.openrndr.webgpu

import org.openrndr.color.ColorRGBa
import org.openrndr.draw.*
import org.openrndr.internal.glcommon.StyleManagerDispatchBufferBindings
import org.openrndr.internal.glcommon.StyleManagerDispatchImageBindings
import org.openrndr.internal.glcommon.StyleManagerDispatchUniform
import org.openrndr.internal.glcommon.UniformNames
import org.openrndr.math.*
import org.openrndr.math.transforms.normalMatrix

/** A parameter of the style of a draw: the name of its uniform and, for a texture, the unit it is bound to. */
internal class ResolvedParameterWebGPU(val name: String, val type: String, val uniformName: String, val unit: Int)

/** What was last written to the uniforms of a shader by the draws of pipelines, which are the only ones that use it. */
internal class ShaderStateWebGPU {
    /** the draw state of which the uniforms are in the shader */
    var state: DrawStyle? = null

    /** the version of the context of a pass, and the model, of which the uniforms are in the shader */
    var contextVersion = -1L
    var model: Matrix44? = null
}

/** The context of the draws of a pass as it was at its last execution, [version] changes when it changes by value. */
internal class PassContextWebGPU {
    var view: Matrix44? = null
    var projection: Matrix44? = null
    var viewNormal: Matrix44 = Matrix44.IDENTITY
    var width = -1
    var height = -1
    var contentScale = 0.0
    var version = 0L
}

/**
 * What the driver keeps of a draw of a [DrawPipeline] between executions: the shader of its style and vertex formats,
 * and the values of its style with those of its group over them, with the names of their uniforms.
 */
internal class PreparedDrawWebGPU(
    /** what prepared the draw: the draws of a pipeline that another application executes are prepared again */
    val owner: DrawPipelineWebGPU,
    val shader: ShaderWebGPU,
    val shaderState: ShaderStateWebGPU,
    val state: DrawStyle,
    val structureVersion: Long,
    val styleVersion: Long,
    var groupVersion: Long,
    val vertexFormats: List<VertexFormat>,
    val instanceFormats: List<VertexFormat>,
    /**
     * Set for a style of which the values are not known by its version: one that is composed of other styles, or has
     * dynamic parameters or libraries. The shade style manager then sets its values for every execution, as it does
     * for the drawer, and only the values of the group are kept.
     */
    val dynamic: Boolean
) {
    /** the model the draw had last, and its normal matrix */
    var model: Matrix44? = null
    var modelNormal: Matrix44 = Matrix44.IDENTITY

    /** the parameters that were looked up, by name, and the texture units of the textures of the style */
    val parameters = HashMap<String, ResolvedParameterWebGPU>()
    val units = HashMap<String, Int>()
    var nextUnit = 0

    /** the values of the style with those of the group over them, written before every draw */
    var baked = emptyArray<ResolvedParameterWebGPU>()
    var bakedValues = emptyArray<Any>()

    /** the parameters that the blocks of the pass and of the draw set the last time, by position */
    val passParameters = ArrayList<ResolvedParameterWebGPU>()
    val blockParameters = ArrayList<ResolvedParameterWebGPU>()

    /**
     * What is prepared, for another draw of the same style, group, state and formats: the shader and the values that
     * are kept are the same ones, what is kept of the model and of the blocks is of the draw.
     */
    fun copy(): PreparedDrawWebGPU = PreparedDrawWebGPU(
        owner, shader, shaderState, state, structureVersion, styleVersion, groupVersion, vertexFormats, instanceFormats,
        dynamic
    ).also {
        it.parameters.putAll(parameters)
        it.units.putAll(units)
        it.nextUnit = nextUnit
        it.baked = baked
        it.bakedValues = bakedValues
    }
}

/**
 * Executes [DrawPipeline]s for the WebGPU driver, after DrawPipelineGL3 of the OpenGL driver.
 *
 * A draw is prepared once: the shader of its style and vertex formats is made by a shade style manager that only
 * pipelines use, and the values of its style and group are kept with the names of their uniforms. An execution runs
 * the blocks of the pass and of the draws, and for every draw writes those values, the values the blocks set over them
 * and the context of the drawer into the uniform blocks of the shader, without resolving the style again or putting
 * values on it. The draw state is written when another draw state was written to the shader last, and the context of
 * a pass when it changed. The draws are then recorded as the drawer records vertex buffers.
 *
 * The uniforms of a shader are kept in memory and copied for every draw, so that the draws of one shader have values
 * of their own; all of them are written to the GPU at once when what is recorded is submitted. Draws have the results
 * they have when they are drawn one by one, see [DrawPipeline].
 *
 * What is prepared is taken over by the draws that have the same style, group, state and formats of vertices, also
 * those of other pipelines: a pipeline that is built again with the draws it had prepares nothing, and the draws of
 * one style are prepared once when its values change.
 *
 * Every canvas has one of these: the shaders are of the sessions of the application that draws on it, and end with it.
 */
/**
 * What a prepared draw is prepared for. The style and the group are compared as the objects they are, their versions
 * tell whether what is prepared is still what they are.
 */
internal data class PreparedKeyWebGPU(
    val style: ShadeStyle?,
    val group: ParameterGroup?,
    val state: DrawStyle,
    val vertexFormats: List<VertexFormat>,
    val instanceFormats: List<VertexFormat>
)

internal class DrawPipelineWebGPU(private val driver: DriverWebGPU) {
    /** the shade style manager of draws of vertex buffers, as that of the drawer; its shaders are of pipelines only */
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

    private val shaderStates = HashMap<ShaderWebGPU, ShaderStateWebGPU>()

    /** what was prepared last, by what it is prepared for: the draws that are the same in that take a copy of it */
    private val preparedDraws = HashMap<PreparedKeyWebGPU, PreparedDrawWebGPU>()

    /** the number of times a draw was prepared, which makes its shader and keeps the values of its style */
    internal var prepares = 0L
        private set

    /** the states of draws, one object for equal states, so that they are compared by identity */
    private val states = HashMap<DrawStyle, DrawStyle>()

    /** counts the changes of the contexts of passes, see [PassContextWebGPU.version] */
    private var contextVersions = 0L

    fun execute(pipeline: DrawPipeline, drawer: Drawer?) {
        for (pass in pipeline.passes) {
            val passValues = pass.runEach()
            if (!passValues.enabled) continue
            val view = passValues.view ?: drawer?.view ?: Matrix44.IDENTITY
            val projection = passValues.projection ?: drawer?.projection ?: Matrix44.IDENTITY
            val target = pass.target
            val context = passContext(pass, view, projection, target)
            target.bind()
            try {
                pass.clear()
                pass.forEachDraw(passValues) { draw ->
                    val values = draw.runBlock()
                    if (!values.enabled) return@forEachDraw
                    val prepared = prepare(draw)
                    val shader = prepared.shader
                    val style = draw.style
                    if (style != null) {
                        dispatch.dispatchBufferBindings(style, shader)
                        dispatch.dispatchImageBindings(style, shader)
                    }
                    writeValues(prepared, draw, passValues, values)
                    writeContext(prepared, values.model, context)
                    val shaderState = prepared.shaderState
                    if (shaderState.state !== prepared.state) {
                        prepared.state.applyToShader(shader)
                        shaderState.state = prepared.state
                    }
                    val state = values.cullTestPass?.let { draw.state.copy(cullTestPass = it) } ?: draw.state
                    driver.setState(state)
                    record(draw, values, state, shader)
                }
            } finally {
                target.unbind()
            }
        }
    }

    /** the context of the draws of [pass], with a new version when the view, projection or target changed by value */
    private fun passContext(pass: DrawPass, view: Matrix44, projection: Matrix44, target: RenderTarget): PassContextWebGPU {
        val context = pass.driverState as? PassContextWebGPU ?: PassContextWebGPU().also { pass.driverState = it }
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
     * Writes the uniforms of the context of the drawer, as [DrawContext.applyToShader] writes them, when they changed
     * for the shader: those of the pass when another context was written last, the model matrix and its normal matrix
     * when another model was.
     */
    private fun writeContext(prepared: PreparedDrawWebGPU, model: Matrix44, context: PassContextWebGPU) {
        val shader = prepared.shader
        val shaderState = prepared.shaderState
        if (shaderState.contextVersion != context.version) {
            shader.uniform("u_viewMatrix", context.view!!)
            shader.uniform("u_projectionMatrix", context.projection!!)
            shader.uniform("u_viewNormalMatrix", context.viewNormal)
            shader.uniform("u_viewDimensions", Vector2(context.width.toDouble(), context.height.toDouble()))
            shader.uniform("u_contentScale", context.contentScale)
            shader.uniform("u_modelViewScalingFactor", 1.0)
            shaderState.contextVersion = context.version
        }
        val last = prepared.model
        if (model !== last && model != last) {
            prepared.modelNormal = if (model == Matrix44.IDENTITY) Matrix44.IDENTITY else normalMatrix(model)
            prepared.model = model
        }
        if (shaderState.model !== model) {
            shader.uniform("u_modelMatrix", model)
            shader.uniform("u_modelNormalMatrix", prepared.modelNormal)
            shaderState.model = model
        }
    }

    /** Records [draw] with [shader], as the drawer draws vertex buffers. */
    private fun record(draw: PipelineDraw, values: DrawValues, state: DrawStyle, shader: ShaderWebGPU) {
        val first = values.first ?: draw.first
        val count = values.count ?: draw.count
        val instances = values.instanceCount ?: draw.instanceCount
        val indexBuffer = draw.indexBuffer
        val commands = draw.commands
        if (commands != null || instances > 0) {
            val attributes = values.instanceAttributes ?: draw.instanceAttributes
            val styleAttributes = state.shadeStyle?.attributes
            val instanceAttributes = if (styleAttributes.isNullOrEmpty()) attributes else attributes + styleAttributes
            @Suppress("UNCHECKED_CAST")
            when {
                commands != null && indexBuffer != null -> driver.drawIndexedCommandBuffer(
                    shader, indexBuffer, commands as CommandBuffer<IndexedCommand>, draw.vertexBuffers, instanceAttributes,
                    draw.primitive, count, first
                )

                commands != null -> driver.drawCommandBuffer(
                    shader, commands as CommandBuffer<Command>, draw.vertexBuffers, instanceAttributes, draw.primitive,
                    count, first
                )

                indexBuffer != null -> driver.drawIndexedInstances(
                    shader, indexBuffer, draw.vertexBuffers, instanceAttributes, draw.primitive, first, count, 0, instances
                )

                else -> driver.drawInstances(
                    shader, draw.vertexBuffers, instanceAttributes, draw.primitive, first, count, 0, instances
                )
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
     * give them, and the values of the style and the group are kept.
     */
    private fun prepare(draw: PipelineDraw): PreparedDrawWebGPU {
        val style = draw.style
        val group = draw.group
        val prepared = (draw.driverState as? PreparedDrawWebGPU)?.takeIf { it.owner === this }
        val dynamic = style != null && (style is ComposedShadeStyle || style.resolveDynamicParameters() !== style)
        if (prepared != null && isCurrent(prepared, style, group, dynamic)) return prepared
        val instanced = draw.instanced
        val vertexFormats = draw.vertexBuffers.map { it.vertexFormat }
        // without the attributes of the style: the shade style manager adds those itself
        val instanceFormats = if (instanced) draw.instanceAttributes.map { it.vertexFormat } else emptyList()
        val state = states.getOrPut(draw.state.copy(shadeStyle = null)) { draw.state.copy(shadeStyle = null) }
        // what another draw prepared: a draw of a pipeline that was built before, or one next to this one
        val key = PreparedKeyWebGPU(style, group, state, vertexFormats, instanceFormats)
        val shared = preparedDraws[key]
        if (shared != null && shared !== prepared && isCurrent(shared, style, group, dynamic)) {
            return shared.copy().also { draw.driverState = it }
        }
        prepares++
        val shader = shaderManager.shader(style, vertexFormats, instanceFormats) as ShaderWebGPU
        val shaderState = shaderStates.getOrPut(shader) { ShaderStateWebGPU() }
        // the shade style manager set the values of the style: the draw state and the context are written again
        shaderState.state = null
        shaderState.contextVersion = -1L
        shaderState.model = null
        val next = PreparedDrawWebGPU(
            this, shader, shaderState, state, style?.structureVersion ?: 0L, style?.valuesVersion ?: 0L,
            group?.version ?: 0L, vertexFormats, instanceFormats, dynamic
        )
        if (style != null) {
            next.nextUnit = style.textureBaseIndex
            for ((name, value) in style.parameterValues) {
                if (value is Texture) next.units[name] = next.nextUnit++
            }
            bake(next, style, group)
        }
        draw.driverState = next
        // the styles and groups of pipelines that are gone are let go of at some point
        if (preparedDraws.size >= 4096) preparedDraws.clear()
        preparedDraws[key] = next
        return next
    }

    /**
     * Is [prepared] what [style] and [group] are now? The values of a changed group are kept again, and a style of
     * which the shade style manager sets the values gets them set.
     */
    private fun isCurrent(prepared: PreparedDrawWebGPU, style: ShadeStyle?, group: ParameterGroup?, dynamic: Boolean): Boolean {
        if (prepared.dynamic != dynamic) return false
        if (style == null) return true
        if (dynamic) {
            // the shade style manager resolves the style and sets its values, the shader is the same one while the
            // structure of the style is
            val shader = shaderManager.shader(style, prepared.vertexFormats, prepared.instanceFormats)
            if (shader !== prepared.shader) return false
            prepared.shaderState.state = null
        } else if (prepared.structureVersion != style.structureVersion || prepared.styleVersion != style.valuesVersion) {
            return false
        }
        if (group != null && group.version != prepared.groupVersion) bake(prepared, style, group)
        return true
    }

    /** Keeps the values of [style] with those of [group] over them. */
    private fun bake(prepared: PreparedDrawWebGPU, style: ShadeStyle, group: ParameterGroup?) {
        // not the values of a style of which the shade style manager sets them
        val values = if (prepared.dynamic) LinkedHashMap<String, Any>() else LinkedHashMap<String, Any>(style.parameterValues)
        val types = HashMap<String, String>()
        if (group != null) {
            for ((name, value) in group.parameterValues) {
                values[name] = value
                types[name] = group.parameterTypes.getValue(name)
            }
        }
        val entries = ArrayList<ResolvedParameterWebGPU>(values.size)
        val bakedValues = ArrayList<Any>(values.size)
        for ((name, value) in values) {
            val type = types[name] ?: style.parameterTypes[name] ?: error("parameter type not found for $name")
            entries += resolve(prepared, style, name, type)
            bakedValues += value
        }
        prepared.baked = entries.toTypedArray()
        prepared.bakedValues = bakedValues.toTypedArray()
        prepared.groupVersion = group?.version ?: 0L
    }

    /**
     * Writes the values of the draw: those of the style and group, then those of the blocks of the pass and of the draw
     * over them. All of them every time: the draws of a shader share the memory of its uniforms, and a draw before
     * this one can have written others.
     */
    private fun writeValues(prepared: PreparedDrawWebGPU, draw: PipelineDraw, pass: DrawPassValues, values: DrawValues) {
        val style = draw.style ?: return
        val shader = prepared.shader
        val baked = prepared.baked
        val bakedValues = prepared.bakedValues
        for (i in baked.indices) write(shader, baked[i], bakedValues[i])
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
        prepared: PreparedDrawWebGPU, list: ArrayList<ResolvedParameterWebGPU>, index: Int, style: ShadeStyle,
        name: String, type: String
    ): ResolvedParameterWebGPU {
        if (index < list.size) {
            val parameter = list[index]
            if (parameter.name == name && parameter.type == type) return parameter
            return resolve(prepared, style, name, type).also { list[index] = it }
        }
        return resolve(prepared, style, name, type).also { list.add(it) }
    }

    /** the parameter [name] of [type] of [style], looked up the first time */
    private fun resolve(prepared: PreparedDrawWebGPU, style: ShadeStyle, name: String, type: String): ResolvedParameterWebGPU {
        val known = prepared.parameters[name]
        if (known != null && known.type == type) return known
        require(style.parameterTypes[name] == type) {
            "'$name' is set as $type, the style has it as ${style.parameterTypes[name] ?: "no parameter"}: " +
                    "parameters of draw pipelines must be parameters of the style of the same type"
        }
        val unit = prepared.units.getOrPut(name) { prepared.nextUnit++ }
        return ResolvedParameterWebGPU(name, type, dispatch.uniformNames.parameter(name), unit)
            .also { prepared.parameters[name] = it }
    }

    /** Writes [value] of [parameter] to [shader], textures to the units they have. */
    private fun write(shader: ShaderWebGPU, parameter: ResolvedParameterWebGPU, value: Any) {
        val name = parameter.uniformName
        when (value) {
            is Texture -> {
                if (shader.textureBindings.binding[parameter.unit] !== value) shader.textureBindings[parameter.unit] = value
                shader.uniform(name, parameter.unit)
            }

            is Boolean -> shader.uniform(name, value)
            // by the type of the parameter: in JavaScript a whole number is an Int and a Double at once
            is Number -> when (parameter.type) {
                "int" -> shader.uniform(name, value.toInt())
                else -> shader.uniform(name, value.toDouble())
            }

            is Matrix44 -> shader.uniform(name, value)
            is Matrix33 -> shader.uniform(name, value)
            is Vector4 -> shader.uniform(name, value)
            is Vector3 -> shader.uniform(name, value)
            is Vector2 -> shader.uniform(name, value)
            is ColorRGBa -> shader.uniform(name, value)
            is IntVector4 -> shader.uniform(name, value)
            is IntVector3 -> shader.uniform(name, value)
            is IntVector2 -> shader.uniform(name, value)
            else -> dispatch.setUniform(shader, shader.textureBindings, name, parameter.type, parameter.name, value)
        }
    }
}
