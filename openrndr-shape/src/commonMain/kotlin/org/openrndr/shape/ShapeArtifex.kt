package org.openrndr.shape


import org.openrndr.kartifex.*
import org.openrndr.kartifex.utils.Intersections
import org.openrndr.math.Vector2
import org.openrndr.math.YPolarity
import kotlin.jvm.JvmName
import kotlin.jvm.JvmRecord
import kotlin.math.abs
import org.openrndr.kartifex.FillRule as KFillRule


private fun Vector2.toVec2(): Vec2 {
    return Vec2(x, y)
}

private fun Vec2.toVector2(): Vector2 {
    return Vector2(x, y)
}

internal fun Segment2D.toCurve2(): Curve2 {
    return when (control.size) {
        0 -> Line2.line(start.toVec2(), end.toVec2())
        1 -> Bezier2.curve(start.toVec2(), control[0].toVec2(), end.toVec2())
        2 -> Bezier2.curve(start.toVec2(), control[0].toVec2(), control[1].toVec2(), end.toVec2())
        else -> throw IllegalArgumentException("unsupported control count ${control.size}")
    }
}

private fun Region2.toShape(): Shape {
    return if (rings.isEmpty()) {
        Shape.EMPTY
    } else {
        Shape(rings.map { it.toShapeContour() }.filter { !it.empty })
    }
}

private fun Region2.toShapes(): List<Shape> {
    val shapes = mutableListOf<Shape>()
    if (rings.isNotEmpty()) {

        val contours = mutableListOf<ShapeContour>()
        rings.forEach { ring ->
            contours.add(ring.toShapeContour())

            if (!ring.isClockwise) {
                if (contours.isNotEmpty()) {
                    shapes.add(Shape(contours.reversed()))
                }
                contours.clear()
            }
        }
        if (contours.isNotEmpty()) {
            shapes.add(Shape(contours.reversed()))
        }

        if (rings.size != shapes.sumOf { it.contours.size }) {
            throw RuntimeException("conversion broken")
        }
    }
    return shapes
}

private fun Curve2.toSegment(): Segment2D {
    return when (this) {
        is Line2 -> Segment2D(this.start().toVector2(), this.end().toVector2())
        is Bezier2.QuadraticBezier2 -> Segment2D(this.p0.toVector2(), this.p1.toVector2(), this.p2.toVector2())
        is Bezier2.CubicBezier2 -> Segment2D(
            this.p0.toVector2(),
            this.p1.toVector2(),
            this.p2.toVector2(),
            this.p3.toVector2()
        )
        else -> throw IllegalArgumentException()
    }
}

private fun Ring2.toShapeContour(): ShapeContour {
    if (curves.isEmpty()) {
        return ShapeContour.EMPTY
    }
    return ShapeContour(this.curves.map { it.toSegment() }, true, YPolarity.CW_NEGATIVE_Y)
}

private fun List<Shape>.toRegion2(): Region2 {
    return Region2(flatMap { shape ->
        shape.contours.map { it.ring2 }
    })
}


/**
 * Applies a boolean difference operation between two [ShapeContour]s.
 */
fun difference(from: ShapeContour, subtract: ShapeContour): Shape {
    return if (from.closed) {
        val result = from.ring2.region().difference(subtract.ring2.region())
        result.toShape()
    } else {
        return if (subtract.closed) {
            val ints = intersections(from, subtract)
            return if (ints.isNotEmpty()) {
                val sortedInts = ints.sortedBy { it.a.contourT }.map { it.a.contourT }
                val weldedInts = (listOf(if (sortedInts.first() > 0.0) 0.0 else null) + sortedInts + (if (sortedInts.last() < 1.0) 1.0 else null)).filterNotNull().merge { a, b ->
                    abs(a - b) < 1E-6
                }
                val partitions = weldedInts.zipWithNext().mapNotNull {
                    val partition = from.sub(it.first, it.second)
                    if (partition.position(0.5) !in subtract) {
                        partition
                    } else {
                        null
                    }
                }
                Shape(partitions)
            } else {
                if (from.position(0.0) !in subtract) from.shape else Shape.EMPTY
            }
        } else {
            from.shape
        }
    }
}

/**
 * Applies a boolean difference operation between a [Shape] and a [ShapeContour].
 */
fun difference(from: Shape, subtract: ShapeContour): Shape {
    return when (from.topology) {
        ShapeTopology.CLOSED -> {
            if (subtract.closed) {
                val result = from.region2.difference(subtract.ring2.region())
                result.toShape()
            } else {
                return from
            }
        }
        ShapeTopology.OPEN -> {
            if (subtract.closed) {
                Shape.compound(from.contours.map {
                    difference(it, subtract)
                })
            } else {
                return from
            }
        }
        ShapeTopology.MIXED -> {
            if (subtract.closed) {
                Shape.compound(from.splitCompounds().map {
                    difference(it, subtract)
                })
            } else {
                return from
            }
        }
    }
}

/**
 * Applies a boolean difference operation between a [ShapeContour] and a [Shape].
 */
fun difference(from: ShapeContour, subtract: Shape): Shape {
    return if (from.closed) {
        val result = from.ring2.region().difference(subtract.region2)
        result.toShape()
    } else {
        when (subtract.topology) {
            ShapeTopology.CLOSED -> {
                val ints = subtract.contours.flatMap { intersections(from, it) }
                if (ints.isNotEmpty()) {
                    val sortedInts = ints.map { it.a.contourT }.sorted()
                    val weldedInts = (listOfNotNull(if (sortedInts.first() > 0.0) 0.0 else null) + sortedInts + (if (sortedInts.last() < 1.0) 1.0 else null)).filterNotNull().merge { a, b ->
                        abs(a - b) < 1E-6
                    }
                    val partitions = weldedInts.zipWithNext().mapNotNull {
                        val partition = from.sub(it.first, it.second)
                        if (partition.position(0.5) !in subtract) {
                            partition
                        } else {
                            null
                        }
                    }
                    Shape(partitions)
                } else {
                    if (from.position(0.0) !in subtract) from.shape else Shape.EMPTY
                }
            }
            ShapeTopology.OPEN -> {
                from.shape
            }
            ShapeTopology.MIXED -> {
                return difference(
                    from,
                    Shape(subtract.splitCompounds().filter { it.topology == ShapeTopology.OPEN }
                        .flatMap { it.contours })
                )
            }
        }
    }
}

/**
 * Applies a boolean difference operation between two [Shape]s.
 */
fun difference(from: Shape, subtract: Shape): Shape {
    if (from.empty) {
        return Shape.EMPTY
    }
    if (subtract.empty) {
        return from
    }
    return when (from.topology) {
        ShapeTopology.OPEN -> {
            when (subtract.topology) {
                ShapeTopology.OPEN -> from
                ShapeTopology.CLOSED -> {
                    Shape.compound(from.contours.map { difference(it, subtract) })
                }
                ShapeTopology.MIXED -> {
                    val closed = Shape(from.splitCompounds().filter { it.topology == ShapeTopology.CLOSED }
                        .flatMap { it.contours })
                    difference(closed, subtract)
                }
            }
        }
        ShapeTopology.CLOSED -> {
            when (subtract.topology) {
                ShapeTopology.OPEN -> from
                ShapeTopology.CLOSED -> {
                    val result = from.region2.difference(subtract.region2)
                    result.toShape()
                }
                ShapeTopology.MIXED -> {
                    val closed = Shape(from.splitCompounds().filter { it.topology == ShapeTopology.CLOSED }
                        .flatMap { it.contours })
                    difference(closed, subtract)
                }
            }
        }
        ShapeTopology.MIXED -> {
            val closed =
                Shape(from.splitCompounds().filter { it.topology == ShapeTopology.CLOSED }.flatMap { it.contours })
            val open = from.openContours
            Shape.compound(listOf(difference(closed, subtract)) + open.map { difference(it, subtract) })
        }
    }
}

/**
 * Applies a boolean difference operation between a [List] of [Shape]s and a [ShapeContour].
 */
fun difference(from: List<Shape>, subtract: ShapeContour): List<Shape> {
    return from.toRegion2().difference(subtract.ring2.region()).toShapes()
}

/**
 * Applies a boolean difference operation between a [List] of [Shape]s and a [Shape].
 */
fun difference(from: List<Shape>, subtract: Shape): List<Shape> {
    return from.toRegion2().difference(subtract.region2).toShapes()
}

/**
 * Applies a boolean difference operation between two [List]s of [Shape]s.
 */
fun difference(from: List<Shape>, subtract: List<Shape>): List<Shape> {
    return from.toRegion2().difference(subtract.toRegion2()).toShapes()
}

/**
 * Applies a boolean difference operation between a [List] of [Shape]s and every element of a two-dimensional [List]
 * of [Shape]s.
 *
 * The result is that of a boolean [difference] between [from] and each element of [subtract] in turn. The union of
 * the elements is subtracted at once: every difference makes what is left more complex, subtracting many elements
 * one after another takes many times as long.
 */
@JvmName("differenceIterative")
fun difference(from: List<Shape>, subtract: List<List<Shape>>): List<Shape> {
    if (subtract.isEmpty()) {
        return from
    }
    return from.toRegion2().difference(unionInPairs(subtract.map { it.toRegion2() })).toShapes()
}

/**
 * Applies a boolean org.openrndr.shape.union operation between two [ShapeContour]s.
 */
fun union(from: ShapeContour, add: ShapeContour): Shape {
    if (from === ShapeContour.EMPTY && add == ShapeContour.EMPTY) {
        return Shape.EMPTY
    }
    if (from === ShapeContour.EMPTY) {
        return add.shape
    }
    if (add === ShapeContour.EMPTY) {
        return from.shape
    }

    return if (from.closed) {
        val result = from.ring2.region().union(add.ring2.region())
        result.toShape()
    } else {
        from.shape
    }
}


/**
 * Applies a boolean org.openrndr.shape.union operation between a [Shape] and a [ShapeContour].
 */
fun union(from: Shape, add: ShapeContour): Shape {
    if (from === Shape.EMPTY && add === ShapeContour.EMPTY) {
        return Shape.EMPTY
    }
    if (from === Shape.EMPTY) {
        return add.shape
    }
    if (add === ShapeContour.EMPTY) {
        return from
    }
    val result = from.region2.union(add.ring2.region())
    return result.toShape()
}

/**
 * Applies a boolean org.openrndr.shape.union operation between two [Shape]s.
 */
fun union(from: Shape, add: Shape): Shape {
    return if (from.topology == ShapeTopology.CLOSED) {
        val result = from.region2.union(add.region2)
        result.toShape()
    } else {
        from
    }
}

/**
 * The union of all shapes of the list that have closed contours only, shapes with open contours are left out.
 *
 * The shapes are joined in pairs, the unions of the pairs in pairs, and so on: a union takes as long as its shapes
 * are complex. Joining the shapes one after another, as `reduce { a, b -> a.union(b) }` does, joins every shape with
 * the union of all shapes before it, which takes many times as long for many shapes.
 */
@JvmName("unionOfAll")
fun List<Shape>.union(): Shape {
    var first: Shape? = null
    val regions = ArrayList<Region2>(size)
    for (shape in this) {
        if (shape.topology == ShapeTopology.CLOSED) {
            if (first == null) first = shape
            regions.add(shape.region2)
        }
    }
    if (regions.size < 2) {
        return first ?: Shape.EMPTY
    }
    return unionInPairs(regions).toShape()
}

/**
 * The union of [regions], of which there is at least one: of pairs of them, of pairs of those unions, and so on. A
 * union takes as long as its regions are complex, joining the regions one after another joins every region with the
 * union of all regions before it.
 */
private fun unionInPairs(regions: List<Region2>): Region2 {
    var level = regions
    while (level.size > 1) {
        val joined = ArrayList<Region2>((level.size + 1) / 2)
        for (i in 0 until level.size step 2) {
            joined.add(if (i + 1 < level.size) level[i].union(level[i + 1]) else level[i])
        }
        level = joined
    }
    return level[0]
}

/**
 * Applies a boolean org.openrndr.shape.union operation between a [List] of [Shape]s and a [ShapeContour].
 */
fun union(from: List<Shape>, add: ShapeContour): List<Shape> {
    return from.toRegion2().union(add.ring2.region()).toShapes()
}

/**
 * Applies a boolean org.openrndr.shape.union operation between a [List] of [Shape]s and a [Shape].
 */
fun union(from: List<Shape>, add: Shape): List<Shape> {
    return from.toRegion2().union(add.region2).toShapes()
}

/**
 * Applies a boolean org.openrndr.shape.union operation between two [List]s of [Shape]s.
 */
fun union(from: List<Shape>, add: List<Shape>): List<Shape> {
    return from.toRegion2().union(add.toRegion2()).toShapes()
}

/**
 * Applies a boolean org.openrndr.shape.union operation between a [List] of [Shape]s and every element of a
 * two-dimensional [List] of [Shape]s.
 *
 * The result is that of a boolean [union] between [from] and each element of [add] in turn. The unions are made in
 * pairs, which takes a fraction of the time for many elements.
 */
@JvmName("unionIterative")
fun union(from: List<Shape>, add: List<List<Shape>>): List<Shape> {
    if (add.isEmpty()) {
        return from
    }
    val regions = ArrayList<Region2>(add.size + 1)
    regions.add(from.toRegion2())
    for (addShapes in add) {
        regions.add(addShapes.toRegion2())
    }
    return unionInPairs(regions).toShapes()
}

fun List<Double>.merge(f: (Double, Double) -> Boolean): List<Double> {
    val result = mutableListOf<Double>()
    result.add(this[0])
    var last = this[0]
    for (i in 1 until size) {
        if (!f(last, this[i])) {
            result.add(this[i])
            last = this[i]
        }
    }
    return result
}

/**
 * Applies a boolean intersection operation between two [ShapeContour]s.
 */
fun intersection(from: ShapeContour, with: ShapeContour): Shape {
    if (from.empty || with.empty)
        return Shape.EMPTY

    return if (from.closed) {
        val result = from.ring2.region().intersection(with.ring2.region())
        result.toShape()
    } else {
        return if (with.closed) {
            val ints = intersections(from, with)
            return if (ints.isNotEmpty()) {
                val sortedInts = ints.map { it.a.contourT }.sorted()
                val weldedInts = (listOf(if (sortedInts.first() > 0.0) 0.0 else null) + sortedInts + (if (sortedInts.last() < 1.0) 1.0 else null)).filterNotNull().merge { a, b ->
                    abs(a - b) < 1E-6
                }
                val partitions = weldedInts.zipWithNext().mapNotNull {
                    val partition = from.sub(it.first, it.second)
                    if (partition.position(0.5) in with) {
                        partition
                    } else {
                        null
                    }
                }
                Shape(partitions)
            } else {
                if (from.position(0.0) in with) from.shape else Shape.EMPTY
            }
        } else {
            from.shape
        }
    }
}

/**
 * Applies a boolean intersection operation between a [Shape] and a [ShapeContour].
 */
fun intersection(from: Shape, with: ShapeContour): Shape {
    if (from.empty || with.empty) {
        return Shape.EMPTY
    }

    return when (from.topology) {
        ShapeTopology.CLOSED -> {
            if (with.closed) {
                val result = from.region2.intersection(with.ring2.region())
                result.toShape()
            } else {
                return from
            }
        }
        ShapeTopology.OPEN -> {
            if (with.closed) {
                Shape.compound(from.contours.map {
                    intersection(it, with)
                })
            } else {
                return from
            }
        }
        ShapeTopology.MIXED -> {
            if (with.closed) {
                Shape.compound(from.splitCompounds().map {
                    intersection(it, with)
                })
            } else {
                return from
            }
        }
    }
}

/**
 * Applies a boolean intersection operation between a [ShapeContour] and [Shape].
 */
fun intersection(from: ShapeContour, with: Shape): Shape {
    if (from.empty || with.empty) {
        return Shape.EMPTY
    }

    return if (from.closed) {
        val result = from.ring2.region().intersection(with.region2)
        result.toShape()
    } else {
        when (with.topology) {
            ShapeTopology.CLOSED -> {
                val ints = with.contours.flatMap { intersections(from, it) }
                if (ints.isNotEmpty()) {
                    val sortedInts = ints.map { it.a.contourT }.sorted()
                    val weldedInts = (listOf(if (sortedInts.first() > 0.0) 0.0 else null) + sortedInts + (if (sortedInts.last() < 1.0) 1.0 else null)).filterNotNull().merge { a, b ->
                        abs(a - b) < 1E-6
                    }
                    val partitions = weldedInts.zipWithNext().mapNotNull {
                        val partition = from.sub(it.first, it.second)
                        if (partition.position(0.5) in with) {
                            partition
                        } else {
                            null
                        }
                    }
                    Shape(partitions)

                } else {
                    if (from.position(0.0) in with) from.shape else Shape.EMPTY
                }
            }
            ShapeTopology.OPEN -> {
                from.shape
            }
            ShapeTopology.MIXED -> {
                return intersection(
                    from,
                    Shape(with.splitCompounds().filter { it.topology == ShapeTopology.OPEN }.flatMap { it.contours })
                )
            }
        }
    }
}

/**
 * Applies a boolean intersection operation between two [Shape]s.
 */
fun intersection(from: Shape, with: Shape): Shape {
    return when (from.topology) {
        ShapeTopology.OPEN -> {
            when (with.topology) {
                ShapeTopology.OPEN -> from
                ShapeTopology.CLOSED -> {
                    Shape.compound(from.contours.map { intersection(it, with) })
                }
                ShapeTopology.MIXED -> {
                    val closed = Shape(from.splitCompounds().filter { it.topology == ShapeTopology.CLOSED }
                        .flatMap { it.contours })
                    intersection(closed, with)
                }
            }
        }
        ShapeTopology.CLOSED -> {
            when (with.topology) {
                ShapeTopology.OPEN -> from
                ShapeTopology.CLOSED -> {
                    val result = from.region2.intersection(with.region2)
                    result.toShape()
                }
                ShapeTopology.MIXED -> {
                    val closed = Shape(from.splitCompounds().filter { it.topology == ShapeTopology.CLOSED }
                        .flatMap { it.contours })
                    intersection(closed, with)
                }
            }
        }
        ShapeTopology.MIXED -> {
            val closed =
                Shape(from.splitCompounds().filter { it.topology == ShapeTopology.CLOSED }.flatMap { it.contours })
            val open = from.openContours
            Shape.compound(listOf(intersection(closed, with)) + open.map { intersection(it, with) })
        }
    }
}

/**
 * Applies a boolean intersection operation between a [List] of [Shape]s and a [ShapeContour].
 */
fun intersection(from: List<Shape>, with: ShapeContour): List<Shape> {
    return from.toRegion2().intersection(with.ring2.region()).toShapes()
}

/**
 * Applies a boolean intersection operation between a [List] of [Shape]s and a [Shape].
 */
fun intersection(from: List<Shape>, with: Shape): List<Shape> {
    return from.toRegion2().intersection(with.region2).toShapes()
}

/**
 * Applies a boolean intersection operation between two [List]s of [Shape]s.
 */
fun intersection(from: List<Shape>, with: List<Shape>): List<Shape> {
    return from.toRegion2().intersection(with.toRegion2()).toShapes()
}

/**
 * Applies a boolean intersection operation iteratively between a [List] of [Shape]s and a two-dimensional [List] of [Shape]s.
 *
 * [with] is traversed and a boolean [intersection] is applied between [from] and each element.
 */
@JvmName("intersectionIterative")
fun intersection(from: List<Shape>, with: List<List<Shape>>): List<Shape> {
    var left = from
    for (withShapes in with) {
        left = intersection(left, withShapes)
    }
    return left
}

class SegmentIntersection(val a: SegmentPoint, val b: SegmentPoint, val position: Vector2)

/** Calculates a [List] of all points where two [Segment2D]s intersect. */
fun intersections(a: Segment2D, b: Segment2D, vertexThreshold: Double = 1E-5): List<SegmentIntersection> {
    // Test if checking against self. This test should be improved such that it is not based on object identity
    if (a === b) {
        // Here we should handle self-intersections properly
        return emptyList()
    }
    return segmentIntersections(a, b, a.toCurve2(), b.toCurve2(), vertexThreshold)
}

/** The intersections of [a] and [b], whose kartifex curves are [ca] and [cb] */
private fun segmentIntersections(
    a: Segment2D,
    b: Segment2D,
    ca: Curve2,
    cb: Curve2,
    vertexThreshold: Double
): List<SegmentIntersection> {
    if ((a.linear && a.length == 0.0) || (b.linear && b.length == 0.0)) {
        return emptyList()
    }
    return run {
        Intersections.intersections(ca, cb).map {
            val at = when {
                it.x < vertexThreshold -> 0.0
                it.x >= 1.0 - vertexThreshold -> 1.0
                else -> it.x
            }
            val bt = when {
                it.y < vertexThreshold -> 0.0
                it.y >= 1.0 - vertexThreshold -> 1.0
                else -> it.y
            }
            val pointA = SegmentPoint(a, at, ca.position(it.x).toVector2())
            val pointB = SegmentPoint(b, bt, pointA.position)
            SegmentIntersection(pointA, pointB, pointA.position)
        }
    }
}

/**
 * Can this segment loop back on itself? Only a cubic can, and only when neither its x nor its y is monotone: the
 * derivative of a coordinate keeps its sign when the differences of its control points do.
 */
private fun Segment2D.canLoop(): Boolean {
    if (control.size != 2) return false
    fun monotone(a: Double, b: Double, c: Double, d: Double): Boolean {
        val d0 = b - a
        val d1 = c - b
        val d2 = d - c
        return (d0 >= 0.0 && d1 >= 0.0 && d2 >= 0.0) || (d0 <= 0.0 && d1 <= 0.0 && d2 <= 0.0)
    }
    return !monotone(start.x, control[0].x, control[1].x, end.x) &&
            !monotone(start.y, control[0].y, control[1].y, end.y)
}

/** Do [a] and [b] overlap, or lie closer than [epsilon] to each other? */
private fun boundsOverlap(a: Rectangle, b: Rectangle, epsilon: Double): Boolean =
    a.x <= b.x + b.width + epsilon && b.x <= a.x + a.width + epsilon &&
            a.y <= b.y + b.height + epsilon && b.y <= a.y + a.height + epsilon

@JvmRecord
data class ContourIntersection(val a: ContourPoint, val b: ContourPoint, val position: Vector2)

/**
 * Calculates a [List] of all points of where paths intersect between two [ShapeContour]s.
 */
fun intersections(a: ShapeContour, b: ShapeContour, vertexThreshold: Double = 1E-5): List<ContourIntersection> {
    val selfTest = a === b
    val result = mutableListOf<ContourIntersection>()

    if (a.empty || b.empty) {
        return emptyList()
    }

    val lastA = a.segments.lastIndex
    val lastB = b.segments.lastIndex
    val curvesA = a.segments.map { it.toCurve2() }
    val curvesB = if (selfTest) curvesA else b.segments.map { it.toCurve2() }
    // segments whose bounds are apart cannot intersect, the margin covers the tolerance of kartifex
    val margin = Intersections.SPATIAL_EPSILON * 10.0
    // this is where we should use a sweepline approach
    for ((ia, sa) in a.segments.withIndex()) {
        for ((ib, sb) in b.segments.withIndex()) {
            if (selfTest && ib > ia) {
                continue
            }
            if (sa === sb || !boundsOverlap(sa.bounds, sb.bounds, margin)) {
                continue
            }
            val segmentIntersections = segmentIntersections(sa, sb, curvesA[ia], curvesB[ib], vertexThreshold).let {
                if (selfTest) {
                    it.filterNot { intersection -> intersection.a.segmentT == 1.0 && intersection.b.segmentT == 0.0 || intersection.a.segmentT == 0.0 && intersection.b.segmentT == 1.0 }
                } else {
                    it
                }
            }
            result.addAll(segmentIntersections.map {
                val at = if (it.a.segmentT == 1.0 && ia != lastA) 0.0 else it.a.segmentT
                val ai = if (it.a.segmentT == 1.0 && ia != lastA) ia + 1 else ia
                val bt = if (it.b.segmentT == 1.0 && ib != lastB) 0.0 else it.b.segmentT
                val bi = if (it.b.segmentT == 1.0 && ib != lastB) ib + 1 else ib

                ContourIntersection(
                    ContourPoint(a, (ai + at) / a.segments.size, a.segments[ai], at, it.position),
                    ContourPoint(b, (bi + bt) / b.segments.size, b.segments[bi], bt, it.position),
                    it.position
                )
            })
        }
    }


    return if (selfTest) {
        // the same intersection is found from both segments that meet at it
        val unique = mutableListOf<ContourIntersection>()
        for (intersection in result) {
            if (unique.none {
                    abs(it.a.contourT - intersection.a.contourT) < 1E-5 &&
                            abs(it.b.contourT - intersection.b.contourT) < 1E-5
                }) {
                unique.add(intersection)
            }
        }
        unique
    } else {
        result
    }
}

/**
 * Calculates a [List] of all points of where paths intersect between the two [Shape]s.
 */
fun intersections(a: Shape, b: Shape): List<ContourIntersection> {
    return a.contours.flatMap { ac ->
        b.contours.flatMap { bc ->
            intersections(ac, bc)
        }
    }
}

/**
 * Finds every pair of distinct parameters (t1, t2), with t1 < t2, at which this [Curve2]
 * revisits the same point, i.e. where it loops back on itself. Only a cubic curve can do this:
 * a line is straight by definition, and a quadratic BΓ©zier traces a monotonic parabolic arc
 * that never revisits a point, so both return an empty list immediately.
 *
 * Detected by recursively bisecting the curve and collecting self-intersections of either half,
 * plus crossings between the two halves -- using kartifex's own pairwise curve-intersection
 * finder, [Intersections.intersections], and ignoring the point the two halves necessarily share
 * at the split. A loop entirely contained within a single leaf interval at [maxDepth] would be
 * missed, but that requires an extremely tight loop relative to the curve's overall size.
 */
private fun Curve2.selfIntersectionParameters(maxDepth: Int = 6): List<Vec2> {
    if (this is Line2 || this is Bezier2.QuadraticBezier2 || maxDepth <= 0) {
        return emptyList()
    }
    val halves = split(0.5)
    val a = halves[0]
    val b = halves[1]
    val result = mutableListOf<Vec2>()
    a.selfIntersectionParameters(maxDepth - 1).forEach { (t1, t2) -> result.add(Vec2(t1 * 0.5, t2 * 0.5)) }
    b.selfIntersectionParameters(maxDepth - 1).forEach { (t1, t2) -> result.add(Vec2(0.5 + t1 * 0.5, 0.5 + t2 * 0.5)) }
    Intersections.intersections(a, b).forEach { (ta, tb) ->
        // ignore the point a and b necessarily share at the split, in either direction: the
        // second also covers this whole curve's own start coinciding with its own end, which
        // happens once this is itself an extracted loop (see removeSelfIntersections) and isn't
        // a genuine self-intersection on its own.
        val trivial = (ta > 1.0 - Intersections.PARAMETRIC_EPSILON && tb < Intersections.PARAMETRIC_EPSILON) ||
            (ta < Intersections.PARAMETRIC_EPSILON && tb > 1.0 - Intersections.PARAMETRIC_EPSILON)
        if (!trivial) {
            result.add(Vec2(ta * 0.5, 0.5 + tb * 0.5))
        }
    }
    return result
}

/** `true` if this [Curve2] loops back on itself anywhere. See [selfIntersectionParameters]. */
private fun Curve2.hasSelfIntersection(maxDepth: Int = 6): Boolean =
    selfIntersectionParameters(maxDepth).isNotEmpty()

/**
 * `true` if this [ShapeContour] crosses or touches itself anywhere: either a single segment
 * that loops back on itself, or two (not necessarily adjacent) segments that cross or touch.
 *
 * This goes directly to kartifex's curve-intersection finder ([Intersections.intersections]) on
 * every pair of segments, rather than reusing [intersections]: that function explicitly skips
 * comparing a segment against itself (`a === b`), so it can never detect a single BΓ©zier segment
 * looping back on itself -- only crossings between distinct segments.
 */
val ShapeContour.isSelfIntersecting: Boolean
    get() {
        val nonEmpty = segments.filterNot { it.linear && it.length == 0.0 }
        val curves = nonEmpty.map { it.toCurve2() }

        if (nonEmpty.indices.any { nonEmpty[it].canLoop() && curves[it].hasSelfIntersection() }) {
            return true
        }

        val margin = Intersections.SPATIAL_EPSILON * 10.0
        for (ia in curves.indices) {
            for (ib in (ia + 1) until curves.size) {
                if (!boundsOverlap(nonEmpty[ia].bounds, nonEmpty[ib].bounds, margin)) {
                    continue
                }
                val hits = Intersections.intersections(curves[ia], curves[ib])
                val genuine = hits.any { (ta, tb) ->
                    !((ta > 1.0 - Intersections.PARAMETRIC_EPSILON && tb < Intersections.PARAMETRIC_EPSILON) ||
                        (ta < Intersections.PARAMETRIC_EPSILON && tb > 1.0 - Intersections.PARAMETRIC_EPSILON))
                }
                if (genuine) {
                    return true
                }
            }
        }

        return false
    }

/**
 * Splits a [Shape] into two separate [Shape]s from given [LineSegment].
 *
 * [LineSegment] doesn't necessarily need to cover the full length of the [Shape],
 * as it will be extended on both ends to ensure it splits the whole [Shape].
 *
 * @return A pair containing two partial [Shape]s.
 */
fun split(shape: Shape, cutter: LineSegment): Pair<Shape, Shape> {
    val center = (cutter.end + cutter.start) / 2.0
    val direction = (cutter.end - cutter.start).normalized
    val perpendicular = direction.perpendicular(shape.contours.first().polarity)
    val extend = 50000.0

    val splitLine = LineSegment(center - direction * extend, center + direction * extend)

    val leftContour = shape {
        contour {
            moveTo(splitLine.start)
            lineTo(cursor + perpendicular * extend)
            lineTo(cursor + direction * extend)
            lineTo(splitLine.end)
            lineTo(splitLine.start)
            close()
        }
    }

    val rightContour = shape {
        contour {
            moveTo(splitLine.start)
            lineTo(cursor - perpendicular * extend)
            lineTo(cursor + direction * extend)
            lineTo(splitLine.end)
            lineTo(splitLine.start)
            close()
        }
    }
    val leftShape = difference(shape, leftContour)
    val rightShape = difference(shape, rightContour)
    return Pair(leftShape, rightShape)
}

/**
 * Splits a [ShapeContour] with another [ShapeContour].
 *
 * If there is no intersection, the original contour is returned.
 */
fun split(from: ShapeContour, cutter: ShapeContour): List<ShapeContour> {
    if (from.empty) return listOf()
    if (cutter.empty) return listOf(from)

    val ints = intersections(from, cutter)
    return performSplit(from, ints)
}

/**
 * Splits a [ShapeContour] with all other [ShapeContour] in a [List].
 */
fun split(from: ShapeContour, cutters: List<ShapeContour>): List<ShapeContour> {
    if (from.empty) return listOf()

    // Do `it != from` because we may want to split all org.openrndr.shape.contours
    // in a collection at their intersections.
    // We would iterate over each element and cut against
    // "all other items". Building a collection with "all other items"
    // for each item is tedious. Easier to just discard if equal.
    val validCutters = cutters.filter { !it.empty && it != from }
    if (validCutters.isEmpty()) return listOf(from)

    val ints = validCutters.map { cutter ->
        intersections(from, cutter)
    }.flatten()

    return performSplit(from, ints)
}

/**
 * Splits this [ShapeContour] at each of the given contour-relative parameters, welding
 * near-duplicate split points (within 1E-6) and padding the ends with 0.0/1.0 for an open
 * contour so the first and last pieces reach all the way to its actual endpoints.
 */
private fun ShapeContour.splitAt(ts: List<Double>): List<ShapeContour> {
    return if (ts.isNotEmpty()) {
        val sortedTs = ts.sorted()
        val weldedTs = (if (closed) {
            sortedTs + (if (sortedTs.first() > 0.0) 1 + sortedTs.first() else null)
        } else {
            listOf(if (sortedTs.first() > 0.0) 0.0 else null) +
                    sortedTs + (if (sortedTs.last() < 1.0) 1.0 else null)
        }).filterNotNull().merge { a, b -> abs(a - b) < 1E-6 }
        weldedTs.zipWithNext().map { sub(it.first, it.second) }
    } else {
        listOf(this)
    }
}

/**
 * Performs the actual ShapeContour cutting. Receive the shape to be cut
 * and a list of all the cut points.
 */
private fun performSplit(from: ShapeContour, ints: List<ContourIntersection>):
        List<ShapeContour> {
    return from.splitAt(ints.map { it.a.contourT })
}

/**
 * `true` if this [Shape] crosses or touches itself anywhere: either one of its [ShapeContour]s
 * is self-intersecting on its own ([ShapeContour.isSelfIntersecting]), or two distinct contours
 * cross or touch each other.
 *
 * Distinct contours are compared with [intersections], which is reliable for that case -- the
 * gap it has (comparing a segment against itself) only matters when checking a contour against
 * itself, which [ShapeContour.isSelfIntersecting] handles correctly instead.
 */
fun Shape.isSelfIntersecting(): Boolean {
    if (contours.any { it.isSelfIntersecting }) {
        return true
    }
    for (i in contours.indices) {
        for (j in (i + 1) until contours.size) {
            if (intersections(contours[i], contours[j]).isNotEmpty()) {
                return true
            }
        }
    }
    return false
}

fun Shape.removeSelfIntersections(fillRule: FillRule = FillRule.NON_ZERO): Shape {

    val kfill = when (fillRule) {
        FillRule.EVEN_ODD -> KFillRule.EVEN_ODD
        FillRule.NON_ZERO -> KFillRule.NON_ZERO
    }

    return this.region2.removeSelfIntersections(kfill).toShape()
}

/**
 * Finds every pair of contour-relative parameters (t1, t2), with t1 < t2, at which this
 * [ShapeContour] revisits a point it has already visited -- whether that's a single segment
 * looping back on itself (via [Curve2.selfIntersectionParameters], which [intersections] can
 * never detect on its own, since it skips comparing a segment against itself), or a crossing
 * between two distinct segments (via [intersections]).
 */
private fun ShapeContour.selfIntersectionParameters(): List<Pair<Double, Double>> {
    val n = segments.size
    val loopPairs = segments.indices.flatMap { i ->
        segments[i].toCurve2().selfIntersectionParameters().map { (t1, t2) -> (i + t1) / n to (i + t2) / n }
    }
    val crossingPairs = intersections(this, this).map {
        val t1 = it.a.contourT
        val t2 = it.b.contourT
        minOf(t1, t2) to maxOf(t1, t2)
    }
    return loopPairs + crossingPairs
}

/**
 * Resolves self-intersections of this [ShapeContour].
 *
 * For a closed contour this delegates to [Shape.removeSelfIntersections], which resolves the
 * enclosed area under [fillRule].
 *
 * An open contour doesn't enclose an area, so there's no fill rule to apply (the [fillRule]
 * parameter is ignored): every self-crossing loop is excised instead, trimming the two crossing
 * strands back to the point they share and reconnecting them, repeatedly, until no crossing
 * remains -- preserving the contour's original start and end point. The result always has
 * exactly one contour.
 */
fun ShapeContour.removeSelfIntersections(fillRule: FillRule = FillRule.NON_ZERO): Shape {
    return if (closed) {
        shape.removeSelfIntersections(fillRule)
    } else {
        Shape(listOf(exciseSelfIntersectionLoops()))
    }
}

private fun ShapeContour.exciseSelfIntersectionLoops(attempts: Int = 0): ShapeContour {
    if (attempts > 32) {
        error("tried more than 32 times to remove self-intersection loops")
    }
    val (t1, t2) = selfIntersectionParameters().minByOrNull { it.first } ?: return this

    val head = sub(0.0, t1)
    val tail = sub(t2, 1.0)
    return when {
        head.segments.isEmpty() -> tail.exciseSelfIntersectionLoops(attempts + 1)
        tail.segments.isEmpty() -> head.exciseSelfIntersectionLoops(attempts + 1)
        else -> {
            val tailSegments = tail.segments.toMutableList()
            tailSegments[0] = tailSegments.first().copy(start = head.segments.last().end)
            val stitchedTail = ShapeContour(tailSegments, closed = false)
            head.exciseSelfIntersectionLoops(attempts + 1) + stitchedTail.exciseSelfIntersectionLoops(attempts + 1)
        }
    }
}