import js.buffer.ArrayBufferLike
import js.buffer.ArrayBufferView
import kotlinx.coroutines.test.runTest
import org.openrndr.Configuration
import org.openrndr.ProgramImplementation
import org.openrndr.color.ColorRGBa
import org.openrndr.draw.BufferMultisample
import org.openrndr.draw.ColorBuffer
import org.openrndr.draw.ColorFormat
import org.openrndr.draw.ColorType
import org.openrndr.draw.Session
import org.openrndr.draw.colorBuffer
import org.openrndr.internal.Driver
import org.openrndr.shape.IntRectangle
import org.openrndr.utils.buffer.MPPBuffer
import org.openrndr.webgpu.ApplicationWebGPU
import org.openrndr.webgpu.DriverWebGPU
import web.dom.ElementId
import web.dom.document
import web.html.HTMLCanvasElement
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertTrue

/** the value of the 16 bit float with [bits] */
private fun halfToDouble(bits: Int): Double {
    val exponent = (bits shr 10) and 0x1f
    val mantissa = bits and 0x3ff
    val value = when (exponent) {
        0 -> mantissa * 2.0.pow(-24)
        31 -> if (mantissa == 0) Double.POSITIVE_INFINITY else Double.NaN
        else -> (1.0 + mantissa / 1024.0) * 2.0.pow(exponent - 15)
    }
    return if (bits and 0x8000 != 0) -value else value
}

private fun decodeSrgb(x: Double) = if (x <= 0.04045) x / 12.92 else ((x + 0.055) / 1.055).pow(2.4)

/**
 * Verifies [ColorBuffer.copyTo] with the cases of TestColorBufferCopyWebGL: source and target rectangles across
 * formats, types, multisampling and mipmap levels.
 *
 * Sources hold a gradient that encodes the source pixel coordinates, every target pixel is compared to the source
 * pixel it should be copied from (nearest sampling), pixels outside of the target rectangle must keep the
 * background color.
 */
class TestColorBufferCopyWebGPU {
    @BeforeTest
    fun canvas() = useOffscreenCanvasWhereNeeded()


    data class Spec(
        val width: Int,
        val height: Int,
        val format: ColorFormat = ColorFormat.RGBa,
        val type: ColorType = ColorType.UINT8,
        val multisample: BufferMultisample = BufferMultisample.Disabled,
        val levels: Int = 1
    )

    data class Case(
        val name: String,
        val source: Spec,
        val target: Spec,
        val sourceRectangle: IntRectangle? = null,
        val targetRectangle: IntRectangle? = null,
        val fromLevel: Int = 0,
        val toLevel: Int = 0,
        /** use copyTo without rectangles, it copies the overlapping region anchored at the bottom-left corner */
        val defaultOverload: Boolean = false
    )

    private val background = ColorRGBa(0.0, 0.0, 1.0, 1.0)

    private fun create(spec: Spec, multisample: BufferMultisample = spec.multisample) = colorBuffer(
        spec.width, spec.height, 1.0, spec.format, spec.type, multisample, spec.levels
    )

    /** the gradient at pixel ([x], [y]) of a level of size [w] x [h] */
    private fun gradient(x: Int, y: Int, w: Int, h: Int) =
        ColorRGBa((x + 0.5) / w, (y + 0.5) / h, 0.5, 1.0)

    /** a source filled with the gradient, multisampled sources are filled by copying from a single sampled buffer */
    private fun source(spec: Spec): ColorBuffer {
        val single = create(spec, BufferMultisample.Disabled)
        val components = spec.format.componentCount
        val buffer = MPPBuffer.allocate(spec.width * spec.height * components * spec.type.componentSize)
        // the data holds the bottom row first, rows are top-down in the rectangles
        for (row in spec.height - 1 downTo 0) for (x in 0 until spec.width) {
            val color = gradient(x, row, spec.width, spec.height).let {
                if (spec.type == ColorType.UINT8_SRGB) it.toSRGB() else it
            }
            val values = listOf(color.r, color.g, color.b, color.alpha).take(components)
            for (value in values) when (spec.type) {
                ColorType.FLOAT32 -> buffer.putFloat(value.toFloat())
                ColorType.UINT8, ColorType.UINT8_SRGB -> buffer.put((value * 255.0).roundToInt().toByte())
                else -> error("unsupported source type ${spec.type}")
            }
        }
        buffer.rewind()
        single.write(buffer, spec.format, spec.type, 0, 0, spec.width, spec.height, 0)
        if (spec.levels > 1) {
            single.generateMipmaps()
        }
        if (spec.multisample == BufferMultisample.Disabled) {
            return single
        }
        val multisampled = create(spec)
        single.copyTo(multisampled)
        single.destroy()
        return multisampled
    }

    /** reads level 0 of [buffer] as linear colors, multisampled buffers are resolved first */
    private suspend fun read(buffer: ColorBuffer, spec: Spec): List<List<ColorRGBa>> {
        val readable = if (spec.multisample == BufferMultisample.Disabled) buffer else {
            create(spec.copy(levels = 1), BufferMultisample.Disabled).also { buffer.copyTo(it) }
        }
        val bytes = spec.type.componentSize * 4
        val data = MPPBuffer.allocate(spec.width * spec.height * bytes)
        @Suppress("UNCHECKED_CAST")
        readable.readSuspend(data.dataView as ArrayBufferView<ArrayBufferLike>)
        fun value(pixel: Int, channel: Int): Double = when (spec.type) {
            ColorType.FLOAT32 -> data.dataView.getFloat32(pixel * bytes + channel * 4, true).toDouble()
            ColorType.FLOAT16 -> halfToDouble(data.dataView.getUint16(pixel * bytes + channel * 2, true).toInt() and 0xffff)
            else -> (data.dataView.getUint8(pixel * bytes + channel).toInt() and 0xff) / 255.0
        }
        // sRGB color buffers hold encoded colors
        val decode: (Double) -> Double = if (spec.type == ColorType.UINT8_SRGB) ::decodeSrgb else { v -> v }
        val colors = (0 until spec.height).map { y ->
            val row = if (ROWS_BOTTOM_FIRST) spec.height - 1 - y else y
            (0 until spec.width).map { x ->
                val i = row * spec.width + x
                ColorRGBa(decode(value(i, 0)), decode(value(i, 1)), decode(value(i, 2)), value(i, 3))
            }
        }
        if (readable !== buffer) readable.destroy()
        return colors
    }

    private fun close(a: ColorRGBa, b: ColorRGBa, tolerance: Double = 0.02) =
        abs(a.r - b.r) < tolerance && abs(a.g - b.g) < tolerance && abs(a.b - b.b) < tolerance &&
                abs(a.alpha - b.alpha) < tolerance

    /** runs [case], returns a description of the failure or null */
    private suspend fun run(case: Case): String? {
        var source: ColorBuffer? = null
        var target: ColorBuffer? = null
        try {
            source = source(case.source)
            target = create(case.target)
            target.fill(background)
            val sourceLevel = IntRectangle(0, 0, case.source.width shr case.fromLevel, case.source.height shr case.fromLevel)
            val targetLevel = IntRectangle(0, 0, case.target.width shr case.toLevel, case.target.height shr case.toLevel)
            val sourceRectangle: IntRectangle
            val targetRectangle: IntRectangle
            if (case.defaultOverload) {
                val w = minOf(sourceLevel.width, targetLevel.width)
                val h = minOf(sourceLevel.height, targetLevel.height)
                sourceRectangle = IntRectangle(0, sourceLevel.height - h, w, h)
                targetRectangle = IntRectangle(0, targetLevel.height - h, w, h)
                source.copyTo(target, case.fromLevel, case.toLevel)
            } else {
                sourceRectangle = case.sourceRectangle ?: sourceLevel
                targetRectangle = case.targetRectangle ?: IntRectangle(0, 0, sourceRectangle.width, sourceRectangle.height)
                source.copyTo(target, case.fromLevel, case.toLevel, sourceRectangle, targetRectangle)
            }

            // the copied level is read through a buffer of its size
            val targetLevelSpec = case.target.copy(
                width = case.target.width shr case.toLevel, height = case.target.height shr case.toLevel, levels = 1
            )
            val pixels = if (case.toLevel == 0) read(target, case.target) else {
                val level = create(targetLevelSpec)
                target.copyTo(level, case.toLevel, 0)
                read(level, targetLevelSpec).also { level.destroy() }
            }
            var wrong = 0
            var first: String? = null
            for (y in 0 until targetLevelSpec.height) for (x in 0 until targetLevelSpec.width) {
                val inside = x >= targetRectangle.x && x < targetRectangle.x + targetRectangle.width &&
                        y >= targetRectangle.y && y < targetRectangle.y + targetRectangle.height
                val expected = if (inside) {
                    val sx = sourceRectangle.x + floor((x - targetRectangle.x + 0.5) * sourceRectangle.width / targetRectangle.width).toInt()
                    val sy = sourceRectangle.y + floor((y - targetRectangle.y + 0.5) * sourceRectangle.height / targetRectangle.height).toInt()
                    gradient(sx, sy, sourceLevel.width, sourceLevel.height)
                } else background
                if (!close(pixels[y][x], expected)) {
                    wrong++
                    if (first == null) first = "($x, $y) is ${pixels[y][x]}, expected $expected"
                }
            }
            return if (wrong > 0) "${case.name}: $wrong wrong pixels, $first" else null
        } catch (e: Throwable) {
            return "${case.name}: ${e::class.simpleName}: ${e.message?.lines()?.first()}"
        } finally {
            source?.destroy()
            target?.destroy()
        }
    }

    private val small = Spec(32, 24)
    private val large = Spec(64, 48)

    val cases = listOf(
        Case("full copy", small, small),
        Case("small into the top-left of large (#392)", small, large),
        Case("into an offset", small, large, targetRectangle = IntRectangle(20, 10, 32, 24)),
        Case("crop and offset", large, small, IntRectangle(30, 20, 16, 12), IntRectangle(5, 7, 16, 12)),
        Case("scaled up", small, large, IntRectangle(0, 0, 32, 24), IntRectangle(0, 0, 64, 48)),
        // the scale factors are chosen so that no target pixel samples exactly between two source pixels
        Case("scaled down", large, small, IntRectangle(0, 0, 60, 45), IntRectangle(0, 0, 32, 24)),
        Case("sRGB into linear", small.copy(type = ColorType.UINT8_SRGB), small),
        Case("linear into sRGB with offset", small, large.copy(type = ColorType.UINT8_SRGB), targetRectangle = IntRectangle(8, 4, 32, 24)),
        Case("float into 8 bit", small.copy(type = ColorType.FLOAT32), small),
        Case("float into 8 bit with offset", small.copy(type = ColorType.FLOAT32), large, targetRectangle = IntRectangle(8, 4, 32, 24)),
        Case("8 bit into float, scaled", small, large.copy(type = ColorType.FLOAT16), IntRectangle(0, 0, 32, 24), IntRectangle(0, 0, 64, 48)),
        Case("RGB into RGBa", small.copy(format = ColorFormat.RGB), small),
        Case("RGB into RGBa with offset", small.copy(format = ColorFormat.RGB), large, targetRectangle = IntRectangle(8, 4, 32, 24)),
        Case("multisampled into single sampled", small.copy(multisample = BufferMultisample.SampleCount(4)), small),
        Case("multisampled into an offset", small.copy(multisample = BufferMultisample.SampleCount(4)), large, targetRectangle = IntRectangle(8, 4, 32, 24)),
        Case("single sampled into multisampled", small, small.copy(multisample = BufferMultisample.SampleCount(4))),
        Case("single sampled into multisampled with offset", small, large.copy(multisample = BufferMultisample.SampleCount(4)), targetRectangle = IntRectangle(8, 4, 32, 24)),
        Case("multisampled into multisampled", small.copy(multisample = BufferMultisample.SampleCount(4)), small.copy(multisample = BufferMultisample.SampleCount(4))),
        Case("level 1 into level 0", large.copy(levels = 2), small, fromLevel = 1),
        Case("level 0 into level 1", small, large.copy(levels = 2), toLevel = 1),
        Case("default copy into a smaller target", large, small, defaultOverload = true),
        Case("default copy into a larger target", small, large, defaultOverload = true),
        Case("default copy into a smaller float target", large.copy(type = ColorType.FLOAT32), small.copy(type = ColorType.FLOAT32), defaultOverload = true),
        Case("target rectangle exceeding the target is clipped", small, large, targetRectangle = IntRectangle(48, 40, 32, 24)),
    )

    @Test
    fun copyTo() = runTest {
        val failures = mutableListOf<String>()
        val configuration = Configuration()
        document.getElementById(ElementId(configuration.canvasId))?.remove()
        val canvas = document.createElement("canvas") as HTMLCanvasElement
        canvas.id = ElementId(configuration.canvasId)
        canvas.setAttribute("style", "width: 200px; height: 100px")
        document.body.appendChild(canvas)
        val application = ApplicationWebGPU(ProgramImplementation(), configuration)
        try {
            application.setup()
            Driver.instance.enableErrorChecking()
            for (case in cases) run(case)?.let { failures += it }
            (Driver.instance as DriverWebGPU).submit()
        } finally {
            Session.root.end()
            closeDriver()
        }
        assertTrue(failures.isEmpty(), "${failures.size} of ${cases.size} cases failed:\n" + failures.joinToString("\n"))
    }

    private companion object {
        /** is the first row that is read the bottom row? */
        const val ROWS_BOTTOM_FIRST = true
    }
}
