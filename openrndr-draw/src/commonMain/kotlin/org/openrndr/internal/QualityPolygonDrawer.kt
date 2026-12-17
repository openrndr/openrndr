package org.openrndr.internal

import org.openrndr.draw.DrawContext
import org.openrndr.draw.DrawStyle
import org.openrndr.draw.LineJoin
import org.openrndr.math.Vector2
import org.openrndr.math.Vector4

/**
 * Class responsible for high-quality polygon rendering with support for advanced features such as
 * smooth fills, fringe widths, and customizable line joins.
 *
 * This class utilizes an internal expansion drawer for generating and rendering polygon expansions
 * based on the provided drawing context and styles. It supports both fill and stroke styles and
 * can handle complex polygon loops with corner definitions.
 */
class QualityPolygonDrawer {
    private val expansionDrawer = ExpansionDrawer()
    private val scratch = ExpansionScratch()
    private val devicePixels = DevicePixelMapCache()

    /** the expansions of convex polygons that [drawPolygons] draws with a single draw call */
    private val convexExpansions = ArrayList<Expansion>()

    /**
     * the expansions of the other polygons that [drawPolygons] draws with the passes of a single stenciled fill, and
     * their fringes, which follow the fills: the fills are drawn with one draw call, and so are the fringes
     */
    private val stenciledExpansions = ArrayList<Expansion>()
    private val stenciledFringes = ArrayList<Expansion>()

    /**
     * Draws a polygon based on the specified parameters including loops, corner settings, and a fringe width for smoothing.
     *
     * @param drawContext The drawing context containing render configurations and transformation matrices.
     * @param drawStyle The style settings including fill, stroke, and other visual customization options.
     * @param loops A list of closed loop paths represented as lists of `Vector2` points defining the edges of the polygon.
     * @param corners A list of lists indicating corner flags for each point in the loops. Defines if a corner is convex or concave.
     * @param fringeWidth A value specifying the fringe width for smoothing, primarily used in rendering filled polygons.
     * @param bounds The bounds that shade styles read positions in as `c_boundsPosition`, the position of the top-left
     *               corner and the size, by default the bounds of the loops.
     */
    fun drawPolygon(drawContext: DrawContext,
                    drawStyle: DrawStyle,
                    loops: List<List<Vector2>>,
                    corners: List<List<Boolean>>,
                    fringeWidth: Double,
                    bounds: Vector4 = expansionBounds(loops)) {

        if (drawStyle.fill != null && loops.isNotEmpty()) {
            // the fill is always anti-aliased, the stroke is drawn over it. A stroke does not necessarily cover the
            // edge of the fill: it can be thinner than a pixel, not be drawn at all (strokeWeight = 0), or lie
            // inside or outside of the outline
            scratch.reset()
            val pixels = if (drawStyle.smooth) devicePixels.of(drawContext) else null
            if (pixels != null) {
                // the fill is expanded in device pixels, so that its fringe is a pixel wide across every edge, however
                // the geometry is scaled, skewed or rotated, and mapped back
                val path = Path.fromLineLoops(loops, corners, scratch, pixels)
                val fillExpansions = path.expandFill(1.0, 1.0, LineJoin.BEVEL, 2.4)
                mapFromDevicePixels(fillExpansions, pixels)
                expansionDrawer.renderFill(drawContext, drawStyle, fillExpansions, path.convex, fringeWidth, bounds)
            } else {
                val path = Path.fromLineLoops(loops, corners, scratch)
                val fw = if (drawStyle.smooth) fringeWidth else 0.0
                val fillExpansions = path.expandFill(fw, fw, LineJoin.BEVEL, 2.4)
                expansionDrawer.renderFill(drawContext, drawStyle, fillExpansions, path.convex, fw, bounds)
            }
        }
    }

    /**
     * Draws every loop of [loops] as a polygon of its own, in their order, like [drawPolygon] draws them one by one.
     * Convex polygons that follow each other are drawn with a single draw call: they need no stencil, and a draw call
     * costs several times as much as expanding a small polygon.
     *
     * Shade styles read positions in the bounds of all loops as `c_boundsPosition`, not in those of their polygon.
     *
     * @param apart no polygon overlaps another: the order of the polygons doesn't matter then, all convex polygons
     * are drawn with one draw call and all others share the passes of a stenciled fill, which counts the windings of
     * polygons that overlap together
     */
    fun drawPolygons(
        drawContext: DrawContext,
        drawStyle: DrawStyle,
        loops: List<List<Vector2>>,
        corners: List<List<Boolean>>,
        fringeWidth: Double,
        apart: Boolean = false
    ) {
        if (drawStyle.fill == null || loops.isEmpty()) return
        // as in drawPolygon: in device pixels when possible
        val pixels = if (drawStyle.smooth) devicePixels.of(drawContext) else null
        val fw = if (pixels != null || drawStyle.smooth) fringeWidth else 0.0
        val bounds = expansionBounds(loops)
        val convex = convexExpansions
        val stenciled = stenciledExpansions
        convex.clear()
        stenciled.clear()
        stenciledFringes.clear()
        var pendingVertices = 0

        // draws what is waiting. The expansions lie in the scratch, which is reused once they are drawn
        fun draw() {
            if (convex.isNotEmpty()) {
                expansionDrawer.renderFill(drawContext, drawStyle, convex, true, fw, bounds)
                convex.clear()
            }
            if (stenciled.isNotEmpty()) {
                stenciled.addAll(stenciledFringes)
                expansionDrawer.renderFill(drawContext, drawStyle, stenciled, false, fw, bounds)
                stenciled.clear()
                stenciledFringes.clear()
            }
            pendingVertices = 0
            scratch.reset()
        }

        scratch.reset()
        for (index in loops.indices) {
            val path = Path.fromLineLoops(listOf(loops[index]), listOf(corners[index]), scratch, pixels)
            val expansions = if (pixels != null) {
                path.expandFill(1.0, 1.0, LineJoin.BEVEL, 2.4).also { mapFromDevicePixels(it, pixels) }
            } else {
                path.expandFill(fw, fw, LineJoin.BEVEL, 2.4)
            }
            for (i in expansions.indices) pendingVertices += expansions[i].vertexCount * 3
            if (path.convex) {
                convex.addAll(expansions)
            } else {
                for (i in expansions.indices) {
                    val expansion = expansions[i]
                    (if (expansion.type == ExpansionType.FRINGE) stenciledFringes else stenciled).add(expansion)
                }
            }
            // a polygon that is stenciled is drawn after the convex polygons before it, unless their order doesn't matter
            if ((!path.convex && !apart) || pendingVertices >= MAX_BATCH_VERTICES) {
                draw()
            }
        }
        draw()
    }

    private companion object {
        /** convex polygons are drawn when about this many vertices are waiting */
        const val MAX_BATCH_VERTICES = 1024 * 1024
    }

//    fun drawPolygons(drawContext: DrawContext,
//                     drawStyle: DrawStyle,
//                     loops: List<List<List<Vector2>>>,
//                     corners: List<List<List<Boolean>>>,
//                     fringeWidth: Double = 1.0) {
//
//        val fw = if (drawStyle.smooth) fringeWidth / 2.0 else 0.0
//        if (drawStyle.fill != null) {
//            val paths =
//                    loops.mapIndexed { loopIndex, loop ->
//                        Path.fromLineLoops(loop.mapIndexed { index, it ->
//                            it.let { it.subList(0, it.size) }
//                                .let { if (index == 0) it else it.reversed() }
//                        }, corners[loopIndex])
//                    }
//            val fillExpansions = paths.flatMap { path -> path.expandFill(fw, 0.25, drawStyle.lineJoin, 2.4) }
//            expansionDrawer.renderFills(drawContext, drawStyle, fillExpansions, fw)
//        }
//    }

}
