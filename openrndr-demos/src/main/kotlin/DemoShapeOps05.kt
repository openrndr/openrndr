import org.openrndr.application
import org.openrndr.color.ColorRGBa
import org.openrndr.draw.loadFont
import org.openrndr.math.Vector2
import org.openrndr.math.Vector3
import org.openrndr.math.transforms.buildTransform
import org.openrndr.resourceUrl
import org.openrndr.shape.Rectangle
import org.openrndr.shape.union
import kotlin.math.cos

/**
 * A demonstration of complex shape unions.
 * This demonstrates perfect clipping for line based shapes
 *
 * The union of the list of 324 shapes joins them in pairs: joining them one after another with `reduce` takes 17
 * times as long.
 *
 * The times of a frame, of making the union and of drawing it are shown, averaged over the last 60 frames.
 */

fun main() = application {
    configure {
        width = 800
        height = 800
    }
    program {
        val font = loadFont(resourceUrl("/fonts/IBMPlexMono-Regular.ttf"), 16.0)

        // the times of the last frames, in milliseconds
        val frameTimes = ArrayDeque<Double>()
        val unionTimes = ArrayDeque<Double>()
        val drawTimes = ArrayDeque<Double>()
        fun ArrayDeque<Double>.record(nanoseconds: Long) {
            addLast(nanoseconds / 1E6)
            if (size > 60) removeFirst()
        }
        var lastFrame = System.nanoTime()

        extend {
            val now = System.nanoTime()
            frameTimes.record(now - lastFrame)
            lastFrame = now

            drawer.clear(ColorRGBa.GRAY)
            val circles = List(18) { y ->
                List(18) { x ->
                    Rectangle.fromCenter(
                       Vector2.ZERO,
                        cos(seconds * 0.1 + (x + y) * 0.1) * 50.0 + 50.0,
                        cos(seconds * 0.1 + (x + y) * 0.1) * 50.0 + 50.0
                    ).shape.transform(buildTransform {
                        translate(Vector2((x + 1.5) * 40.0,
                            (y + 1.5) * 40.0))
                        rotate(Vector3.UNIT_Z, 45.0 + x*10.0 + y*10.0 + seconds * 30.0)
                    })
                }
            }.flatten()
            val unionStart = System.nanoTime()
            // the union of the list joins the shapes in pairs, a reduce would join every shape with the union of all
            // shapes before it
            val result = circles.union()
            unionTimes.record(System.nanoTime() - unionStart)

            drawer.fill = ColorRGBa.BLACK
            //drawer.fill = null
            drawer.stroke = ColorRGBa.WHITE
            val drawStart = System.nanoTime()
            drawer.shape(result)
            drawTimes.record(System.nanoTime() - drawStart)

            drawer.fill = ColorRGBa.BLACK.opacify(0.8)
            drawer.stroke = null
            drawer.rectangle(10.0, 10.0, 300.0, 78.0)
            drawer.fill = ColorRGBa.WHITE
            drawer.fontMap = font
            drawer.text("frame: ${"%6.2f".format(frameTimes.average())} ms", 20.0, 34.0)
            drawer.text("union: ${"%6.2f".format(unionTimes.average())} ms", 20.0, 56.0)
            drawer.text("draw:  ${"%6.2f".format(drawTimes.average())} ms", 20.0, 78.0)
        }
    }
}