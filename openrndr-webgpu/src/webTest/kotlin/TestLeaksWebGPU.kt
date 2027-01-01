import kotlinx.coroutines.test.runTest
import org.openrndr.Configuration
import org.openrndr.ProgramImplementation
import org.openrndr.color.ColorRGBa
import org.openrndr.draw.DrawPrimitive
import org.openrndr.draw.Drawer
import org.openrndr.draw.Session
import org.openrndr.draw.Shader
import org.openrndr.draw.ShaderType
import org.openrndr.draw.colorBuffer
import org.openrndr.draw.isolatedWithTarget
import org.openrndr.draw.renderTarget
import org.openrndr.draw.shadeStyle
import org.openrndr.draw.vertexBuffer
import org.openrndr.draw.vertexFormat
import org.openrndr.internal.Driver
import org.openrndr.math.Vector2
import org.openrndr.math.Vector3
import org.openrndr.shape.Circle
import org.openrndr.shape.contour
import org.openrndr.webgpu.ApplicationWebGPU
import org.openrndr.webgpu.DriverWebGPU
import org.openrndr.webgpu.ShaderTranslatorGlslangNaga
import web.dom.ElementId
import web.dom.document
import web.html.HTMLCanvasElement
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Counts what is made on and taken off the GPU from now on, in `window.openrndrCounts`. Installed once. */
@OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
private fun countGpuObjects(): Unit = js(
    """{
        if (!window.openrndrCounts) {
            var counts = window.openrndrCounts = {};
            var count = function (prototype, method, name) {
                var original = prototype[method];
                counts[name] = 0;
                prototype[method] = function () { counts[name]++; return original.apply(this, arguments); };
            };
            count(GPUDevice.prototype, 'createBuffer', 'buffers');
            count(GPUBuffer.prototype, 'destroy', 'buffersDestroyed');
            count(GPUDevice.prototype, 'createTexture', 'textures');
            count(GPUTexture.prototype, 'destroy', 'texturesDestroyed');
            count(GPUDevice.prototype, 'createBindGroup', 'bindGroups');
            count(GPUDevice.prototype, 'createRenderPipeline', 'pipelines');
            count(GPUDevice.prototype, 'createShaderModule', 'shaderModules');
            count(GPUDevice.prototype, 'createSampler', 'samplers');
            count(GPUDevice.prototype, 'createBindGroupLayout', 'bindGroupLayouts');
        }
    }"""
)

@OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
private fun identical(a: JsAny, b: JsAny): Boolean = js("a === b")

@OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
private fun gpuCount(name: String): Int = js("window.openrndrCounts[name]")

private val counted = listOf(
    "buffers", "buffersDestroyed", "textures", "texturesDestroyed", "bindGroups", "pipelines", "shaderModules",
    "samplers", "bindGroupLayouts"
)

private fun gpuCounts(): Map<String, Int> = counted.associateWith { gpuCount(it) }

/**
 * What the driver makes on the GPU does not grow with the number of frames, or with the number of things that were
 * made and destroyed.
 */
class TestLeaksWebGPU {
    @BeforeTest
    fun canvas() = useOffscreenCanvasWhereNeeded()

    private suspend fun withApplication(test: suspend (ApplicationWebGPU, DriverWebGPU) -> Unit) {
        val configuration = Configuration()
        document.getElementById(ElementId(configuration.canvasId))?.remove()
        val canvas = document.createElement("canvas") as HTMLCanvasElement
        canvas.id = ElementId(configuration.canvasId)
        canvas.setAttribute("style", "width: 200px; height: 100px")
        document.body.appendChild(canvas)
        val application = ApplicationWebGPU(ProgramImplementation(), configuration)
        try {
            application.setup()
            countGpuObjects()
            test(application, Driver.instance as DriverWebGPU)
        } finally {
            Session.root.end()
            application.close()
            closeDriver()
        }
    }

    private fun Drawer.begin() {
        @Suppress("DEPRECATION")
        reset()
        ortho()
    }

    @Test
    fun makesNothingNewInFramesThatDrawTheSame() = runTest {
        withApplication { application, driver ->
            val drawer = application.program.drawer
            val image = colorBuffer(16, 16).also { it.fill(ColorRGBa.PINK) }
            val target = renderTarget(64, 64) { colorBuffer(); depthBuffer() }
            val style = shadeStyle { fragmentTransform = "x_fill.rgb = vec3(c_boundsPosition.xy, p_time);" }
            fun frame(number: Int) {
                drawer.begin()
                drawer.clear(ColorRGBa.BLACK)
                drawer.fill = ColorRGBa.RED
                drawer.stroke = ColorRGBa.WHITE
                drawer.circles(List(20) { Circle(10.0 + it * 9.0, 20.0 + (number % 7), 4.0) })
                drawer.rectangle(10.0, 40.0, 30.0 + number % 5, 20.0)
                drawer.lineStrip(List(10) { Vector2(10.0 + it * 15.0, 70.0 + (it + number) % 3 * 5.0) })
                drawer.contour(contour { moveTo(120.0, 80.0); curveTo(140.0, 20.0, 160.0, 20.0, 180.0, 80.0); close() })
                drawer.text("frame $number", 100.0, 50.0)
                drawer.image(image, 150.0, 5.0)
                drawer.isolatedWithTarget(target) {
                    ortho(target)
                    clear(ColorRGBa.BLUE)
                    circle(32.0, 32.0, 10.0 + number % 10)
                }
                drawer.image(target.colorBuffer(0), 60.0, 30.0, 32.0, 32.0)
                style.parameter("time", (number % 100) / 100.0)
                drawer.shadeStyle = style
                drawer.rectangle(170.0, 60.0, 20.0, 20.0)
                drawer.shadeStyle = null
                driver.submit()
            }
            // the first frames make the shaders, pipelines, buffers and bind groups of what is drawn
            for (number in 0 until 100) {
                frame(number)
                if (number % 25 == 0) nextFrame()
            }
            val before = gpuCounts()
            for (number in 100 until 1100) {
                frame(number)
                if (number % 100 == 0) nextFrame()
            }
            val after = gpuCounts()
            val made = counted.associateWith { after.getValue(it) - before.getValue(it) }
            assertEquals(counted.associateWith { 0 }, made, "made in 1000 frames")
            assertEquals(emptyList(), driver.surface.errors.take())
        }
    }

    @Test
    fun loadsTheShaderTranslatorsOncePerPage() = runTest {
        // every application that starts after another one was closed gets a driver of its own: they translate with
        // the same modules, which have memory that is never given back
        var first: ShaderTranslatorGlslangNaga? = null
        withApplication { _, driver -> first = driver.translator as ShaderTranslatorGlslangNaga }
        withApplication { _, driver ->
            assertTrue(identical(first!!.modules, (driver.translator as ShaderTranslatorGlslangNaga).modules))
        }
        assertTrue(identical(first!!.modules, ShaderTranslatorGlslangNaga.load().modules))
    }

    @Test
    fun takesOffTheGpuWhatIsDestroyed() = runTest {
        withApplication { application, driver ->
            val drawer = application.program.drawer
            fun round(number: Int) {
                drawer.begin()
                drawer.clear(ColorRGBa.BLACK)
                val image = colorBuffer(8, 8).also { it.fill(ColorRGBa.PINK) }
                val target = renderTarget(16, 16) { colorBuffer(); depthBuffer() }
                val vertices = vertexBuffer(vertexFormat { position(3) }, 3)
                vertices.put { write(Vector3(0.0, 0.0, 0.0)); write(Vector3(50.0, 0.0, 0.0)); write(Vector3(0.0, 50.0, 0.0)) }
                val shader = Shader.createFromCode(
                    vsCode = Driver.instance.shaderConfiguration(ShaderType.VERTEX) + "\n" + """
                        in vec3 a_position;
                        void main() { gl_Position = vec4(a_position * 0.01, 1.0); }
                    """.trimIndent(),
                    fsCode = Driver.instance.shaderConfiguration(ShaderType.FRAGMENT) + "\n" + """
                        out vec4 o_color;
                        void main() { o_color = vec4(1.0, 0.0, ${number % 2}.0, 1.0); }
                    """.trimIndent(),
                    name = "round"
                )
                drawer.isolatedWithTarget(target) {
                    ortho(target)
                    clear(ColorRGBa.BLUE)
                    image(image)
                }
                drawer.image(target.colorBuffer(0))
                drawer.vertexBuffer(vertices, DrawPrimitive.TRIANGLES)
                Driver.instance.setState(drawer.drawStyle)
                Driver.instance.drawVertexBuffer(shader, listOf(vertices), DrawPrimitive.TRIANGLES, 0, 3)
                driver.submit()
                shader.destroy()
                vertices.destroy()
                target.colorBuffer(0).destroy()
                target.depthBuffer?.destroy()
                target.destroy()
                image.destroy()
            }
            for (number in 0 until 20) round(number)
            nextFrame()
            val before = gpuCounts()
            for (number in 20 until 220) {
                round(number)
                if (number % 50 == 0) nextFrame()
            }
            val after = gpuCounts()
            fun made(name: String) = after.getValue(name) - before.getValue(name)
            // what was made was destroyed
            assertEquals(made("buffers"), made("buffersDestroyed"), "buffers made and destroyed")
            assertEquals(made("textures"), made("texturesDestroyed"), "textures made and destroyed")
            assertTrue(made("textures") >= 600, "${made("textures")} textures were made")
            // one new pipeline for each new shader and no more than that, and no samplers
            assertTrue(made("pipelines") <= 200, "${made("pipelines")} pipelines for 200 shaders")
            assertEquals(0, made("samplers"))
            assertEquals(emptyList(), driver.surface.errors.take())
        }
    }
}
