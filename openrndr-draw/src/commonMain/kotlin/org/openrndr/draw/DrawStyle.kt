package org.openrndr.draw

import org.openrndr.color.ColorRGBa
import org.openrndr.internal.Driver
import org.openrndr.math.Matrix55
import org.openrndr.shape.FillRule
import org.openrndr.shape.Rectangle
import kotlin.jvm.JvmRecord
import kotlin.math.sqrt

/**
 * Line join enumeration
 */
enum class LineJoin {
    MITER,
    BEVEL,
    ROUND,

    /**
     * Like [MITER], but a miter longer than the miter limit is clipped instead of beveled: by a line perpendicular to
     * the bisector of the join, at the miter limit times half the stroke weight from the vertex, like the
     * `miter-clip` join of SVG 2
     */
    MITER_CLIP
}

/**
 * Line cap enumeration
 */
enum class LineCap {
    ROUND,
    BUTT,
    SQUARE
}

/**
 * Stroke alignment enumeration, the position of the stroke relative to the outline of closed geometry. Open geometry,
 * like line segments and open contours, is always stroked centered.
 */
enum class StrokeAlignment(
    /** the fraction of the stroke weight that lies outside of the outline */
    val outsideFraction: Double
) {
    /** the stroke lies inside of the outline */
    INSIDE(0.0),

    /** the stroke is centered on the outline, as in CSS and SVG */
    CENTER(0.5),

    /** the stroke lies outside of the outline */
    OUTSIDE(1.0)
}


/**
 * Draw primitive type enumeration
 */
enum class DrawPrimitive {
    TRIANGLES,
    TRIANGLE_STRIP,
    TRIANGLE_FAN,
    POINTS,
    LINES,
    LINE_STRIP,
    LINE_LOOP,

    @Deprecated("Metal has no geometry and tessellation shaders, generate geometry with compute shaders")
    PATCHES
}

enum class StencilTest {
    NEVER,
    LESS,
    LESS_OR_EQUAL,
    GREATER,
    GREATER_OR_EQUAL,
    EQUAL,
    NOT_EQUAL,
    ALWAYS,
    DISABLED,
}

enum class StencilOperation {
    KEEP,
    ZERO,
    REPLACE,
    INCREASE,
    INCREASE_WRAP,
    DECREASE,
    DECREASE_WRAP,
    INVERT
}

/**
 * Depth format enumeration
 */
enum class DepthFormat(val hasDepth: Boolean, val hasStencil: Boolean) {
    /** 16 bit integer depth */
    DEPTH16(true, false),

    /** 24 bit integer depth */
    DEPTH24(true, false),

    /** 32 bit floating point depth */
    DEPTH32F(true, false),

    /** 24 bit integer depth plus 8 bit integer stencil */
    DEPTH24_STENCIL8(true, true),

    /** 32 bit float depth plus 8 bit integer stencil */
    DEPTH32F_STENCIL8(true, true),

    /** 8 bit integer stencil */
    STENCIL8(false, true),

    /** depth buffer and stencil buffer with unspecified types */
    DEPTH_STENCIL(true, true),
}

/**
 * Represents a style for stencil operations and tests used in rendering pipelines.
 *
 * This class defines the operations to perform based on different stencil and depth test scenarios,
 * as well as parameters to configure the stencil test and operation behavior.
 *
 * @property stencilFailOperation Operation to perform when the stencil test fails.
 * @property depthFailOperation Operation to perform when the depth test fails after passing the stencil test.
 * @property depthPassOperation Operation to perform when both stencil and depth tests pass.
 * @property stencilTestMask Mask to apply during stencil testing.
 * @property stencilTestReference Reference value to compare with during stencil testing.
 * @property stencilWriteMask Mask to apply while writing to the stencil buffer.
 * @property stencilTest Specifies the stencil test function to use.
 */
data class StencilStyle(
    var stencilFailOperation: StencilOperation = StencilOperation.KEEP,
    var depthFailOperation: StencilOperation = StencilOperation.KEEP,
    var depthPassOperation: StencilOperation = StencilOperation.KEEP,
    var stencilTestMask: Int = 0xff,
    var stencilTestReference: Int = 0,
    var stencilWriteMask: Int = 0xff,
    var stencilTest: StencilTest = StencilTest.DISABLED
) {

    fun stencilMask(writeMask: Int) {
        this.stencilWriteMask = writeMask
    }

    fun stencilFunc(stencilTest: StencilTest, testReference: Int, testMask: Int) {
        this.stencilTest = stencilTest
        this.stencilTestReference = testReference
        this.stencilTestMask = testMask
    }

    fun stencilOp(
        onStencilTestFail: StencilOperation,
        onDepthTestFail: StencilOperation,
        onDepthTestPass: StencilOperation
    ) {
        stencilFailOperation = onStencilTestFail
        depthFailOperation = onDepthTestFail
        depthPassOperation = onDepthTestPass
    }

    /** sets all properties to those of [other] */
    internal fun setFrom(other: StencilStyle) {
        stencilFailOperation = other.stencilFailOperation
        depthFailOperation = other.depthFailOperation
        depthPassOperation = other.depthPassOperation
        stencilTestMask = other.stencilTestMask
        stencilTestReference = other.stencilTestReference
        stencilWriteMask = other.stencilWriteMask
        stencilTest = other.stencilTest
    }
}


/**
 * Color format enumeration
 */
@Suppress("EnumEntryName")
enum class ColorFormat {
    /** Format with a single component (red)*/
    R,

    /** Format with two components (red, green)*/
    RG,

    /** Format with three components (red, green, blue)*/
    RGB,

    /** Format with three components in reverse order (blue, green, red)*/
    BGR,

    /** Format with four components (red, green, blue, alpha)*/
    RGBa,

    /** Format with four components in reverse order (blue, green, red, alpha)*/
    BGRa;

    /**
     * The number of (color) components in the format
     */
    val componentCount: Int
        get() {
            return when (this) {
                R -> 1
                RG -> 2
                BGR, RGB -> 3
                BGRa, RGBa -> 4
            }
        }


}

/**
 * Color sampling enumeration
 */
enum class ColorSampling {
    /** Normalized between 0 and 1 */
    NORMALIZED,
    UNSIGNED_INTEGER,
    SIGNED_INTEGER
}

/**
 * Color type enumeration
 */
enum class ColorType {
    /** unsigned 8 bit integer type */
    UINT8,

    /** unsigned 8 bit integer type with sRGB encoding */
    UINT8_SRGB,

    /** unsigned 16 bit integer type */
    UINT16,

    /** unsigned 8 bit integer type, with integer sampler */
    UINT8_INT,

    /** unsigned 16 bit integer type, with integer sampler */
    UINT16_INT,

    /** unsigned 32 bit integer type, with integer sampler */
    UINT32_INT,

    /** signed 8 bit integer type, with integer sampler */
    SINT8_INT,

    /** signed 16 bit integer type, with integer sampler */
    SINT16_INT,

    /** signed 32 bit integer type, with integer sampler */
    SINT32_INT,

    /** 16-bit float type, or half precision float type */
    FLOAT16,

    /** 32-bit float type, or single precision float type */
    FLOAT32,

    /** Compressed in DXT1 format */
    DXT1,

    /** Compressed in DXT3 format */
    DXT3,

    /** Compressed in DXT5 format */
    DXT5,

    /** Compressed in DXT1 format */
    DXT1_SRGB,

    /** Compressed in DXT3 format */
    DXT3_SRGB,

    /** Compressed in DXT5 format */
    DXT5_SRGB,

    /** Compressed in unsigned normalized BPTC format */
    BPTC_UNORM,

    BPTC_UNORM_SRGB,

    /** Compressed in floating point BPTC format */
    BPTC_FLOAT,

    /** Compressed in unsigned floating point BPTC format */
    BPTC_UFLOAT;

    /**
     * The type of color sampler to use for this color type
     */
    val colorSampling: ColorSampling
        get() {
            return when (this) {
                UINT32_INT, UINT8_INT, UINT16_INT -> ColorSampling.UNSIGNED_INTEGER
                SINT32_INT, SINT16_INT, SINT8_INT -> ColorSampling.SIGNED_INTEGER
                else -> ColorSampling.NORMALIZED
            }
        }

    /**
     * The size (in bytes) for this color type
     */
    val componentSize: Int
        get() {
            return when (this) {
                UINT8, UINT8_SRGB, UINT8_INT, SINT8_INT -> 1
                UINT16, UINT16_INT, SINT16_INT, FLOAT16 -> 2
                UINT32_INT, SINT32_INT, FLOAT32 -> 4
                DXT1, DXT3, DXT5,
                DXT1_SRGB, DXT3_SRGB, DXT5_SRGB,
                BPTC_UNORM, BPTC_UNORM_SRGB, BPTC_FLOAT, BPTC_UFLOAT -> throw RuntimeException("component size of compressed types cannot be queried")
            }
        }

    /**
     * Specifies if this is a compressed format
     */
    val compressed: Boolean
        get() {
            return when (this) {
                DXT1, DXT3, DXT5, DXT1_SRGB, DXT3_SRGB, DXT5_SRGB,
                BPTC_UNORM, BPTC_UNORM_SRGB, BPTC_FLOAT, BPTC_UFLOAT -> true
                else -> false
            }
        }

    val isFloat: Boolean
        get() {
            return when (this) {
                FLOAT16, FLOAT32, BPTC_FLOAT, BPTC_UFLOAT -> true
                else -> false
            }
        }

    val isSRGB: Boolean
        get() = when (this) {
            UINT8_SRGB, DXT1_SRGB, DXT3_SRGB, DXT5_SRGB, BPTC_UNORM_SRGB -> true
            else -> false
        }
}

/**
 * Cull test pass condition enumeration
 */
enum class CullTestPass {
    /** Cull test should always pass */
    ALWAYS,
    FRONT,
    BACK,
    NEVER
}

/**
 * the range of depth that clip space maps onto: [MINUS_ONE_TO_ONE], as OpenGL has it, or [ZERO_TO_ONE], as Direct3D,
 * Metal and Vulkan have it, which with a floating point depth buffer and a projection that maps the near plane to 1
 * and the far plane to 0, reversed depth, keeps nearly the same precision at every distance. Only where the driver
 * has it, see [org.openrndr.internal.DriverProperties.hasZeroToOneDepth]
 */
enum class DepthRange {
    MINUS_ONE_TO_ONE,
    ZERO_TO_ONE
}

/**
 * Depth test pass condition enumeration
 */
enum class DepthTestPass {
    /** Depth test should always pass */
    ALWAYS,

    /** Depth test will only pass when the test value is less than the target value */
    LESS,

    /** Depth test will only pass when the test value is less than or equal to the target value */
    LESS_OR_EQUAL,

    /** Depth test will only pass when the test value is equal to the target value */
    EQUAL,

    /** Depth test will only pass when the test value is greater than the target value */
    GREATER,

    /** Depth test will only pass when the test value is greater than or equal to the target value */
    GREATER_OR_EQUAL,

    /** Depth test will never pass, thus always fail */
    NEVER
}

/**
 * Used for controlling how pixels are blended together. The different modes
 * can be used to simulate different kinds of effects like transparency,
 * adding light, subtracting color and others.
 */
enum class BlendMode {
    OVER,
    BLEND,
    ADD,
    SUBTRACT,
    MULTIPLY,
    REPLACE,
    REMOVE,
    MIN,
    MAX
}


enum class KernMode {
    DISABLED,
    METRIC
}

enum class TextSettingMode {
    PIXEL,
    SUBPIXEL
}

/**
 * Represents a mask for RGBA color channels.
 *
 * This data class is used to specify the inclusion or exclusion of the red, green, blue, and alpha channels.
 *
 * @property red Indicates whether the red channel is included in the mask.
 * @property green Indicates whether the green channel is included in the mask.
 * @property blue Indicates whether the blue channel is included in the mask.
 * @property alpha Indicates whether the alpha channel is included in the mask.
 */
@Suppress("unused")
@JvmRecord
data class ChannelMask(val red: Boolean, val green: Boolean, val blue: Boolean, val alpha: Boolean) {
    companion object {
        const val RED = 1
        const val GREEN = 2
        const val BLUE = 4
        const val ALPHA = 8
        val NONE = ChannelMask(red = false, green = false, blue = false, alpha = false)
        val ALL = ChannelMask(red = true, green = true, blue = true, alpha = true)
    }
}

/**
 * The order in which the fill and the stroke of geometry are painted, like the `paint-order` of SVG
 */
enum class PaintOrder {
    /** the fill is painted first, the stroke over it */
    FILL_STROKE,

    /** the stroke is painted first, the fill over it: a centered stroke shows outside of the outline only */
    STROKE_FILL
}

/**
 * How the stroke weight of 3D lines ([DrawQuality.QUALITY]) translates to their width on screen
 */
enum class LineWidthMode {
    /** the stroke weight is the width in pixels at w = 1, lines get thinner with distance */
    PERSPECTIVE,

    /** the stroke weight is the width in pixels at any distance, the model and view transforms do not scale it */
    SCREEN
}

/**
 * Specifies if to optimize drawing for quality or performance.
 */
enum class DrawQuality {
    QUALITY,
    PERFORMANCE
}


var styleBlocks = mutableMapOf<Long, UniformBlock?>()
expect val useStyleBlock: Boolean

/**
 * A data class that controls the look of
 * drawing operations including stroke and fill color, stroke
 * weight and more.
 */
data class DrawStyle(
    /** Clipping rectangle, set to null for no clipping */
    var clip: Rectangle? = null,

    /** Fill color, set to null for no fill */
    var fill: ColorRGBa? = ColorRGBa.WHITE,

    /** Stroke color, set to null for no stroke */
    var stroke: ColorRGBa? = ColorRGBa.BLACK,

    var lineCap: LineCap = LineCap.BUTT,
    var lineJoin: LineJoin = LineJoin.MITER,

    var strokeWeight: Double = 1.0,

    /** Draw anti-aliased edges, set to false for hard edges: a pixel is covered when its center is */
    var smooth: Boolean = true,
    var miterLimit: Double = 4.0,

    var quality: DrawQuality = DrawQuality.QUALITY,

    var depthTestPass: DepthTestPass = DepthTestPass.ALWAYS,
    var depthWrite: Boolean = false,
    /** the range of depth clip space maps onto, see [DepthRange] */
    var depthRange: DepthRange = DepthRange.MINUS_ONE_TO_ONE,
    var blendMode: BlendMode? = null,
    var cullTestPass: CullTestPass = CullTestPass.ALWAYS,
    var channelWriteMask: ChannelMask = ChannelMask(red = true, green = true, blue = true, alpha = true),

    /** Use alpha to coverage in rendering, used in multi-sampling modes */
    var alphaToCoverage: Boolean = false,

    var shadeStyle: ShadeStyle? = null,
    var fontMap: FontMap? = null,
    var kerning: KernMode = KernMode.METRIC,
    var textSetting: TextSettingMode = TextSettingMode.SUBPIXEL,

    var stencil: StencilStyle = StencilStyle(),
    var frontStencil: StencilStyle = stencil,
    var backStencil: StencilStyle = stencil,

    var colorMatrix: Matrix55 = Matrix55.IDENTITY,

    /** The position of the stroke relative to the outline of closed geometry */
    var strokeAlignment: StrokeAlignment = StrokeAlignment.CENTER,

    /** The rule that determines which parts of shapes and contours that overlap themselves are filled */
    var fillRule: FillRule = FillRule.NON_ZERO,

    /** The order in which the fill and the stroke are painted */
    var paintOrder: PaintOrder = PaintOrder.FILL_STROKE,

    /**
     * Blend every pixel of a draw of 3D lines ([DrawQuality.QUALITY]) once, translucent lines that cross themselves or
     * each other within the draw are not drawn twice where they overlap. It uses the stencil buffer of the render
     * target, without a stencil buffer lines are drawn as when false. Joins are drawn once either way.
     */
    var lineBlendOnce: Boolean = false,

    /** How the stroke weight of 3D lines translates to their width on screen */
    var lineWidthMode: LineWidthMode = LineWidthMode.PERSPECTIVE
) {

    /**
     * Sets all properties to those of [other], like [copy] does: the stencil styles are shared with [other]
     */
    internal fun setFrom(other: DrawStyle) {
        clip = other.clip
        fill = other.fill
        stroke = other.stroke
        lineCap = other.lineCap
        lineJoin = other.lineJoin
        strokeWeight = other.strokeWeight
        smooth = other.smooth
        miterLimit = other.miterLimit
        quality = other.quality
        depthTestPass = other.depthTestPass
        depthWrite = other.depthWrite
        depthRange = other.depthRange
        blendMode = other.blendMode
        cullTestPass = other.cullTestPass
        channelWriteMask = other.channelWriteMask
        alphaToCoverage = other.alphaToCoverage
        shadeStyle = other.shadeStyle
        fontMap = other.fontMap
        kerning = other.kerning
        textSetting = other.textSetting
        stencil = other.stencil
        frontStencil = other.frontStencil
        backStencil = other.backStencil
        colorMatrix = other.colorMatrix
        strokeAlignment = other.strokeAlignment
        fillRule = other.fillRule
        paintOrder = other.paintOrder
        lineBlendOnce = other.lineBlendOnce
        lineWidthMode = other.lineWidthMode
    }

    /**
     * A copy with stencil styles of its own: changes to the stencils of the copy do not change those of this style.
     * Front and back stencils that are the stencil stay the stencil of the copy.
     */
    internal fun deepCopy(): DrawStyle {
        val stencilCopy = stencil.copy()
        return copy(
            stencil = stencilCopy,
            frontStencil = if (frontStencil === stencil) stencilCopy else frontStencil.copy(),
            backStencil = if (backStencil === stencil) stencilCopy else backStencil.copy()
        )
    }

    fun applyToShader(shader: Shader) {
        if (shader.hasUniform("u_strokeAlignment")) {
            shader.uniform("u_strokeAlignment", strokeAlignment.outsideFraction)
        }
        if (shader.hasUniform("u_paintOrder")) {
            shader.uniform("u_paintOrder", paintOrder.ordinal)
        }
        if (shader.hasUniform("u_smooth")) {
            shader.uniform("u_smooth", if (smooth) 1.0 else 0.0)
        }
        if (shader.hasUniform("u_lineJoin")) {
            // the right angled corners of rectangles have a miter ratio of sqrt(2)
            val join = when {
                lineJoin == LineJoin.MITER && miterLimit < sqrt(2.0) -> LineJoin.BEVEL
                lineJoin == LineJoin.MITER_CLIP && miterLimit >= sqrt(2.0) -> LineJoin.MITER
                else -> lineJoin
            }
            shader.uniform("u_lineJoin", join.ordinal)
        }
        if (shader.hasUniform("u_miterLimit")) {
            shader.uniform("u_miterLimit", miterLimit)
        }
        if (!useStyleBlock) {
            if (shader.hasUniform("u_fill")) {
                shader.uniform("u_fill", fill ?: ColorRGBa.TRANSPARENT)
            }

            if (shader.hasUniform("u_stroke")) {
                shader.uniform("u_stroke", stroke ?: ColorRGBa.TRANSPARENT)
            }

            if (shader.hasUniform("u_strokeWeight")) {
                shader.uniform("u_strokeWeight", if (stroke != null) strokeWeight else 0.0)
            }

            if (shader.hasUniform("u_colorMatrix")) {
                shader.uniform("u_colorMatrix", colorMatrix)
            }
        } else {
            val styleBlock = styleBlocks.getOrPut(Driver.instance.contextID) {
                val styleBlock = shader.createBlock("StyleBlock")
                styleBlock
            }

            styleBlock?.apply {
                uniform("u_fill", fill?.toLinear() ?: ColorRGBa.TRANSPARENT)
                uniform("u_stroke", stroke?.toLinear() ?: ColorRGBa.TRANSPARENT)
                uniform("u_strokeWeight", strokeWeight.toFloat())
                uniform("u_colorMatrix", colorMatrix)
                shader.block("StyleBlock", this)
                if (dirty) {
                    upload()
                }
            }
        }
    }
}
