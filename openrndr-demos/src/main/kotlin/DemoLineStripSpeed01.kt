import org.openrndr.KEY_SPACEBAR
import org.openrndr.application
import org.openrndr.color.ColorRGBa
import org.openrndr.draw.DrawerConfiguration
import org.openrndr.draw.LineCap
import org.openrndr.draw.LineJoin
import org.openrndr.draw.isolated
import org.openrndr.draw.loadFont
import org.openrndr.math.Vector2
import org.openrndr.resourceUrl
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/**
 * Demonstrates the speed of strokes that are expanded by shaders, [DrawerConfiguration.shaderStrokes]: 200 line
 * strips of 1000 points each are drawn with a single call of `drawer.lineStrips`. The points are made once, the time
 * that is shown is that of the call alone, averaged over the last frames.
 *
 * Space switches between expanding the strokes in shaders and on the CPU, as before. `j` changes the line join and
 * `c` the line cap: on the CPU round joins and caps cost several times as much as miters and butt caps, in shaders
 * they cost the same. `r` changes between smooth strips and rough strips, which have a sharp turn at every point.
 *
 * Strokes are expanded by shaders while the view scales them by the same amount in all directions, as the slow
 * rotation and zoom here do.
 */
fun main() = application {
    configure {
        width = 1280
        height = 720
    }
    program {
        val font = loadFont(resourceUrl("/fonts/IBMPlexMono-Regular.ttf"), 16.0)

        /** 200 waves across the window, of 1000 points each, [roughness] moves every point up or down */
        fun strips(roughness: Double): List<List<Vector2>> {
            val random = Random(0)
            return List(200) { s ->
                val phase = s * 0.37
                val y = height * (s + 0.5) / 200.0
                List(1000) { i ->
                    val x = width * i / 999.0
                    Vector2(
                        x,
                        y + 30.0 * sin(x * 0.01 + phase) + 6.0 * cos(x * 0.07 + phase * 3.0) + random.nextDouble(-1.0, 1.0) * roughness
                    )
                }
            }
        }

        val smooth = strips(0.0)
        val rough = strips(1.5)
        var useRough = false
        var join = LineJoin.ROUND
        var cap = LineCap.ROUND

        keyboard.keyDown.listen {
            when {
                it.key == KEY_SPACEBAR -> DrawerConfiguration.shaderStrokes = !DrawerConfiguration.shaderStrokes
                it.name == "j" -> join = LineJoin.entries[(join.ordinal + 1) % LineJoin.entries.size]
                it.name == "c" -> cap = LineCap.entries[(cap.ordinal + 1) % LineCap.entries.size]
                it.name == "r" -> useRough = !useRough
            }
        }

        // the time of the last calls, in milliseconds
        val times = ArrayDeque<Double>()

        extend {
            drawer.clear(ColorRGBa.BLACK)
            drawer.isolated {
                // a rotation and a zoom about the center: a uniform scale
                translate(width / 2.0, height / 2.0)
                rotate(sin(seconds * 0.2) * 4.0)
                scale(1.0 + 0.1 * sin(seconds * 0.5))
                translate(-width / 2.0, -height / 2.0)

                stroke = ColorRGBa.WHITE.opacify(0.6)
                strokeWeight = 1.5
                lineJoin = join
                lineCap = cap

                val start = System.nanoTime()
                lineStrips(if (useRough) rough else smooth)
                times.addLast((System.nanoTime() - start) / 1E6)
                if (times.size > 60) times.removeFirst()
            }

            drawer.fill = ColorRGBa.BLACK.opacify(0.8)
            drawer.stroke = null
            drawer.rectangle(10.0, 10.0, 560.0, 100.0)
            drawer.fill = ColorRGBa.WHITE
            drawer.fontMap = font
            val mode = if (DrawerConfiguration.shaderStrokes) "shaders" else "CPU"
            drawer.text("strokes expanded by: $mode  (space)", 20.0, 34.0)
            drawer.text("lineStrips of 200 x 1000 points: ${"%.2f".format(times.average())} ms", 20.0, 56.0)
            drawer.text("join: $join (j)   cap: $cap (c)", 20.0, 78.0)
            drawer.text("strips: ${if (useRough) "rough" else "smooth"} (r)", 20.0, 100.0)
        }
    }
}
