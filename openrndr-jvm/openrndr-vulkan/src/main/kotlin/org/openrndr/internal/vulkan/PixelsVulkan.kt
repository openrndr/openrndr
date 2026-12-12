package org.openrndr.internal.vulkan

import org.openrndr.draw.ColorFormat
import org.openrndr.draw.ColorType
import org.openrndr.math.Float16
import org.openrndr.math.toFloat16
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToLong

/** the bytes of a block of 4 by 4 pixels of a compressed type */
internal val ColorType.blockBytes: Int
    get() = when (this) {
        ColorType.DXT1, ColorType.DXT1_SRGB -> 8
        else -> 16
    }

/** the bytes of [width] by [height] pixels of a compressed type, in blocks of 4 by 4 */
internal fun ColorType.compressedSize(width: Int, height: Int) = ((width + 3) / 4) * ((height + 3) / 4) * blockBytes

/**
 * The format images of [format] are stored in. Images of three components are rarely supported, they are stored with
 * four, which writes and reads add and drop
 */
internal fun storedFormat(format: ColorFormat, type: ColorType): ColorFormat = when (format) {
    ColorFormat.RGB -> if (type.compressed) ColorFormat.RGB else ColorFormat.RGBa
    // images of blue first are 8 bit only
    ColorFormat.BGR, ColorFormat.BGRa -> if (type == ColorType.UINT8 || type == ColorType.UINT8_SRGB) ColorFormat.BGRa else ColorFormat.RGBa
    else -> format
}

/**
 * [source] as pixels of the [stored] format and [type] of an image, converted when they are of another format or
 * type. [count] pixels are converted.
 */
internal fun toStored(
    source: ByteBuffer, sourceFormat: ColorFormat, sourceType: ColorType, count: Int, stored: ColorFormat, type: ColorType
): ByteBuffer = if (sameBytes(stored, type, sourceFormat, sourceType)) source else {
    require(!sourceType.compressed) { "compressed pixels of $sourceType are written to color buffers of $sourceType only" }
    convertPixels(source, sourceFormat, sourceType, count, stored, type)
}

/** the index in RGBA of each component of pixels of [format], in the order they are stored */
private fun components(format: ColorFormat): IntArray = when (format) {
    ColorFormat.R -> intArrayOf(0)
    ColorFormat.RG -> intArrayOf(0, 1)
    ColorFormat.RGB -> intArrayOf(0, 1, 2)
    ColorFormat.BGR -> intArrayOf(2, 1, 0)
    ColorFormat.RGBa -> intArrayOf(0, 1, 2, 3)
    ColorFormat.BGRa -> intArrayOf(2, 1, 0, 3)
}

/** the value of the component at [offset] of [buffer] of [type], normalized types from 0 to 1 */
private fun decode(buffer: ByteBuffer, offset: Int, type: ColorType): Double = when (type) {
    ColorType.UINT8, ColorType.UINT8_SRGB -> (buffer.get(offset).toInt() and 0xff) / 255.0
    ColorType.UINT16 -> (buffer.getShort(offset).toInt() and 0xffff) / 65535.0
    ColorType.UINT8_INT -> (buffer.get(offset).toInt() and 0xff).toDouble()
    ColorType.UINT16_INT -> (buffer.getShort(offset).toInt() and 0xffff).toDouble()
    ColorType.UINT32_INT -> (buffer.getInt(offset).toLong() and 0xffffffffL).toDouble()
    ColorType.SINT8_INT -> buffer.get(offset).toDouble()
    ColorType.SINT16_INT -> buffer.getShort(offset).toDouble()
    ColorType.SINT32_INT -> buffer.getInt(offset).toDouble()
    ColorType.FLOAT16 -> Float16(buffer.getShort(offset).toUShort()).toDouble()
    ColorType.FLOAT32 -> buffer.getFloat(offset).toDouble()
    else -> throw IllegalArgumentException("pixels of $type can't be converted")
}

/** writes [value] as a component of [type] at [offset] of [buffer], normalized types are clamped and rounded */
private fun encode(buffer: ByteBuffer, offset: Int, type: ColorType, value: Double) {
    fun normalized(max: Long) = (value.coerceIn(0.0, 1.0) * max).roundToLong()
    fun integer(min: Long, max: Long) = value.roundToLong().coerceIn(min, max)
    when (type) {
        ColorType.UINT8, ColorType.UINT8_SRGB -> buffer.put(offset, normalized(255).toByte())
        ColorType.UINT16 -> buffer.putShort(offset, normalized(65535).toShort())
        ColorType.UINT8_INT -> buffer.put(offset, integer(0, 255).toByte())
        ColorType.UINT16_INT -> buffer.putShort(offset, integer(0, 65535).toShort())
        ColorType.UINT32_INT -> buffer.putInt(offset, integer(0, 0xffffffffL).toInt())
        ColorType.SINT8_INT -> buffer.put(offset, integer(-128, 127).toByte())
        ColorType.SINT16_INT -> buffer.putShort(offset, integer(-32768, 32767).toShort())
        ColorType.SINT32_INT -> buffer.putInt(offset, integer(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt())
        ColorType.FLOAT16 -> buffer.putShort(offset, value.toFloat16().v.toShort())
        ColorType.FLOAT32 -> buffer.putFloat(offset, value.toFloat())
        else -> throw IllegalArgumentException("pixels of $type can't be converted")
    }
}

/**
 * Converts [count] pixels of [sourceFormat] and [sourceType] in [source], from its position, to pixels of
 * [targetFormat] and [targetType] in a new direct buffer, as OpenGL converts the pixels it uploads and reads back:
 * missing color components are 0, missing alpha is 1, integer and normalized values are not scaled to each other
 */
internal fun convertPixels(
    source: ByteBuffer,
    sourceFormat: ColorFormat,
    sourceType: ColorType,
    count: Int,
    targetFormat: ColorFormat,
    targetType: ColorType
): ByteBuffer {
    val sourceComponents = components(sourceFormat)
    val targetComponents = components(targetFormat)
    val sourceSize = sourceType.componentSize
    val targetSize = targetType.componentSize
    val src = source.duplicate().order(ByteOrder.nativeOrder())
    val base = src.position()
    val target = ByteBuffer.allocateDirect(count * targetComponents.size * targetSize).order(ByteOrder.nativeOrder())
    val rgba = DoubleArray(4)
    for (i in 0 until count) {
        rgba[0] = 0.0; rgba[1] = 0.0; rgba[2] = 0.0; rgba[3] = 1.0
        val sourceOffset = base + i * sourceComponents.size * sourceSize
        for ((c, index) in sourceComponents.withIndex()) {
            rgba[index] = decode(src, sourceOffset + c * sourceSize, sourceType)
        }
        val targetOffset = i * targetComponents.size * targetSize
        for ((c, index) in targetComponents.withIndex()) {
            encode(target, targetOffset + c * targetSize, targetType, rgba[index])
        }
    }
    return target
}
