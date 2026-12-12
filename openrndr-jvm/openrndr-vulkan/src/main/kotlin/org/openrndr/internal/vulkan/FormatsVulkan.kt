package org.openrndr.internal.vulkan

import org.lwjgl.vulkan.VK10.*
import org.openrndr.draw.*

/**
 * The Vulkan format of a color buffer of [format] and [type]. Three component formats are stored with four, see
 * [storedFormat]
 */
internal fun colorFormat(format: ColorFormat, type: ColorType): Int =
    if (type.compressed) compressedFormat(format, type) else uncompressedFormat(storedFormat(format, type), type)

/** the Vulkan format of block compressed images, the BC formats of the DXT and BPTC types */
private fun compressedFormat(format: ColorFormat, type: ColorType): Int = when (type) {
    ColorType.DXT1 -> if (format == ColorFormat.RGB) VK_FORMAT_BC1_RGB_UNORM_BLOCK else VK_FORMAT_BC1_RGBA_UNORM_BLOCK
    ColorType.DXT1_SRGB -> if (format == ColorFormat.RGB) VK_FORMAT_BC1_RGB_SRGB_BLOCK else VK_FORMAT_BC1_RGBA_SRGB_BLOCK
    ColorType.DXT3 -> VK_FORMAT_BC2_UNORM_BLOCK
    ColorType.DXT3_SRGB -> VK_FORMAT_BC2_SRGB_BLOCK
    ColorType.DXT5 -> VK_FORMAT_BC3_UNORM_BLOCK
    ColorType.DXT5_SRGB -> VK_FORMAT_BC3_SRGB_BLOCK
    ColorType.BPTC_UNORM -> VK_FORMAT_BC7_UNORM_BLOCK
    ColorType.BPTC_UNORM_SRGB -> VK_FORMAT_BC7_SRGB_BLOCK
    ColorType.BPTC_FLOAT -> VK_FORMAT_BC6H_SFLOAT_BLOCK
    ColorType.BPTC_UFLOAT -> VK_FORMAT_BC6H_UFLOAT_BLOCK
    else -> unsupported(format, type)
}

private fun uncompressedFormat(format: ColorFormat, type: ColorType): Int = when (format) {
    ColorFormat.R -> when (type) {
        ColorType.UINT8 -> VK_FORMAT_R8_UNORM
        ColorType.UINT8_SRGB -> VK_FORMAT_R8_SRGB
        ColorType.UINT16 -> VK_FORMAT_R16_UNORM
        ColorType.UINT8_INT -> VK_FORMAT_R8_UINT
        ColorType.UINT16_INT -> VK_FORMAT_R16_UINT
        ColorType.UINT32_INT -> VK_FORMAT_R32_UINT
        ColorType.SINT8_INT -> VK_FORMAT_R8_SINT
        ColorType.SINT16_INT -> VK_FORMAT_R16_SINT
        ColorType.SINT32_INT -> VK_FORMAT_R32_SINT
        ColorType.FLOAT16 -> VK_FORMAT_R16_SFLOAT
        ColorType.FLOAT32 -> VK_FORMAT_R32_SFLOAT
        else -> unsupported(format, type)
    }

    ColorFormat.RG -> when (type) {
        ColorType.UINT8 -> VK_FORMAT_R8G8_UNORM
        ColorType.UINT8_SRGB -> VK_FORMAT_R8G8_SRGB
        ColorType.UINT16 -> VK_FORMAT_R16G16_UNORM
        ColorType.UINT8_INT -> VK_FORMAT_R8G8_UINT
        ColorType.UINT16_INT -> VK_FORMAT_R16G16_UINT
        ColorType.UINT32_INT -> VK_FORMAT_R32G32_UINT
        ColorType.SINT8_INT -> VK_FORMAT_R8G8_SINT
        ColorType.SINT16_INT -> VK_FORMAT_R16G16_SINT
        ColorType.SINT32_INT -> VK_FORMAT_R32G32_SINT
        ColorType.FLOAT16 -> VK_FORMAT_R16G16_SFLOAT
        ColorType.FLOAT32 -> VK_FORMAT_R32G32_SFLOAT
        else -> unsupported(format, type)
    }

    ColorFormat.RGBa -> when (type) {
        ColorType.UINT8 -> VK_FORMAT_R8G8B8A8_UNORM
        ColorType.UINT8_SRGB -> VK_FORMAT_R8G8B8A8_SRGB
        ColorType.UINT16 -> VK_FORMAT_R16G16B16A16_UNORM
        ColorType.UINT8_INT -> VK_FORMAT_R8G8B8A8_UINT
        ColorType.UINT16_INT -> VK_FORMAT_R16G16B16A16_UINT
        ColorType.UINT32_INT -> VK_FORMAT_R32G32B32A32_UINT
        ColorType.SINT8_INT -> VK_FORMAT_R8G8B8A8_SINT
        ColorType.SINT16_INT -> VK_FORMAT_R16G16B16A16_SINT
        ColorType.SINT32_INT -> VK_FORMAT_R32G32B32A32_SINT
        ColorType.FLOAT16 -> VK_FORMAT_R16G16B16A16_SFLOAT
        ColorType.FLOAT32 -> VK_FORMAT_R32G32B32A32_SFLOAT
        else -> unsupported(format, type)
    }

    ColorFormat.BGRa -> when (type) {
        ColorType.UINT8 -> VK_FORMAT_B8G8R8A8_UNORM
        ColorType.UINT8_SRGB -> VK_FORMAT_B8G8R8A8_SRGB
        else -> unsupported(format, type)
    }

    // stored with four components
    ColorFormat.RGB, ColorFormat.BGR -> unsupported(format, type)
}

private fun unsupported(format: ColorFormat, type: ColorType): Nothing =
    throw IllegalArgumentException("color buffers of $format and $type are not supported by the Vulkan backend yet")

/** the Vulkan format of a depth buffer of [format] */
internal fun depthFormat(format: DepthFormat): Int = when (format) {
    DepthFormat.DEPTH16 -> VK_FORMAT_D16_UNORM
    // DEPTH24 has no Vulkan format of its own, MoltenVK has no 24 bit depth on Apple silicon
    DepthFormat.DEPTH24, DepthFormat.DEPTH32F -> VK_FORMAT_D32_SFLOAT
    DepthFormat.DEPTH24_STENCIL8, DepthFormat.DEPTH32F_STENCIL8, DepthFormat.DEPTH_STENCIL -> VK_FORMAT_D32_SFLOAT_S8_UINT
    DepthFormat.STENCIL8 -> VK_FORMAT_S8_UINT
}

internal fun depthAspect(format: DepthFormat): Int =
    (if (format.hasDepth) VK_IMAGE_ASPECT_DEPTH_BIT else 0) or (if (format.hasStencil) VK_IMAGE_ASPECT_STENCIL_BIT else 0)

/** the Vulkan format of one location of a vertex attribute of [type], matrices take a location per column */
internal fun vertexFormat(type: VertexElementType): Int = when (type) {
    VertexElementType.INT8 -> VK_FORMAT_R8_SINT
    VertexElementType.UINT8 -> VK_FORMAT_R8_UINT
    VertexElementType.INT16 -> VK_FORMAT_R16_SINT
    VertexElementType.UINT16 -> VK_FORMAT_R16_UINT
    VertexElementType.INT32 -> VK_FORMAT_R32_SINT
    VertexElementType.UINT32 -> VK_FORMAT_R32_UINT
    VertexElementType.VECTOR2_UINT8 -> VK_FORMAT_R8G8_UINT
    VertexElementType.VECTOR2_INT8 -> VK_FORMAT_R8G8_SINT
    VertexElementType.VECTOR2_UINT16 -> VK_FORMAT_R16G16_UINT
    VertexElementType.VECTOR2_INT16 -> VK_FORMAT_R16G16_SINT
    VertexElementType.VECTOR2_UINT32 -> VK_FORMAT_R32G32_UINT
    VertexElementType.VECTOR2_INT32 -> VK_FORMAT_R32G32_SINT
    VertexElementType.VECTOR3_UINT8 -> VK_FORMAT_R8G8B8_UINT
    VertexElementType.VECTOR3_INT8 -> VK_FORMAT_R8G8B8_SINT
    VertexElementType.VECTOR3_UINT16 -> VK_FORMAT_R16G16B16_UINT
    VertexElementType.VECTOR3_INT16 -> VK_FORMAT_R16G16B16_SINT
    VertexElementType.VECTOR3_UINT32 -> VK_FORMAT_R32G32B32_UINT
    VertexElementType.VECTOR3_INT32 -> VK_FORMAT_R32G32B32_SINT
    VertexElementType.VECTOR4_UINT8 -> VK_FORMAT_R8G8B8A8_UINT
    VertexElementType.VECTOR4_INT8 -> VK_FORMAT_R8G8B8A8_SINT
    VertexElementType.VECTOR4_UINT16 -> VK_FORMAT_R16G16B16A16_UINT
    VertexElementType.VECTOR4_INT16 -> VK_FORMAT_R16G16B16A16_SINT
    VertexElementType.VECTOR4_UINT32 -> VK_FORMAT_R32G32B32A32_UINT
    VertexElementType.VECTOR4_INT32 -> VK_FORMAT_R32G32B32A32_SINT
    VertexElementType.FLOAT32 -> VK_FORMAT_R32_SFLOAT
    VertexElementType.VECTOR2_FLOAT32, VertexElementType.MATRIX22_FLOAT32 -> VK_FORMAT_R32G32_SFLOAT
    VertexElementType.VECTOR3_FLOAT32, VertexElementType.MATRIX33_FLOAT32 -> VK_FORMAT_R32G32B32_SFLOAT
    VertexElementType.VECTOR4_FLOAT32, VertexElementType.MATRIX44_FLOAT32 -> VK_FORMAT_R32G32B32A32_SFLOAT
}

/** the locations a vertex attribute of [type] takes, and the size of each */
internal fun vertexColumns(type: VertexElementType): Pair<Int, Int> = when (type) {
    VertexElementType.MATRIX22_FLOAT32 -> 2 to 8
    VertexElementType.MATRIX33_FLOAT32 -> 3 to 12
    VertexElementType.MATRIX44_FLOAT32 -> 4 to 16
    else -> 1 to type.sizeInBytes
}

internal fun topology(primitive: DrawPrimitive): Int = when (primitive) {
    DrawPrimitive.TRIANGLES -> VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST
    DrawPrimitive.TRIANGLE_STRIP -> VK_PRIMITIVE_TOPOLOGY_TRIANGLE_STRIP
    DrawPrimitive.POINTS -> VK_PRIMITIVE_TOPOLOGY_POINT_LIST
    DrawPrimitive.LINES -> VK_PRIMITIVE_TOPOLOGY_LINE_LIST
    DrawPrimitive.LINE_STRIP -> VK_PRIMITIVE_TOPOLOGY_LINE_STRIP
    // the driver draws triangle fans and line loops as triangle lists and line strips
    else -> throw IllegalArgumentException("$primitive has no Vulkan topology")
}

/** the color and alpha equations and factors of [blendMode] as in the OpenGL driver, null for no blending */
internal fun blendFactors(blendMode: BlendMode): IntArray? = when (blendMode) {
    BlendMode.OVER -> intArrayOf(VK_BLEND_OP_ADD, VK_BLEND_OP_ADD, VK_BLEND_FACTOR_ONE, VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA, VK_BLEND_FACTOR_ONE, VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA)
    BlendMode.BLEND -> intArrayOf(VK_BLEND_OP_ADD, VK_BLEND_OP_ADD, VK_BLEND_FACTOR_SRC_ALPHA, VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA, VK_BLEND_FACTOR_SRC_ALPHA, VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA)
    BlendMode.ADD -> intArrayOf(VK_BLEND_OP_ADD, VK_BLEND_OP_ADD, VK_BLEND_FACTOR_ONE, VK_BLEND_FACTOR_ONE, VK_BLEND_FACTOR_ONE, VK_BLEND_FACTOR_ONE)
    BlendMode.REPLACE -> null
    BlendMode.SUBTRACT -> intArrayOf(VK_BLEND_OP_REVERSE_SUBTRACT, VK_BLEND_OP_ADD, VK_BLEND_FACTOR_SRC_ALPHA, VK_BLEND_FACTOR_ONE, VK_BLEND_FACTOR_ONE, VK_BLEND_FACTOR_ONE)
    BlendMode.MULTIPLY -> intArrayOf(VK_BLEND_OP_ADD, VK_BLEND_OP_ADD, VK_BLEND_FACTOR_DST_COLOR, VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA, VK_BLEND_FACTOR_DST_COLOR, VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA)
    BlendMode.REMOVE -> intArrayOf(VK_BLEND_OP_ADD, VK_BLEND_OP_ADD, VK_BLEND_FACTOR_ZERO, VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA, VK_BLEND_FACTOR_ZERO, VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA)
    BlendMode.MIN -> intArrayOf(VK_BLEND_OP_MIN, VK_BLEND_OP_MIN, VK_BLEND_FACTOR_ONE, VK_BLEND_FACTOR_ONE, VK_BLEND_FACTOR_ONE, VK_BLEND_FACTOR_ONE)
    BlendMode.MAX -> intArrayOf(VK_BLEND_OP_MAX, VK_BLEND_OP_MAX, VK_BLEND_FACTOR_ONE, VK_BLEND_FACTOR_ONE, VK_BLEND_FACTOR_ONE, VK_BLEND_FACTOR_ONE)
}

internal fun compareOp(pass: DepthTestPass): Int = when (pass) {
    DepthTestPass.ALWAYS -> VK_COMPARE_OP_ALWAYS
    DepthTestPass.GREATER -> VK_COMPARE_OP_GREATER
    DepthTestPass.GREATER_OR_EQUAL -> VK_COMPARE_OP_GREATER_OR_EQUAL
    DepthTestPass.LESS -> VK_COMPARE_OP_LESS
    DepthTestPass.LESS_OR_EQUAL -> VK_COMPARE_OP_LESS_OR_EQUAL
    DepthTestPass.EQUAL -> VK_COMPARE_OP_EQUAL
    DepthTestPass.NEVER -> VK_COMPARE_OP_NEVER
}

internal fun cullMode(pass: CullTestPass): Int = when (pass) {
    CullTestPass.ALWAYS -> VK_CULL_MODE_NONE
    CullTestPass.FRONT -> VK_CULL_MODE_BACK_BIT
    CullTestPass.BACK -> VK_CULL_MODE_FRONT_BIT
    CullTestPass.NEVER -> VK_CULL_MODE_FRONT_AND_BACK
}
