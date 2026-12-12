package org.openrndr.internal.vulkan

import org.openrndr.draw.*
import org.openrndr.internal.glcommon.StyleManagerDispatchUniform
import org.openrndr.internal.glcommon.UniformNames
import org.openrndr.math.Matrix44
import org.openrndr.math.transforms.normalMatrix

/**
 * What the Vulkan driver keeps of a draw of a [DrawPipeline]: a shader of its own, of the program of its style, which
 * holds the values of its uniforms, its textures and buffers from one execution to the next. Only the values that
 * changed are written again: those of the style when its [ShadeStyle.valuesVersion] changed, those of the group when
 * its [ParameterGroup.version] changed and those the blocks of the pass and the draw set.
 */
internal class PreparedDraw(
    val shader: ShaderVulkan,
    val structureVersion: Long,
    var styleVersion: Long,
    var groupVersion: Long
) {
    /** the context the draw's shader has the uniforms of, see [DrawPipelineVulkan.writeContext] */
    var view: Matrix44? = null
    var projection: Matrix44? = null
    var width = -1
    var height = -1
    var contentScale = 0.0
    var model: Matrix44? = null
    val hasModel = shader.hasUniform("u_modelMatrix")
    val hasModelNormal = shader.hasUniform("u_modelNormalMatrix")

    /** the parameters the blocks set when the pipeline was executed last, their values come from the group or style otherwise */
    var overridden = HashSet<String>()
    var overriddenNow = HashSet<String>()
}

/**
 * Executes [DrawPipeline]s for the Vulkan driver. A draw is prepared once: the shade style manager makes the shader of
 * its style and sets its values, and the draw keeps a shader of its own with a copy of them. Each execution then only
 * writes what changed and records the draw, without resolving the style and setting all of its parameters again.
 * Draws have the results they have when drawn one by one, see [DrawPipeline].
 */
internal class DrawPipelineVulkan(private val driver: DriverVulkan) {
    /** the shade style manager of draws of vertex buffers, as the drawer's */
    private val shaderManager by lazy {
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

    fun execute(pipeline: DrawPipeline, drawer: Drawer?) {
        for (pass in pipeline.passes) {
            val passValues = pass.runEach()
            if (!passValues.enabled) continue
            val view = passValues.view ?: drawer?.view ?: Matrix44.IDENTITY
            val projection = passValues.projection ?: drawer?.projection ?: Matrix44.IDENTITY
            val target = pass.target
            target.bind()
            try {
                // deferred clears, they are the load operations of the pass's rendering
                pass.clear()
                pass.forEachDraw(passValues) { draw ->
                    val values = draw.runBlock()
                    if (!values.enabled) return@forEachDraw
                    val prepared = prepare(draw)
                    val shader = prepared.shader
                    writeValues(prepared, draw, passValues, values)
                    val state = values.cullTestPass?.let { draw.state.copy(cullTestPass = it) } ?: draw.state
                    writeContext(prepared, values.model, view, projection, target)
                    driver.setState(state)
                    record(draw, values, state, shader)
                }
            } finally {
                target.unbind()
            }
        }
    }

    /**
     * Writes the uniforms of the drawer's context that changed to the draw's shader: all of them when the view,
     * projection or target changed, as [DrawContext.applyToShader] writes them, otherwise only the model matrix and its
     * normal matrix
     */
    private fun writeContext(prepared: PreparedDraw, model: Matrix44, view: Matrix44, projection: Matrix44, target: RenderTarget) {
        val shader = prepared.shader
        if (view !== prepared.view || projection !== prepared.projection || target.width != prepared.width ||
            target.height != prepared.height || target.contentScale != prepared.contentScale
        ) {
            DrawContext(model, view, projection, target.width, target.height, target.contentScale, 1.0).applyToShader(shader)
            prepared.view = view
            prepared.projection = projection
            prepared.width = target.width
            prepared.height = target.height
            prepared.contentScale = target.contentScale
            prepared.model = model
        } else if (model !== prepared.model) {
            if (prepared.hasModel) shader.uniform("u_modelMatrix", model)
            if (prepared.hasModelNormal) {
                shader.uniform("u_modelNormalMatrix", if (model === Matrix44.IDENTITY) Matrix44.IDENTITY else normalMatrix(model))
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
        if (instances > 0) {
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
        val prepared = draw.driverState as? PreparedDraw
        if (prepared != null && (style == null ||
                    (prepared.structureVersion == style.structureVersion && prepared.styleVersion == style.valuesVersion))
        ) return prepared

        val group = draw.group
        val instanced = draw.instanceCount > 0
        val instanceAttributes = if (instanced) {
            val styleAttributes = style?.attributes
            if (styleAttributes.isNullOrEmpty()) draw.instanceAttributes else draw.instanceAttributes + styleAttributes
        } else emptyList()
        // the style has all parameters of the group, its textures get units from the style's: the group's values are
        // written to the draw's shader after, the style itself is not changed
        val shared = shaderManager.shader(
            style, draw.vertexBuffers.map { it.vertexFormat },
            if (instanced) instanceAttributes.map { it.vertexFormat } else emptyList()
        ) as ShaderVulkan
        val own = (prepared?.shader?.takeIf { it.program === shared.program } ?: ShaderVulkan(driver, shared.program, null))
        own.copyStateFrom(shared)
        // the state of a draw is fixed, its uniforms, such as the fill and stroke, are written once
        draw.state.applyToShader(own)
        if (style != null && group != null) {
            for ((name, value) in group.parameterValues) write(own, style, name, group.parameterTypes.getValue(name), value)
        }
        return PreparedDraw(own, style?.structureVersion ?: 0L, style?.valuesVersion ?: 0L, group?.version ?: 0L)
            .also { draw.driverState = it }
    }

    /**
     * Writes the values that changed since the last execution to the draw's shader: the group's when its version
     * changed, those of the blocks of the pass and the draw, and those of the group or the style for parameters that
     * the blocks set the last time but not this time
     */
    private fun writeValues(prepared: PreparedDraw, draw: PipelineDraw, pass: DrawPassValues, values: DrawValues) {
        val style = draw.style ?: return
        val group = draw.group
        val shader = prepared.shader
        if (group != null && group.version != prepared.groupVersion) {
            for ((name, value) in group.parameterValues) write(shader, style, name, group.parameterTypes.getValue(name), value)
            prepared.groupVersion = group.version
        }
        val now = prepared.overriddenNow
        now.clear()
        for (i in 0 until pass.parameterCount) {
            write(shader, style, pass.parameterName(i), pass.parameterType(i), pass.parameterValue(i))
            now += pass.parameterName(i)
        }
        for (i in 0 until values.parameterCount) {
            write(shader, style, values.parameterName(i), values.parameterType(i), values.parameterValue(i))
            now += values.parameterName(i)
        }
        // parameters a block set before but not now get the values of the group or the style back
        for (name in prepared.overridden) {
            if (name in now) continue
            val value = group?.parameterValues?.get(name) ?: style.parameterValues[name] ?: continue
            write(shader, style, name, style.parameterTypes.getValue(name), value)
        }
        prepared.overriddenNow = prepared.overridden
        prepared.overridden = now
    }

    /** writes [value] of the parameter [name] of [type] of [style] to [shader], textures to the units they have */
    private fun write(shader: ShaderVulkan, style: ShadeStyle, name: String, type: String, value: Any) {
        require(style.parameterTypes[name] == type) {
            "'$name' is set as $type, the style has it as ${style.parameterTypes[name] ?: "no parameter"}: " +
                    "parameters of draw pipelines must be parameters of the style of the same type"
        }
        val uniformName = dispatch.uniformNames.parameter(name)
        when (value) {
            is ColorBuffer, is DepthBuffer, is Cubemap, is ArrayTexture, is ArrayCubemap, is VolumeTexture ->
                shader.textureBindings[shader.samplerUnit(uniformName, 0)] = value as Texture

            else -> dispatch.setUniform(shader, shader.textureBindings, uniformName, type, name, value)
        }
    }
}
