package org.openrndr.internal

import org.openrndr.color.ColorRGBa
import org.openrndr.draw.*
import org.openrndr.math.Vector2
import org.openrndr.math.Vector3
import org.openrndr.math.Vector4
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Draws lines in 3D space as screen space meshes, a quad per segment. The segments are the instances of a draw of the
 * corners of the quad, a segment is written once.
 *
 * The vertex shader projects the end points and the neighbours of every segment and expands the segment in
 * device pixels, the fragment shader cuts out the joins ([DrawStyle.lineJoin], [DrawStyle.miterLimit]) and caps
 * ([DrawStyle.lineCap]) and anti-aliases the outline. The joins between segments are split along their bisector, so
 * no pixel of a join is drawn twice. Segments that cross the near plane are clipped by it.
 *
 * With [LineWidthMode.PERSPECTIVE] a stroke weight of 1 is 1 pixel wide at w = 1, lines get thinner with distance,
 * with [LineWidthMode.SCREEN] it is 1 pixel wide at any distance.
 * With [DrawStyle.lineBlendOnce] every pixel of a draw is blended once, also where lines overlap.
 * Without [DrawStyle.smooth] on a multisampled target the outline is cut out for every sample, where the driver
 * supports it, so that multisampling anti-aliases it.
 *
 * It also draws strokes in the plane z = 0, [drawStrokes] and [drawStrokeSegments], as the [ExpansionDrawer] draws
 * them, for the [QualityLineDrawer].
 */
class MeshLineDrawer {
    private val shaderManager: ShadeStyleManager = ShadeStyleManager.fromGenerators(
        "mesh-line",
        vsGenerator = Driver.instance.shaderGenerators::meshLineVertexShader,
        fsGenerator = Driver.instance.shaderGenerators::meshLineFragmentShader
    )

    /** the shaders that cut out the outline for every sample instead of for every pixel */
    private val perSampleShaderManager: ShadeStyleManager = ShadeStyleManager.fromGenerators(
        "mesh-line-per-sample",
        vsGenerator = Driver.instance.shaderGenerators::meshLineVertexShader,
        fsGenerator = { "#define OR_MESH_LINE_PER_SAMPLE\n" + Driver.instance.shaderGenerators.meshLineFragmentShader(it) }
    )

    /** the corners of the quad of a segment, see [corners] */
    private val cornerFormat = vertexFormat {
        attribute("corner", VertexElementType.VECTOR2_FLOAT32)
    }

    /** an instance holds a segment: the start is the position attribute */
    private val segmentFormat = vertexFormat {
        attribute("previous", VertexElementType.VECTOR3_FLOAT32)
        position(3)
        attribute("end", VertexElementType.VECTOR3_FLOAT32)
        attribute("next", VertexElementType.VECTOR3_FLOAT32)
        attribute("width", VertexElementType.FLOAT32)
        textureCoordinate(2)
        attribute("element", VertexElementType.FLOAT32)
        color(4)
    }

    private val cornerVertices = vertexBuffer(cornerFormat, 6, Session.root).apply {
        put { for (corner in 0 until 6) write(corners[corner * 2], corners[corner * 2 + 1]) }
    }

    private val manySegments = vertexBuffer(segmentFormat, 256 * 1024, Session.root)
    private val fewSegmentsCount = 170
    private val fewSegments = List(DrawerConfiguration.vertexBufferMultiBufferCount) {
        vertexBuffer(segmentFormat, fewSegmentsCount, Session.root)
    }
    private var counter = 0

    private val vertexFormats = listOf(cornerFormat)
    private val instanceFormats = listOf(segmentFormat)
    private val cornerVerticesList = listOf(cornerVertices)
    private val manySegmentsList = listOf(manySegments)
    private val fewSegmentsLists = fewSegments.map { listOf(it) }

    /** [segments] in a list */
    private fun listOfBuffer(segments: VertexBuffer): List<VertexBuffer> =
        if (segments === manySegments) manySegmentsList else fewSegmentsLists[fewSegments.indexOf(segments)]

    /** the style and stencil of the passes of [lineBlendOnce][DrawStyle.lineBlendOnce] draws, reused */
    private val blendOnceStyle = DrawStyle()
    private val blendOnceStencil = StencilStyle()
    private val defaultStencil = StencilStyle()

    /** the linear color of the last color [linear] converted */
    private var lastColor: ColorRGBa? = null
    private var lastLinearColor: ColorRGBa = ColorRGBa.TRANSPARENT

    /** [color] converted to linear, the conversion of the last color is reused */
    private fun linear(color: ColorRGBa): ColorRGBa {
        if (color !== lastColor) {
            lastColor = color
            lastLinearColor = color.toLinear()
        }
        return lastLinearColor
    }

    /** a buffer for [count] segments, or for as many as fit in a draw */
    private fun segments(count: Int): VertexBuffer {
        return if (count <= fewSegmentsCount) {
            counter++
            fewSegments[counter.mod(fewSegments.size)]
        } else {
            manySegments
        }
    }

    /**
     * Writes the segments of a draw, the segments are drawn when the buffer is full and when the writing ends
     */
    private inner class SegmentWriter(
        val drawStyle: DrawStyle,
        val shader: Shader,
        val segments: VertexBuffer,
        val blendOnce: Boolean
    ) {
        /** a segment in the plane z = 0 as it is written, the zeros of z and of the element stay */
        private val record = FloatArray(20)

        private val w = segments.shadow.writer().also { it.rewind() }
        private var segmentCount = 0

        /**
         * Writes the segment from [start] to [end], [previous] equals [start] for a segment without a join at its
         * start, [next] equals [end] for a segment without a join at its end
         */
        fun segment(
            previous: Vector3, start: Vector3, end: Vector3, next: Vector3,
            width: Float, u0: Double, u1: Double, element: Float, color: ColorRGBa
        ) {
            if (segmentCount == segments.vertexCount) {
                flush()
            }
            w.write(previous)
            w.write(start)
            w.write(end)
            w.write(next)
            w.write(width)
            w.write(u0.toFloat(), u1.toFloat())
            w.write(element)
            w.write(color)
            segmentCount++
        }

        /**
         * Writes the segment from ([sx], [sy]) to ([ex], [ey]) in the plane z = 0, between the points ([px], [py]) and
         * ([nx], [ny]), see [segment]. [u0] and [u1] are the lengths along the contour at its start and end.
         */
        fun planeSegment(
            px: Double, py: Double, sx: Double, sy: Double, ex: Double, ey: Double, nx: Double, ny: Double,
            width: Float, u0: Double, u1: Double, color: ColorRGBa
        ) {
            if (segmentCount == segments.vertexCount) {
                flush()
            }
            val r = record
            r[0] = px.toFloat(); r[1] = py.toFloat()
            r[3] = sx.toFloat(); r[4] = sy.toFloat()
            r[6] = ex.toFloat(); r[7] = ey.toFloat()
            r[9] = nx.toFloat(); r[10] = ny.toFloat()
            r[12] = width
            r[13] = u0.toFloat(); r[14] = u1.toFloat()
            r[16] = color.r.toFloat(); r[17] = color.g.toFloat(); r[18] = color.b.toFloat(); r[19] = color.alpha.toFloat()
            w.write(r)
            segmentCount++
        }

        fun flush() {
            if (segmentCount > 0) {
                segments.shadow.uploadElements(0, segmentCount)
                drawSegments(drawStyle, shader, segments, segmentCount, blendOnce)
            }
            w.rewind()
            segmentCount = 0
        }
    }

    /** screen widths are not scaled by the model and view transforms */
    private fun widthScale(drawContext: DrawContext, drawStyle: DrawStyle) =
        if (drawStyle.lineWidthMode == LineWidthMode.SCREEN) 1.0f else drawContext.modelViewScalingFactor.toFloat()

    private fun drawSegments(drawStyle: DrawStyle, shader: Shader, segments: VertexBuffer, segmentCount: Int, blendOnce: Boolean) {
        val buffers = listOfBuffer(segments)
        fun drawCall() = Driver.instance.drawInstances(
            shader, cornerVerticesList, buffers, DrawPrimitive.TRIANGLES, 0, 6, 0, segmentCount, verticesPerPatch = 0
        )
        if (!blendOnce || !RenderTarget.active.hasStencilBuffer) {
            shader.uniform("u_meshLineCoverageThreshold", -1.0f)
            drawCall()
            return
        }
        // like the strokes of the expansion drawer: the covered pixels are drawn where the stencil holds 0 and counted,
        // then the anti-aliased edges where it still holds 0, the stencil is reset to 0 afterwards
        val stencil = blendOnceStencil
        stencil.setFrom(defaultStencil)
        val localStyle = blendOnceStyle
        localStyle.setFrom(drawStyle)
        localStyle.stencil = stencil
        localStyle.frontStencil = stencil
        localStyle.backStencil = stencil
        shader.uniform("u_meshLineCoverageThreshold", 1.0f - 0.5f / 255.0f)
        stencil.stencilFunc(StencilTest.EQUAL, 0x00, 0xff)
        stencil.stencilOp(StencilOperation.KEEP, StencilOperation.KEEP, StencilOperation.INCREASE)
        Driver.instance.setState(localStyle)
        drawCall()

        shader.uniform("u_meshLineCoverageThreshold", -1.0f)
        stencil.stencilOp(StencilOperation.KEEP, StencilOperation.KEEP, StencilOperation.KEEP)
        Driver.instance.setState(localStyle)
        drawCall()

        localStyle.channelWriteMask = ChannelMask.NONE
        stencil.stencilFunc(StencilTest.ALWAYS, 0x00, 0xff)
        stencil.stencilOp(StencilOperation.ZERO, StencilOperation.ZERO, StencilOperation.ZERO)
        Driver.instance.setState(localStyle)
        drawCall()
        Driver.instance.setState(drawStyle)
    }

    /**
     * @param planeScale not 0 for strokes in the plane z = 0: the device pixels of a unit of the plane, negative when
     * the plane is mirrored, the widths of the segments are then in pixels of the target
     * @param bounds the bounds of strokes in the plane, see [expansionBounds]
     */
    private inline fun draw(
        drawContext: DrawContext,
        drawStyle: DrawStyle,
        segmentCount: Int,
        blendOnce: Boolean = drawStyle.lineBlendOnce,
        planeScale: Double = 0.0,
        bounds: Vector4 = Vector4.ZERO,
        write: SegmentWriter.() -> Unit
    ) {
        if (segmentCount == 0) return
        val segments = segments(segmentCount)
        val multisample = RenderTarget.active.multisample
        val perSample = !drawStyle.smooth && multisample is BufferMultisample.SampleCount && multisample.sampleCount > 1
        val shader = (if (perSample) perSampleShaderManager else shaderManager).shader(drawStyle.shadeStyle, vertexFormats, instanceFormats)
        shader.begin()
        drawContext.applyToShader(shader)
        drawStyle.applyToShader(shader)
        shader.uniform("u_meshLineJoin", drawStyle.lineJoin.ordinal)
        shader.uniform("u_meshLineCap", drawStyle.lineCap.ordinal)
        shader.uniform("u_meshLineWidthMode", if (planeScale != 0.0) LineWidthMode.SCREEN.ordinal else drawStyle.lineWidthMode.ordinal)
        shader.uniform("u_meshLinePlaneScale", planeScale.toFloat())
        shader.uniform("bounds", bounds)
        Driver.instance.setState(drawStyle)
        val writer = SegmentWriter(drawStyle, shader, segments, blendOnce)
        writer.write()
        writer.flush()
        shader.end()
    }

    /**
     * Draws line segments, every two consecutive points in [segments] are a segment
     * @param weights the stroke weights per segment, [DrawStyle.strokeWeight] for segments without a weight
     * @param colors the colors per segment, the last color or [DrawStyle.stroke] for segments without a color
     */
    fun drawLineSegments(
        drawContext: DrawContext, drawStyle: DrawStyle, segments: List<Vector3>,
        weights: List<Double> = emptyList(),
        colors: List<ColorRGBa> = emptyList()
    ) {
        val defaultColor = (colors.lastOrNull() ?: drawStyle.stroke)?.let { linear(it) } ?: ColorRGBa.TRANSPARENT
        draw(drawContext, drawStyle, segments.size / 2) {
            for (i in 0 until segments.size / 2) {
                val start = segments[2 * i]
                val end = segments[2 * i + 1]
                val width = weights.getOrElse(i) { drawStyle.strokeWeight }.toFloat() * widthScale(drawContext, drawStyle)
                val color = colors.getOrNull(i)?.let { linear(it) } ?: defaultColor
                segment(start, start, end, end, width, 0.0, 1.0, i.toFloat(), color)
            }
        }
    }

    /**
     * Draws line strips, a strip is closed when its entry in [closed] is true
     * @param weights the stroke weights per strip, [DrawStyle.strokeWeight] for strips without a weight
     * @param colors the colors per strip, the last color or [DrawStyle.stroke] for strips without a color
     */
    fun drawLineStrips(
        drawContext: DrawContext,
        drawStyle: DrawStyle,
        strips: List<List<Vector3>>,
        weights: List<Double> = emptyList(),
        colors: List<ColorRGBa> = emptyList(),
        closed: List<Boolean> = emptyList()
    ) {
        val defaultColor = (colors.lastOrNull() ?: drawStyle.stroke)?.let { linear(it) } ?: ColorRGBa.TRANSPARENT
        // repeated points have no direction, they would break the joins
        val points = ArrayList<List<Vector3>>(strips.size)
        for (index in strips.indices) {
            val strip = strips[index]
            var repeats = false
            for (i in 1 until strip.size) {
                if (strip[i] == strip[i - 1]) {
                    repeats = true
                    break
                }
            }
            // strips without repeated points are used as they are
            val distinct = if (repeats) strip.filterIndexed { i, p -> i == 0 || p != strip[i - 1] } else strip
            points.add(
                if (closed.getOrElse(index) { false } && distinct.size > 1 && distinct.first() == distinct.last()) {
                    distinct.subList(0, distinct.size - 1)
                } else distinct
            )
        }
        fun segmentCount(index: Int): Int {
            val n = points[index].size
            return if (n < 2) 0 else if (closed.getOrElse(index) { false } && n > 2) n else n - 1
        }

        draw(drawContext, drawStyle, points.indices.sumOf { segmentCount(it) }) {
            for (element in points.indices) {
                val strip = points[element]
                val segmentCount = segmentCount(element)
                if (segmentCount == 0) continue
                val stripClosed = segmentCount == strip.size
                val n = strip.size
                val width = weights.getOrElse(element) { drawStyle.strokeWeight }.toFloat() * widthScale(drawContext, drawStyle)
                val color = colors.getOrNull(element)?.let { linear(it) } ?: defaultColor

                var length = 0.0
                for (i in 0 until segmentCount) {
                    length += strip[i].distanceTo(strip[(i + 1) % n])
                }
                if (length == 0.0) length = 1.0

                var offset = 0.0
                for (i in 0 until segmentCount) {
                    val start = strip[i]
                    val end = strip[(i + 1) % n]
                    val previous = if (stripClosed) strip[(i - 1).mod(n)] else if (i > 0) strip[i - 1] else start
                    val next = if (stripClosed) strip[(i + 2) % n] else if (i + 2 < n) strip[i + 2] else end
                    val segmentLength = start.distanceTo(end)
                    segment(
                        previous, start, end, next, width,
                        offset / length, (offset + segmentLength) / length, element.toFloat(), color
                    )
                    offset += segmentLength
                }
            }
        }
    }

    /**
     * Draws the strokes of line segments in the plane z = 0 as the [ExpansionDrawer] draws them: with widths in units
     * of the plane and every pixel blended once. Every two consecutive points in [points] are a segment.
     *
     * @param weights the stroke weights of the segments, [DrawStyle.strokeWeight] when null
     * @param planeScale the device pixels of a unit of the plane, which the transforms scale uniformly, negative when
     * they mirror it
     * @param bounds the bounds that shade styles read positions in, see [expansionBounds]
     */
    fun drawStrokeSegments(
        drawContext: DrawContext, drawStyle: DrawStyle, points: List<Vector2>, weights: List<Double>?,
        planeScale: Double, bounds: Vector4
    ) {
        val color = drawStyle.stroke?.let { linear(it) } ?: ColorRGBa.TRANSPARENT
        val widthScale = abs(planeScale) / drawContext.contentScale
        val segmentCount = points.size / 2
        // a single segment cannot overlap itself
        draw(drawContext, drawStyle, segmentCount, segmentCount > 1, planeScale, bounds) {
            for (i in 0 until segmentCount) {
                val start = points[2 * i]
                val end = points[2 * i + 1]
                val width = ((weights?.get(i) ?: drawStyle.strokeWeight) * widthScale).toFloat()
                val dx = end.x - start.x
                val dy = end.y - start.y
                planeSegment(start.x, start.y, start.x, start.y, end.x, end.y, end.x, end.y, width, 0.0, sqrt(dx * dx + dy * dy), color)
            }
        }
    }

    /**
     * Draws the strokes of line strips in the plane z = 0, or of loops when they are [closed], as the
     * [ExpansionDrawer] draws them, see [drawStrokeSegments]. All points are corners, the strokes are centered on the
     * strips.
     *
     * @param weights the stroke weights of the strips, [DrawStyle.strokeWeight] when null
     */
    fun drawStrokes(
        drawContext: DrawContext, drawStyle: DrawStyle, strips: List<List<Vector2>>, closed: Boolean,
        weights: List<Double>?, planeScale: Double, bounds: Vector4
    ) {
        val color = drawStyle.stroke?.let { linear(it) } ?: ColorRGBa.TRANSPARENT
        val widthScale = abs(planeScale) / drawContext.contentScale
        // repeated points have no direction, they would break the joins
        val points = ArrayList<List<Vector2>>(strips.size)
        var total = 0
        for (index in strips.indices) {
            val strip = strips[index]
            var repeats = false
            for (i in 1 until strip.size) {
                if (strip[i] == strip[i - 1]) {
                    repeats = true
                    break
                }
            }
            val distinct = if (repeats) strip.filterIndexed { i, p -> i == 0 || p != strip[i - 1] } else strip
            val open = if (closed && distinct.size > 1 && distinct.first() == distinct.last()) {
                distinct.subList(0, distinct.size - 1)
            } else distinct
            points.add(open)
            total += planeSegmentCount(open.size, closed)
        }
        // a single segment cannot overlap itself
        draw(drawContext, drawStyle, total, total > 1, planeScale, bounds) {
            for (index in points.indices) {
                val strip = points[index]
                val n = strip.size
                val segmentCount = planeSegmentCount(n, closed)
                if (segmentCount == 0) continue
                val loop = segmentCount == n
                val width = ((weights?.get(index) ?: drawStyle.strokeWeight) * widthScale).toFloat()
                var offset = 0.0
                var previous = if (loop) strip[n - 1] else strip[0]
                var start = strip[0]
                for (i in 0 until segmentCount) {
                    val end = strip[if (i + 1 < n) i + 1 else 0]
                    val next = if (loop) strip[(i + 2) % n] else if (i + 2 < n) strip[i + 2] else end
                    val dx = end.x - start.x
                    val dy = end.y - start.y
                    val length = sqrt(dx * dx + dy * dy)
                    planeSegment(previous.x, previous.y, start.x, start.y, end.x, end.y, next.x, next.y, width, offset, offset + length, color)
                    offset += length
                    previous = start
                    start = end
                }
            }
        }
    }

    /** the number of segments of a strip of [pointCount] distinct points */
    private fun planeSegmentCount(pointCount: Int, closed: Boolean) =
        if (pointCount < 2) 0 else if (closed && pointCount > 2) pointCount else pointCount - 1

    private companion object {
        /**
         * The corners of the two triangles of a segment, pairs of the position along the segment (0 or 1) and across
         * the segment (-1 or 1)
         */
        val corners = floatArrayOf(0f, -1f, 1f, -1f, 1f, 1f, 0f, -1f, 1f, 1f, 0f, 1f)
    }
}
