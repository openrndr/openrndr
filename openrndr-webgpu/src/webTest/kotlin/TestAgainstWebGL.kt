import kotlinx.coroutines.test.runTest
import org.graphiks.webgpu.GPUErrorFilter
import org.openrndr.Configuration
import org.openrndr.WindowMultisample
import org.openrndr.ProgramImplementation
import org.openrndr.color.ColorRGBa
import org.openrndr.draw.*
import org.openrndr.draw.boundary.BoundaryCommand
import org.openrndr.math.transforms.buildTransform
import org.openrndr.filter.color.Delinearize
import org.openrndr.filter.color.HybridLogGamma
import org.openrndr.filter.color.copy
import org.openrndr.filter.color.linearize
import org.openrndr.internal.Driver
import org.openrndr.math.Vector2
import org.openrndr.math.Vector3
import org.openrndr.shape.Circle
import org.openrndr.shape.Rectangle
import org.openrndr.shape.contour
import org.openrndr.utils.buffer.MPPBuffer
import org.openrndr.webgl.ApplicationWebGL
import org.openrndr.webgpu.ApplicationWebGPU
import org.openrndr.webgpu.DriverWebGPU
import org.openrndr.webgpu.SurfaceWebGPU
import web.dom.ElementId
import web.dom.document
import web.html.HTMLCanvasElement
import kotlin.math.abs
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The same scenes drawn with WebGPU and with WebGL give the same pixels, but for some pixels on the edges of shapes.
 */
class TestAgainstWebGL {
    @BeforeTest
    fun canvas() = useOffscreenCanvasWhereNeeded()

    private val width = 200
    private val height = 100

    private fun canvas(configuration: Configuration): HTMLCanvasElement {
        document.getElementById(ElementId(configuration.canvasId))?.remove()
        val canvas = document.createElement("canvas") as HTMLCanvasElement
        canvas.id = ElementId(configuration.canvasId)
        canvas.setAttribute("style", "width: ${width}px; height: ${height}px")
        document.body.appendChild(canvas)
        return canvas
    }

    private fun Drawer.frame(draw: Drawer.() -> Unit) {
        @Suppress("DEPRECATION")
        reset()
        ortho()
        clear(ColorRGBa.BLACK)
        draw()
    }

    /** the pixels of [draw] with WebGPU, in the layout of [canvasPixels] */
    private suspend fun webgpu(name: String, draw: Drawer.() -> Unit): IntArray {
        val configuration = Configuration()
        // as the canvas of WebGL, which the browser multisamples
        configuration.multisample = WindowMultisample.SampleCount(4)
        canvas(configuration)
        val program = ProgramImplementation()
        val application = ApplicationWebGPU(program, configuration)
        try {
            application.setup()
            val driver = Driver.instance as DriverWebGPU
            driver.device.pushErrorScope(GPUErrorFilter.Validation)
            program.drawer.frame(draw)
            driver.submit()
            val pixels = driver.surface.readPixels()
            assertNull(driver.device.popErrorScope().getOrThrow()?.message, name)
            val result = IntArray(pixels.width * pixels.height * 4)
            for (y in 0 until pixels.height) for (x in 0 until pixels.width) {
                val color = pixels.color(x, y)
                val offset = (y * pixels.width + x) * 4
                // The pixels of WebGL are read through the browser, which gives colors that are not multiplied with
                // their alpha, as the canvas has them: these are divided by it too.
                val alpha = color.alpha
                fun channel(value: Double) =
                    ((if (alpha > 0.0 && alpha < 1.0) minOf(1.0, value / alpha) else value) * 255).toInt()
                result[offset] = channel(color.r)
                result[offset + 1] = channel(color.g)
                result[offset + 2] = channel(color.b)
                result[offset + 3] = (alpha * 255).toInt()
            }
            return result
        } finally {
            Session.root.end()
            closeDriver()
        }
    }

    private suspend fun webgl(draw: Drawer.() -> Unit): IntArray {
        val configuration = Configuration()
        val canvas = canvas(configuration)
        val program = ProgramImplementation()
        val application = ApplicationWebGL(program, configuration)
        try {
            application.setup()
            program.drawer.frame(draw)
            Driver.instance.finish()
            return canvasPixels(canvas)
        } finally {
            Session.root.end()
            closeDriver()
        }
    }

    private fun quadrants() = colorBuffer(2, 2).apply {
        val bytes = MPPBuffer.allocate(16)
        for (color in listOf(ColorRGBa.RED, ColorRGBa.GREEN, ColorRGBa.BLUE, ColorRGBa.WHITE)) {
            for (value in listOf(color.r, color.g, color.b, 1.0)) bytes.put((value * 255).toInt().toByte())
        }
        bytes.rewind()
        write(bytes, ColorFormat.RGBa, ColorType.UINT8_SRGB, 0, 0, 2, 2, 0)
        filter(MinifyingFilter.NEAREST, MagnifyingFilter.NEAREST)
    }

    private val scenes = mapOf<String, Drawer.() -> Unit>(
        "rectangle with stroke" to {
            fill = ColorRGBa.PINK; stroke = ColorRGBa.WHITE; strokeWeight = 4.0
            rectangle(20.0, 20.0, 100.0, 50.0)
        },
        "circles" to {
            fill = ColorRGBa.RED; stroke = ColorRGBa.WHITE; strokeWeight = 2.0
            circles(listOf(Circle(50.0, 50.0, 30.0), Circle(150.0, 40.0, 20.0)))
        },
        "wide line segment" to { stroke = ColorRGBa.WHITE; strokeWeight = 8.0; lineSegment(10.0, 10.0, 190.0, 90.0) },
        "line strip" to {
            stroke = ColorRGBa.YELLOW; strokeWeight = 3.0
            lineStrip(listOf(Vector2(10.0, 80.0), Vector2(60.0, 20.0), Vector2(120.0, 80.0), Vector2(190.0, 20.0)))
        },
        "contour" to {
            fill = ColorRGBa.BLUE; stroke = ColorRGBa.WHITE; strokeWeight = 3.0
            contour(contour { moveTo(20.0, 80.0); curveTo(60.0, 0.0, 140.0, 0.0, 180.0, 80.0); close() })
        },
        "shade style on the bounds" to {
            stroke = null
            shadeStyle = shadeStyle { fragmentTransform = "x_fill.rgb = vec3(c_boundsPosition.xy, 0.25);" }
            rectangle(10.0, 10.0, 180.0, 80.0)
        },
        "shade style on the screen position" to {
            stroke = null
            shadeStyle = shadeStyle {
                fragmentTransform = "x_fill.rgb = vec3(c_screenPosition.x / 200.0, c_screenPosition.y / 100.0, 0.0);"
            }
            rectangle(10.0, 10.0, 180.0, 80.0)
        },
        "shade style with derivatives" to {
            stroke = null
            shadeStyle = shadeStyle {
                fragmentTransform = """
                    x_fill.rgb = vec3(0.5 + dFdx(c_boundsPosition.x) * 60.0, 0.5 + dFdy(c_boundsPosition.y) * 30.0, 0.0);
                """.trimIndent()
            }
            rectangle(10.0, 10.0, 180.0, 80.0)
        },
        "image" to { image(quadrants(), 10.0, 10.0, 180.0, 80.0) },
        "flipped image" to { image(quadrants().apply { flipV = true }, 10.0, 10.0, 180.0, 80.0) },
        "render target" to {
            val target = renderTarget(100, 50) { colorBuffer(); depthBuffer() }
            isolatedWithTarget(target) {
                ortho(target)
                clear(ColorRGBa.BLUE)
                stroke = null
                fill = ColorRGBa.RED
                rectangle(0.0, 0.0, 50.0, 25.0)
                drawStyle.clip = Rectangle(50.0, 25.0, 25.0, 25.0)
                fill = ColorRGBa.GREEN
                rectangle(0.0, 0.0, 100.0, 50.0)
            }
            target.colorBuffer(0).filter(MinifyingFilter.NEAREST, MagnifyingFilter.NEAREST)
            image(target.colorBuffer(0), 0.0, 0.0, 200.0, 100.0)
        },
        "text" to { fill = ColorRGBa.WHITE; text("Hello WebGPU", 20.0, 60.0) },
        "cull front" to {
            stroke = null; fill = ColorRGBa.RED; cullTestPass = CullTestPass.FRONT
            rectangle(20.0, 20.0, 160.0, 60.0)
        },
        "cull back" to {
            stroke = null; fill = ColorRGBa.RED; cullTestPass = CullTestPass.BACK
            rectangle(20.0, 20.0, 160.0, 60.0)
        },
        "blend over" to {
            stroke = null
            fill = ColorRGBa.RED; rectangle(20.0, 20.0, 100.0, 60.0)
            fill = ColorRGBa.GREEN.opacify(0.5); rectangle(80.0, 30.0, 100.0, 60.0)
        },
        "blend add" to {
            stroke = null
            fill = ColorRGBa(0.5, 0.0, 0.0, 1.0); rectangle(20.0, 20.0, 100.0, 60.0)
            drawStyle.blendMode = BlendMode.ADD
            fill = ColorRGBa(0.0, 0.5, 0.25, 1.0); rectangle(80.0, 30.0, 100.0, 60.0)
        },
        "clip" to {
            stroke = null; fill = ColorRGBa.WHITE
            drawStyle.clip = Rectangle(30.0, 20.0, 70.0, 40.0)
            rectangle(0.0, 0.0, 200.0, 100.0)
        },
        "depth test" to {
            stroke = null
            depthWrite = true
            depthTestPass = DepthTestPass.LESS_OR_EQUAL
            isolated { translate(0.0, 0.0, -0.2); fill = ColorRGBa.RED; rectangle(0.0, 0.0, 100.0, 100.0) }
            isolated { translate(0.0, 0.0, -0.6); fill = ColorRGBa.GREEN; rectangle(50.0, 0.0, 100.0, 100.0) }
        },
        "triangle fan" to {
            val vertices = vertexBuffer(vertexFormat { position(3) }, 4)
            vertices.put {
                write(Vector3(20.0, 10.0, 0.0)); write(Vector3(20.0, 90.0, 0.0))
                write(Vector3(180.0, 90.0, 0.0)); write(Vector3(100.0, 30.0, 0.0))
            }
            fill = ColorRGBa.RED
            vertexBuffer(vertices, DrawPrimitive.TRIANGLE_FAN)
        },
        "gray fill" to { stroke = null; fill = ColorRGBa(0.5, 0.25, 0.75, 1.0); rectangle(0.0, 0.0, 200.0, 100.0) },
        // every blend mode, on a gradient: a half transparent color over a part of it
        *BlendMode.entries.map { mode ->
            "blend mode $mode" to fun Drawer.() {
                stroke = null
                shadeStyle = shadeStyle { fragmentTransform = "x_fill.rgb = vec3(c_boundsPosition.xy, 0.5);" }
                rectangle(0.0, 0.0, 200.0, 100.0)
                shadeStyle = null
                drawStyle.blendMode = mode
                fill = ColorRGBa(0.8, 0.4, 0.2, 0.5)
                rectangle(40.0, 20.0, 120.0, 60.0)
            }
        }.toTypedArray(),
        // outlines that are drawn from a map of them, as the glyphs of text are: read from textures of integers
        "outlines of the boundary drawer" to {
            val map = boundaryDrawer.createMap()
            val shape = contour {
                moveTo(0.0, 60.0); curveTo(20.0, -20.0, 60.0, -20.0, 80.0, 60.0); lineTo(40.0, 30.0); close()
            }.shape
            val boundary = map.addShape(shape)
            val commands = listOf(
                BoundaryCommand(boundary, buildTransform { translate(10.0, 20.0) }, ColorRGBa.WHITE, null, 0.0),
                BoundaryCommand(boundary, buildTransform { translate(110.0, 20.0) }, ColorRGBa.PINK, null, 0.0)
            )
            val command = boundaryDrawer.prepare(map, commands, boundaryDrawer.createInstanceBuffer(commands.size))
            boundaryDrawer.draw(this, map, command)
        },
        // the filters of openrndr-filter, the shared ones and new ones
        "filter: copy" to { filtered(copy) },
        "filter: linearize" to { filtered(linearize) },
        "filter: delinearize" to { filtered(Delinearize()) },
        "filter: hybrid log gamma" to { filtered(HybridLogGamma()) },
    )

    /** A gradient with a circle on it, drawn on a render target, filtered with [filter] and drawn on the canvas. */
    private fun Drawer.filtered(filter: Filter1to1) {
        val source = renderTarget(200, 100) { colorBuffer() }
        isolatedWithTarget(source) {
            ortho(source)
            clear(ColorRGBa.BLACK)
            stroke = null
            shadeStyle = shadeStyle { fragmentTransform = "x_fill.rgb = vec3(c_boundsPosition.xy, 0.25);" }
            rectangle(0.0, 0.0, 200.0, 100.0)
            shadeStyle = null
            fill = ColorRGBa(0.9, 0.6, 0.1, 1.0)
            circle(60.0, 50.0, 30.0)
        }
        val result = colorBuffer(200, 100)
        filter.apply(source.colorBuffer(0), result)
        image(result)
    }

    @Test
    fun drawsTheSameAsWebGL() = runTest {
        // not where the tests draw off-screen, which is on the runners of GitHub Actions: headless Chrome has WebGPU
        // there with flags that leave its WebGL without working shaders
        if (SurfaceWebGPU.offscreen) return@runTest
        val report = mutableListOf<String>()
        for ((name, draw) in scenes) {
            val gpu = webgpu(name, draw)
            val gl = webgl(draw)
            assertTrue(gpu.size == gl.size && gpu.size == width * height * 4, "$name: ${gpu.size} and ${gl.size} values")
            // the pixels of which a channel differs by more than a tenth
            var different = 0
            var lit = 0
            for (pixel in 0 until width * height) {
                val offset = pixel * 4
                if ((0 until 4).any { abs(gpu[offset + it] - gl[offset + it]) > 25 }) different++
                if (gl[offset] + gl[offset + 1] + gl[offset + 2] > 25) lit++
            }
            assertTrue(lit > 0 || name == "cull back", "$name: nothing is drawn with WebGL")
            // both canvases are multisampled, but the samples of a pixel are not in the same places: edges of
            // geometry that pass exactly through them are covered differently, in the triangle fan
            if (different > width * height / 200) {
                val examples = (0 until width * height).filter { pixel ->
                    (0 until 4).any { abs(gpu[pixel * 4 + it] - gl[pixel * 4 + it]) > 25 }
                }.take(3).joinToString { pixel ->
                    "(${pixel % width}, ${pixel / width}) WebGPU ${gpu.slice(pixel * 4 until pixel * 4 + 4)} WebGL ${gl.slice(pixel * 4 until pixel * 4 + 4)}"
                }
                report.add("$name: $different of ${width * height} pixels differ, $lit are lit with WebGL: $examples")
            }
        }
        assertTrue(report.isEmpty(), report.joinToString("\n"))
    }
}
