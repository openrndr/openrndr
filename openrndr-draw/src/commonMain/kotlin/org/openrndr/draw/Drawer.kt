@file:Suppress("unused")

package org.openrndr.draw

import org.openrndr.collections.pop
import org.openrndr.collections.push
import org.openrndr.color.ColorRGBa
import org.openrndr.draw.boundary.BoundaryDrawer
import org.openrndr.draw.windfoil.WindfoilDrawer
import org.openrndr.internal.*
import org.openrndr.math.Matrix44
import org.openrndr.math.Vector2
import org.openrndr.math.Vector3
import org.openrndr.math.fmaDot
import org.openrndr.math.transforms.rotate
import org.openrndr.math.transforms.rotateZ
import org.openrndr.shape.*
import kotlin.contracts.ExperimentalContracts
import kotlin.contracts.contract
import kotlin.jvm.JvmName
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sqrt
import org.openrndr.math.transforms.lookAt as _lookAt
import org.openrndr.math.transforms.ortho as _ortho
import org.openrndr.math.transforms.perspective as _perspective


/**
 * Represents the target of a transformation within a graphical or computational system.
 *
 * The enumeration contains the following values:
 * - MODEL: Targeting the model transformation, which typically applies to object-space transformations.
 * - VIEW: Targeting the view transformation, which determines the position and orientation of the camera or observer.
 * - PROJECTION: Targeting the projection transformation, which handles the conversion of 3D space to a 2D representation.
 */
@Suppress("MemberVisibilityCanPrivate")

enum class TransformTarget {
    MODEL,
    VIEW,
    PROJECTION
}


/**
 * The `Drawer` class is a utility that provides various drawing operations such as drawing shapes,
 * transformations, and managing drawing states in a graphical rendering context.
 * It serves as the primary interface for rendering graphics and provides control
 * for styling and transformations.
 */
@Suppress("MemberVisibilityCanPrivate", "unused")
class Drawer(val driver: Driver) {

    /**
     * The bounds of the drawable area as a [Rectangle]
     */
    val bounds: Rectangle
        get() {
            val target = RenderTarget.active
            val cached = cachedBounds
            return if (cached != null && cached.width == target.width * 1.0 && cached.height == target.height * 1.0) {
                cached
            } else {
                Rectangle(Vector2(0.0, 0.0), target.width * 1.0, target.height * 1.0).also { cachedBounds = it }
            }
        }

    /** the last [bounds], reused while the size of the active render target does not change */
    private var cachedBounds: Rectangle? = null

    private val drawStyles = ArrayDeque<DrawStyle>().apply {
        addLast(DrawStyle())
    }
    private var rectangleDrawer = RectangleDrawer()
    private var vertexBufferDrawer = VertexBufferDrawer()


    private val circleDrawer = CircleDrawer()
    private var pointDrawer = PointDrawer()
    private var imageDrawer = ImageDrawer()
    private var fastLineDrawer = PerformanceLineDrawer()
    private val meshLineDrawer by lazy { MeshLineDrawer() }
    private var qualityLineDrawer = QualityLineDrawer { meshLineDrawer }
    private var qualityPolygonDrawer = QualityPolygonDrawer()

    val fontImageMapDrawer = FontImageMapDrawer()
    /**
     * The drawer for boundaries of shapes and glyphs, a [WindfoilDrawer]. Maps for it are created with
     * [BoundaryDrawer.createMap].
     */
    val boundaryDrawer: BoundaryDrawer by lazy { WindfoilDrawer() }

    private val modelStack = ArrayDeque<Matrix44>()
    private val viewStack = ArrayDeque<Matrix44>()
    private val projectionStack = ArrayDeque<Matrix44>()

    val width: Int get() = RenderTarget.active.width
    val height: Int get() = RenderTarget.active.height

    /** the scaling factors are computed when they are needed after the model or view matrix changed */
    private var scalingFactorsDirty = false
    private var modelViewScalingFactorValue = 1.0
    private var planeScalingFactorValue = 1.0

    private val modelViewScalingFactor: Double
        get() {
            if (scalingFactorsDirty) updateScalingFactors()
            return modelViewScalingFactorValue
        }

    private val modelViewScaling: Double
        get() {
            return modelViewScalingFactor * RenderTarget.active.contentScale
        }

    /**
     * The scale of the plane z = 0 by the model and view matrices: the square root of the scale of areas, falls back
     * to [modelViewScalingFactor] when the plane is seen edge-on
     */
    private val planeScalingFactor: Double
        get() {
            if (scalingFactorsDirty) updateScalingFactors()
            return planeScalingFactorValue
        }

    /**
     * The scale of the plane z = 0 in device pixels, the fringes of shapes, contours and lines are a device pixel wide
     * where their geometry is scaled uniformly
     */
    private val planeScaling: Double
        get() = planeScalingFactor * RenderTarget.active.contentScale

    private fun updateScalingFactors() {
        scalingFactorsDirty = false
        val v = view
        val m = model
        // the upper left 3x3 of view * model, as Matrix44.times computes it
        val c0r0: Double; val c1r0: Double; val c2r0: Double
        val c0r1: Double; val c1r1: Double; val c2r1: Double
        val c0r2: Double; val c1r2: Double; val c2r2: Double
        if (v === Matrix44.IDENTITY || m === Matrix44.IDENTITY) {
            val r = if (v === Matrix44.IDENTITY) m else v
            c0r0 = r.c0r0; c1r0 = r.c1r0; c2r0 = r.c2r0
            c0r1 = r.c0r1; c1r1 = r.c1r1; c2r1 = r.c2r1
            c0r2 = r.c0r2; c1r2 = r.c1r2; c2r2 = r.c2r2
        } else {
            c0r0 = fmaDot(v.c0r0, m.c0r0, v.c1r0, m.c0r1, v.c2r0, m.c0r2, v.c3r0, m.c0r3)
            c1r0 = fmaDot(v.c0r0, m.c1r0, v.c1r0, m.c1r1, v.c2r0, m.c1r2, v.c3r0, m.c1r3)
            c2r0 = fmaDot(v.c0r0, m.c2r0, v.c1r0, m.c2r1, v.c2r0, m.c2r2, v.c3r0, m.c2r3)
            c0r1 = fmaDot(v.c0r1, m.c0r0, v.c1r1, m.c0r1, v.c2r1, m.c0r2, v.c3r1, m.c0r3)
            c1r1 = fmaDot(v.c0r1, m.c1r0, v.c1r1, m.c1r1, v.c2r1, m.c1r2, v.c3r1, m.c1r3)
            c2r1 = fmaDot(v.c0r1, m.c2r0, v.c1r1, m.c2r1, v.c2r1, m.c2r2, v.c3r1, m.c2r3)
            c0r2 = fmaDot(v.c0r2, m.c0r0, v.c1r2, m.c0r1, v.c2r2, m.c0r2, v.c3r2, m.c0r3)
            c1r2 = fmaDot(v.c0r2, m.c1r0, v.c1r2, m.c1r1, v.c2r2, m.c1r2, v.c3r2, m.c1r3)
            c2r2 = fmaDot(v.c0r2, m.c2r0, v.c1r2, m.c2r1, v.c2r2, m.c2r2, v.c3r2, m.c2r3)
        }
        // the length of the upper left 3x3 times Vector3.UNIT_XYZ, as Matrix33.times computes it
        val u = Vector3.UNIT_XYZ
        val x = u.x * c0r0 + u.y * c1r0 + u.z * c2r0
        val y = u.x * c0r1 + u.y * c1r1 + u.z * c2r1
        val z = u.x * c0r2 + u.y * c1r2 + u.z * c2r2
        modelViewScalingFactorValue = sqrt(x * x + y * y + z * z)
        val areaScale = abs(c0r0 * c1r1 - c1r0 * c0r1)
        planeScalingFactorValue = if (areaScale > 1E-12) sqrt(areaScale) else modelViewScalingFactorValue
    }


    /**
     * Represents the transformation matrix of a model.
     *
     * This variable holds a 4x4 matrix (`Matrix44`) that defines the current
     * transformation state of the model, such as translation, rotation,
     * and scaling. It defaults to the identity matrix (`Matrix44.IDENTITY`).
     *
     * When this variable is updated, it automatically recalculates the
     * `modelViewScalingFactor` using the product of the view matrix and
     * the updated model matrix. The scaling factor is derived from the
     * length of the transformed unit vector, providing a measure of
     * scaling applied along all axes.
     */
    var model: Matrix44 = Matrix44.IDENTITY
        set(value) {
            field = value
            scalingFactorsDirty = true
            contextDirty = true
        }


    /**
     * Represents the transformation matrix for the view in a 3D rendering context.
     *
     * This matrix is used to define the position, orientation, and scaling of the view.
     * When updated, it recalculates the `modelViewScalingFactor` based on the current
     * view and model matrices to account for changes in scaling.
     */
    var view: Matrix44 = Matrix44.IDENTITY
        set(value) {
            field = value
            scalingFactorsDirty = true
            contextDirty = true
        }


    /**
     * Represents a 4x4 transformation matrix used for projection in graphics rendering.
     * Typically utilized in 3D rendering to define views, perspectives, or transformations.
     * Defaults to the identity matrix, meaning no transformation is applied.
     */
    var projection: Matrix44 = Matrix44.IDENTITY
        set(value) {
            field = value
            contextDirty = true
        }

    /** the last [context], reused while the matrices and the size and content scale of the target do not change */
    private var cachedContext: DrawContext? = null
    private var contextTarget: RenderTarget? = null
    private var contextDirty = true


    /**
     * Provides the current drawing context for rendering operations. This includes information
     * about the model matrix, view matrix, projection matrix, the active render target's dimensions,
     * content scale, and the model-view scaling factor. The provided context is dynamically
     * derived based on the active rendering state.
     */
    val context: DrawContext
        get() {
            val target = RenderTarget.active
            val cached = cachedContext
            if (cached != null && !contextDirty && target === contextTarget && cached.width == target.width &&
                cached.height == target.height && cached.contentScale == target.contentScale
            ) {
                return cached
            }
            return DrawContext(
                model,
                view,
                projection,
                target.width,
                target.height,
                target.contentScale,
                modelViewScalingFactor
            ).also {
                cachedContext = it
                contextTarget = target
                contextDirty = false
            }
        }

    /**
     * Represents the style settings used for drawing operations.
     * This variable specifies how shapes or paths should be rendered,
     * such as stroke, fill, or other stylistic configurations.
     */
    var drawStyle = DrawStyle()


    /**
     * @see isolatedWithTarget
     * @see isolated
     */
    fun withTarget(target: RenderTarget, action: Drawer.() -> Unit) {
        target.bind()
        this.action()
        target.unbind()
    }

    /**
     *  Resets state stacks and load default values for draw style and transformations.
     *  This destroys the state stacks, consider using defaults() instead of reset()
     *  @see defaults
     */
    @Deprecated("reset is considered harmful, use defaults()")
    fun reset() {
        viewStack.clear()
        modelStack.clear()
        projectionStack.clear()
        drawStyles.clear()
        defaults()
    }

    /**
     * Loads default values for draw style and transformations
     */
    fun defaults() {
        drawStyle = DrawStyle()
        ortho()
        view = Matrix44.IDENTITY
        model = Matrix44.IDENTITY
    }

    /**
     * Sets the [projection] matrix to orthogonal using the sizes of a [RenderTarget]
     * @param renderTarget the render target to take the sizes from
     */
    fun ortho(renderTarget: RenderTarget) {
        ortho(0.0, renderTarget.width.toDouble(), renderTarget.height.toDouble(), 0.0, -1.0, 1.0)
    }

    /**
     * Sets the [projection] matrix to orthogonal using the drawer's current size
     */
    fun ortho() {
        ortho(0.0, width.toDouble(), height.toDouble(), 0.0, -1.0, 1.0)
    }

    /**
     * Sets the [projection] matrix to orthogonal using [left], [right], [bottom], [top], [near], [far]
     *
     * Usage example:
     * ```
     * drawer.ortho(left = 0.0, right = 100.0, bottom = 100.0, top = 0.0, near = -1.0, far = 1.0)
     * ```
     * @param left left value
     * @param right right value
     * @param bottom bottom value
     * @param top top value
     * @param near near value
     * @param far far value
     * @see perspective
     */
    fun ortho(left: Double, right: Double, bottom: Double, top: Double, near: Double, far: Double) {
        projection = _ortho(left, right, bottom, top, near, far)
    }

    /**
     *  Sets the projection to a perspective projection matrix
     *
     *  [fovY] Y field of view in degrees
     *  [aspectRatio] lens aspect aspectRatio
     *  [zNear] The distance to the zNear clipping plane along the -Z axis.
     *  [zFar]The distance to the zFar clipping plane along the -Z axis.
     *  @see ortho
     */
    fun perspective(fovY: Double, aspectRatio: Double, zNear: Double, zFar: Double) {
        projection = _perspective(fovY, aspectRatio, zNear, zFar)
    }

    /**
     * Rotates a transform to look at a given target point in 3D space.
     *
     * Usage example:
     * ```
     * drawer.lookAt(from = Vector3(0.0, 0.0, 10.0), to = Vector3.ZERO, up = Vector3.UNIT_Y)
     * ```
     * @param from The starting point of the look-at operation as a Vector3.
     * @param to The target point to look at as a Vector3.
     * @param up The "up" direction as a Vector3, defaulting to UNIT_Y.
     * @param target The transformation target, defaulting to TransformTarget.VIEW.
     */
    fun lookAt(
        from: Vector3,
        to: Vector3,
        up: Vector3 = Vector3.UNIT_Y,
        target: TransformTarget = TransformTarget.VIEW
    ) {
        multiply(target, _lookAt(from, to, up))
    }

    /**
     * Scales the target transformation uniformly along all axes by the given scalar value.
     *
     * @param s The scalar value by which to scale the transformation.
     * @param target The target transformation to be scaled. Defaults to the MODEL transformation.
     */
    fun scale(s: Double, target: TransformTarget = TransformTarget.MODEL) {
        scale(s, s, s, target)
    }

    /**
     * Applies non-uniform scale to the model matrix
     * @param x the scaling factor for the x-axis
     * @param y the scaling factor for the y-axis
     */
    fun scale(x: Double, y: Double, target: TransformTarget = TransformTarget.MODEL) {
        scale(x, y, 1.0, target)
    }

    /**
     * Scales a transformation matrix by the specified factors along the x, y, and z axes.
     *
     * @param x The scale factor along the x-axis.
     * @param y The scale factor along the y-axis.
     * @param z The scale factor along the z-axis.
     * @param target The transformation target to which the scaling is applied. Defaults to TransformTarget.MODEL.
     */
    fun scale(x: Double, y: Double, z: Double, target: TransformTarget = TransformTarget.MODEL) {
        setMatrix(target, matrix(target).timesScale(x, y, z))
    }

    /**
     * Applies a translation transformation to the specified target.
     *
     * @param t The translation vector to apply.
     * @param target The transformation target to which the translation is applied. Defaults to TransformTarget.MODEL.
     */
    fun translate(t: Vector2, target: TransformTarget = TransformTarget.MODEL) {
        translate(t.x, t.y, 0.0, target)
    }


    /**
     * Applies a translation transformation to the specified target.
     *
     * @param t The translation vector that specifies the direction and magnitude of the transformation.
     * @param target The transformation target to which the translation is applied. Defaults to TransformTarget.MODEL.
     */
    fun translate(t: Vector3, target: TransformTarget = TransformTarget.MODEL) {
        translate(t.x, t.y, t.z, target)
    }

    /**
     * Translates a point or object by the given x and y offsets.
     *
     * @param x The x-axis offset by which the object is translated.
     * @param y The y-axis offset by which the object is translated.
     * @param target The transformation target that determines the coordinate system to apply the translation in (default is TransformTarget.MODEL).
     */
    fun translate(x: Double, y: Double, target: TransformTarget = TransformTarget.MODEL) {
        translate(x, y, 0.0, target)
    }

    /**
     * Translates the target by the specified x, y, and z values.
     * Usage example:
     * ```
     * drawer.translate(1.0, 1.0, 1.0)
     * ```
     * @param x The translation value along the X-axis.
     * @param y The translation value along the Y-axis.
     * @param z The translation value along the Z-axis.
     * @param target The target of the transformation. Defaults to TransformTarget.MODEL.
     */
    fun translate(x: Double, y: Double, z: Double, target: TransformTarget = TransformTarget.MODEL) {
        setMatrix(target, matrix(target).timesTranslate(x, y, z))
    }


    /**
     * Rotates the target by the specified angle in degrees around the Z-axis.
     *
     * Usage example:
     * ```
     * // rotate around the point at (100.0, 100.0)
     * drawer.translate(100.0, 100.0)
     * drawer.rotate(45.0)
     * drawer.translate(-100.0, -100.0)
     * ```
     * @param rotationInDegrees The angle in degrees by which to rotate.
     * @param target The target object to apply the rotation to. Defaults to TransformTarget.MODEL.
     */
    fun rotate(rotationInDegrees: Double, target: TransformTarget = TransformTarget.MODEL) {
        multiply(target, Matrix44.rotateZ(rotationInDegrees))
    }


    /**
     * Rotates a transformation using the specified axis and angle in degrees,
     * applying the rotation to the given transformation target.
     *
     * @param axis the axis of rotation represented as a 3D vector.
     * @param rotationInDegrees the angle of rotation in degrees.
     * @param target the transformation target to which the rotation is applied;
     * defaults to TransformTarget.MODEL.
     */
    fun rotate(axis: Vector3, rotationInDegrees: Double, target: TransformTarget = TransformTarget.MODEL) {
        multiply(target, Matrix44.rotate(axis, rotationInDegrees))
    }


    /**
     * Clears the current drawing buffer with the specified color.
     *
     * Usage example:
     * ```
     * drawer.clear(ColorRGBa.PINK)
     * ```
     * @param color The color used to clear the buffer. It is an instance of ColorRGBa.
     */
    fun clear(color: ColorRGBa) {
        driver.clear(color)
    }

    /**
     * Push the active draw style on the draw style stack
     * @see drawStyle
     * @see popStyle
     */
    fun pushStyle(): DrawStyle = drawStyles.push(drawStyle.deepCopy())

    /**
     * Pop the draw style from the draw style stack
     * @see drawStyle
     * @see popStyle
     */
    fun popStyle() {
        // the popped style is no longer on the stack, it becomes the draw style
        drawStyle = drawStyles.pop()
    }

    /**
     * Pushes the current view onto the view stack and returns the top entry
     * of the stack after the push operation.
     *
     * @return The top entry of the view stack after the view has been pushed.
     */
    fun pushView(): Matrix44 = viewStack.push(view)
    fun popView() {
        view = viewStack.pop()
    }

    fun pushModel(): Matrix44 = modelStack.push(model)
    fun popModel() {
        model = modelStack.pop()
    }

    /**
     * Push the active projection matrix on the projection state stack
     */
    fun pushProjection(): Matrix44 = projectionStack.push(projection)

    /**
     * Pop the active projection matrix from the projection state stack
     */
    fun popProjection() {
        projection = projectionStack.pop()
    }

    /**
     * Push the active model, view and projection matrices on their respective stacks
     * @see pushTransforms
     * @see popTransforms
     * @see isolated
     * @see isolatedWithTarget
     */
    fun pushTransforms() {
        pushModel()
        pushView()
        pushProjection()
    }

    /**
     * Pop the active the model, view and projection matrices from their respective stacks
     * @see pushTransforms
     * @see popTransforms
     * @see isolated
     * @see isolatedWithTarget
     */
    fun popTransforms() {
        popModel()
        popView()
        popProjection()
    }

    var depthWrite: Boolean
        set(value) {
            drawStyle.depthWrite = value
        }
        get() = drawStyle.depthWrite

    var cullTestPass: CullTestPass
        set(value) {
            drawStyle.cullTestPass = value
        }
        get() = drawStyle.cullTestPass

    var depthTestPass: DepthTestPass
        set(value) {
            drawStyle.depthTestPass = value
        }
        get() = drawStyle.depthTestPass


    var shadeStyle: ShadeStyle?
        set(value) {
            drawStyle.shadeStyle = value
        }
        get() = drawStyle.shadeStyle

    /**
     * The active fill color
     * @see stroke
     */
    var fill: ColorRGBa?
        set(value) {
            drawStyle.fill = value
        }
        get() = drawStyle.fill

    /**
     * The active stroke color
     * @see fill
     * @see strokeWeight
     */
    var stroke: ColorRGBa?
        set(value) {
            drawStyle.stroke = value
        }
        get() = drawStyle.stroke

    /**
     * The active stroke weight
     * @see stroke
     * @see lineCap
     * @see lineJoin
     */
    var strokeWeight: Double
        set(value) {
            drawStyle.strokeWeight = value
        }
        get() = drawStyle.strokeWeight

    /**
     * The position of the stroke relative to the outline of closed geometry: circles, rectangles and closed contours
     * and shapes. Open geometry is always stroked centered.
     * @see strokeWeight
     * @see stroke
     */
    var strokeAlignment: StrokeAlignment
        set(value) {
            drawStyle.strokeAlignment = value
        }
        get() = drawStyle.strokeAlignment

    /**
     * The rule that determines which parts of shapes and contours are filled where their contours overlap, or where a
     * contour overlaps itself: [FillRule.NON_ZERO] fills where the contours wind around a point, [FillRule.EVEN_ODD]
     * fills where an odd number of contours surround a point. Like the `fill-rule` of SVG.
     * @see fill
     */
    var fillRule: FillRule
        set(value) {
            drawStyle.fillRule = value
        }
        get() = drawStyle.fillRule

    /**
     * The order in which the fill and the stroke of shapes, contours, circles, rectangles and text are painted, like
     * the `paint-order` of SVG. With [PaintOrder.STROKE_FILL] the fill is painted over the stroke, a centered stroke
     * shows outside of the outline only.
     * @see fill
     * @see stroke
     */
    var paintOrder: PaintOrder
        set(value) {
            drawStyle.paintOrder = value
        }
        get() = drawStyle.paintOrder

    /**
     * The active line cap method
     * @see strokeWeight
     * @see stroke
     * @see lineJoin
     */
    var lineCap: LineCap
        set(value) {
            drawStyle.lineCap = value
        }
        get() = drawStyle.lineCap


    /**
     * The active line join method
     * @see strokeWeight
     * @see stroke
     * @see lineCap
     */
    var lineJoin: LineJoin
        set(value) {
            drawStyle.lineJoin = value
        }
        get() = drawStyle.lineJoin

    /**
     * When two line segments meet at a sharp angle and miter joins have been specified for [lineJoin],
     * it is possible for the miter to extend far beyond the thickness of the line stroking the path.
     * The miterlimit imposes a limit on the ratio of the miter length to the [strokeWeight].
     */
    var miterLimit: Double
        set(value) {
            drawStyle.miterLimit = value
        }
        get() = drawStyle.miterLimit

    /**
     * The active fontmap, default is null
     */
    var fontMap: FontMap?
        set(value) {
            drawStyle.fontMap = value
        }
        get() {
            if (drawStyle.fontMap == null) {
                drawStyle.fontMap = defaultFontMap
            }
            return drawStyle.fontMap
        }

    /**
     * Draws a rectangle based on the specified properties.
     *
     * Usage example:
     * ```
     * drawer.fill = ColorRGBa.PINK
     * drawer.stroke = null
     * drawer.rectangle(Rectangle(10.0, 10.0, 100.0, 100.0))
     * ```
     * @param rectangle The Rectangle object containing the x and y coordinates, width, and height of the rectangle.
     */
    fun rectangle(rectangle: Rectangle) {
        rectangleDrawer.drawRectangle(context, drawStyle, rectangle.x, rectangle.y, rectangle.width, rectangle.height)
    }

    /**
     * Draws a rectangle on the canvas based on the provided position and dimensions.
     *
     * @param x The x-coordinate of the top-left corner of the rectangle.
     * @param y The y-coordinate of the top-left corner of the rectangle.
     * @param width The width of the rectangle.
     * @param height The height of the rectangle. Defaults to the value of width if not specified.
     */
    fun rectangle(x: Double, y: Double, width: Double, height: Double = width) {
        rectangleDrawer.drawRectangle(context, drawStyle, x, y, width, height)
    }

    /**
     * Draws a rectangle on the canvas using the specified parameters.
     *
     * @param corner The top-left corner of the rectangle represented as a Vector2 object.
     * @param width The width of the rectangle.
     * @param height The height of the rectangle. If not specified, it defaults to the width, creating a square.
     */
    fun rectangle(corner: Vector2, width: Double, height: Double = width) {
        rectangleDrawer.drawRectangle(context, drawStyle, corner.x, corner.y, width, height)
    }

    /**
     * The draw style for raw rectangles: fill only, hard edges
     */
    private fun rawRectangleStyle(): DrawStyle {
        rawRectangleStyle.setFrom(drawStyle)
        rawRectangleStyle.stroke = null
        rawRectangleStyle.smooth = false
        return rawRectangleStyle
    }

    /** the style of raw rectangles, reused */
    private val rawRectangleStyle = DrawStyle()

    /**
     * Draws a raw rectangle: a quad that covers exactly the pixels whose centers lie inside the rectangle, without
     * anti-aliasing and without a stroke. Use raw rectangles to run shade styles over a region of pixels, for
     * computation or blitting, where [rectangle] would anti-alias the edges and draw outside of the rectangle.
     *
     * Shade styles see the same inputs as for [rectangle], `c_boundsPosition` spans `[0, 1]` over the rectangle.
     *
     * @param rectangle the rectangle to draw
     */
    fun rawRectangle(rectangle: Rectangle) {
        rectangleDrawer.drawRectangle(context, rawRectangleStyle(), rectangle.x, rectangle.y, rectangle.width, rectangle.height)
    }

    /**
     * Draws a raw rectangle, see [rawRectangle]
     *
     * @param x The x-coordinate of the top-left corner of the rectangle.
     * @param y The y-coordinate of the top-left corner of the rectangle.
     * @param width The width of the rectangle.
     * @param height The height of the rectangle. Defaults to the value of width if not specified.
     */
    fun rawRectangle(x: Double, y: Double, width: Double, height: Double = width) {
        rectangleDrawer.drawRectangle(context, rawRectangleStyle(), x, y, width, height)
    }

    /**
     * Draws a raw rectangle, see [rawRectangle]
     *
     * @param corner The top-left corner of the rectangle.
     * @param width The width of the rectangle.
     * @param height The height of the rectangle. Defaults to the value of width if not specified.
     */
    fun rawRectangle(corner: Vector2, width: Double, height: Double = width) {
        rectangleDrawer.drawRectangle(context, rawRectangleStyle(), corner.x, corner.y, width, height)
    }

    /**
     * Draws raw rectangles, see [rawRectangle]
     *
     * @param rectangles the rectangles to draw
     */
    fun rawRectangles(rectangles: List<Rectangle>) {
        rectangleDrawer.drawRectangles(context, rawRectangleStyle(), rectangles)
    }

    /**
     * Draws raw rectangles, see [rawRectangle]
     *
     * @param positions the top-left corners of the rectangles
     * @param width The width of each rectangle.
     * @param height The height of each rectangle. Defaults to the value of the width parameter.
     */
    fun rawRectangles(positions: List<Vector2>, width: Double, height: Double = width) {
        rectangleDrawer.drawRectangles(context, rawRectangleStyle(), positions, width, height)
    }

    /**
     * Draws raw rectangles, see [rawRectangle]
     *
     * @param positions the top-left corners of the rectangles
     * @param dimensions the dimensions of the rectangles
     */
    fun rawRectangles(positions: List<Vector2>, dimensions: List<Vector2>) {
        rectangleDrawer.drawRectangles(context, rawRectangleStyle(), positions, dimensions)
    }

    /**
     * Draws a set of rectangles based on the given positions and dimensions.
     *
     * @param positions A list of Vector2 objects representing the positions where rectangles will be drawn.
     * @param width The width of each rectangle.
     * @param height The height of each rectangle. Defaults to the value of the width parameter.
     */
    fun rectangles(positions: List<Vector2>, width: Double, height: Double = width) {
        rectangleDrawer.drawRectangles(context, drawStyle, positions, width, height)
    }

    /**
     * Draws multiple rectangles based on the specified positions and dimensions.
     *
     * @param positions A list of Vector2 representing the positions of the rectangles.
     * @param dimensions A list of Vector2 representing the dimensions (width and height) of the rectangles.
     */
    fun rectangles(positions: List<Vector2>, dimensions: List<Vector2>) {
        rectangleDrawer.drawRectangles(context, drawStyle, positions, dimensions)
    }

    /**
     * Draws a list of rectangles on the specified context using the given draw style.
     *
     * @param rectangles A list of Rectangle objects to be drawn.
     */
    fun rectangles(rectangles: List<Rectangle>) {
        rectangleDrawer.drawRectangles(context, drawStyle, rectangles)
    }

    /**
     * Draws a specified number of rectangles from the given rectangle batch.
     *
     * @param batch The batch of rectangles to be drawn.
     * @param count The number of rectangles to draw from the batch. Defaults to the size of the batch.
     */
    fun rectangles(batch: RectangleBatch, count: Int = batch.size) {
        rectangleDrawer.drawRectangles(context, drawStyle, batch, count)
    }

    /**
     * Facilitates the construction and rendering of rectangles in a batch process.
     *
     * @param build A lambda function with receiver of type `RectangleBatchBuilder` to define
     * the attributes and properties of the rectangles to be drawn.
     */
    fun rectangles(build: RectangleBatchBuilder.() -> Unit) {
        val batchBuilder = builder(rectangleBatchBuilder) { RectangleBatchBuilder(this) }
        try {
            batchBuilder.build()
            val batch = rectangleDrawer.batchFor(batchBuilder.entries.size)
            batchBuilder.batch(batch)
            rectangleDrawer.drawRectangles(context, drawStyle, batch, batchBuilder.entries.size)
        } finally {
            batchBuilder.building = false
        }
    }

    private val rectangleBatchBuilder = RectangleBatchBuilder(this)
    private val circleBatchBuilder = CircleBatchBuilder(this)
    private val pointBatchBuilder = PointBatchBuilder(this)

    /**
     * The builder of the drawer, reset, or a new builder when it is building a batch already: batches built while
     * building a batch
     */
    private inline fun <T : BatchBuilder> builder(builder: T, create: () -> T): T {
        val result = if (builder.building) create() else builder.also { it.reset() }
        result.building = true
        return result
    }

    /**
     * Draws a point in a 2D or 3D space.
     *
     * @param x The x-coordinate of the point.
     * @param y The y-coordinate of the point.
     * @param z The z-coordinate of the point. Defaults to 0.0 for 2D points.
     */
    fun point(x: Double, y: Double, z: Double = 0.0) {
        pointDrawer.drawPoint(context, drawStyle, x, y, z)
    }

    /**
     * Draws a point on the canvas at the specified vector's coordinates.
     *
     * @param vector The 2D vector containing the x and y coordinates where the point will be drawn.
     */
    fun point(vector: Vector2) {
        pointDrawer.drawPoint(context, drawStyle, vector.x, vector.y, 0.0)
    }

    /**
     * Draws a point in 3D space using the specified vector.
     *
     * @param vector The 3D vector containing the coordinates (x, y, z) of the point to be drawn.
     */
    fun point(vector: Vector3) {
        pointDrawer.drawPoint(context, drawStyle, vector.x, vector.y, vector.z)
    }

    /**
     * Draws a list of 2D points using the specified context and draw style.
     *
     * @param points The list of 2D points to be drawn, represented as Vector2 objects.
     */
    @JvmName("points2D")
    fun points(points: List<Vector2>) {
        pointDrawer.drawPoints(context, drawStyle, points)
    }

    /**
     * Draws a list of 3D points using the specified drawing style and context.
     *
     * @param points The list of 3D points to be drawn.
     */
    @JvmName("points3D")
    fun points(points: List<Vector3>) {
        pointDrawer.drawPoints(context, drawStyle, points)
    }

    /**
     * Draws a batch of points using the provided configuration builder.
     *
     * @param build A lambda with receiver of type PointBatchBuilder that is used
     *              to configure the batch of points to be drawn.
     */
    fun points(build: PointBatchBuilder.() -> Unit) {
        val batchBuilder = builder(pointBatchBuilder) { PointBatchBuilder(this) }
        try {
            batchBuilder.build()
            val batch = pointDrawer.batchFor(batchBuilder.entries.size)
            batchBuilder.batch(batch)
            pointDrawer.drawPoints(context, drawStyle, batch, batchBuilder.entries.size)
        } finally {
            batchBuilder.building = false
        }
    }

    /**
     * Draws a specified number of points from the given point batch.
     *
     * @param batch The batch of points to be drawn.
     * @param count The number of points to draw from the batch. If not specified, it defaults to the size of the batch.
     */
    fun points(batch: PointBatch, count: Int = batch.size) {
        pointDrawer.drawPoints(context, drawStyle, batch, count)
    }

    /**
     * Draws a circle with the specified parameters.
     *
     * @param x The x-coordinate of the center of the circle.
     * @param y The y-coordinate of the center of the circle.
     * @param radius The radius of the circle.
     */
    fun circle(x: Double, y: Double, radius: Double) {
        circleDrawer.drawCircle(context, drawStyle, x, y, radius)
    }

    /**
     * Draws a circle at the specified position with the given radius.
     *
     * @param position The center position of the circle as a Vector2 object.
     * @param radius The radius of the circle as a Double.
     */
    fun circle(position: Vector2, radius: Double) {
        circleDrawer.drawCircle(context, drawStyle, position.x, position.y, radius)
    }

    /**
     * Draws a circle on the given context using the specified draw style and circle properties.
     *
     * @param circle The Circle object containing the center coordinates and radius to define the circle to be drawn.
     */
    fun circle(circle: Circle) {
        circleDrawer.drawCircle(context, drawStyle, circle.center.x, circle.center.y, circle.radius)
    }

    /**
     * Draws multiple circles at specified positions with a given radius.
     *
     * @param positions A list of positions where each circle will be drawn. Each position is represented as a Vector2 object.
     * @param radius The radius of the circles to be drawn.
     */
    fun circles(positions: List<Vector2>, radius: Double) {
        circleDrawer.drawCircles(context, drawStyle, positions, radius)
    }

    /**
     * Draws multiple circles on a given context using specified positions and radii.
     *
     * @param positions A list of Vector2 objects representing the positions of the circle centers.
     * @param radii A list of Double values representing the radii of the circles, corresponding to each position.
     */
    fun circles(positions: List<Vector2>, radii: List<Double>) {
        circleDrawer.drawCircles(context, drawStyle, positions, radii)
    }

    /**
     * Draws the given list of circles using the specified drawing context and style.
     *
     * @param circles A list of Circle objects to be drawn.
     */
    fun circles(circles: List<Circle>) {
        circleDrawer.drawCircles(context, drawStyle, circles)
    }

    /**
     * Draws multiple circles in a batch using the specified drawing context and style.
     *
     * @param batch The batch of circles to be drawn.
     * @param count The number of circles to draw from the batch. Defaults to the size of the batch.
     */
    fun circles(batch: CircleBatch, count: Int = batch.size) {
        circleDrawer.drawCircles(context, drawStyle, batch, count)
    }

    /**
     * Draws a batch of circles on a canvas using the provided building instructions.
     *
     * @param build A lambda with receiver that defines the properties and parameters for
     * creating a batch of circles using the CircleBatchBuilder.
     */
    fun circles(build: CircleBatchBuilder.() -> Unit) {
        val batchBuilder = builder(circleBatchBuilder) { CircleBatchBuilder(this) }
        try {
            batchBuilder.build()
            val batch = circleDrawer.batchFor(batchBuilder.entries.size)
            batchBuilder.batch(batch)
            circleDrawer.drawCircles(context, drawStyle, batch, batchBuilder.entries.size)
        } finally {
            batchBuilder.building = false
        }
    }


    /**
     * Renders a given shape on the current render target. Supports shapes with different topology types: CLOSED, OPEN, and MIXED.
     *
     * @param shape The shape to be rendered. It contains the geometric data and topology information for rendering.
     */
    fun shape(shape: Shape) {
        val distanceTolerance = flatteningTolerance()
        val fringeWidth = 1.0 / planeScaling
        if (abs(modelViewScaling) < 1E-6) {
            return
        }

        if (RenderTarget.active.hasStencilBuffer) {
            when (shape.topology) {
                ShapeTopology.CLOSED -> {
                    val closedP = ArrayList<List<Vector2>>(shape.contours.size)
                    val closedC = ArrayList<List<Boolean>>(shape.contours.size)
                    sample(shape.contours, distanceTolerance, closedP, closedC)
                    paintInOrder(
                        fill = { qualityPolygonDrawer.drawPolygon(context, drawStyle, closedP, closedC, fringeWidth) },
                        stroke = {
                            qualityLineDrawer.drawLineLoops(context, drawStyle, closedP, closedC, fringeWidth, asShape = true)
                        }
                    )
                }

                ShapeTopology.OPEN -> {
                    val openContours = shape.openContours
                    val openP = ArrayList<List<Vector2>>(openContours.size)
                    val openC = ArrayList<List<Boolean>>(openContours.size)
                    sample(openContours, distanceTolerance, openP, openC)
                    qualityLineDrawer.drawLineStrips(context, drawStyle, openP, openC, fringeWidth)
                }

                ShapeTopology.MIXED -> {
                    val closedContours = shape.closedContours
                    val closedP = ArrayList<List<Vector2>>(closedContours.size)
                    val closedC = ArrayList<List<Boolean>>(closedContours.size)
                    sample(closedContours, distanceTolerance, closedP, closedC)
                    val openContours = shape.openContours
                    val openP = ArrayList<List<Vector2>>(openContours.size)
                    val openC = ArrayList<List<Boolean>>(openContours.size)
                    sample(openContours, distanceTolerance, openP, openC)
                    // the fill and the strokes have the bounds of the whole shape
                    val bounds = expansionBounds(closedP + openP)
                    paintInOrder(
                        fill = { qualityPolygonDrawer.drawPolygon(context, drawStyle, closedP, closedC, fringeWidth, bounds) },
                        stroke = {
                            qualityLineDrawer.drawLineLoops(context, drawStyle, closedP, closedC, fringeWidth, asShape = true, bounds = bounds)
                            qualityLineDrawer.drawLineStrips(context, drawStyle, openP, openC, fringeWidth, bounds)
                        }
                    )
                }
            }
        } else {
            error("Drawing shapes requires a render target with a stencil attachment.")
        }
    }

    /**
     * The distance tolerance that curves are flattened with: half a pixel, less for wide strokes. It is the largest
     * power of the fourth root of 2 that is not larger: contours keep their last flattening, a view that zooms a little
     * flattens them with the same tolerance.
     */
    private fun flatteningTolerance(): Double {
        val tolerance = 0.5 / (planeScaling * log2(strokeWeight).coerceAtLeast(1.0))
        if (!(tolerance > 0.0) || tolerance.isInfinite()) {
            return tolerance
        }
        return 2.0.pow(floor(log2(tolerance) * 4.0) / 4.0)
    }

    /** adds the adaptive positions and corners of [contours] to [positions] and [corners] */
    private fun sample(
        contours: List<ShapeContour>,
        distanceTolerance: Double,
        positions: MutableList<List<Vector2>>,
        corners: MutableList<List<Boolean>>
    ) {
        for (i in contours.indices) {
            val (p, c) = contours[i].adaptivePositionsAndCorners(distanceTolerance)
            positions.add(p)
            corners.add(c)
        }
    }

    /**
     * Draws shapes using [fill], [stroke] and [strokeWeight] settings
     * @see shape
     * @see contour
     * @see contours
     */
    fun shapes(shapes: List<Shape>) {
        // shapes of a single contour are drawn like the contour
        var single = shapes.size > 1
        for (i in shapes.indices) {
            if (shapes[i].contours.size != 1) {
                single = false
                break
            }
        }
        if (single && contoursBatched(shapes.map { it.contours[0] })) {
            return
        }
        shapes.forEach {
            shape(it)
        }
    }

    /**
     * Draws a single [ShapeContour] using [fill], [stroke] and [strokeWeight] settings
     */
    fun contour(contour: ShapeContour) {
        val distanceTolerance = flatteningTolerance()
        val fringeWidth = 1.0 / planeScaling
        if (abs(modelViewScaling) < 1E-6) {
            return
        }

        if (RenderTarget.active.hasStencilBuffer) {
            // the fill and a quality stroke are drawn from the same positions and corners
            val filled = drawStyle.fill != null && contour.closed
            val stroked = drawStyle.stroke != null && drawStyle.strokeWeight > 1E-4
            val apc = if (filled || (stroked && drawStyle.quality == DrawQuality.QUALITY)) {
                contour.adaptivePositionsAndCorners(distanceTolerance)
            } else null
            paintInOrder(fill = { if (filled && apc != null) contourFill(apc, fringeWidth) }, stroke = {
                if (stroked) contourStroke(contour, apc, distanceTolerance, fringeWidth)
            })
        } else {
            error("Drawing contours requires a render target with a stencil attachment")
        }
    }

    /** paints the fill and the stroke in the [paintOrder] */
    private inline fun paintInOrder(fill: () -> Unit, stroke: () -> Unit) {
        when (drawStyle.paintOrder) {
            PaintOrder.FILL_STROKE -> {
                fill(); stroke()
            }

            PaintOrder.STROKE_FILL -> {
                stroke(); fill()
            }
        }
    }

    /** fills the closed contour of the adaptive positions and corners [apc] */
    private fun contourFill(apc: Pair<List<Vector2>, List<Boolean>>, fringeWidth: Double) {
        qualityPolygonDrawer.drawPolygon(context, drawStyle, listOf(apc.first), listOf(apc.second), fringeWidth)
    }

    /** strokes [contour], a quality stroke is drawn from its adaptive positions and corners [apc] */
    private fun contourStroke(
        contour: ShapeContour,
        apc: Pair<List<Vector2>, List<Boolean>>?,
        distanceTolerance: Double,
        fringeWidth: Double
    ) {
        when (drawStyle.quality) {
            DrawQuality.PERFORMANCE -> fastLineDrawer.drawLineStrips(
                context,
                drawStyle,
                listOf(contour.adaptivePositions(distanceTolerance)),
                listOf(contour.closed)
            )

            DrawQuality.QUALITY -> {
                val ap = listOf(apc!!.first)
                val ac = listOf(apc.second)
                when (contour.closed) {
                    true -> qualityLineDrawer.drawLineLoops(context, drawStyle, ap, ac, fringeWidth)
                    false -> qualityLineDrawer.drawLineStrips(context, drawStyle, ap, ac, fringeWidth)
                }
            }
        }
    }

    /**
     * Draws org.openrndr.shape.contours using [fill], [stroke] and [strokeWeight] settings
     */
    fun contours(contours: List<ShapeContour>) {
        if (contoursBatched(contours)) {
            return
        }
        for (contour in contours) {
            contour(contour)
        }
    }

    /**
     * Draws [contours] with fewer draw calls than [contour] takes for each of them, when that draws the same: a draw
     * call costs several times as much as the geometry of a small contour.
     *
     * The fills are drawn in their order, convex fills that follow each other with a single draw call. When no contour
     * overlaps another, their order doesn't matter: all fills are drawn with the draw calls of a convex fill and of a
     * stenciled fill, and all strokes with those of one stroke, before or after the fills. Contours that overlap are
     * drawn one by one when they are stroked. Shade styles read positions in the bounds of the contour that is drawn, which
     * draws of several contours don't have.
     *
     * @return false when nothing was drawn, the contours are to be drawn one by one
     */
    private fun contoursBatched(contours: List<ShapeContour>): Boolean {
        if (contours.size < 2 || drawStyle.shadeStyle != null || !RenderTarget.active.hasStencilBuffer || abs(modelViewScaling) < 1E-6) {
            return false
        }
        val filled = drawStyle.fill != null
        val stroked = drawStyle.stroke != null && drawStyle.strokeWeight > 1E-4
        if (stroked && drawStyle.quality != DrawQuality.QUALITY) {
            return false
        }
        val distanceTolerance = flatteningTolerance()
        val fringeWidth = 1.0 / planeScaling
        val closedP = ArrayList<List<Vector2>>(contours.size)
        val closedC = ArrayList<List<Boolean>>(contours.size)
        val openP = ArrayList<List<Vector2>>()
        val openC = ArrayList<List<Boolean>>()
        val all = ArrayList<List<Vector2>>(contours.size)
        for (i in contours.indices) {
            val contour = contours[i]
            if (contour.empty) continue
            val (p, c) = contour.adaptivePositionsAndCorners(distanceTolerance)
            all.add(p)
            if (contour.closed) {
                closedP.add(p)
                closedC.add(c)
            } else {
                openP.add(p)
                openC.add(c)
            }
        }
        // how far strokes reach outside of the contour: all of their weight when they are aligned outside, square caps
        // and miters further
        val outside = if (!stroked) 0.0 else if (drawStyle.strokeAlignment == StrokeAlignment.CENTER) strokeWeight * 0.5 else strokeWeight
        val apart = disjoint(all, outside, drawStyle.miterLimit, fringeWidth)
        if (stroked && !apart) {
            return false
        }
        paintInOrder(fill = {
            if (filled && closedP.isNotEmpty()) qualityPolygonDrawer.drawPolygons(context, drawStyle, closedP, closedC, fringeWidth, apart)
        }, stroke = {
            if (stroked) {
                if (closedP.isNotEmpty()) qualityLineDrawer.drawLineLoops(context, drawStyle, closedP, closedC, fringeWidth)
                if (openP.isNotEmpty()) qualityLineDrawer.drawLineStrips(context, drawStyle, openP, openC, fringeWidth)
            }
        })
        return true
    }

    /**
     * Do the bounds of no two of [loops] overlap, when they are grown by what strokes reach outside of them: [outside]
     * times the largest miter of the loop, miters longer than [miterLimit] are beveled, and [fringe]
     */
    private fun disjoint(loops: List<List<Vector2>>, outside: Double, miterLimit: Double, fringe: Double): Boolean {
        val n = loops.size
        val bounds = DoubleArray(n * 4)
        // the smallest squared length of the mean of the normals at a point of which the miter is within the limit
        val limit = 1.0 / (max(1.0, miterLimit) * max(1.0, miterLimit))
        for (i in 0 until n) {
            var minX = Double.POSITIVE_INFINITY
            var minY = Double.POSITIVE_INFINITY
            var maxX = Double.NEGATIVE_INFINITY
            var maxY = Double.NEGATIVE_INFINITY
            val loop = loops[i]
            // the miter of a point is 1 / |m| long, m the mean of the directions of the segments it joins; square caps
            // reach as far as a miter of a right angle
            var smallest = 0.5
            var px = 0.0
            var py = 0.0
            for (j in 0 until loop.size + 2) {
                val p = loop[j % loop.size]
                val q = loop[(j + 1) % loop.size]
                if (j < loop.size) {
                    if (p.x < minX) minX = p.x
                    if (p.x > maxX) maxX = p.x
                    if (p.y < minY) minY = p.y
                    if (p.y > maxY) maxY = p.y
                }
                var dx = q.x - p.x
                var dy = q.y - p.y
                val length = sqrt(dx * dx + dy * dy)
                if (length == 0.0) continue
                dx /= length
                dy /= length
                if (j > 0) {
                    val mx = (px + dx) * 0.5
                    val my = (py + dy) * 0.5
                    val m2 = mx * mx + my * my
                    if (m2 >= limit && m2 < smallest) smallest = m2
                }
                px = dx
                py = dy
            }
            val margin = outside / sqrt(smallest) + fringe
            bounds[i * 4] = minX - margin
            bounds[i * 4 + 1] = minY - margin
            bounds[i * 4 + 2] = maxX + margin
            bounds[i * 4 + 3] = maxY + margin
        }
        // a sweep along x: bounds are compared with those that start before they end
        val order = (0 until n).sortedBy { bounds[it * 4] }
        for (a in 0 until n) {
            val i = order[a]
            for (b in a + 1 until n) {
                val j = order[b]
                if (bounds[j * 4] > bounds[i * 4 + 2]) break
                if (bounds[j * 4 + 1] <= bounds[i * 4 + 3] && bounds[i * 4 + 1] <= bounds[j * 4 + 3]) return false
            }
        }
        return true
    }

    /**
     * Draws a line segment between two points in a 2D space.
     *
     * @param x0 The x-coordinate of the starting point of the line segment.
     * @param y0 The y-coordinate of the starting point of the line segment.
     * @param x1 The x-coordinate of the ending point of the line segment.
     * @param y1 The y-coordinate of the ending point of the line segment.
     */
    fun lineSegment(x0: Double, y0: Double, x1: Double, y1: Double) {
        lineSegment(Vector2(x0, y0), Vector2(x1, y1))
    }

    /**
     * Draws a line segment using the specified `LineSegment`.
     *
     * @param lineSegment The `LineSegment` object containing the start and end points of the line segment.
     */
    fun lineSegment(lineSegment: LineSegment) {
        lineSegment(lineSegment.start, lineSegment.end)
    }

    /**
     * Draws a line segment from [start] to [end] using 2d coordinates
     */
    fun lineSegment(start: Vector2, end: Vector2) {
        val fringeWidth = 1.0 / planeScaling
        if (abs(modelViewScaling) < 1E-6) {
            return
        }

        val points = listOf(start, end)
        when (drawStyle.quality) {
            DrawQuality.PERFORMANCE -> fastLineDrawer.drawLineSegments(context, drawStyle, points)
            DrawQuality.QUALITY -> qualityLineDrawer.drawLineSegments(context, drawStyle, points, null, fringeWidth)
        }
    }

    /**
     * Draws a line segment from [start] to [end] using 3d coordinates
     */
    fun lineSegment(start: Vector3, end: Vector3) {
        when (drawStyle.quality) {
            DrawQuality.PERFORMANCE -> fastLineDrawer.drawLineSegments(context, drawStyle, listOf(start, end))
            DrawQuality.QUALITY -> meshLineDrawer.drawLineSegments(context, drawStyle, listOf(start, end))
        }
    }

    fun lineSegments(segments: List<Vector2>) {
        val fringeWidth = 1.0 / planeScaling
        if (abs(modelViewScaling) < 1E-6) {
            return
        }

        when (drawStyle.quality) {
            DrawQuality.PERFORMANCE -> fastLineDrawer.drawLineSegments(context, drawStyle, segments)
            DrawQuality.QUALITY -> qualityLineDrawer.drawLineSegments(context, drawStyle, segments, null, fringeWidth)
        }
    }

    /**
     * Draws a series of line segments with specified weights
     *
     * @param segments A list of `Vector2` instances representing the points of the line segments.
     *                 Each consecutive pair of points defines a single line segment.
     * @param weights  A list of `Double` values representing the weights (thickness) of each line segment.
     */
    fun lineSegments(segments: List<Vector2>, weights: List<Double>) {
        val fringeWidth = 1.0 / planeScaling
        if (abs(modelViewScaling) < 1E-6) {
            return
        }

        when (drawStyle.quality) {
            DrawQuality.PERFORMANCE -> fastLineDrawer.drawLineSegments(context, drawStyle, segments)
            DrawQuality.QUALITY -> qualityLineDrawer.drawLineSegments(context, drawStyle, segments, weights, fringeWidth)
        }
    }

    /**
     * Draws line segments using the specified list of 3D vectors.
     *
     * @param segments A list of [Vector3] objects representing the line segments to be drawn.
     */
    @JvmName("lineSegments3d")
    fun lineSegments(segments: List<Vector3>) {
        when (drawStyle.quality) {
            DrawQuality.QUALITY -> meshLineDrawer.drawLineSegments(context, drawStyle, segments)
            DrawQuality.PERFORMANCE -> fastLineDrawer.drawLineSegments(context, drawStyle, segments)
        }
    }

    /**
     * Draws a series of line segments based on the provided 3D vectors and weights.
     *
     * @param segments A list of Vector3 objects representing the points that define the line segments.
     * @param weights A list of Double values representing the weights for each line segment, influencing their appearance.
     */
    @JvmName("lineSegments3d")
    fun lineSegments(segments: List<Vector3>, weights: List<Double>) {
        when (drawStyle.quality) {
            DrawQuality.QUALITY -> meshLineDrawer.drawLineSegments(context, drawStyle, segments, weights)
            DrawQuality.PERFORMANCE -> fastLineDrawer.drawLineSegments(context, drawStyle, segments)
        }
    }

    @JvmName("lineSegments3d")
    fun lineSegments(segments: List<Vector3>, weights: List<Double>, colors: List<ColorRGBa>) {
        when (drawStyle.quality) {
            DrawQuality.QUALITY -> meshLineDrawer.drawLineSegments(context, drawStyle, segments, weights, colors)
            DrawQuality.PERFORMANCE -> fastLineDrawer.drawLineSegments(context, drawStyle, segments)
        }
    }

    @JvmName("lineSegmentsFromLineSegmentList")
    fun lineSegments(segments: List<LineSegment>) {
        val fringeWidth = 1.0 / planeScaling
        if (abs(modelViewScaling) < 1E-6) {
            return
        }

        // the start and the end of every segment
        val points = SegmentPoints(segments)
        when (drawStyle.quality) {
            DrawQuality.PERFORMANCE -> fastLineDrawer.drawLineSegments(context, drawStyle, points)
            DrawQuality.QUALITY -> qualityLineDrawer.drawLineSegments(context, drawStyle, points, null, fringeWidth)
        }
    }

    /**
     * Renders a closed loop of connected line segments given a list of points.
     *
     * @param points A list of 2D vectors representing the points to create the line loop.
     * Each point in the list is connected sequentially, with the last point connecting back to the first.
     */
    fun lineLoop(points: List<Vector2>) {
        val fringeWidth = 1.0 / planeScaling
        if (abs(modelViewScaling) < 1E-6) {
            return
        }

        when (drawStyle.quality) {
            DrawQuality.PERFORMANCE -> fastLineDrawer.drawLineLoops(context, drawStyle, listOf(points))
            DrawQuality.QUALITY -> qualityLineDrawer.drawLineLoops(
                context,
                drawStyle,
                listOf(points),
                listOf(AllTrue(points.size)),
                fringeWidth
            )
        }
    }

    /**
     * Draws a closed loop connecting given 3D points.
     *
     * @param points A list of `Vector3` objects representing the 3D points to form the closed loop.
     */
    @JvmName("lineLoop3d")
    fun lineLoop(points: List<Vector3>) {
        if (abs(modelViewScaling) < 1E-6) {
            return
        }
        when (drawStyle.quality) {
            DrawQuality.PERFORMANCE -> fastLineDrawer.drawLineLoops(context, drawStyle, listOf(points))
            DrawQuality.QUALITY -> meshLineDrawer.drawLineStrips(
                context,
                drawStyle,
                listOf(points),
                closed = listOf(true)
            )
        }
    }

    /**
     * Renders a list of line loops based on the current drawing style and quality settings.
     *
     * @param loops A list of line loops, where each loop is represented as a list of Vector2 points.
     */
    fun lineLoops(loops: List<List<Vector2>>) {
        val fringeWidth = 1.0 / planeScaling
        if (abs(modelViewScaling) < 1E-6) {
            return
        }
        when (drawStyle.quality) {
            DrawQuality.PERFORMANCE -> fastLineDrawer.drawLineLoops(context, drawStyle, loops)
            DrawQuality.QUALITY -> qualityLineDrawer.drawLineLoops(
                context,
                drawStyle,
                loops,
                AllTrueLists(loops),
                fringeWidth
            )
        }
    }

    /**
     * Draws a series of line loops based on the provided list of loops.
     *
     * @param loops A list of line loops where each loop is represented as a list of `Vector3` points.
     */
    @JvmName("lineLoops3d")
    fun lineLoops(loops: List<List<Vector3>>) {
        when (drawStyle.quality) {
            DrawQuality.PERFORMANCE -> fastLineDrawer.drawLineLoops(context, drawStyle, loops)
            DrawQuality.QUALITY -> meshLineDrawer.drawLineStrips(
                context,
                drawStyle,
                loops,
                closed = AllTrue(loops.size))
        }
    }

    /**
     * Renders a series of line loops with specified weights.
     *
     * @param loops A list of line loops, where each loop is represented as a list of 2D vectors.
     * @param weights A list of weights corresponding to each line in the loops, determining their thickness.
     */
    fun lineLoops(loops: List<List<Vector2>>, weights: List<Double>) {
        val fringeWidth = 1.0 / planeScaling
        if (abs(modelViewScaling) < 1E-6) {
            return
        }
        when (drawStyle.quality) {
            DrawQuality.PERFORMANCE -> fastLineDrawer.drawLineLoops(context, drawStyle, loops)
            DrawQuality.QUALITY -> qualityLineDrawer.drawLineLoops(
                context,
                drawStyle,
                loops,
                AllTrueLists(loops),
                weights,
                fringeWidth
            )
        }
    }

    /**
     * Draws line loops in either performance or quality mode based on the current draw style.
     *
     * @param loops A list of lists representing the points for each line loop, where each inner list defines a single loop using Vector3 points.
     * @param weights A list of weights corresponding to each line loop, used in the quality drawing mode.
     */
    @JvmName("lineLoops3d)")
    fun lineLoops(loops: List<List<Vector3>>, weights: List<Double>) {
        when (drawStyle.quality) {
            DrawQuality.PERFORMANCE -> fastLineDrawer.drawLineLoops(context, drawStyle, loops)
            DrawQuality.QUALITY -> meshLineDrawer.drawLineStrips(
                context,
                drawStyle,
                loops,
                weights,
                closed = AllTrue(loops.size))
        }
    }

    /**
     * Draws a line strip with 2d coordinates
     */
    fun lineStrip(points: List<Vector2>) {
        val fringeWidth = 1.0 / planeScaling
        if (abs(modelViewScaling) < 1E-6) {
            return
        }

        when (drawStyle.quality) {
            DrawQuality.PERFORMANCE -> fastLineDrawer.drawLineStrips(context, drawStyle, listOf(points))
            DrawQuality.QUALITY -> qualityLineDrawer.drawLineStrips(
                context,
                drawStyle,
                listOf(points),
                listOf(AllTrue(points.size)),
                fringeWidth
            )
        }
    }

    /**
     * Draws a line strip with 3d coordinates
     */
    @JvmName("lineStrip3d")
    fun lineStrip(points: List<Vector3>) {
        when (drawStyle.quality) {
            DrawQuality.PERFORMANCE -> fastLineDrawer.drawLineStrips(context, drawStyle, listOf(points))
            DrawQuality.QUALITY -> meshLineDrawer.drawLineStrips(context, drawStyle, listOf(points))
        }
    }

    /**
     * Draws line strips with 3d coordinates
     */
    fun lineStrips(strips: List<List<Vector2>>) {
        val fringeWidth = 1.0 / planeScaling
        if (abs(modelViewScaling) < 1E-6) {
            return
        }

        when (drawStyle.quality) {
            DrawQuality.PERFORMANCE -> fastLineDrawer.drawLineStrips(context, drawStyle, strips)
            DrawQuality.QUALITY -> qualityLineDrawer.drawLineStrips(
                context,
                drawStyle,
                strips,
                AllTrueLists(strips),
                fringeWidth
            )
        }
    }

    /**
     * Draws line strips with 3d coordinates
     */
    @JvmName("lineStrips3d")
    fun lineStrips(strips: List<List<Vector3>>) {
        when (drawStyle.quality) {
            DrawQuality.PERFORMANCE -> fastLineDrawer.drawLineStrips(context, drawStyle, strips)
            DrawQuality.QUALITY -> meshLineDrawer.drawLineStrips(context, drawStyle, strips)
        }
    }

    /**
     * Draws line strips with 2d coordinates and stroke weights per strip
     */
    fun lineStrips(strips: List<List<Vector2>>, weights: List<Double>) {
        val fringeWidth = 1.0 / planeScaling
        if (abs(modelViewScaling) < 1E-6) {
            return
        }

        when (drawStyle.quality) {
            DrawQuality.PERFORMANCE -> fastLineDrawer.drawLineStrips(context, drawStyle, strips)
            DrawQuality.QUALITY -> qualityLineDrawer.drawLineStrips(
                context,
                drawStyle,
                strips,
                AllTrueLists(strips),
                weights,
                fringeWidth
            )
        }
    }

    /**
     * Draws line strips with 3d coordinates and stroke weights per strip
     */
    @JvmName("lineStrips3d")
    fun lineStrips(strips: List<List<Vector3>>, weights: List<Double>) {
        when (drawStyle.quality) {
            DrawQuality.PERFORMANCE -> fastLineDrawer.drawLineStrips(context, drawStyle, strips)
            DrawQuality.QUALITY -> meshLineDrawer.drawLineStrips(context, drawStyle, strips, weights)
        }
    }

    /**
     * Draws line strips with 3d coordinates and stroke weights per strip
     */
    @JvmName("lineStrips3d")
    fun lineStrips(strips: List<List<Vector3>>, weights: List<Double>, colors: List<ColorRGBa>) {
        when (drawStyle.quality) {
            DrawQuality.PERFORMANCE -> fastLineDrawer.drawLineStrips(context, drawStyle, strips)
            DrawQuality.QUALITY -> meshLineDrawer.drawLineStrips(context, drawStyle, strips, weights, colors)
        }
    }

    /**
     * Draws line strips with 3d coordinates, a strip is closed when its entry in [closed] is true
     * @param strips the points of the strips
     * @param closed per strip whether the strip is closed, strips without an entry are open
     * @param weights optional stroke weights per strip, only used for [DrawQuality.QUALITY]
     * @param colors optional colors per strip, only used for [DrawQuality.QUALITY]
     */
    @JvmName("lineStrips3d")
    fun lineStrips(
        strips: List<List<Vector3>>,
        closed: List<Boolean>,
        weights: List<Double> = emptyList(),
        colors: List<ColorRGBa> = emptyList()
    ) {
        when (drawStyle.quality) {
            DrawQuality.PERFORMANCE -> fastLineDrawer.drawLineStrips(context, drawStyle, strips, closed)
            DrawQuality.QUALITY -> meshLineDrawer.drawLineStrips(context, drawStyle, strips, weights, colors, closed)
        }
    }

    /**
     * Draw a single segment
     * @see contour
     */
    fun segment(segment: Segment2D) {
        val distanceTolerance = flatteningTolerance()
        if (abs(modelViewScaling) < 1E-6) {
            return
        }
        lineStrip(segment.adaptivePositions(distanceTolerance))
    }

    /**
     * Draws a single 3D segment
     */
    fun segment(segment: Segment3D) {
        lineStrip(segment.adaptivePositions())
    }

    /**
     * Draws a list of 2D segments
     */
    @JvmName("segments2d")
    fun segments(segments: List<Segment2D>) {
        val distanceTolerance = flatteningTolerance()
        if (abs(modelViewScaling) < 1E-6) {
            return
        }
        lineStrips(segments.map { it.adaptivePositions(distanceTolerance) })
    }

    /**
     * Draws a list of 3D segments
     */
    fun segments(segments: List<Segment3D>) {
        lineStrips(segments.map { it.adaptivePositions() })
    }

    /**
     * Draws a list of 3D segments, each with their weight and color
     */
    fun segments(segments: List<Segment3D>, weights: List<Double>, colors: List<ColorRGBa>) {
        lineStrips(segments.map { it.adaptivePositions() }, weights, colors)
    }

    /**
     * Draws a single 3D path
     * @param path the path to draw
     */
    fun path(path: Path3D) {
        if (path.closed) {
            lineLoop(path.adaptivePositions(0.03).withoutLast())
        } else {
            lineStrip(path.adaptivePositions(0.03))
        }
    }

    /**
     * Draw a list of [Path3D]
     * @param paths the paths to draw
     * @param weights a list of weights
     * @param colors a list of colors
     */
    fun paths(paths: List<Path3D>, weights: List<Double> = emptyList(), colors: List<ColorRGBa> = emptyList()) {
        meshLineDrawer.drawLineStrips(
            context,
            drawStyle,
            paths.map { p -> p.adaptivePositions(0.03).let { if (p.closed) it.withoutLast() else it } },
            weights,
            colors,
            closed = paths.map { it.closed })
    }


    /**
     * Draws a [source] area of an image ([ColorBuffer]) into a [target] area
     */
    fun image(colorBuffer: ColorBuffer, source: Rectangle, target: Rectangle) {
        imageDrawer.drawImage(context, drawStyle, colorBuffer, source, target.x, target.y, target.width, target.height)
    }

    /**
     * Draws an image ([ColorBuffer]) into a [target] area
     */
    fun image(colorBuffer: ColorBuffer, target: Rectangle) {
        imageDrawer.drawImage(context, drawStyle, colorBuffer, target.x, target.y, target.width, target.height)
    }

    /**
     * Draws an image with its top-left corner at ([x], [y]) and dimensions ([width], [height])
     */
    fun image(
        colorBuffer: ColorBuffer,
        x: Double,
        y: Double,
        width: Double = colorBuffer.width.toDouble(),
        height: Double = colorBuffer.height.toDouble()
    ) {
        imageDrawer.drawImage(context, drawStyle, colorBuffer, x, y, width, height)
    }

    /**
     * Draws an image with its top-left corner at ([position]) and dimensions ([width], [height])
     */
    fun image(
        colorBuffer: ColorBuffer,
        position: Vector2,
        width: Double = colorBuffer.width.toDouble(),
        height: Double = colorBuffer.height.toDouble()
    ) {
        imageDrawer.drawImage(context, drawStyle, colorBuffer, position.x, position.y, width, height)
    }

    /**
     * Draws an image with its top-left corner at (0,0)
     */
    fun image(colorBuffer: ColorBuffer) = image(colorBuffer, 0.0, 0.0)

    /**
     * Draws an image onto the specified context using the provided color buffer and rectangles.
     *
     * @param colorBuffer The color buffer containing the image to be drawn.
     * @param rectangles A list of pairs of rectangles where the first rectangle in each pair represents
     * the source region in the color buffer, and the second rectangle represents the target region
     * in the context where the portion of the image will be drawn.
     */
    fun image(colorBuffer: ColorBuffer, rectangles: List<Pair<Rectangle, Rectangle>>) {
        imageDrawer.drawImage(context, drawStyle, colorBuffer, rectangles)
    }

    /**
     * Draws an image using an ArrayTexture as source
     */
    fun image(
        arrayTexture: ArrayTexture, layer: Int = 0, x: Double = 0.0, y: Double = 0.0,
        width: Double = arrayTexture.width.toDouble(), height: Double = arrayTexture.height.toDouble()
    ) {
        imageDrawer.drawImage(context, drawStyle, arrayTexture, layer, x, y, width, height)
    }

    /**
     * Draws an image from a specified layer of an ArrayTexture onto a target rectangle.
     *
     * @param arrayTexture the ArrayTexture that contains the image layers.
     * @param layer the layer of the texture to use, defaults to 0 if not specified.
     * @param source the rectangle defining the region of the texture to draw.
     * @param target the rectangle defining the region on the target to draw the texture onto.
     */
    fun image(arrayTexture: ArrayTexture, layer: Int = 0, source: Rectangle, target: Rectangle) {
        imageDrawer.drawImage(context, drawStyle, arrayTexture, listOf(layer), listOf(source to target))
    }

    /**
     * Draws an image using the given array texture, layers, and mapping of rectangles.
     *
     * @param arrayTexture The texture containing the image data to be drawn.
     * @param layers The list of layer indices to be used from the array texture.
     * @param rectangles A list of pairs where each pair maps a rectangle in the array texture
     * to a corresponding rectangle in the target space.
     */
    fun image(arrayTexture: ArrayTexture, layers: List<Int>, rectangles: List<Pair<Rectangle, Rectangle>>) {
        imageDrawer.drawImage(context, drawStyle, arrayTexture, layers, rectangles)
    }


    /**
     * Renders the given text at the specified position.
     *
     * @param text the string to be rendered
     * @param position the position where text should be drawn, specified as a Vector2 object
     * @param visible a flag indicating if the text should be visible. Default is true.
     * @param glyphOutput an optional GlyphOutput object to capture glyph-level rendering details
     */
    fun text(text: String, position: Vector2, visible: Boolean = true, glyphOutput: GlyphOutput? = null) {
        if (fontMap is FontImageMap) {
            fontImageMapDrawer.drawText(context, drawStyle, text, position.x, position.y, visible, glyphOutput)
        }
    }

    /**
     * Draws text at the specified coordinates using the font map.
     *
     * @param text The string of text to be drawn.
     * @param x The x-coordinate where the text rendering starts. Default is 0.0.
     * @param y The y-coordinate where the text rendering starts. Default is 0.0.
     * @param glyphOutput Optional parameter to output glyph data for further usage or analysis.
     */
    fun text(
        text: String,
        x: Double = 0.0,
        y: Double = 0.0,
        visible: Boolean = true,
        glyphOutput: GlyphOutput? = null
    ) {
        if (fontMap is FontImageMap) {
            fontImageMapDrawer.drawText(context, drawStyle, text, x, y, visible, glyphOutput)
        }
    }

    /**
     * Draws a list of texts at the specified positions.
     *
     * @param texts A list of text strings to be drawn.
     * @param positions A list of positions corresponding to each text string.
     * @param visible A flag indicating whether the texts should be visible. Default is true.
     * @param glyphOutput An optional parameter for glyph output configuration.
     */
    fun texts(
        texts: List<String>,
        positions: List<Vector2>,
        visible: Boolean = true,
        glyphOutput: GlyphOutput? = null
    ) {
        if (fontMap is FontImageMap) {
            fontImageMapDrawer.drawTexts(context, drawStyle, texts, positions, visible, glyphOutput)
        }
    }

    /**
     * Draws a [VertexBuffer] using [primitive]
     */
    fun vertexBuffer(
        vertexBuffer: VertexBuffer,
        primitive: DrawPrimitive,
        vertexOffset: Int = 0,
        vertexCount: Int = vertexBuffer.vertexCount
    ) {
        vertexBuffer(listOf(vertexBuffer), primitive, vertexOffset, vertexCount)
    }

    /**
     * Draws the specified vertex buffers using the given draw primitive and parameters.
     *
     * @param vertexBuffers A list of vertex buffers to be drawn.
     * @param primitive The type of drawing primitive to use for rendering (e.g., triangles, lines).
     * @param offset The starting index in the vertex buffer from which to begin drawing. Default is 0.
     * @param vertexCount The number of vertices to be drawn from the vertex buffer. Default is the vertex count of the first buffer in the list.
     */
    fun vertexBuffer(
        vertexBuffers: List<VertexBuffer>,
        primitive: DrawPrimitive,
        offset: Int = 0,
        vertexCount: Int = vertexBuffers[0].vertexCount
    ) {
        vertexBufferDrawer.drawVertexBuffer(context, drawStyle, primitive, vertexBuffers, offset, vertexCount)
    }

    /**
     * Draws a vertex buffer using the specified parameters.
     *
     * @param indexBuffer The index buffer that contains indices for drawing vertices.
     * @param vertexBuffers A list of vertex buffers containing vertex data.
     * @param primitive The primitive type used for drawing (e.g., triangle, line).
     * @param offset The first index to draw, counted in indices of the index buffer, not in bytes. Defaults to 0.
     * @param indexCount The number of indices to use for drawing. Defaults to the total index count in the index buffer.
     */
    fun vertexBuffer(
        indexBuffer: IndexBuffer,
        vertexBuffers: List<VertexBuffer>,
        primitive: DrawPrimitive,
        offset: Int = 0,
        indexCount: Int = indexBuffer.indexCount
    ) {
        vertexBufferDrawer.drawVertexBuffer(
            context,
            drawStyle,
            primitive,
            indexBuffer,
            vertexBuffers,
            offset,
            indexCount
        )
    }

    /**
     * Issues a draw call for rendering geometry using multiple vertex buffers with instancing.
     *
     * @param vertexBuffers A list of vertex buffers containing per-vertex attributes for the geometry.
     * @param instanceAttributes A list of vertex buffers containing per-instance attributes for instanced rendering.
     * @param primitive The type of geometric primitive to be drawn (e.g., triangles, lines).
     * @param instanceCount The number of instances of the geometry to render.
     * @param offset The starting position in the vertex buffer from which to begin drawing.
     * @param vertexCount The number of vertices to be rendered. Defaults to the vertex count of the first vertex buffer.
     */
    fun vertexBufferInstances(
        vertexBuffers: List<VertexBuffer>,
        instanceAttributes: List<VertexBuffer>,
        primitive: DrawPrimitive,
        instanceCount: Int,
        offset: Int = 0,
        vertexCount: Int = vertexBuffers[0].vertexCount
    ) {
        vertexBufferDrawer.drawVertexBufferInstances(
            context,
            drawStyle,
            primitive,
            vertexBuffers,
            instanceAttributes,
            offset,
            vertexCount,
            instanceCount
        )
    }

    /**
     * Draws instances of a vertex buffer with the specified parameters.
     *
     * @param indexBuffer The index buffer containing indices to define the vertices to be drawn.
     * @param vertexBuffers A list of vertex buffers that define the vertex data for rendering.
     * @param instanceAttributes A list of vertex buffers that define attributes for each instance.
     * @param primitive The primitive type used for rendering (e.g., triangles, lines).
     * @param instanceCount The number of instances to render.
     * @param offset The first index to draw, counted in indices of the index buffer, not in bytes, defaults to 0.
     * @param indexCount The number of indices to use for drawing, defaults to the total index count in the index buffer.
     */
    fun vertexBufferInstances(
        indexBuffer: IndexBuffer,
        vertexBuffers: List<VertexBuffer>,
        instanceAttributes: List<VertexBuffer>,
        primitive: DrawPrimitive,
        instanceCount: Int,
        offset: Int = 0,
        indexCount: Int = indexBuffer.indexCount
    ) {
        vertexBufferDrawer.drawVertexBufferInstances(
            context,
            drawStyle,
            primitive,
            indexBuffer,
            vertexBuffers,
            instanceAttributes,
            offset,
            indexCount,
            instanceCount
        )
    }

    /**
     * Executes a series of drawing commands using the provided vertex buffers and draw parameters.
     *
     * @param vertexBuffers The list of vertex buffers containing the vertex data to be used for rendering.
     * @param instanceAttributes The list of vertex buffers containing instance-specific attributes, for instanced rendering.
     * @param primitive The type of primitive to be drawn (e.g., triangles, lines).
     * @param commandBuffer The buffer containing the sequence of drawing commands to execute.
     * @param commandCount The number of drawing commands to execute from the command buffer.
     * @param commandOffset The starting offset in the command buffer from which to begin executing commands. Defaults to 0.
     */

    fun vertexBufferCommands(
        vertexBuffers: List<VertexBuffer>,
        instanceAttributes: List<VertexBuffer>,
        primitive: DrawPrimitive,
        commandBuffer: CommandBuffer<Command>,
        commandCount: Int,
        commandOffset: Int = 0
    ) {
        vertexBufferDrawer.drawVertexBufferCommands(
            context,
            drawStyle,
            primitive,
            vertexBuffers,
            instanceAttributes,
            commandBuffer,
            commandCount,
            commandOffset
        )
    }

    /**
     * Executes indexed drawing commands, which draw indices of [indexBuffer], see the other [vertexBufferCommands]
     * @since 0.5.1
     */
    fun vertexBufferCommands(
        indexBuffer: IndexBuffer,
        vertexBuffers: List<VertexBuffer>,
        instanceAttributes: List<VertexBuffer>,
        primitive: DrawPrimitive,
        commandBuffer: CommandBuffer<IndexedCommand>,
        commandCount: Int,
        commandOffset: Int = 0
    ) {
        vertexBufferDrawer.drawVertexBufferCommands(
            context,
            drawStyle,
            primitive,
            indexBuffer,
            vertexBuffers,
            instanceAttributes,
            commandBuffer,
            commandCount,
            commandOffset
        )
    }

    /** the matrix of [transform]: the projection, model or view matrix */
    private fun matrix(transform: TransformTarget): Matrix44 = when (transform) {
        TransformTarget.PROJECTION -> projection
        TransformTarget.MODEL -> model
        TransformTarget.VIEW -> view
    }

    /** sets the matrix of [transform] to [matrix] */
    private fun setMatrix(transform: TransformTarget, matrix: Matrix44) {
        when (transform) {
            TransformTarget.PROJECTION -> projection = matrix
            TransformTarget.MODEL -> model = matrix
            TransformTarget.VIEW -> view = matrix
        }
    }

    /** multiplies the matrix of [transform] by [matrix] */
    private fun multiply(transform: TransformTarget, matrix: Matrix44) {
        setMatrix(transform, matrix(transform) * matrix)
    }
}

/** the list without its last element, a view of it, empty when it is empty */
private fun <T> List<T>.withoutLast(): List<T> = if (isEmpty()) this else subList(0, size - 1)

/**
 * Executes a given function within an isolated context where transforms and styles
 * are managed. Ensures that the applied transforms and styles are reverted after
 * the function execution, maintaining isolation for the block of code.
 *
 * Usage example:
 * ```
 * drawer.fill = ColorRGBa.PINK
 * drawer.isolated {
 *     drawer.fill = ColorRGBa.BLACK
 *     drawer.translate(100.0, 100.0)
 *     drawer.circle(0.0, 0.0, 50.0)
 * }
 * // fill is PINK and translation is reset
 * drawer.circle(0.0, 0.0, 50.0)
 * ```
 *
 * @param function A lambda function that operates within the isolated drawing context.
 * @see Drawer.isolatedWithTarget
 */
@OptIn(ExperimentalContracts::class)
inline fun Drawer.isolated(function: Drawer.() -> Unit) {
    contract {
        callsInPlace(function, kotlin.contracts.InvocationKind.EXACTLY_ONCE)
    }
    pushTransforms()
    pushStyle()
    try {
        function()
    } finally {
        popStyle()
        popTransforms()
    }
}


/**
 * Executes the given function within an isolated drawing context bound to the specified render target.
 *
 * This method binds the provided render target, executes the function within an isolated context,
 * and then ensures that the render target is unbound after execution.
 *
 * Usage example:
 * ```
 * val rt = renderTarget(100, 100) {
 *     colorBuffer()
 *     depthBuffer()
 * }
 * drawer.fill = ColorRGBa.PINK
 * drawer.isolatedWithTarget(rt) {
 *     // set a new projection transform
 *     drawer.ortho(rt)
 *     drawer.fill = ColorRGBa.BLACK
 *     drawer.translate(100.0, 100.0)
 *     drawer.circle(0.0, 0.0, 50.0)
 * }
 * drawer.image(rt.colorBuffer(0))
 * // close the render target to free up resources
 * rt.close()
 * ```
 * @param target The render target to bind during the execution of the provided function.
 * @param function The drawing function to execute within the isolated context.
 * @see Drawer.isolated
 */
@OptIn(ExperimentalContracts::class)
inline fun Drawer.isolatedWithTarget(target: RenderTarget, function: Drawer.() -> Unit) {
    contract {
        callsInPlace(function, kotlin.contracts.InvocationKind.EXACTLY_ONCE)
    }
    target.bind()
    try {
        isolated(function)
    } finally {
        target.unbind()
    }
}

