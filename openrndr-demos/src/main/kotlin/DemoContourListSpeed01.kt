import org.openrndr.KEY_SPACEBAR
import org.openrndr.application
import org.openrndr.color.ColorRGBa
import org.openrndr.draw.isolated
import org.openrndr.draw.loadFont
import org.openrndr.math.Polar
import org.openrndr.math.Vector2
import org.openrndr.resourceUrl
import org.openrndr.shape.Circle
import org.openrndr.shape.ShapeContour
import kotlin.math.sin

/**
 * Demonstrates the speed of `drawer.contours`: 1400 small contours are drawn with a single call of it, or one by one
 * with `drawer.contour`. The contours are made once, the time that is shown is that of the calls alone, averaged over
 * the last frames.
 *
 * Space switches between the list and the single contours. A list is drawn with the draw calls of a few contours:
 * convex fills that follow each other share a draw call, and when no contour overlaps another all fills and all
 * strokes are drawn together.
 *
 * `k` changes the kind of contour: hexagons, which are convex, stars, whose fills are stenciled, and circles, whose
 * curves are flattened for every draw. `s` switches the strokes on and off. `o` makes the contours overlap: their
 * fills and strokes then have to be drawn in the order of the contours, with strokes a list is drawn one by one as
 * well and takes as long.
 */
fun main() = application {
    configure {
        width = 1280
        height = 720
    }
    program {
        val font = loadFont(resourceUrl("/fonts/IBMPlexMono-Regular.ttf"), 16.0)

        val columns = 50
        val rows = 28
        val spacing = 25.0
        val centers = List(columns * rows) { Vector2(27.5 + (it % columns) * spacing, 22.5 + (it / columns) * spacing) }

        fun ngon(center: Vector2, n: Int, outer: Double, inner: Double) = ShapeContour.fromPoints(
            List(n) { i -> center + Polar(i * 360.0 / n, if (i % 2 == 0) outer else inner).cartesian }, closed = true
        )

        val kinds = listOf("hexagons", "stars", "circles")

        /** the contours of [kind] with [radius]: 9 keeps them apart, 16 makes them overlap their neighbours */
        fun contours(kind: Int, radius: Double) = centers.map {
            when (kind) {
                0 -> ngon(it, 6, radius, radius)
                1 -> ngon(it, 10, radius, radius * 0.45)
                else -> Circle(it, radius).contour
            }
        }

        val apart = kinds.indices.map { contours(it, 9.0) }
        val overlapping = kinds.indices.map { contours(it, 16.0) }

        var asList = true
        var kind = 0
        var stroked = true
        var overlap = false

        // the time of the last calls, in milliseconds
        val times = ArrayDeque<Double>()

        keyboard.keyDown.listen {
            when {
                it.key == KEY_SPACEBAR -> asList = !asList
                it.name == "k" -> kind = (kind + 1) % kinds.size
                it.name == "s" -> stroked = !stroked
                it.name == "o" -> overlap = !overlap
            }
            times.clear()
        }

        extend {
            drawer.clear(ColorRGBa.BLACK)
            drawer.isolated {
                // a slow zoom about the center
                translate(width / 2.0, height / 2.0)
                scale(1.0 + 0.05 * sin(seconds * 0.5))
                translate(-width / 2.0, -height / 2.0)

                fill = ColorRGBa.PINK.opacify(0.7)
                stroke = if (stroked) ColorRGBa.WHITE else null
                strokeWeight = 1.0

                val contours = (if (overlap) overlapping else apart)[kind]
                val start = System.nanoTime()
                if (asList) {
                    contours(contours)
                } else {
                    for (contour in contours) contour(contour)
                }
                times.addLast((System.nanoTime() - start) / 1E6)
                if (times.size > 60) times.removeFirst()
            }

            drawer.fill = ColorRGBa.BLACK.opacify(0.8)
            drawer.stroke = null
            drawer.rectangle(10.0, 10.0, 600.0, 100.0)
            drawer.fill = ColorRGBa.WHITE
            drawer.fontMap = font
            val mode = if (asList) "drawer.contours(list)" else "drawer.contour, one by one"
            drawer.text("$mode  (space)", 20.0, 34.0)
            drawer.text("${centers.size} ${kinds[kind]}: ${"%.2f".format(times.average())} ms", 20.0, 56.0)
            drawer.text("kind: ${kinds[kind]} (k)   strokes: ${if (stroked) "on" else "off"} (s)", 20.0, 78.0)
            drawer.text("contours: ${if (overlap) "overlapping" else "apart"} (o)", 20.0, 100.0)
        }
    }
}
