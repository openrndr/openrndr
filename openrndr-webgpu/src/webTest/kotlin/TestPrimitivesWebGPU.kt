import kotlinx.coroutines.test.runTest
import org.graphiks.webgpu.GPUErrorFilter
import org.openrndr.Configuration
import org.openrndr.ProgramImplementation
import org.openrndr.color.ColorRGBa
import org.openrndr.draw.*
import org.openrndr.internal.Driver
import org.openrndr.math.Vector2
import org.openrndr.math.Vector3
import org.openrndr.shape.Circle
import org.openrndr.shape.Rectangle
import org.openrndr.shape.contour
import org.openrndr.webgpu.ApplicationWebGPU
import org.openrndr.webgpu.DriverWebGPU
import web.dom.ElementId
import web.dom.document
import web.html.HTMLCanvasElement
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The primitives of the drawer on the WebGPU driver: each is drawn in white or red on black, without an error of the
 * driver or of WebGPU, and lights about as many pixels as its shape has.
 */
class TestPrimitivesWebGPU {
    @BeforeTest
    fun canvas() = useOffscreenCanvasWhereNeeded()

    @Test
    fun drawsThePrimitivesOfTheDrawer() = runTest {
        // the number of pixels that are lit, on a canvas of 200 by 100
        val expected = mapOf(
            "lineSegment" to 300..600,
            "lineSegment wide" to 1400..2200,
            "lineStrip" to 350..700,
            "lineLoop" to 600..1100,
            "lineSegments" to 300..600,
            "contour open" to 250..600,
            "contour closed fill" to 4900..5700,
            "shape" to 4900..5300,
            "circle stroke" to 3100..3500,
            "circles batch" to 2400..2900,
            "rectangles batch" to 1800..2100,
            // on the corner of four pixels of the multisampled canvas
            "point" to 1..4,
            "points" to 2..8,
            "lineSegment 3d" to 300..600,
            "vertexBuffer fan" to 14400..14400,
            "vertexBuffer strip" to 14400..14400,
        )
        val cases = mapOf<String, Drawer.() -> Unit>(
            "lineSegment" to { stroke = ColorRGBa.WHITE; lineSegment(10.0, 10.0, 190.0, 90.0) },
            "lineSegment wide" to { stroke = ColorRGBa.WHITE; strokeWeight = 8.0; lineSegment(10.0, 10.0, 190.0, 90.0) },
            "lineStrip" to { stroke = ColorRGBa.WHITE; lineStrip(listOf(Vector2(10.0, 10.0), Vector2(100.0, 90.0), Vector2(190.0, 10.0))) },
            "lineLoop" to { stroke = ColorRGBa.WHITE; lineLoop(listOf(Vector2(10.0, 10.0), Vector2(100.0, 90.0), Vector2(190.0, 10.0))) },
            "lineSegments" to { stroke = ColorRGBa.WHITE; lineSegments(listOf(Vector2(10.0, 10.0), Vector2(100.0, 90.0), Vector2(190.0, 10.0), Vector2(190.0, 90.0))) },
            "contour open" to { stroke = ColorRGBa.WHITE; fill = null; contour(contour { moveTo(10.0, 10.0); curveTo(100.0, 90.0, 190.0, 10.0) }) },
            "contour closed fill" to { stroke = ColorRGBa.WHITE; fill = ColorRGBa.RED; contour(Circle(100.0, 50.0, 40.0).contour) },
            "shape" to { stroke = null; fill = ColorRGBa.RED; shape(Circle(100.0, 50.0, 40.0).shape) },
            "circle stroke" to { stroke = ColorRGBa.WHITE; strokeWeight = 4.0; circle(100.0, 50.0, 30.0) },
            "circles batch" to { circles(listOf(Circle(50.0, 50.0, 20.0), Circle(150.0, 50.0, 20.0))) },
            "rectangles batch" to { rectangles(listOf(Rectangle(10.0, 10.0, 30.0, 30.0), Rectangle(100.0, 10.0, 30.0, 30.0))) },
            "point" to { fill = ColorRGBa.WHITE; point(100.0, 50.0) },
            "points" to { fill = ColorRGBa.WHITE; points(listOf(Vector2(10.0, 10.0), Vector2(100.0, 50.0))) },
            "lineSegment 3d" to { stroke = ColorRGBa.WHITE; lineSegment(Vector3(10.0, 10.0, 0.0), Vector3(190.0, 90.0, 0.0)) },
            "vertexBuffer fan" to {
                val vb = vertexBuffer(vertexFormat { position(3) }, 4)
                vb.put { write(Vector3(10.0, 10.0, 0.0)); write(Vector3(10.0, 90.0, 0.0)); write(Vector3(190.0, 90.0, 0.0)); write(Vector3(190.0, 10.0, 0.0)) }
                fill = ColorRGBa.RED
                vertexBuffer(vb, DrawPrimitive.TRIANGLE_FAN)
            },
            "vertexBuffer strip" to {
                val vb = vertexBuffer(vertexFormat { position(3); color(4) }, 4)
                vb.put { for (p in listOf(Vector3(10.0, 10.0, 0.0), Vector3(10.0, 90.0, 0.0), Vector3(190.0, 10.0, 0.0), Vector3(190.0, 90.0, 0.0))) { write(p); write(ColorRGBa.RED) } }
                shadeStyle = shadeStyle { fragmentTransform = "x_fill = va_color;" }
                vertexBuffer(vb, DrawPrimitive.TRIANGLE_STRIP)
            },
        )
        for ((name, draw) in cases) {
            val configuration = Configuration()
            document.getElementById(ElementId(configuration.canvasId))?.remove()
            val canvas = document.createElement("canvas") as HTMLCanvasElement
            canvas.id = ElementId(configuration.canvasId)
            canvas.setAttribute("style", "width: 200px; height: 100px")
            document.body.appendChild(canvas)
            val program = ProgramImplementation()
            val application = ApplicationWebGPU(program, configuration)
            try {
                application.setup()
                val driver = Driver.instance as DriverWebGPU
                driver.device.pushErrorScope(GPUErrorFilter.Validation)
                @Suppress("DEPRECATION")
                program.drawer.reset()
                program.drawer.ortho()
                program.drawer.clear(ColorRGBa.BLACK)
                program.drawer.draw()
                driver.submit()
                val pixels = driver.surface.readPixels()
                assertNull(driver.device.popErrorScope().getOrThrow()?.message, name)
                // in the pixels of the drawer
                val scale = pixels.width / 200
                var lit = 0
                for (y in 0 until 100) for (x in 0 until 200) {
                    val c = pixels.color(x * scale, y * scale)
                    if (c.r + c.g + c.b > 0.1) lit++
                }
                assertTrue(lit in expected.getValue(name), "$name: $lit pixels are lit, expected ${expected.getValue(name)}")
            } finally {
                Session.root.end()
                Driver.driver = null
            }
        }
    }
}
