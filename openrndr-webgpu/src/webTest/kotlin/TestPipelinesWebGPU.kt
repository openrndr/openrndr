import js.buffer.ArrayBufferLike
import js.buffer.ArrayBufferView
import kotlinx.coroutines.test.runTest
import org.openrndr.Configuration
import org.openrndr.ProgramImplementation
import org.openrndr.color.ColorRGBa
import org.openrndr.draw.BlendMode
import org.openrndr.draw.BufferPrimitiveType
import org.openrndr.draw.ColorType
import org.openrndr.draw.DrawPrimitive
import org.openrndr.draw.RenderTarget
import org.openrndr.draw.Session
import org.openrndr.draw.computePipeline
import org.openrndr.draw.computeStyle
import org.openrndr.draw.drawPipeline
import org.openrndr.draw.parameterGroup
import org.openrndr.draw.renderTarget
import org.openrndr.draw.shadeStyle
import org.openrndr.draw.shaderStorageBuffer
import org.openrndr.draw.shaderStorageFormat
import org.openrndr.draw.vertexBuffer
import org.openrndr.draw.vertexFormat
import org.openrndr.internal.Driver
import org.openrndr.math.Vector3
import org.openrndr.math.Vector4
import org.openrndr.math.transforms.ortho
import org.openrndr.math.transforms.transform
import org.openrndr.utils.buffer.MPPBuffer
import org.openrndr.webgpu.ApplicationWebGPU
import org.openrndr.webgpu.DriverWebGPU
import org.openrndr.webgpu.ShaderStorageBufferWebGPU
import web.dom.ElementId
import web.dom.document
import web.html.HTMLCanvasElement
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Draw pipelines and compute pipelines on the WebGPU driver, which has no way of its own to execute them: their draws
 * and dispatches are done one by one, as the drawer and compute styles do them. The cases follow those of
 * TestDrawPipelineGL3 and TestComputePipelineGL3.
 */
class TestPipelinesWebGPU {
    @BeforeTest
    fun canvas() = useOffscreenCanvasWhereNeeded()

    private suspend fun withApplication(test: suspend (DriverWebGPU) -> Unit) {
        val configuration = Configuration()
        document.getElementById(ElementId(configuration.canvasId))?.remove()
        val canvas = document.createElement("canvas") as HTMLCanvasElement
        canvas.id = ElementId(configuration.canvasId)
        canvas.setAttribute("style", "width: 200px; height: 100px")
        document.body.appendChild(canvas)
        val application = ApplicationWebGPU(ProgramImplementation(), configuration)
        try {
            application.setup()
            test(Driver.instance as DriverWebGPU)
        } finally {
            Session.root.end()
            application.close()
            closeDriver()
        }
    }

    /** the red channels of the 4 pixels of [target], of 255 */
    private suspend fun reds(target: RenderTarget): List<Int> {
        val data = MPPBuffer.allocate(4 * 4)
        @Suppress("UNCHECKED_CAST")
        target.colorBuffer(0).readSuspend(data.dataView as ArrayBufferView<ArrayBufferLike>)
        return (0 until 4).map { data.dataView.getUint8(it * 4).toInt() and 0xff }
    }

    @Test
    fun executesADrawPipeline() = runTest {
        withApplication { driver ->
            // a quad over one pixel of a target of 4 by 1, at x = 0
            val quad = vertexBuffer(vertexFormat { position(3) }, 6)
            quad.put {
                write(Vector3(0.0, 0.0, 0.0)); write(Vector3(1.0, 0.0, 0.0)); write(Vector3(1.0, 1.0, 0.0))
                write(Vector3(0.0, 0.0, 0.0)); write(Vector3(1.0, 1.0, 0.0)); write(Vector3(0.0, 1.0, 0.0))
            }
            val pixels = ortho(0.0, 4.0, 0.0, 1.0, -1.0, 1.0)
            fun at(x: Int) = transform { translate(x.toDouble(), 0.0, 0.0) }
            val target = renderTarget(4, 1, 1.0) { colorBuffer(type = ColorType.UINT8) }
            val style = shadeStyle {
                fragmentTransform = "x_fill = vec4(p_color.rgb * p_scale, 1.0);"
                parameter("color", Vector4(1.0, 0.0, 0.0, 1.0))
                parameter("scale", 1.0)
            }
            val material = parameterGroup { parameter("color", Vector4(0.25, 0.0, 0.0, 1.0)) }
            var passScale = 1.0
            var blockColor = Vector4(0.5, 0.0, 0.0, 1.0)
            val pipeline = drawPipeline {
                pass(target) {
                    clear(color = ColorRGBa.BLACK)
                    state { blendMode = BlendMode.REPLACE }
                    each { projection = pixels; parameter("scale", passScale) }
                    // the values of the style, the color of the group, and the color of the block over that of the group
                    draw(quad, DrawPrimitive.TRIANGLES, style = style) { model = at(0); parameter("scale", 1.0) }
                    draw(quad, DrawPrimitive.TRIANGLES, style = style, group = material) { model = at(1) }
                    draw(quad, DrawPrimitive.TRIANGLES, style = style, group = material) { model = at(2); parameter("color", blockColor) }
                }
            }
            pipeline.execute()
            assertEquals(listOf(255, 64, 128, 0), reds(target))

            // values that change between executions: of the style, the group, the pass and the block
            style.parameter("color", Vector4(0.75, 0.0, 0.0, 1.0))
            material.parameter("color", Vector4(0.125, 0.0, 0.0, 1.0))
            blockColor = Vector4(1.0, 0.0, 0.0, 1.0)
            passScale = 0.5
            pipeline.execute()
            // the first draw sets its own scale of 1, the others take the scale of the pass
            assertEquals(listOf(191, 16, 128, 0), reds(target))
            assertEquals(emptyList(), driver.surface.errors.take())
        }
    }

    @Test
    fun executesAComputePipeline() = runTest {
        withApplication { driver ->
            val buffer = shaderStorageBuffer(shaderStorageFormat {
                primitive("values", BufferPrimitiveType.INT32, 4)
            }) as ShaderStorageBufferWebGPU
            buffer.write(intArrayOf(0, 1, 2, 3))
            val add = computeStyle {
                computeTransform = "uint i = gl_GlobalInvocationID.x; b_values.values[i] = b_values.values[i] + p_add;"
                buffer("values", buffer)
                parameter("add", 1)
            }
            val double = computeStyle {
                computeTransform = "uint i = gl_GlobalInvocationID.x; b_values.values[i] = b_values.values[i] * 2;"
                buffer("values", buffer)
            }
            // two stages, the second reads what the first wrote
            val pipeline = computePipeline {
                stage { dispatch(add, 4) }
                stage { dispatch(double, 4) }
            }
            pipeline.execute()
            val values = IntArray(4)
            buffer.readSuspend(values)
            assertEquals(listOf(2, 4, 6, 8), values.toList())
            // twice more, in one call
            pipeline.execute(2)
            buffer.readSuspend(values)
            assertEquals(listOf(14, 22, 30, 38), values.toList())
            assertEquals(emptyList(), driver.surface.errors.take())
        }
    }
}
