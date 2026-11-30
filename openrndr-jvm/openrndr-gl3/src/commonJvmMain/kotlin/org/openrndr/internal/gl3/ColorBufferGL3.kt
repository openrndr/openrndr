package org.openrndr.internal.gl3

import io.github.oshai.kotlinlogging.KotlinLogging
import org.openrndr.color.ColorRGBa
import org.openrndr.draw.*
import org.openrndr.draw.BufferMultisample.Disabled
import org.openrndr.draw.BufferMultisample.SampleCount
import org.openrndr.filter.color.copy
import org.openrndr.internal.Driver
import org.openrndr.internal.ImageData
import org.openrndr.internal.ImageDriver
import org.openrndr.internal.ImageSaveConfiguration
import org.openrndr.internal.glcommon.clipCopyRectangles
import org.openrndr.internal.glcommon.copyRectangleShader
import org.openrndr.internal.glcommon.defaultCopyRectangles
import org.openrndr.math.Vector2
import org.openrndr.math.Vector4
import org.openrndr.shape.IntRectangle
import org.openrndr.utils.buffer.MPPBuffer
import java.io.File
import java.nio.Buffer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.jvm.JvmRecord

@JvmRecord
internal data class ConversionEntry(val format: ColorFormat, val type: ColorType, val glFormat: Int, val glType: Int)

private val logger = KotlinLogging.logger {}

enum class TextureStorageModeGL {
    IMAGE,
    STORAGE
}


/** the GL internal formats and formats of the color formats and types */
private val conversionEntries = arrayOf(
        ConversionEntry(ColorFormat.R, ColorType.UINT8, GL_R8, GL_RED),
        ConversionEntry(ColorFormat.R, ColorType.UINT8_INT, GL_R8UI, GL_RED_INTEGER),
        ConversionEntry(ColorFormat.R, ColorType.SINT8_INT, GL_R8I, GL_RED_INTEGER),
        ConversionEntry(ColorFormat.R, ColorType.UINT16, GL_R16, GL_RED),
        ConversionEntry(ColorFormat.R, ColorType.UINT16_INT, GL_R16UI, GL_RED_INTEGER),
        ConversionEntry(ColorFormat.R, ColorType.SINT16_INT, GL_R16I, GL_RED_INTEGER),
        ConversionEntry(ColorFormat.R, ColorType.UINT32_INT, GL_R32UI, GL_RED_INTEGER),
        ConversionEntry(ColorFormat.R, ColorType.SINT32_INT, GL_R32I, GL_RED_INTEGER),

        ConversionEntry(ColorFormat.R, ColorType.FLOAT16, GL_R16F, GL_RED),
        ConversionEntry(ColorFormat.R, ColorType.FLOAT32, GL_R32F, GL_RED),

        ConversionEntry(ColorFormat.RG, ColorType.UINT8, GL_RG8, GL_RG),
        ConversionEntry(ColorFormat.RG, ColorType.UINT8_INT, GL_RG8UI, GL_RG_INTEGER),
        ConversionEntry(ColorFormat.RG, ColorType.SINT16_INT, GL_RG16I, GL_RG_INTEGER),
        ConversionEntry(ColorFormat.RG, ColorType.SINT32_INT, GL_RG32I, GL_RG_INTEGER),
        ConversionEntry(ColorFormat.RG, ColorType.UINT16, GL_RG16, GL_RG),
        ConversionEntry(ColorFormat.RG, ColorType.UINT16_INT, GL_RG16UI, GL_RG_INTEGER),
        ConversionEntry(ColorFormat.RG, ColorType.UINT32_INT, GL_RG32UI, GL_RG_INTEGER),

        ConversionEntry(ColorFormat.RG, ColorType.FLOAT16, GL_RG16F, GL_RG),
        ConversionEntry(ColorFormat.RG, ColorType.FLOAT32, GL_RG32F, GL_RG),

        ConversionEntry(ColorFormat.RGB, ColorType.UINT8, GL_RGB8, GL_RGB),
        ConversionEntry(ColorFormat.RGB, ColorType.UINT8_INT, GL_RGB8UI, GL_RGB_INTEGER),
        ConversionEntry(ColorFormat.RGB, ColorType.UINT16, GL_RGB16, GL_RGB),
        ConversionEntry(ColorFormat.RGB, ColorType.UINT16_INT, GL_RGB16UI, GL_RGB_INTEGER),
        ConversionEntry(ColorFormat.RGB, ColorType.UINT32_INT, GL_RGB32UI, GL_RGB_INTEGER),
        ConversionEntry(ColorFormat.RGB, ColorType.SINT16_INT, GL_RGB16I, GL_RGB_INTEGER),
        ConversionEntry(ColorFormat.RGB, ColorType.SINT32_INT, GL_RGB32I, GL_RGB_INTEGER),
        ConversionEntry(ColorFormat.RGB, ColorType.FLOAT16, GL_RGB16F, GL_RGB),
        ConversionEntry(ColorFormat.RGB, ColorType.FLOAT32, GL_RGB32F, GL_RGB),
        ConversionEntry(ColorFormat.BGR, ColorType.UINT8, GL_RGB8, GL_BGR),

        ConversionEntry(ColorFormat.RGBa, ColorType.UINT8, GL_RGBA8, GL_RGBA),
        ConversionEntry(ColorFormat.RGBa, ColorType.UINT8_INT, GL_RGBA8UI, GL_RGBA_INTEGER),
        ConversionEntry(ColorFormat.RGBa, ColorType.UINT16, GL_RGBA16, GL_RGBA),
        ConversionEntry(ColorFormat.RGBa, ColorType.UINT16_INT, GL_RGBA16UI, GL_RGBA_INTEGER),
        ConversionEntry(ColorFormat.RGBa, ColorType.SINT16_INT, GL_RGBA16I, GL_RGBA_INTEGER),
        ConversionEntry(ColorFormat.RGBa, ColorType.UINT32_INT, GL_RGBA32UI, GL_RGBA_INTEGER),
        ConversionEntry(ColorFormat.RGBa, ColorType.SINT32_INT, GL_RGBA32I, GL_RGBA_INTEGER),
        ConversionEntry(ColorFormat.RGBa, ColorType.FLOAT16, GL_RGBA16F, GL_RGBA),
        ConversionEntry(ColorFormat.RGBa, ColorType.FLOAT32, GL_RGBA32F, GL_RGBA),

        ConversionEntry(ColorFormat.RGB, ColorType.UINT8_SRGB, GL_SRGB8, GL_RGB),
        ConversionEntry(ColorFormat.RGBa, ColorType.UINT8_SRGB, GL_SRGB8_ALPHA8, GL_RGBA),
        ConversionEntry(ColorFormat.RGBa, ColorType.DXT1, GL_COMPRESSED_RGBA_S3TC_DXT1_EXT, GL_RGBA),
        ConversionEntry(ColorFormat.RGBa, ColorType.DXT3, GL_COMPRESSED_RGBA_S3TC_DXT3_EXT, GL_RGBA),
        ConversionEntry(ColorFormat.RGBa, ColorType.DXT5, GL_COMPRESSED_RGBA_S3TC_DXT5_EXT, GL_RGBA),
        ConversionEntry(ColorFormat.RGB, ColorType.DXT1, GL_COMPRESSED_RGB_S3TC_DXT1_EXT, GL_RGBA),
        ConversionEntry(ColorFormat.RGBa, ColorType.DXT1_SRGB, GL_COMPRESSED_SRGB_ALPHA_S3TC_DXT1_EXT, GL_RGBA),
        ConversionEntry(ColorFormat.RGBa, ColorType.DXT3_SRGB, GL_COMPRESSED_SRGB_ALPHA_S3TC_DXT3_EXT, GL_RGBA),
        ConversionEntry(ColorFormat.RGBa, ColorType.DXT5_SRGB, GL_COMPRESSED_SRGB_ALPHA_S3TC_DXT5_EXT, GL_RGBA),
        ConversionEntry(ColorFormat.RGB, ColorType.DXT1_SRGB, GL_COMPRESSED_SRGB_S3TC_DXT1_EXT, GL_RGBA),
        ConversionEntry(ColorFormat.RGBa, ColorType.BPTC_UNORM, GL_COMPRESSED_RGBA_BPTC_UNORM_ARB, GL_RGBA),
        ConversionEntry(ColorFormat.RGBa, ColorType.BPTC_UNORM_SRGB, GL_COMPRESSED_SRGB_ALPHA_BPTC_UNORM_ARB, GL_RGBA),
        ConversionEntry(ColorFormat.RGB, ColorType.BPTC_FLOAT, GL_COMPRESSED_RGB_BPTC_SIGNED_FLOAT_ARB, GL_RGBA),
        ConversionEntry(ColorFormat.RGB, ColorType.BPTC_UFLOAT, GL_COMPRESSED_RGB_BPTC_UNSIGNED_FLOAT_ARB, GL_RGBA)
    )

/** the pairs of internal format and format by the ordinals of format and type, null when there is no conversion */
private val internalFormats: Array<Array<Pair<Int, Int>?>> =
    Array(ColorFormat.entries.size) { format ->
        Array(ColorType.entries.size) { type ->
            conversionEntries.firstOrNull { it.format.ordinal == format && it.type.ordinal == type }
                ?.let { Pair(it.glFormat, it.glType) }
        }
    }

/**
 * The GL internal format and format of [format] and [type]
 */
internal fun internalFormat(format: ColorFormat, type: ColorType): Pair<Int, Int> =
    internalFormats[format.ordinal][type.ordinal] ?: throw Exception("no conversion entry for $format/$type")

@Suppress("MemberVisibilityCanBePrivate")
class ColorBufferGL3(
    val resourceId: Long,
    val target: Int,
    val texture: Int,
    override val width: Int,
    override val height: Int,
    override val contentScale: Double,
    override val format: ColorFormat,
    override val type: ColorType,
    override val levels: Int,
    override val multisample: BufferMultisample,
    override val session: Session?
) : ColorBuffer() {

    override fun close() {
        destroy()
    }


    internal var destroyed = false
    override var flipV: Boolean = false

    internal fun glFormat(): Int {
        return internalFormat(format, type).first
    }

    companion object {
        /** the filter that draws copies, recreated when the driver, and with it the application, changes */
        private var copyRectangleFilter: Filter? = null
        private var copyRectangleFilterDriver: Driver? = null

        fun create(
            width: Int,
            height: Int,
            contentScale: Double = 1.0,
            format: ColorFormat = ColorFormat.RGBa,
            type: ColorType = ColorType.FLOAT32,
            multisample: BufferMultisample,
            levels: Int,
            session: Session?
        ): ColorBufferGL3 {
            if (type.compressed && multisample is SampleCount) {
                error("cannot create ColorBuffer that is both compressed and multi-sampled")
            }

            val (internalFormat, internalType) = internalFormat(format, type)
            if (width <= 0 || height <= 0) {
                throw Exception("cannot create ColorBuffer with dimensions: ${width}x$height")
            }
            checkGLErrors()

            val storageMode = when {
                Driver.capabilities.textureStorage && multisample == Disabled -> TextureStorageModeGL.STORAGE
                Driver.capabilities.textureMultisampleStorage && multisample is SampleCount -> TextureStorageModeGL.STORAGE
                else -> TextureStorageModeGL.IMAGE
            }

            val texture = glGenTextures()
            checkGLErrors()

            glActiveTexture(GL_TEXTURE0)

            val target = when (multisample) {
                Disabled -> GL_TEXTURE_2D
                is SampleCount -> GL_TEXTURE_2D_MULTISAMPLE
            }


            val current = when (multisample) {
                Disabled -> glGetInteger(GL_TEXTURE_BINDING_2D)
                is SampleCount -> glGetInteger(GL_TEXTURE_BINDING_2D_MULTISAMPLE)
            }
            glBindTexture(target, texture)

            checkGLErrors()

            val nullBB: ByteBuffer? = null

            if (levels > 1) {
                glTexParameteri(target, GL_TEXTURE_MAX_LEVEL, levels - 1)
            }

            when (storageMode) {
                TextureStorageModeGL.IMAGE -> {
                    for (level in 0 until levels) {
                        val pixelDimensions = dimensionsInPixels(width, height, contentScale, level)
                        when (multisample) {
                            Disabled -> if (!type.compressed) {
                                glTexImage2D(
                                    target,
                                    level,
                                    internalFormat,
                                    pixelDimensions.x,
                                    pixelDimensions.y,
                                    0,
                                    internalType,
                                    type.glType(),
                                    nullBB
                                )
                            } else {
                                glTexImage2D(
                                    target,
                                    level,
                                    internalFormat,
                                    pixelDimensions.x,
                                    pixelDimensions.y,
                                    0,
                                    internalType,
                                    GL_UNSIGNED_BYTE,
                                    nullBB
                                )
                            }

                            is SampleCount -> glTexImage2DMultisample(
                                target,
                                multisample.sampleCount,
                                internalFormat,
                                pixelDimensions.x,
                                pixelDimensions.y,
                                true
                            )
                        }
                    }
                }

                TextureStorageModeGL.STORAGE -> {
                    val pixelDimensions = dimensionsInPixels(width, height, contentScale, 0)
                    when (multisample) {
                        Disabled ->
                            glTexStorage2D(target, levels, internalFormat, pixelDimensions.x, pixelDimensions.y)

                        is SampleCount -> glTexStorage2DMultisample(
                            target,
                            multisample.sampleCount.coerceAtMost(glGetInteger(GL_MAX_COLOR_TEXTURE_SAMPLES)),
                            internalFormat,
                            pixelDimensions.x,
                            pixelDimensions.y,
                            true
                        )
                    }
                }
            }
            checkGLErrors {
                logger.error { "Texture creation failed. width: $width, height: $height, contentScale: $contentScale, format: $format, type: $type, multisample: $multisample" }
                when (it) {
                    GL_INVALID_OPERATION -> """format is GL_DEPTH_COMPONENT (${format.glFormat() == GL_DEPTH_COMPONENT}) and internalFormat is not GL_DEPTH_COMPONENT, GL_DEPTH_COMPONENT16, GL_DEPTH_COMPONENT24, or GL_DEPTH_COMPONENT32F"""
                    GL_INVALID_FRAMEBUFFER_OPERATION -> "buh?"
                    else -> null
                }
            }


            if (multisample == Disabled) {
                glTexParameteri(target, GL_TEXTURE_MIN_FILTER, GL_LINEAR)
                glTexParameteri(target, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
                glTexParameteri(target, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
                glTexParameteri(target, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
                checkGLErrors()
            }

            glBindTexture(target, current)
            checkGLErrors { "failed to bind texture to current" }
            return ColorBufferGL3(
                DriverGL3.generateResourceId(),
                target,
                texture,
                width,
                height,
                contentScale,
                format,
                type,
                levels,
                multisample,
                session
            )
        }
    }

    /**
     * Runs [f] with this color buffer bound to texture unit 0. It stays bound there, the texture bindings that
     * [DriverGL3] keeps track of are updated, so the binding is not queried and restored.
     */
    inline fun <T> bound(f: ColorBufferGL3.() -> T): T {
        bindToUnit0()
        return this.f()
    }

    @PublishedApi
    internal fun bindToUnit0() {
        checkDestroyed()
        glActiveTexture(GL_TEXTURE0)
        debugGLErrors()
        glBindTexture(target, texture)
        debugGLErrors()
        (Driver.instance as DriverGL3).contextState().cachedTextureBindings[0] = resourceId
    }

    fun destroyShadow() {
        realShadow = null
    }

    override fun generateMipmaps() {
        if (levels == 1) {
            return
        }

        if (Driver.glType == DriverTypeGL.GLES) {
            if (format.componentCount == 3) {
                return
            }
        }
        val useGenerateTextureMipmap =
            Driver.glType == DriverTypeGL.GL && Driver.glVersion >= DriverVersionGL.GL_VERSION_4_5

        checkDestroyed()
        if (multisample == Disabled) {
            if (useGenerateTextureMipmap) {
                glGenerateTextureMipmap(texture)
            } else {
                bound {
                    glGenerateMipmap(target)
                    debugGLErrors {
                        "failed to generate mipmap for $this"
                    }
                }
            }
        } else {
            throw IllegalArgumentException("generating Mipmaps for multisample targets is not possible")
        }
    }

    override fun copyTo(target: ColorBuffer, fromLevel: Int, toLevel: Int, filter: MagnifyingFilter) {
        val sourceWidth = effectiveWidth / (1 shl fromLevel)
        val sourceHeight = effectiveHeight / (1 shl fromLevel)
        val targetWidth = target.effectiveWidth / (1 shl toLevel)
        val targetHeight = target.effectiveHeight / (1 shl toLevel)

        // the overlapping region, anchored at the texture origin (the bottom-left corner) as copies always were
        val (sourceRectangle, targetRectangle) = defaultCopyRectangles(
            IntRectangle(0, 0, sourceWidth, sourceHeight), IntRectangle(0, 0, targetWidth, targetHeight)
        )
        copyTo(target, fromLevel, toLevel, sourceRectangle, targetRectangle, filter)
    }

    override fun copyTo(
        target: ColorBuffer,
        fromLevel: Int,
        toLevel: Int,
        sourceRectangle: IntRectangle,
        targetRectangle: IntRectangle,
        filter: MagnifyingFilter
    ) {
        checkDestroyed()
        target as ColorBufferGL3

        if (Driver.glType == DriverTypeGL.GLES) {
            require(target.format.componentCount != 3) {
                "Cannot copy to ColorBuffer with RGB format in GLES mode."
            }
        }

        val sourceLevel = IntRectangle(0, 0, effectiveWidth / (1 shl fromLevel), effectiveHeight / (1 shl fromLevel))
        val targetLevel = IntRectangle(0, 0, target.effectiveWidth / (1 shl toLevel), target.effectiveHeight / (1 shl toLevel))

        if (target.type.compressed) {
            require(sourceRectangle == sourceLevel && targetRectangle == sourceLevel && sourceLevel == targetLevel) {
                "only complete copies into compressed color buffers are supported: $this -> $target"
            }
            copyTexSubImage(target, fromLevel, toLevel, sourceRectangle, targetRectangle)
            return
        }

        val scaled = sourceRectangle.width != targetRectangle.width || sourceRectangle.height != targetRectangle.height
        val sameFormat = type == target.type && format == target.format

        if (!scaled) {
            val (clippedSource, clippedTarget) =
                clipCopyRectangles(sourceRectangle, targetRectangle, sourceLevel, targetLevel) ?: return
            if (clippedSource != sourceRectangle || clippedTarget != targetRectangle) {
                return copyTo(target, fromLevel, toLevel, clippedSource, clippedTarget, filter)
            }
        }

        when {
            !scaled && sameFormat && multisample == Disabled && target.multisample == Disabled ->
                copyTexSubImage(target, fromLevel, toLevel, sourceRectangle, targetRectangle)

            !scaled && canBlit(target, sourceRectangle, targetRectangle) ->
                blit(target, fromLevel, toLevel, sourceRectangle, targetRectangle)

            // scaled copies are drawn, glBlitFramebuffer does not honor GL_NEAREST for all drivers
            else -> drawCopy(target, fromLevel, toLevel, sourceRectangle, targetRectangle, filter)
        }
    }

    /**
     * Can glBlitFramebuffer copy from [sourceRectangle] of this color buffer to [targetRectangle] of [target], without
     * scaling?
     */
    private fun canBlit(target: ColorBufferGL3, sourceRectangle: IntRectangle, targetRectangle: IntRectangle): Boolean {
        val sourceMultisampled = multisample != Disabled
        val targetMultisampled = target.multisample != Disabled

        // sRGB encoding is not converted consistently by blits
        if (type.isSRGB != target.type.isSRGB) return false
        if (type.colorSampling != target.type.colorSampling) return false
        if (sourceMultisampled && targetMultisampled && multisample != target.multisample) return false

        if (Driver.glType == DriverTypeGL.GLES) {
            // GLES 3 blits do not convert between fixed and floating point formats, can not write to multisampled
            // buffers and only resolve between identical formats and rectangles
            if (type.isFloat != target.type.isFloat || format.componentCount == 3) return false
            if (targetMultisampled) return false
            if (sourceMultisampled && (type != target.type || format != target.format || sourceRectangle != targetRectangle)) return false
        }
        return true
    }

    /**
     * Copies without scaling between single sampled color buffers of the same format and type using
     * glCopyTexSubImage2D
     */
    private fun copyTexSubImage(
        target: ColorBufferGL3,
        fromLevel: Int,
        toLevel: Int,
        sourceRectangle: IntRectangle,
        targetRectangle: IntRectangle
    ) {
        val fromDiv = 1 shl fromLevel
        val toDiv = 1 shl toLevel
        val state = (Driver.instance as DriverGL3).contextState()
        attachToCopyFramebuffer(state, GL_READ_FRAMEBUFFER, this, fromLevel)

        // color buffers are stored bottom-up, the rectangles are top-down
        val sourceHeight = effectiveHeight / fromDiv
        val targetHeight = target.effectiveHeight / toDiv
        target.bound {
            glCopyTexSubImage2D(
                target.target,
                toLevel,
                targetRectangle.x,
                targetHeight - targetRectangle.y - targetRectangle.height,
                sourceRectangle.x,
                sourceHeight - sourceRectangle.y - sourceRectangle.height,
                sourceRectangle.width,
                sourceRectangle.height
            )
            debugGLErrors {
                when (it) {
                    GL_INVALID_VALUE -> "invalid copy from $sourceRectangle of level $fromLevel to $targetRectangle of level $toLevel"
                    else -> null
                }
            }
        }
        detachFromCopyFramebuffer(GL_READ_FRAMEBUFFER, this)
        restoreFramebuffer()
    }

    /**
     * Copies without scaling using glBlitFramebuffer, which converts between formats and resolves multisampled
     * color buffers
     */
    private fun blit(
        target: ColorBufferGL3,
        fromLevel: Int,
        toLevel: Int,
        sourceRectangle: IntRectangle,
        targetRectangle: IntRectangle
    ) {
        val fromDiv = 1 shl fromLevel
        val toDiv = 1 shl toLevel
        val state = (Driver.instance as DriverGL3).contextState()
        attachToCopyFramebuffer(state, GL_READ_FRAMEBUFFER, this, fromLevel)
        attachToCopyFramebuffer(state, GL_DRAW_FRAMEBUFFER, target, toLevel)

        // color buffers are stored bottom-up, the rectangles are top-down
        val sourceHeight = effectiveHeight / fromDiv
        val targetHeight = target.effectiveHeight / toDiv
        // blits are scissored, the scissor of the last draw style must not cut the copy
        (Driver.instance as DriverGL3).withoutScissor {
            glBlitFramebuffer(
                sourceRectangle.x,
                sourceHeight - sourceRectangle.y,
                sourceRectangle.x + sourceRectangle.width,
                sourceHeight - sourceRectangle.y - sourceRectangle.height,
                targetRectangle.x,
                targetHeight - targetRectangle.y,
                targetRectangle.x + targetRectangle.width,
                targetHeight - targetRectangle.y - targetRectangle.height,
                GL_COLOR_BUFFER_BIT,
                GL_NEAREST
            )
        }
        debugGLErrors {
            logger.error {
                """failed to copy ${this@ColorBufferGL3} to $target, source rect: $sourceRectangle, target rect: $targetRectangle"""
            }
            null
        }
        detachFromCopyFramebuffer(GL_READ_FRAMEBUFFER, this)
        detachFromCopyFramebuffer(GL_DRAW_FRAMEBUFFER, target)
        restoreFramebuffer()
    }

    /**
     * Binds the framebuffer of the context that copies read from ([GL_READ_FRAMEBUFFER]) or write to
     * ([GL_DRAW_FRAMEBUFFER]) to [binding] and attaches [level] of [buffer] to it. The framebuffers are made once per
     * context instead of a render target per copy.
     */
    private fun attachToCopyFramebuffer(state: ContextState, binding: Int, buffer: ColorBufferGL3, level: Int) {
        val read = binding == GL_READ_FRAMEBUFFER
        var framebuffer = if (read) state.copyReadFramebuffer else state.copyDrawFramebuffer
        val created = framebuffer == 0
        if (created) {
            framebuffer = glGenFramebuffers()
            if (read) state.copyReadFramebuffer = framebuffer else state.copyDrawFramebuffer = framebuffer
        }
        glBindFramebuffer(binding, framebuffer)
        glFramebufferTexture2D(binding, GL_COLOR_ATTACHMENT0, buffer.target, buffer.texture, level)
        if (created) {
            if (read) {
                glReadBuffer(GL_COLOR_ATTACHMENT0)
            } else {
                glDrawBuffers(intArrayOf(GL_COLOR_ATTACHMENT0))
            }
        }
        debugGLErrors()
    }

    /** detaches [buffer] from the copy framebuffer bound to [binding], it would keep a deleted texture alive */
    private fun detachFromCopyFramebuffer(binding: Int, buffer: ColorBufferGL3) {
        glFramebufferTexture2D(binding, GL_COLOR_ATTACHMENT0, buffer.target, 0, 0)
        debugGLErrors()
    }

    /** binds the framebuffer of the active render target again after a copy */
    private fun restoreFramebuffer() {
        glBindFramebuffer(GL_FRAMEBUFFER, RenderTargetGL3.activeRenderTarget.framebuffer)
        debugGLErrors()
    }

    /**
     * Copies by drawing the source rectangle into the target rectangle, which handles scaling with [filter],
     * conversions between sRGB and linear, fixed and floating point formats, and multisampled targets
     */
    private fun drawCopy(
        target: ColorBufferGL3,
        fromLevel: Int,
        toLevel: Int,
        sourceRectangle: IntRectangle,
        targetRectangle: IntRectangle,
        filter: MagnifyingFilter
    ) {
        require(type.colorSampling == ColorSampling.NORMALIZED && target.type.colorSampling == ColorSampling.NORMALIZED) {
            "integer color buffers can only be copied to color buffers of the same format and type, without scaling: $this -> $target"
        }

        if (multisample != Disabled) {
            // multisampled color buffers can not be sampled, resolve them first
            val resolved = colorBuffer(width, height, contentScale, format, type, Disabled, 1) as ColorBufferGL3
            copyTo(resolved)
            resolved.drawCopy(target, 0, toLevel, sourceRectangle, targetRectangle, filter)
            resolved.destroy()
            return
        }

        val toDiv = 1 shl toLevel
        val writeTarget = renderTarget(
            target.width / toDiv,
            target.height / toDiv,
            target.contentScale,
            multisample = target.multisample
        ) {
            colorBuffer(target, toLevel)
        }
        writeTarget.setBlendMode(0, BlendMode.REPLACE)

        val previousMin = filterMin
        val previousMag = filterMag
        this.filter(
            when (filter) {
                MagnifyingFilter.NEAREST -> if (levels > 1) MinifyingFilter.NEAREST_MIPMAP_NEAREST else MinifyingFilter.NEAREST
                MagnifyingFilter.LINEAR -> if (levels > 1) MinifyingFilter.LINEAR_MIPMAP_NEAREST else MinifyingFilter.LINEAR
            },
            filter
        )

        val copy = copyRectangleFilter.takeIf { copyRectangleFilterDriver === Driver.instance }
            ?: Filter(filterShaderFromCode(copyRectangleShader, "copy-rectangle")).apply {
                untrack()
                copyRectangleFilter = this
                copyRectangleFilterDriver = Driver.instance
            }
        val fromDiv = 1 shl fromLevel
        copy.parameters["sourceRectangle"] = Vector4(
            sourceRectangle.x.toDouble(), sourceRectangle.y.toDouble(),
            sourceRectangle.width.toDouble(), sourceRectangle.height.toDouble()
        )
        copy.parameters["targetRectangle"] = Vector4(
            targetRectangle.x.toDouble(), targetRectangle.y.toDouble(),
            targetRectangle.width.toDouble(), targetRectangle.height.toDouble()
        )
        copy.parameters["sourceLevelSize"] =
            Vector2((effectiveWidth / fromDiv).toDouble(), (effectiveHeight / fromDiv).toDouble())
        copy.parameters["targetLevelSize"] =
            Vector2((target.effectiveWidth / toDiv).toDouble(), (target.effectiveHeight / toDiv).toDouble())
        copy.parameters["sourceLevel"] = fromLevel.toDouble()
        copy.apply(arrayOf(this), writeTarget)

        this.filter(previousMin, previousMag)
        writeTarget.detachColorAttachments()
        writeTarget.destroy()
    }

    override fun copyTo(target: ArrayTexture, layer: Int, fromLevel: Int, toLevel: Int) {
        debugGLErrors {
            "leaking error"
        }
        require(fromLevel < this.levels) { """requested to copy from mipmap level $fromLevel, but source color buffer has $levels mipmap levels.""" }
        require(toLevel < target.levels) { """requested to copy to mipmap level $toLevel, but target array texture only has $levels mipmap levels.""" }

        val useCopyFilter = Driver.glType == DriverTypeGL.GLES && (

                type.isFloat != target.type.isFloat
                )

        if (useCopyFilter) {
            require(
                this.effectiveWidth == target.width && this.effectiveHeight == target.height
            )

            val rt = renderTarget(target.width, target.height, 1.0) {
                arrayTexture(target, layer)
            }
            copy.apply(arrayOf(this), rt)
            rt.destroy()
            return
        }


        if (!type.compressed) {
            checkDestroyed()
            val fromDiv = 1 shl fromLevel
            val toDiv = 1 shl toLevel
            val readTarget = renderTarget(width / fromDiv, height / fromDiv, contentScale) {
                colorBuffer(this@ColorBufferGL3, fromLevel)
            } as RenderTargetGL3
            debugGLErrors()

            target as ArrayTextureGL3
            readTarget.bind()
            glReadBuffer(GL_COLOR_ATTACHMENT0)
            debugGLErrors()

            target.bound {
                glCopyTexSubImage3D(
                    target.target,
                    toLevel,
                    0,
                    0,
                    layer,
                    0,
                    0,
                    target.width / toDiv,
                    target.height / toDiv
                )
                debugGLErrors {
                    when (it) {
                        GL_INVALID_FRAMEBUFFER_OPERATION -> "the object bound to GL_READ_FRAMEBUFFER_BINDING is not framebuffer complete."
                        else -> null
                    }
                }
            }
            readTarget.unbind()

            readTarget.detachColorAttachments()
            readTarget.destroy()
        } else {
            if (type == target.type && format == target.format) {
                if (Driver.glVersion >= DriverVersionGL.GL_VERSION_4_3) {
                    val tgl = target as ArrayTextureGL3
                    val fromDiv = 1 shl fromLevel
                    glCopyImageSubData(
                        texture,
                        this.target,
                        fromLevel,
                        0,
                        0,
                        0,
                        tgl.texture,
                        tgl.target,
                        toLevel,
                        0,
                        0,
                        layer,
                        effectiveWidth / fromDiv,
                        effectiveHeight / fromDiv,
                        1
                    )
                    debugGLErrors()
                } else {
                    val copyBuffer = MemoryUtil.memAlloc(bufferSize(fromLevel).toInt())
                    try {
                        read(copyBuffer, level = fromLevel)
                        copyBuffer.rewind()
                        target.write(layer = layer, copyBuffer, level = toLevel)
                        copyBuffer.rewind()
                    } finally {
                        MemoryUtil.memFree(copyBuffer)
                    }
                }
            } else {
                error("can't copy from compressed source ${format}/${type} to compressed target ${target.format}/${target.type}")
            }
        }
    }

    override fun fill(color: ColorRGBa, level: Int) {
        checkDestroyed()
        require(level < levels)
        @Suppress("SpellCheckingInspection") val lwidth = (width / 2.0.pow(level.toDouble())).toInt()
        @Suppress("SpellCheckingInspection") val lheight = (height / 2.0.pow(level.toDouble())).toInt()
        @Suppress("SpellCheckingInspection") val lcolor = color.toLinear()

        val floatColorData = floatArrayOf(
            lcolor.r.toFloat(),
            lcolor.g.toFloat(),
            lcolor.b.toFloat(),
            lcolor.alpha.toFloat()
        )
        when {
            (Driver.glVersion < DriverVersionGL.GL_VERSION_4_4 || Driver.glType == DriverTypeGL.GLES) -> {

                val pixelDimensions = this.dimensionsInPixels(level)
                val writeTarget = renderTarget(pixelDimensions.x, pixelDimensions.y, 1.0) {
                    colorBuffer(this@ColorBufferGL3, level)
                } as RenderTargetGL3

                writeTarget.bind()
                glClearBufferfv(GL_COLOR, 0, floatColorData)
                debugGLErrors()
                writeTarget.unbind()

                writeTarget.detachColorAttachments()
                writeTarget.destroy()
            }

            else -> {
                glClearTexImage(
                    texture,
                    level,
                    ColorFormat.RGBa.glFormat(),
                    ColorType.FLOAT32.glType(),
                    floatColorData
                )
                debugGLErrors()
            }
        }
    }

    // the texture parameters last set or read, null until they are known, so that setting them again does not bind
    // the texture and reading them does not query it
    private var knownWrapU: WrapMode? = null
    private var knownWrapV: WrapMode? = null
    private var knownFilterMin: MinifyingFilter? = null
    private var knownFilterMag: MagnifyingFilter? = null

    override var wrapU: WrapMode
        get() = knownWrapU ?: bound {
            val wrap = glGetTexParameteri(target, GL_TEXTURE_WRAP_S)
            WrapMode.entries.first { it.glWrap() == wrap }
        }.also { knownWrapU = it }
        set(value) {
            if (knownWrapU != value) {
                bound {
                    glTexParameteri(target, GL_TEXTURE_WRAP_S, value.glWrap())
                }
                knownWrapU = value
            }
        }

    override var wrapV: WrapMode
        get() = knownWrapV ?: bound {
            val wrap = glGetTexParameteri(target, GL_TEXTURE_WRAP_T)
            WrapMode.entries.first { it.glWrap() == wrap }
        }.also { knownWrapV = it }
        set(value) {
            if (knownWrapV != value) {
                bound {
                    glTexParameteri(target, GL_TEXTURE_WRAP_T, value.glWrap())
                }
                knownWrapV = value
            }
        }

    override var filterMin: MinifyingFilter
        get() = knownFilterMin ?: bound {
            val filter = glGetTexParameteri(target, GL_TEXTURE_MIN_FILTER)
            MinifyingFilter.entries.first { it.toGLFilter() == filter }
        }.also { knownFilterMin = it }
        set(value) {
            if (knownFilterMin != value) {
                bound {
                    glTexParameteri(target, GL_TEXTURE_MIN_FILTER, value.toGLFilter())
                }
                knownFilterMin = value
            }
        }

    override var filterMag: MagnifyingFilter
        get() = knownFilterMag ?: bound {
            val filter = glGetTexParameteri(target, GL_TEXTURE_MAG_FILTER)
            MagnifyingFilter.entries.first { it.toGLFilter() == filter }
        }.also { knownFilterMag = it }
        set(value) {
            if (knownFilterMag != value) {
                bound {
                    glTexParameteri(target, GL_TEXTURE_MAG_FILTER, value.toGLFilter())
                }
                knownFilterMag = value
            }
        }

    override var anisotropy: Double
        get() {
            return bound {
                glGetTexParameterf(target, GL_TEXTURE_MAX_ANISOTROPY_EXT).toDouble()
            }
        }
        set(value) {
            bound {
                glTexParameterf(target, GL_TEXTURE_MAX_ANISOTROPY_EXT, value.toFloat())
            }
        }

    override val shadow: ColorBufferShadow
        get() {
            if (multisample == Disabled) {
                if (realShadow == null) {
                    realShadow = ColorBufferShadowGL3(this)
                }
                return realShadow!!
            } else {
                throw IllegalArgumentException("multisample targets cannot be shadowed")
            }
        }

    override fun filter(filterMin: MinifyingFilter, filterMag: MagnifyingFilter) {
        this.filterMin = filterMin
        this.filterMag = filterMag
    }

    var realShadow: ColorBufferShadow? = null

    override fun writeBuffer(
        sourceBuffer: ByteBuffer,
        sourceFormat: ColorFormat,
        sourceType: ColorType,
        level: Int,
        x: Int,
        y: Int,
        width: Int,
        height: Int
    ) {

        require(sourceBuffer.remaining() > 0) {
            "sourceBuffer $sourceBuffer has no remaining data"
        }

        checkDestroyed()
        if (!sourceBuffer.isDirect) {
            throw IllegalArgumentException("buffer is not a direct buffer.")
        }
        if (!sourceType.compressed) {
            val bytesNeeded =
                sourceFormat.componentCount * sourceType.componentSize * width * height
            require(bytesNeeded <= sourceBuffer.remaining()) {
                "write requires $bytesNeeded bytes, buffer only has ${sourceBuffer.remaining()} bytes left, buffer capacity is ${sourceBuffer.capacity()}"
            }
        }

        if (multisample == Disabled) {
            bound {
                debugGLErrors()
                logger.traceIfEnabled {
                    "Writing to color buffer in: $format ${format.glFormat()}, $type ${type.glType()}"
                }
                sourceBuffer.order(ByteOrder.nativeOrder())
                val unpackAlignment = glGetInteger(GL_UNPACK_ALIGNMENT)
                glPixelStorei(GL_UNPACK_ALIGNMENT, 1)

                if (sourceType.compressed) {
                    glCompressedTexSubImage2D(
                        target,
                        level,
                        x,
                        y,
                        width,
                        height,
                        compressedType(sourceFormat, sourceType),
                        sourceBuffer
                    )
                    debugGLErrors {
                        when (it) {
                            GL_INVALID_VALUE -> "data size mismatch? ${sourceBuffer.remaining()}"
                            else -> null
                        }
                    }
                } else {
                    val internalType = internalFormat(sourceFormat, sourceType).second
                    glTexSubImage2D(
                        target,
                        level,
                        x,
                        y,
                        width,
                        height,
                        internalType,
                        sourceType.glType(),
                        sourceBuffer
                    )
                    debugGLErrors()
                }
                glPixelStorei(GL_UNPACK_ALIGNMENT, unpackAlignment)
                debugGLErrors()
            }
        } else {
            throw IllegalArgumentException("multisample targets cannot be written to")
        }
    }

    override fun write(
        sourceBuffer: MPPBuffer,
        sourceFormat: ColorFormat,
        sourceType: ColorType,
        x: Int,
        y: Int,
        width: Int,
        height: Int,
        level: Int
    ) {
        writeBuffer(
            sourceBuffer.byteBuffer,
            sourceFormat,
            sourceType,
            level = level,
            x,
            y,
            width,
            height,
        )
    }


    override fun read(targetBuffer: ByteBuffer, targetFormat: ColorFormat, targetType: ColorType, level: Int) {
        debugGLErrors()
        checkDestroyed()
        if (!targetBuffer.isDirect) {
            throw IllegalArgumentException("buffer is not a direct buffer.")
        }
        require(multisample == Disabled) { "can not read from multi-sampled color buffers" }
        if (!targetType.compressed) {
            // pixels are written from the start of the buffer, a buffer that is too small would be overrun
            val levelWidth = max(1, effectiveWidth shr level)
            val levelHeight = max(1, effectiveHeight shr level)
            val requiredBytes = levelWidth * levelHeight * targetFormat.componentCount * targetType.componentSize
            require(targetBuffer.capacity() >= requiredBytes) {
                "buffer of ${targetBuffer.capacity()} bytes is too small for level $level of the color buffer, reading ${levelWidth}x${levelHeight} pixels as $targetFormat/$targetType needs $requiredBytes bytes"
            }
        }
        when (Driver.glType) {
            DriverTypeGL.GL -> {

                bound {
                    logger.traceIfEnabled {
                        "Reading from color buffer in: $format ${format.glFormat()}, $type ${type.glType()} "
                    }
                    debugGLErrors()
                    // the alignment is restored afterwards, it is read before it is set
                    val packAlignment = glGetInteger(GL_PACK_ALIGNMENT)
                    glPixelStorei(GL_PACK_ALIGNMENT, 1)
                    debugGLErrors()
                    targetBuffer.order(ByteOrder.nativeOrder())
                    (targetBuffer as Buffer).rewind()
                    if (!targetType.compressed) {
                        val internalType = internalFormat(targetFormat, targetType).second
                        glGetTexImage(target, level, internalType, targetType.glType(), targetBuffer)
                    } else {
                        require(targetType == type && targetFormat == format) {
                            "source format/type (${format}/${type}) and target format/type ${targetFormat}/${targetType}) must match"
                        }
                        glGetCompressedTexImage(target, level, targetBuffer)
                    }
                    debugGLErrors()
                    (targetBuffer as Buffer).rewind()
                    glPixelStorei(GL_PACK_ALIGNMENT, packAlignment)
                    debugGLErrors()
                }
            }

            DriverTypeGL.GLES -> {
                require(targetFormat.componentCount != 3) {
                    "Reading from ColorBuffers with 3-component format (=$format/$type) is not supported in GLES. "
                }
                val fb = glGenFramebuffers()
                checkGLErrors()
                val currentFB = glGetInteger(GL_FRAMEBUFFER_BINDING)
                debugGLErrors()
                glBindFramebuffer(GL_FRAMEBUFFER, fb)
                debugGLErrors()
                glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, target, texture, level)
                debugGLErrors()
                val status = glCheckFramebufferStatus(GL_FRAMEBUFFER)
                require(status == GL_FRAMEBUFFER_COMPLETE) {
                    when (status) {
                        GL_FRAMEBUFFER_UNDEFINED -> "target is the default framebuffer, but the default framebuffer does not exist."
                        GL_FRAMEBUFFER_INCOMPLETE_ATTACHMENT -> "any of the framebuffer attachment points are framebuffer incomplete."
                        GL_FRAMEBUFFER_INCOMPLETE_MISSING_ATTACHMENT -> "the framebuffer does not have at least one image attached to it."
                        GL_FRAMEBUFFER_UNSUPPORTED -> "depth and stencil attachments, if present, are not the same renderbuffer, or if the combination of internal formats of the attached images violates an implementation-dependent set of restrictions."
                        GL_FRAMEBUFFER_INCOMPLETE_MULTISAMPLE -> "he value of GL_RENDERBUFFER_SAMPLES is not the same for all attached renderbuffers or, if the attached images are a mix of renderbuffers and textures, the value of GL_RENDERBUFFER_SAMPLES is not zero."
                        else -> "unknown error $status"
                    }
                }
                glPixelStorei(GL_PACK_ALIGNMENT, 1)
                debugGLErrors()
                glReadBuffer(GL_COLOR_ATTACHMENT0)
                debugGLErrors()

                val levelWidth = max(1, effectiveWidth shr level)
                val levelHeight = max(1, effectiveHeight shr level)
                val readFormat = internalFormat(targetFormat, targetType).second
                val readType = targetType.glType()

                // GLES only reads RGBA in one type for each kind of color buffer, and in one format and type that
                // the implementation chooses
                val guaranteed = when (type.colorSampling) {
                    ColorSampling.UNSIGNED_INTEGER -> Pair(GL_RGBA_INTEGER, GL_UNSIGNED_INT)
                    ColorSampling.SIGNED_INTEGER -> Pair(GL_RGBA_INTEGER, GL_INT)
                    else -> if (type.isFloat) Pair(GL_RGBA, GL_FLOAT) else Pair(GL_RGBA, GL_UNSIGNED_BYTE)
                }
                val implementation = Pair(
                    glGetInteger(GL_IMPLEMENTATION_COLOR_READ_FORMAT),
                    glGetInteger(GL_IMPLEMENTATION_COLOR_READ_TYPE)
                )
                val requested = Pair(readFormat, readType)

                targetBuffer.order(ByteOrder.nativeOrder())
                (targetBuffer as Buffer).rewind()
                if (requested == guaranteed || requested == implementation) {
                    glReadPixels(0, 0, levelWidth, levelHeight, readFormat, readType, targetBuffer)
                } else {
                    require(type.colorSampling == ColorSampling.NORMALIZED) {
                        "reading $format/$type color buffers as $targetFormat/$targetType is not supported in GLES"
                    }
                    // read RGBA in the guaranteed type and convert it to the target format and type
                    val sourceType = if (type.isFloat) ColorType.FLOAT32 else ColorType.UINT8
                    val pixels = levelWidth * levelHeight
                    val source = ByteBuffer.allocateDirect(pixels * 4 * sourceType.componentSize)
                        .order(ByteOrder.nativeOrder())
                    glReadPixels(0, 0, levelWidth, levelHeight, guaranteed.first, guaranteed.second, source)
                    convertRGBAPixels(source, sourceType, targetBuffer, targetFormat, targetType, pixels)
                }
                (targetBuffer as Buffer).rewind()
                debugGLErrors()
                glDeleteFramebuffers(fb)
                debugGLErrors()
                glBindFramebuffer(GL_FRAMEBUFFER, currentFB)
                debugGLErrors()
            }
        }
    }

    fun toImageData(): ImageData {
        val buffer = MemoryUtil.memAlloc(effectiveWidth * effectiveHeight * format.componentCount * type.componentSize)
        read(buffer)

        return ImageDriver.instance.createImageData(
            effectiveWidth, effectiveHeight, format, type, flipV, MPPBuffer(buffer)
        )
    }

    override fun saveToFile(file: File, imageFileFormat: ImageFileFormat, async: Boolean) {
        checkDestroyed()
        require(multisample == Disabled)
        Driver.instance.finish()
        toImageData().use { data ->
            ImageDriver.instance.saveImage(data, file.absolutePath, imageFileFormat)
        }
    }

    override fun saveToFile(file: File, async: Boolean, configuration: ImageSaveConfiguration) {
        checkDestroyed()
        require(multisample == Disabled)
        Driver.instance.finish()
        toImageData().use { data ->
            ImageDriver.instance.saveImage(data, file.absolutePath, configuration)
        }
    }

    override fun toDataUrl(imageFileFormat: ImageFileFormat): String {
        checkDestroyed()
        require(multisample == Disabled)
        require(type == ColorType.UINT8 || type == ColorType.UINT8_SRGB)

        return toImageData().use { data ->
            ImageDriver.instance.imageToDataUrl(data, imageFileFormat)
        }
    }

    override fun destroy() {
        if (!destroyed) {
            checkGLErrors { "pre-existing errors before destroying colorbuffer" }
            session?.untrack(this)
            glDeleteTextures(texture)
            destroyed = true
            checkGLErrors()
        }
    }


    @PublishedApi
    internal fun checkDestroyed() {
        if (destroyed) {
            throw IllegalStateException("color buffer is destroyed")
        }
    }

    override fun toString(): String {
        return "ColorBufferGL3(target=$target, texture=$texture, width=$width, height=$height, contentScale=$contentScale, format=$format, type=$type, levels=$levels, multisample=$multisample)"
    }
}

internal fun MinifyingFilter.toGLFilter(): Int {
    return when (this) {
        MinifyingFilter.NEAREST -> GL_NEAREST
        MinifyingFilter.LINEAR -> GL_LINEAR
        MinifyingFilter.LINEAR_MIPMAP_LINEAR -> GL_LINEAR_MIPMAP_LINEAR
        MinifyingFilter.LINEAR_MIPMAP_NEAREST -> GL_LINEAR_MIPMAP_NEAREST
        MinifyingFilter.NEAREST_MIPMAP_LINEAR -> GL_NEAREST_MIPMAP_LINEAR
        MinifyingFilter.NEAREST_MIPMAP_NEAREST -> GL_NEAREST_MIPMAP_NEAREST
    }
}

internal fun MagnifyingFilter.toGLFilter(): Int {
    return when (this) {
        MagnifyingFilter.NEAREST -> GL_NEAREST
        MagnifyingFilter.LINEAR -> GL_LINEAR
    }
}

internal fun WrapMode.glWrap(): Int {
    return when (this) {
        WrapMode.CLAMP_TO_EDGE -> GL_CLAMP_TO_EDGE
        WrapMode.MIRRORED_REPEAT -> GL_MIRRORED_REPEAT
        WrapMode.REPEAT -> GL_REPEAT
    }
}

internal fun ColorFormat.glFormat(): Int {
    return when (this) {
        ColorFormat.R -> GL_RED
        ColorFormat.RG -> GL_RG
        ColorFormat.RGB -> GL_RGB
        ColorFormat.RGBa -> GL_RGBA
        ColorFormat.BGR -> GL_BGR
        ColorFormat.BGRa -> GL_BGRA
    }
}

internal fun ColorType.glType(): Int {
    return when (this) {
        ColorType.UINT8, ColorType.UINT8_SRGB, ColorType.UINT8_INT -> GL_UNSIGNED_BYTE
        ColorType.SINT8_INT -> GL_BYTE
        ColorType.UINT16, ColorType.UINT16_INT -> GL_UNSIGNED_SHORT
        ColorType.SINT16_INT -> GL_SHORT
        ColorType.UINT32_INT -> GL_UNSIGNED_INT
        ColorType.SINT32_INT -> GL_INT
        ColorType.FLOAT16 -> GL_HALF_FLOAT
        ColorType.FLOAT32 -> GL_FLOAT
        ColorType.DXT1, ColorType.DXT3, ColorType.DXT5,
        ColorType.DXT1_SRGB, ColorType.DXT3_SRGB, ColorType.DXT5_SRGB,
        ColorType.BPTC_UNORM_SRGB,
        ColorType.BPTC_UNORM, ColorType.BPTC_FLOAT, ColorType.BPTC_UFLOAT -> throw RuntimeException("gl type of compressed types cannot be queried")
    }
}


internal fun compressedType(format: ColorFormat, type: ColorType): Int {
    when (format) {
        ColorFormat.RGBa -> return when (type) {
            ColorType.DXT1 -> GL_COMPRESSED_RGBA_S3TC_DXT1_EXT
            ColorType.DXT3 -> GL_COMPRESSED_RGBA_S3TC_DXT3_EXT
            ColorType.DXT5 -> GL_COMPRESSED_RGBA_S3TC_DXT5_EXT
            ColorType.DXT1_SRGB -> GL_COMPRESSED_SRGB_ALPHA_S3TC_DXT1_EXT
            ColorType.DXT3_SRGB -> GL_COMPRESSED_SRGB_ALPHA_S3TC_DXT3_EXT
            ColorType.DXT5_SRGB -> GL_COMPRESSED_SRGB_ALPHA_S3TC_DXT5_EXT
            ColorType.BPTC_UNORM -> GL_COMPRESSED_RGBA_BPTC_UNORM_ARB
            ColorType.BPTC_UNORM_SRGB -> GL_COMPRESSED_SRGB_ALPHA_BPTC_UNORM_ARB
            else -> throw IllegalArgumentException()
        }

        ColorFormat.RGB -> return when (type) {
            ColorType.DXT1 -> GL_COMPRESSED_RGB_S3TC_DXT1_EXT
            ColorType.DXT1_SRGB -> GL_COMPRESSED_SRGB_S3TC_DXT1_EXT
            else -> throw IllegalArgumentException()
        }

        else -> throw IllegalArgumentException()
    }
}