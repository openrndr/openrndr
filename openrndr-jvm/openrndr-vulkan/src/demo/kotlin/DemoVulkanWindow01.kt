import org.openrndr.WindowConfiguration
import org.openrndr.application
import org.openrndr.color.ColorRGBa
import org.openrndr.draw.isolatedWithTarget
import org.openrndr.draw.renderTarget
import org.openrndr.math.Vector2
import org.openrndr.window
import kotlin.math.sin

/**
 * An SDL window and a child window drawn with the Vulkan backend. Run it with `./gradlew
 * :openrndr-jvm:openrndr-vulkan:runDemoVulkanWindow01` or from the IDE: the build sets
 * `-Dorg.openrndr.sdl.graphics=vulkan` for everything this module runs.
 *
 * The top right quarter is green and the red square sits in the top left corner when the image is upright.
 */
fun main() = application {
    configure {
        width = 640
        height = 480
        title = "Vulkan"
        windowResizable = true
    }
    program {
        window(WindowConfiguration(width = 240, height = 180, title = "child")) {
            extend {
                drawer.clear(ColorRGBa.BLUE)
                drawer.fill = ColorRGBa.YELLOW
                drawer.circle(drawer.bounds.center, 40.0 + 10.0 * sin(seconds * 3.0))
            }
        }
        val offscreen = renderTarget(64, 64) { colorBuffer() }
        extend {
            drawer.isolatedWithTarget(offscreen) { clear(ColorRGBa.RED) }
            drawer.clear(ColorRGBa.PINK)
            drawer.image(offscreen.colorBuffer(0))
            drawer.fill = ColorRGBa.GREEN
            drawer.stroke = null
            drawer.rectangle(width / 2.0, 0.0, width / 2.0, height / 2.0)
            drawer.fill = ColorRGBa.WHITE
            drawer.stroke = ColorRGBa.BLACK
            drawer.strokeWeight = 4.0
            drawer.circle(Vector2(width * 0.25 + 40.0 * sin(seconds), height * 0.75), 50.0)
        }
    }
}
