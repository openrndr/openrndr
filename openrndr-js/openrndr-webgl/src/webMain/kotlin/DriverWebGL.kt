@file:Suppress("DEPRECATION")

package org.openrndr.webgl

import EXT_clip_control
import io.github.oshai.kotlinlogging.KotlinLogging
import js.internal.InternalApi
import js.numbers.JsUInt
import js.numbers.plus
import org.openrndr.color.ColorRGBa
import org.openrndr.draw.*
import org.openrndr.internal.*
import org.openrndr.internal.glcommon.ShadeStyleManagerGLCommon
import org.openrndr.internal.glcommon.FontImageMapManager
import org.openrndr.internal.glcommon.ShaderGeneratorsGLCommon
import web.gl.*
import web.gl.WebGL2RenderingContext as GL

@OptIn(ExperimentalWasmJsInterop::class)
internal fun Int.toJsUInt(): JsUInt = this.toJsNumber().unsafeCast<JsUInt>()

private val logger = KotlinLogging.logger {  }

class DriverWebGL(var context: GL) : Driver, ShareGroups {
    init {
        logger.debug { "Creating WebGL driver" }
        Driver.driver = this
    }

    var enableErrorChecking = false
        private set

    override fun enableErrorChecking() {
        enableErrorChecking = true
    }

    override fun createCommandBuffer(size: UInt, session: Session?): CommandBuffer<Command> = error("command buffers are not supported in WebGL")

    override fun createIndexedCommandBuffer(
        size: UInt,
        session: Session?
    ): CommandBuffer<IndexedCommand> = error("command buffers are not supported in WebGL")


    data class ShaderVertexDescription(
        val context: GL,
        val shader: Int,
        val vertexBuffers: IntArray,
        val instanceAttributeBuffers: IntArray
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true

            other as ShaderVertexDescription
            if (context !== other.context) return false
            if (shader != other.shader) return false
            if (!vertexBuffers.contentEquals(other.vertexBuffers)) return false
            if (!instanceAttributeBuffers.contentEquals(other.instanceAttributeBuffers)) return false

            return true
        }

        override fun hashCode(): Int {
            var result = shader
            result = 31 * result + context.hashCode()
            result = 31 * result + vertexBuffers.contentHashCode()
            result = 31 * result + instanceAttributeBuffers.contentHashCode()
            return result
        }
    }

    data class Capabilities(
        val srgb: Boolean,
        val colorBufferFloat: Boolean,
        val floatTexturesLinear: Boolean,
        val multiDraw: Boolean
    )

    class Extensions(context: GL) {
        val multiDraw by lazy { context.getExtensionOrNull<WEBGL_multi_draw>() }

        @OptIn(InternalApi::class)
        val clipControl by lazy { context.getExtensionOrNullUnsafe<EXT_clip_control>("EXT_clip_control") }
//        val baseInstance by lazy { context.getExtensionOrNull<WEBGL_multi_draw>() }
    }

    val extensions = Extensions(context)
    @OptIn(ExperimentalWasmJsInterop::class)
    val capabilities = Capabilities(
        srgb = context.getExtensionOrNull<EXT_sRGB>() != null,
        colorBufferFloat = context.getExtensionOrNull<EXT_color_buffer_float>() != null,
        floatTexturesLinear = context.getExtensionOrNull<OES_texture_float_linear>() != null,
        multiDraw = extensions.multiDraw != null
    )

    override val contextID: Long
        get() = context.hashCode().toLong()

    /** WebGL contexts do not share resources, every canvas has its own context */
    override val shareGroupID: Long
        get() = contextID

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
            """only vertex and fragment shaders are supported in WebGL"""
        }
        logger.debug { "Creating vertex shader: $name" }
        val vertexShader = VertexShaderWebGL.fromString(context, vsCode, name)
        logger.debug { "Creating fragment shader: $name" }
        val fragmentShader = FragmentShaderWebGL.fromString(context, fsCode, name)

        logger.debug { "Creating shader: $name" }
        return ShaderWebGL.create(context, vertexShader, fragmentShader, name, session)

    }

    override fun createComputeShader(code: String, name: String, session: Session?): ComputeShader {
        error("not supported")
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
        require(tcsGenerator == null)
        require(tesGenerator == null)
        require(gsGenerator == null)
        return ShadeStyleManagerGLCommon(name, vsGenerator, tcsGenerator, tesGenerator, gsGenerator, fsGenerator)
    }

    override fun createRenderTarget(
        width: Int,
        height: Int,
        contentScale: Double,
        multisample: BufferMultisample,
        session: Session?
    ): RenderTargetWebGL {
        return RenderTargetWebGL.create(context, width, height, contentScale, multisample, session)
    }

    override fun createArrayCubemap(
        width: Int,
        layers: Int,
        format: ColorFormat,
        type: ColorType,
        levels: Int,
        session: Session?
    ): ArrayCubemap {
        error("array cubemaps are not supported by WebGL(1)")
    }

    override fun createArrayTexture(
        width: Int,
        height: Int,
        layers: Int,
        format: ColorFormat,
        type: ColorType,
        levels: Int,
        session: Session?
    ): ArrayTexture {
        error("not supported")
    }

    override fun createAtomicCounterBuffer(counterCount: Int, session: Session?): AtomicCounterBuffer {
        error("not supported")
    }

    override fun createColorBuffer(
        width: Int,
        height: Int,
        contentScale: Double,
        format: ColorFormat,
        type: ColorType,
        multisample: BufferMultisample,
        levels: Int,
        session: Session?
    ): ColorBuffer {
        return ColorBufferWebGL.create(context, width, height, contentScale, format, type, multisample, levels, session)
    }


    override fun createDepthBuffer(
        width: Int,
        height: Int,
        format: DepthFormat,
        multisample: BufferMultisample,
        session: Session?
    ): DepthBuffer {
        return DepthBufferWebGL.create(context, width, height, format, multisample, session)
    }

    override fun createBufferTexture(
        elementCount: Int,
        format: ColorFormat,
        type: ColorType,
        session: Session?
    ): BufferTexture {
        error("not supported")
    }

    override fun createCubemap(
        width: Int,
        format: ColorFormat,
        type: ColorType,
        levels: Int,
        session: Session?
    ): Cubemap {
        return CubemapWebGL.create(context, width, format, type, levels, session)
    }

    override fun createVolumeTexture(
        width: Int,
        height: Int,
        depth: Int,
        format: ColorFormat,
        type: ColorType,
        levels: Int,
        session: Session?
    ): VolumeTexture {
        error("not supported")
    }

    override fun clear(color: ColorRGBa) {
        context.checkErrors("pre-existing errors")
        // the color is linear, sRGB targets and the sRGB drawing buffer encode it
        val linear = color.toLinear()
        context.clearColor(linear.r.toFloat(), linear.g.toFloat(), linear.b.toFloat(), linear.alpha.toFloat())
        context.checkErrors("clearColor")
        context.clearDepth(1.0f)
        context.checkErrors("clearDepth")
        withOpenWriteMasks {
            context.clear(COLOR_BUFFER_BIT + DEPTH_BUFFER_BIT + STENCIL_BUFFER_BIT)
            context.checkErrors("clear")
        }
    }

    override fun createDynamicVertexBuffer(format: VertexFormat, vertexCount: Int, session: Session?): VertexBuffer {
        return VertexBufferWebGL.createDynamic(context, format, vertexCount, session)
    }

    override fun createDynamicIndexBuffer(elementCount: Int, type: IndexType, session: Session?): IndexBuffer {
        error("not supported")
    }

    override fun createShaderStorageBuffer(format: ShaderStorageFormat, session: Session?): ShaderStorageBuffer {
        error("not supported")
    }

    private fun setupFormat(
        vertexBuffer: List<VertexBuffer>,
        instanceAttributes: List<VertexBuffer>,
        shader: ShaderWebGL
    ) {
        val scalarVectorTypes = setOf(
            VertexElementType.FLOAT32,
            VertexElementType.VECTOR2_FLOAT32,
            VertexElementType.VECTOR3_FLOAT32,
            VertexElementType.VECTOR4_FLOAT32
        )
        // 32-bit integer attributes, written as 4-byte values by BufferWriterWebGL
        val integerTypes = setOf(
            VertexElementType.INT32,
            VertexElementType.VECTOR2_INT32,
            VertexElementType.VECTOR3_INT32,
            VertexElementType.VECTOR4_INT32,
            VertexElementType.UINT32,
            VertexElementType.VECTOR2_UINT32,
            VertexElementType.VECTOR3_UINT32,
            VertexElementType.VECTOR4_UINT32
        )

        var attribute0Used = false

        fun setupBuffer(buffer: VertexBuffer, divisor: Int = 0) {
            val prefix = if (divisor == 0) "a" else "i"
            var attributeBindings = 0

            context.bindBuffer(ARRAY_BUFFER, (buffer as VertexBufferWebGL).buffer)
            context.checkErrors("bindBuffer(ARRAY_BUFFER)")
            val format = buffer.vertexFormat
            for (item in format.items) {
                // skip over padding attributes
                if (item.attribute == "_") {
                    continue
                }

                val attributeIndex = shader.attributeIndex("${prefix}_${item.attribute}")
                if (attributeIndex == 0) {
                    attribute0Used = true
                }
                if (attributeIndex != -1) {
                    when (item.type) {
                        in scalarVectorTypes -> {
                            for (i in 0 until item.arraySize) {
                                context.enableVertexAttribArray((attributeIndex + i).toJsUInt())
                                context.checkErrors("enableVertexAttribArray")
                                val glType = item.type.glType()
                                if (glType == FLOAT) {
                                    context.vertexAttribPointer(
                                        (attributeIndex + i).toJsUInt(),
                                        item.type.componentCount,
                                        glType, false, format.size, item.offset + i * item.type.sizeInBytes
                                    )
                                    context.checkErrors("vertexAttribPointer")
                                } else {
                                    error("integer attributes are not supported by WebGL")
                                }
                                context.vertexAttribDivisor((attributeIndex + i).toJsUInt(), divisor.toJsUInt())
                                context.checkErrors()
                                attributeBindings++
                            }
                        }

                        in integerTypes -> {
                            for (i in 0 until item.arraySize) {
                                context.enableVertexAttribArray((attributeIndex + i).toJsUInt())
                                context.checkErrors("enableVertexAttribArray")
                                context.vertexAttribIPointer(
                                    (attributeIndex + i).toJsUInt(),
                                    item.type.componentCount,
                                    item.type.glType(), format.size, item.offset + i * item.type.sizeInBytes
                                )
                                context.checkErrors("vertexAttribIPointer")
                                context.vertexAttribDivisor((attributeIndex + i).toJsUInt(), divisor.toJsUInt())
                                context.checkErrors()
                                attributeBindings++
                            }
                        }

                        VertexElementType.MATRIX44_FLOAT32 -> {
                            for (i in 0 until item.arraySize) {
                                for (column in 0 until 4) {
                                    context.enableVertexAttribArray((attributeIndex + column + i * 4).toJsUInt())
                                    context.checkErrors()
                                    context.vertexAttribPointer(
                                        (attributeIndex + column + i * 4).toJsUInt(),
                                        4,
                                        item.type.glType(),
                                        false,
                                        format.size,
                                        item.offset + column * 16 + i * 64
                                    )
                                    context.checkErrors()
                                    context.vertexAttribDivisor((attributeIndex + column + i * 4).toJsUInt(), divisor.toJsUInt())
                                    context.checkErrors()
                                    attributeBindings++
                                }
                            }
                        }

                        VertexElementType.MATRIX33_FLOAT32 -> {
                            for (i in 0 until item.arraySize) {
                                for (column in 0 until 3) {
                                    context.enableVertexAttribArray((attributeIndex + column + i * 3).toJsUInt())
                                    context.checkErrors()
                                    context.vertexAttribPointer(
                                        (attributeIndex + column + i * 3).toJsUInt(),
                                        3,
                                        item.type.glType(), false, format.size, item.offset + column * 12 + i * 48
                                    )
                                    context.checkErrors()
                                    context.vertexAttribDivisor((attributeIndex + column + i * 3).toJsUInt(), divisor.toJsUInt())
                                    context.checkErrors()
                                    attributeBindings++
                                }
                            }
                        }

                        else -> {
                            TODO("implement support for ${item.type}")
                        }
                    }
                }
            }

            if (attributeBindings > 16) {
                error("Maximum vertex attributes exceeded $attributeBindings (limit is 16)")
            }
        }
        vertexBuffer.forEach {
            setupBuffer(it, 0)
        }
        instanceAttributes.forEach {
            setupBuffer(it, 1)
        }

        if (!attribute0Used) {
            println("attribute 0 is not used")
        }
    }

    override fun drawCommandBuffer(
        shader: Shader,
        commandBuffer: CommandBuffer<Command>,
        vertexBuffers: List<VertexBuffer>,
        instanceAttributes: List<VertexBuffer>,
        primitiveType: DrawPrimitive,
        commandCount: Int,
        commandBufferIndex: Int
    ) {
        error("not supported")
    }

    /**
     * Binds the textures of [bindings] to their texture units
     */
    private fun applyTextureBindings(bindings: TextureBindings) {
        for ((unit, texture) in bindings.binding) {
            when (texture) {
                is ColorBufferWebGL -> {
                    context.activeTexture(glTextureEnum(unit))
                    context.bindTexture(texture.target, texture.texture)
                    context.checkErrors("bind texture to unit $unit")
                }

                else -> logger.warn { "binding ${texture::class.simpleName} textures is not supported by WebGL" }
            }
        }
    }

    override fun drawVertexBuffer(
        shader: Shader,
        vertexBuffers: List<VertexBuffer>,
        drawPrimitive: DrawPrimitive,
        vertexOffset: Int,
        vertexCount: Int,
        verticesPerPatch: Int
    ) {
        shader as ShaderWebGL
        applyTextureBindings(shader.textureBindings)

        val shaderVertexDescription = ShaderVertexDescription(
            context,
            shader.program.hashCode(),
            vertexBuffers.map { (it as VertexBufferWebGL).buffer.hashCode() }.toIntArray(),
            IntArray(0)
        )

        val vao = vaos.getOrPut(shaderVertexDescription) {
            val localVao = context.createVertexArray()
            context.checkErrors()
            context.bindVertexArray(localVao)
            context.checkErrors()
            setupFormat(vertexBuffers, emptyList(), shader)
            context.bindVertexArray(null)
            context.checkErrors()
            localVao
        }

        context.bindVertexArray(vao)
        context.checkErrors()
        context.drawArrays(drawPrimitive.glType(), vertexOffset, vertexCount)
        context.checkErrors()
        context.bindVertexArray(null)
        context.checkErrors()
    }

    override fun drawIndexedVertexBuffer(
        shader: Shader,
        indexBuffer: IndexBuffer,
        vertexBuffers: List<VertexBuffer>,
        drawPrimitive: DrawPrimitive,
        indexOffset: Int,
        indexCount: Int,
        verticesPerPatch: Int
    ) {
        shader as ShaderWebGL
        setupFormat(vertexBuffers, emptyList(), shader)
        //context.drawElements(drawPrimitive.glType(), indexCount, indexBuffer.type.glType(), )
        TODO()
    }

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
    ) {
        shader as ShaderWebGL
        applyTextureBindings(shader.textureBindings)
        setupFormat(vertexBuffers, instanceAttributes, shader)
        require(instanceOffset == 0) {
            "instance offsets are not supported"
        }
        context.drawArraysInstanced(drawPrimitive.glType(), vertexOffset, vertexCount, instanceCount)
        context.checkErrors()
    }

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
    ) {
        TODO()
    }

    private val cached = DrawStyle()
    private var dirty = true

    /**
     * Runs [function] without the scissor test, which clears and blits honor, and restores the scissor test afterwards
     */
    internal fun withoutScissor(function: () -> Unit) {
        val scissorTestEnabled = context.isEnabled(SCISSOR_TEST)
        if (scissorTestEnabled) {
            context.disable(SCISSOR_TEST)
        }
        function()
        if (scissorTestEnabled) {
            context.enable(SCISSOR_TEST)
        }
    }

    /**
     * Runs [clear] without the scissor test and with all color, depth and stencil write masks open, clears are
     * scissored and masked like draws. The masks of the cached draw style are restored afterwards, the masks of the
     * first draw style otherwise.
     */
    internal fun withOpenWriteMasks(clear: () -> Unit) = withoutScissor {
        context.colorMask(true, true, true, true)
        context.depthMask(true)
        context.stencilMask(0xff.toJsUInt())
        clear()
        if (!dirty) {
            val mask = cached.channelWriteMask
            context.colorMask(mask.red, mask.green, mask.blue, mask.alpha)
            context.depthMask(cached.depthWrite)
            context.stencilMaskSeparate(FRONT, cached.frontStencil.stencilWriteMask.toJsUInt())
            context.stencilMaskSeparate(BACK, cached.backStencil.stencilWriteMask.toJsUInt())
        }
        context.checkErrors("withOpenWriteMasks")
    }
    override fun setState(drawStyle: DrawStyle) {
        if (dirty || cached.clip != drawStyle.clip) {
            if (drawStyle.clip != null) {
                drawStyle.clip?.let {
                    val target = RenderTarget.active
                    context.scissor(
                        (it.x * target.contentScale).toInt(),
                        (target.height * target.contentScale - it.y * target.contentScale - it.height * target.contentScale).toInt(),
                        (it.width * target.contentScale).toInt(),
                        (it.height * target.contentScale).toInt()
                    )
                    context.enable(SCISSOR_TEST)
                    context.checkErrors()
                }
            } else {
                context.disable(SCISSOR_TEST)
                context.checkErrors()
            }
            cached.clip = drawStyle.clip
        }
        if (dirty || cached.channelWriteMask != drawStyle.channelWriteMask) {
            context.colorMask(
                drawStyle.channelWriteMask.red,
                drawStyle.channelWriteMask.green,
                drawStyle.channelWriteMask.blue,
                drawStyle.channelWriteMask.alpha
            )
            context.checkErrors()
            cached.channelWriteMask = drawStyle.channelWriteMask
        }
        if (dirty || cached.depthWrite != drawStyle.depthWrite) {
            when (drawStyle.depthWrite) {
                true -> context.depthMask(true)
                false -> context.depthMask(false)
            }
            context.enable(DEPTH_TEST)
            context.checkErrors()
            cached.depthWrite = drawStyle.depthWrite
            context.checkErrors()
        }
        if (drawStyle.frontStencil === drawStyle.backStencil) {
            if (drawStyle.stencil.stencilTest === StencilTest.DISABLED) {
                context.disable(STENCIL_TEST)
            } else {
                context.enable(STENCIL_TEST)
                context.stencilFunc(
                    glStencilTest(drawStyle.stencil.stencilTest),
                    drawStyle.stencil.stencilTestReference,
                    drawStyle.stencil.stencilTestMask.toJsUInt()
                )
                //debugGLErrors()
                context.stencilOp(
                    glStencilOp(drawStyle.stencil.stencilFailOperation),
                    glStencilOp(drawStyle.stencil.depthFailOperation),
                    glStencilOp(drawStyle.stencil.depthPassOperation)
                )
                //debugGLErrors()
                context.stencilMask(drawStyle.stencil.stencilWriteMask.toJsUInt())
                //debugGLErrors()
            }
        } else {
            context.enable(STENCIL_TEST)
            context.stencilFuncSeparate(
                FRONT,
                glStencilTest(drawStyle.frontStencil.stencilTest),
                drawStyle.frontStencil.stencilTestReference,
                drawStyle.frontStencil.stencilTestMask.toJsUInt()
            )
            context.stencilFuncSeparate(
                BACK,
                glStencilTest(drawStyle.backStencil.stencilTest),
                drawStyle.backStencil.stencilTestReference,
                drawStyle.backStencil.stencilTestMask.toJsUInt()
            )
            context.stencilOpSeparate(
                FRONT,
                glStencilOp(drawStyle.frontStencil.stencilFailOperation),
                glStencilOp(drawStyle.frontStencil.depthFailOperation),
                glStencilOp(drawStyle.frontStencil.depthPassOperation)
            )
            context.stencilOpSeparate(
                BACK,
                glStencilOp(drawStyle.backStencil.stencilFailOperation),
                glStencilOp(drawStyle.backStencil.depthFailOperation),
                glStencilOp(drawStyle.backStencil.depthPassOperation)
            )
            context.stencilMaskSeparate(FRONT, drawStyle.frontStencil.stencilWriteMask.toJsUInt())
            context.stencilMaskSeparate(BACK, drawStyle.backStencil.stencilWriteMask.toJsUInt())
        }
        if (true) {

            val rt = RenderTarget.active
            for (i in 0 until rt.blendModes.size) {
                val blendMode = drawStyle.blendMode ?: rt.blendModes[i]

                // TODO: use https://developer.mozilla.org/en-US/docs/Web/API/OES_draw_buffers_indexed/blendEquationiOES
                when (blendMode) {
                    BlendMode.OVER -> {
                        context.enable(BLEND)
                        context.blendEquation(FUNC_ADD)
                        context.blendFunc(ONE, ONE_MINUS_SRC_ALPHA)
                    }

                    BlendMode.BLEND -> {
                        context.enable(BLEND)
                        context.blendEquation(FUNC_ADD)
                        context.blendFunc(SRC_ALPHA, ONE_MINUS_SRC_ALPHA)
                    }

                    BlendMode.ADD -> {
                        context.enable(BLEND)
                        context.blendEquation(FUNC_ADD)
                        context.blendFunc(ONE, ONE)
                    }

                    BlendMode.REPLACE -> {
                        context.disable(BLEND)
                    }

                    BlendMode.SUBTRACT -> {
                        context.enable(BLEND)
                        context.blendEquationSeparate(FUNC_REVERSE_SUBTRACT, FUNC_ADD)
                        context.blendFuncSeparate(SRC_ALPHA, ONE, ONE, ONE)
                    }

                    BlendMode.MULTIPLY -> {
                        context.enable(BLEND)
                        context.blendEquation(FUNC_ADD)
                        context.blendFunc(DST_COLOR, ONE_MINUS_SRC_ALPHA)
                    }

                    BlendMode.REMOVE -> {
                        context.enable(BLEND)
                        context.blendEquation(FUNC_ADD)
                        context.blendFunc(ZERO, ONE_MINUS_SRC_ALPHA)
                    }

                    BlendMode.MIN -> {
                        context.enable(BLEND)
                        context.blendEquation(MIN)
                        context.blendFunc(ONE, ONE)
                    }

                    BlendMode.MAX -> {
                        context.enable(BLEND)
                        context.blendEquation(MAX)
                        context.blendFunc(ONE, ONE)
                    }
                    else -> error("blendmode ${drawStyle.blendMode} is not supported")
                }
            }
//            cached.blendMode = drawStyle.blendMode
        }
        if (dirty || cached.alphaToCoverage != drawStyle.alphaToCoverage) {
            if (drawStyle.alphaToCoverage) {
                context.enable(SAMPLE_ALPHA_TO_COVERAGE)
                context.disable(BLEND)
            } else {
                context.disable(SAMPLE_ALPHA_TO_COVERAGE)
            }
            cached.alphaToCoverage = drawStyle.alphaToCoverage
        }
        if (dirty || cached.depthTestPass != drawStyle.depthTestPass) {
            when (drawStyle.depthTestPass) {
                DepthTestPass.ALWAYS -> {
                    context.depthFunc(ALWAYS)
                }

                DepthTestPass.GREATER -> {
                    context.depthFunc(GREATER)
                }

                DepthTestPass.GREATER_OR_EQUAL -> {
                    context.depthFunc(GEQUAL)
                }

                DepthTestPass.LESS -> {
                    context.depthFunc(LESS)
                }

                DepthTestPass.LESS_OR_EQUAL -> {
                    context.depthFunc(LEQUAL)
                }

                DepthTestPass.EQUAL -> {
                    context.depthFunc(EQUAL)
                }

                DepthTestPass.NEVER -> {
                    context.depthFunc(NEVER)
                }
            }
            //debugGLErrors()
            cached.depthTestPass = drawStyle.depthTestPass
        }
        if (dirty || cached.depthRange != drawStyle.depthRange) {
            extensions.clipControl?.let {
                it.clipControlEXT(
                    it.LOWER_LEFT_EXT,
                    if (drawStyle.depthRange == DepthRange.ZERO_TO_ONE) it.ZERO_TO_ONE_EXT else it.NEGATIVE_ONE_TO_ONE_EXT
                )
            }
            cached.depthRange = drawStyle.depthRange
        }
        if (dirty || cached.cullTestPass != drawStyle.cullTestPass) {
            when (drawStyle.cullTestPass) {
                CullTestPass.ALWAYS -> {
                    context.disable(CULL_FACE)
                }

                CullTestPass.FRONT -> {
                    context.enable(CULL_FACE)
                    context.cullFace(BACK)
                }

                CullTestPass.BACK -> {
                    context.enable(CULL_FACE)
                    context.cullFace(FRONT)
                }

                CullTestPass.NEVER -> {
                    context.enable(CULL_FACE)
                    context.cullFace(FRONT_AND_BACK)
                }
            }
            cached.cullTestPass = drawStyle.cullTestPass
        }
    }

    override fun destroyContext(context: Long) {
        TODO("Not yet implemented")
    }

    override val fontImageMapManager: FontMapManager by lazy { FontImageMapManager() }
    override val fontVectorMapManager: FontMapManager
        get() = TODO("Not yet implemented")
    override val shaderGenerators: ShaderGenerators by lazy {
        ShaderGeneratorsGLCommon()
    }
    private val vaos = mutableMapOf<ShaderVertexDescription, WebGLVertexArrayObject>()


    override val activeRenderTarget: RenderTargetWebGL
        get() = RenderTargetWebGL.activeRenderTarget

    override fun finish() {
        context.flush()
        context.finish()
    }

    // WebGL has no compute shaders or shader writes to buffers and images, there is nothing to wait for
    override fun memoryBarrier(barriers: Set<MemoryBarrier>) {
    }

    override fun createGpuTimer(): GpuTimer = UnsupportedGpuTimer()

    override fun internalShaderResource(resourceId: String): String {
        return when (resourceId) {
            "filter.vert" -> {
                """
                attribute vec2 a_texCoord0;
                attribute vec2 a_position;

                uniform vec2 targetSize;
                uniform vec2 padding;
                uniform mat4 projectionMatrix;

                varying mediump vec2 v_texCoord0;

                void main() {
                    v_texCoord0 = a_texCoord0;
                    vec2 transformed = a_position * (targetSize - 2.0 * padding) + padding;
                    gl_Position = projectionMatrix * vec4(transformed, 0.0, 1.0);
                }
                """
            }

            else -> error("unknown resource '$resourceId'")
        }
    }

    override val shaderLanguage: ShaderLanguage
        get() = WebGLSL("300 es")

    override fun createComputeStyleManager(session: Session?): ComputeStyleManager {
        TODO("Not yet implemented")
    }

    override val properties: DriverProperties by lazy {
        DriverProperties(
            maxRenderTargetSamples = 4,
            maxTextureSamples = 4,
            maxTextureSize = context.getParameter(MAX_TEXTURE_SIZE) as? Int ?: 4096,
            hasComputeShaders = false,
            hasCommandBuffers = false,
            hasZeroToOneDepth = extensions.clipControl != null
        )
    }

    override fun createCommand(
        vertexCount: UInt,
        instanceCount: UInt,
        baseVertex: Int,
        baseInstance: UInt
    ): Command {
        TODO("Not yet implemented")
    }

    override fun createIndexedCommand(
        vertexCount: UInt,
        instanceCount: UInt,
        firstIndex: UInt,
        baseVertex: Int,
        baseInstance: UInt
    ): IndexedCommand {
        TODO("Not yet implemented")
    }

    override fun drawIndexedCommandBuffer(
        shader: Shader,
        indexBuffer: IndexBuffer,
        commandBuffer: CommandBuffer<IndexedCommand>,
        vertexBuffers: List<VertexBuffer>,
        instanceAttributes: List<VertexBuffer>,
        primitiveType: DrawPrimitive,
        commandCount: Int,
        commandBufferIndex: Int
    ) {
        TODO("Not yet implemented")
    }


    override fun shaderConfiguration(type: ShaderType): String {
        return """
            #version 300 es
            precision highp float;
            precision highp int;
            precision highp usampler2D;
            precision highp isampler2D;
            #define OR_WEBGL2
            #define OR_IN_OUT
        """.trimIndent()
    }
}

