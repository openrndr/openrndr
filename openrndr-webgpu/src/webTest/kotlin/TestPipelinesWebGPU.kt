import js.buffer.ArrayBufferLike
import js.buffer.ArrayBufferView
import kotlinx.coroutines.test.runTest
import org.openrndr.Configuration
import org.openrndr.ProgramImplementation
import org.openrndr.color.ColorRGBa
import org.openrndr.draw.*
import org.openrndr.math.Matrix44
import org.openrndr.webgpu.IndexBufferWebGPU
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith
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
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Counts the writes to buffers and the compute passes from now on, in `window.openrndrCalls`. Installed once. */
@OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
private fun countCalls(): Unit = js(
    """{
        if (!window.openrndrCalls) {
            var calls = window.openrndrCalls = { writes: 0, computePasses: 0 };
            var write = GPUQueue.prototype.writeBuffer;
            GPUQueue.prototype.writeBuffer = function () { calls.writes++; return write.apply(this, arguments); };
            var begin = GPUCommandEncoder.prototype.beginComputePass;
            GPUCommandEncoder.prototype.beginComputePass = function () { calls.computePasses++; return begin.apply(this, arguments); };
        }
    }"""
)

@OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
private fun calls(name: String): Int = js("window.openrndrCalls[name]")

/**
 * Draw pipelines and compute pipelines on the WebGPU driver, which has no way of its own to execute them: their draws
 * and dispatches are done one by one, as the drawer and compute styles do them. The cases follow those of
 * TestDrawPipelineGL3 and TestComputePipelineGL3.
 */
class TestPipelinesWebGPU {
    @BeforeTest
    fun canvas() = useOffscreenCanvasWhereNeeded()

    private lateinit var program: ProgramImplementation

    private suspend fun withApplication(test: suspend (DriverWebGPU) -> Unit) {
        val configuration = Configuration()
        document.getElementById(ElementId(configuration.canvasId))?.remove()
        val canvas = document.createElement("canvas") as HTMLCanvasElement
        canvas.id = ElementId(configuration.canvasId)
        canvas.setAttribute("style", "width: 200px; height: 100px")
        document.body.appendChild(canvas)
        program = ProgramImplementation()
        val application = ApplicationWebGPU(program, configuration)
        try {
            application.setup()
            test(Driver.instance as DriverWebGPU)
        } finally {
            Session.root.end()
            application.close()
            closeDriver()
        }
    }

    private fun pipelineTest(test: suspend () -> Unit) = runTest { withApplication { test() } }

    /** a quad over one pixel of a target of 4 by 1, at x = 0 */
    private val quad by lazy {
        vertexBuffer(vertexFormat { position(3) }, 6).apply {
            put {
                write(Vector3(0.0, 0.0, 0.0)); write(Vector3(1.0, 0.0, 0.0)); write(Vector3(1.0, 1.0, 0.0))
                write(Vector3(0.0, 0.0, 0.0)); write(Vector3(1.0, 1.0, 0.0)); write(Vector3(0.0, 1.0, 0.0))
            }
        }
    }

    /** a per instance attribute the instanced draws need, the shader uses c_instance */
    private val instanceIndices by lazy {
        vertexBuffer(vertexFormat { attribute("unused", VertexElementType.FLOAT32) }, 4).apply {
            put { repeat(4) { write(0.0f) } }
        }
    }

    /** pixels in a target of 4 by 1: the view is the identity, the projection maps x 0..4 and y 0..1 */
    private val pixels = ortho(0.0, 4.0, 0.0, 1.0, -1.0, 1.0)

    private fun target() = renderTarget(4, 1, 1.0) { colorBuffer(type = ColorType.FLOAT32) }

    private fun style() = shadeStyle {
        // the scale leaves alpha at 1, the drawer premultiplies the color by alpha
        fragmentTransform = "x_fill = vec4(p_color.rgb * p_scale, 1.0);"
        parameter("color", Vector4(1.0, 0.0, 0.0, 1.0))
        parameter("scale", 1.0)
    }

    /** the red and green channels of the 4 pixels of [target] */
    private suspend fun channels(target: RenderTarget): List<Pair<Float, Float>> {
        val data = MPPBuffer.allocate(4 * 16)
        @Suppress("UNCHECKED_CAST")
        target.colorBuffer(0).readSuspend(data.dataView as ArrayBufferView<ArrayBufferLike>)
        return (0 until 4).map { data.dataView.getFloat32(it * 16, true) to data.dataView.getFloat32(it * 16 + 4, true) }
    }

    /** the red channels of the 4 pixels of [target] */
    private suspend fun reds(target: RenderTarget): List<Float> = channels(target).map { it.first }

    private fun at(x: Int) = transform { translate(x.toDouble(), 0.0, 0.0) }

    private fun ints(count: Int) = shaderStorageBuffer(shaderStorageFormat {
        primitive("values", BufferPrimitiveType.INT32, count)
    }) as ShaderStorageBufferWebGPU

    private suspend fun read(buffer: ShaderStorageBufferWebGPU, count: Int) = IntArray(count).also { buffer.readSuspend(it) }

    @Test
    fun drawsTakeTheValuesOfTheStyleTheirGroupThePassAndTheirBlockInThatOrder() = pipelineTest {
        val target = target()
        val style = style()
        val material = parameterGroup { parameter("color", Vector4(0.25, 0.0, 0.0, 1.0)) }
        var passScale = 1.0
        var blockColor = Vector4(0.5, 0.0, 0.0, 1.0)
        val pipeline = drawPipeline {
            pass(target) {
                clear(color = ColorRGBa.BLACK)
                state { blendMode = BlendMode.REPLACE }
                each { projection = pixels; parameter("scale", passScale) }
                // the style's values
                draw(quad, DrawPrimitive.TRIANGLES, style = style) { model = at(0); parameter("scale", 1.0) }
                // the group's color
                draw(quad, DrawPrimitive.TRIANGLES, style = style, group = material) { model = at(1) }
                // the block's color over the group's
                draw(quad, DrawPrimitive.TRIANGLES, style = style, group = material) { model = at(2); parameter("color", blockColor) }
            }
        }
        pipeline.execute()
        assertEquals(listOf(1.0f, 0.25f, 0.5f, 0.0f), reds(target))

        // values that change between executions: the style's own, the group's, the pass's and the block's
        style.parameter("color", Vector4(0.75, 0.0, 0.0, 1.0))
        material.parameter("color", Vector4(0.125, 0.0, 0.0, 1.0))
        blockColor = Vector4(0.0625, 0.0, 0.0, 1.0)
        passScale = 2.0
        pipeline.execute()
        // the first draw's block sets the scale back to 1, the pass's 2 applies to the others
        assertEquals(listOf(0.75f, 0.25f, 0.125f, 0.0f), reds(target))
    }

    @Test
    fun drawsAndPassesAreSkippedAndChangeTheirCullTestAndInstanceCount() = pipelineTest {
        val target = target()
        val style = shadeStyle {
            vertexTransform = "x_position.x += float(c_instance);"
            fragmentTransform = "x_fill = vec4(1.0, 0.0, 0.0, 1.0);"
        }
        var visible = true
        var instances = 2
        var passEnabled = true
        var cull = CullTestPass.ALWAYS
        val pipeline = drawPipeline {
            pass(target) {
                clear(color = ColorRGBa.BLACK)
                state { blendMode = BlendMode.REPLACE }
                each { projection = pixels; enabled = passEnabled }
                draw(quad, DrawPrimitive.TRIANGLES, style = style, instanceAttributes = listOf(instanceIndices), instanceCount = 1) {
                    enabled = visible
                    instanceCount = instances
                    cullTestPass = cull
                }
            }
        }
        pipeline.execute()
        assertEquals(listOf(1.0f, 1.0f, 0.0f, 0.0f), reds(target), "two instances")
        instances = 3
        pipeline.execute()
        assertEquals(listOf(1.0f, 1.0f, 1.0f, 0.0f), reds(target), "three instances")
        // the quad is counter-clockwise, culling front faces culls it
        cull = CullTestPass.BACK
        pipeline.execute()
        assertEquals(listOf(0.0f, 0.0f, 0.0f, 0.0f), reds(target), "culled")
        cull = CullTestPass.ALWAYS
        visible = false
        pipeline.execute()
        assertEquals(listOf(0.0f, 0.0f, 0.0f, 0.0f), reds(target), "skipped, the target is cleared")
        visible = true
        target.clearColor(0, ColorRGBa(0.5, 0.0, 0.0, 1.0))
        passEnabled = false
        pipeline.execute()
        assertEquals(listOf(0.5f, 0.5f, 0.5f, 0.5f), reds(target), "the pass is skipped, not cleared")
    }

    @Test
    fun parameterGroupsShareTheirTexturesAndValuesBetweenDraws() = pipelineTest {
        val target = target()
        val texture = colorBuffer(1, 1, 1.0, type = ColorType.FLOAT32).apply { fill(ColorRGBa(0.25, 0.0, 0.0, 1.0)) }
        val other = colorBuffer(1, 1, 1.0, type = ColorType.FLOAT32).apply { fill(ColorRGBa(0.75, 0.0, 0.0, 1.0)) }
        val style = shadeStyle {
            fragmentTransform = "x_fill = vec4(texture(p_map, vec2(0.5)).rgb * p_scale, 1.0);"
            parameter("map", texture)
            parameter("scale", 1.0)
        }
        val material = parameterGroup { parameter("map", texture); parameter("scale", 2.0) }
        val pipeline = drawPipeline {
            pass(target) {
                clear(color = ColorRGBa.BLACK)
                state { blendMode = BlendMode.REPLACE }
                each { projection = pixels }
                for (x in 0 until 3) draw(quad, DrawPrimitive.TRIANGLES, style = style, group = material) { model = at(x) }
            }
        }
        pipeline.execute()
        assertEquals(listOf(0.5f, 0.5f, 0.5f, 0.0f), reds(target))
        material.parameter("map", other)
        pipeline.execute()
        assertEquals(listOf(1.5f, 1.5f, 1.5f, 0.0f), reds(target))
    }

    @Test
    fun parametersABlockSetBeforeAndNotNowGetTheValuesOfTheGroupOrTheStyleBack() = pipelineTest {
        val target = target()
        val style = style()
        val material = parameterGroup { parameter("color", Vector4(0.25, 0.0, 0.0, 1.0)) }
        var override = true
        val pipeline = drawPipeline {
            pass(target) {
                clear(color = ColorRGBa.BLACK)
                state { blendMode = BlendMode.REPLACE }
                each { projection = pixels }
                draw(quad, DrawPrimitive.TRIANGLES, style = style) { model = at(0); if (override) parameter("color", Vector4(0.5, 0.0, 0.0, 1.0)) }
                draw(quad, DrawPrimitive.TRIANGLES, style = style, group = material) { model = at(1); if (override) parameter("color", Vector4(0.5, 0.0, 0.0, 1.0)) }
            }
        }
        pipeline.execute()
        assertEquals(listOf(0.5f, 0.5f, 0.0f, 0.0f), reds(target))
        override = false
        pipeline.execute()
        assertEquals(listOf(1.0f, 0.25f, 0.0f, 0.0f), reds(target), "the style's and the group's colors again")
    }

    @Test
    fun passesDrawOnlyTheDrawsTheirBlockSelectsInThatOrderWithoutRunningTheBlocksOfTheOthers() = pipelineTest {
        val target = target()
        val style = style()
        var blocksRun = 0
        var selection: IntArray? = intArrayOf(3, 1, 0)
        var selected = 2
        val indices = mutableListOf<Int>()
        val pipeline = drawPipeline {
            pass(target) {
                clear(color = ColorRGBa.BLACK)
                state { blendMode = BlendMode.REPLACE }
                each { projection = pixels; selection?.let { drawOnly(it, selected) } }
                for (x in 0 until 4) {
                    indices += draw(quad, DrawPrimitive.TRIANGLES, style = style) {
                        blocksRun++
                        model = at(x)
                        parameter("color", Vector4((x + 1) * 0.25, 0.0, 0.0, 1.0))
                    }
                }
            }
        }
        assertEquals(listOf(0, 1, 2, 3), indices)
        pipeline.execute()
        assertEquals(listOf(0.0f, 0.5f, 0.0f, 1.0f), reds(target))
        assertEquals(2, blocksRun)

        selection = null
        pipeline.execute()
        assertEquals(listOf(0.25f, 0.5f, 0.75f, 1.0f), reds(target))
        assertEquals(6, blocksRun)

        selection = intArrayOf(2)
        selected = 0
        pipeline.execute()
        assertEquals(listOf(0.0f, 0.0f, 0.0f, 0.0f), reds(target))
        assertEquals(6, blocksRun)
    }

    @Test
    fun drawsFollowTheViewProjectionAndModelOfEachExecutionAlsoWhenTheyAreNewObjectsOfEqualValues() = pipelineTest {
        val target = target()
        val style = style()
        var x = 0
        var shift = 0.0
        val pipeline = drawPipeline {
            pass(target) {
                clear(color = ColorRGBa.BLACK)
                state { blendMode = BlendMode.REPLACE }
                each {
                    projection = ortho(0.0, 4.0, 0.0, 1.0, -1.0, 1.0)
                    view = transform { translate(shift, 0.0, 0.0) }
                }
                draw(quad, DrawPrimitive.TRIANGLES, style = style) { model = at(x) }
            }
        }
        pipeline.execute()
        assertEquals(listOf(1.0f, 0.0f, 0.0f, 0.0f), reds(target))
        // the same values in new objects
        pipeline.execute()
        assertEquals(listOf(1.0f, 0.0f, 0.0f, 0.0f), reds(target))
        x = 2
        pipeline.execute()
        assertEquals(listOf(0.0f, 0.0f, 1.0f, 0.0f), reds(target))
        shift = 1.0
        pipeline.execute()
        assertEquals(listOf(0.0f, 0.0f, 0.0f, 1.0f), reds(target))
        x = 0
        shift = 0.0
        pipeline.execute()
        assertEquals(listOf(1.0f, 0.0f, 0.0f, 0.0f), reds(target))
    }

    @Test
    fun parametersOfPassesFollowEachExecutionUnderThoseOfBlocksAndBackToTheStyleS() = pipelineTest {
        val target = target()
        val style = style()
        var passScale: Double? = 0.5
        var blockScale: Double? = null
        val pipeline = drawPipeline {
            pass(target) {
                clear(color = ColorRGBa.BLACK)
                state { blendMode = BlendMode.REPLACE }
                each { projection = pixels; passScale?.let { parameter("scale", it) } }
                draw(quad, DrawPrimitive.TRIANGLES, style = style) { model = at(0); blockScale?.let { parameter("scale", it) } }
                draw(quad, DrawPrimitive.TRIANGLES, style = style) { model = at(1) }
            }
        }
        pipeline.execute()
        assertEquals(listOf(0.5f, 0.5f, 0.0f, 0.0f), reds(target))
        passScale = 0.25
        pipeline.execute()
        assertEquals(listOf(0.25f, 0.25f, 0.0f, 0.0f), reds(target))
        blockScale = 0.75
        pipeline.execute()
        assertEquals(listOf(0.75f, 0.25f, 0.0f, 0.0f), reds(target))
        // the block stops, the pass's value is back
        blockScale = null
        pipeline.execute()
        assertEquals(listOf(0.25f, 0.25f, 0.0f, 0.0f), reds(target))
        // the pass stops, the style's value is back
        passScale = null
        pipeline.execute()
        assertEquals(listOf(1.0f, 1.0f, 0.0f, 0.0f), reds(target))
        passScale = 0.5
        blockScale = 0.75
        pipeline.execute()
        assertEquals(listOf(0.75f, 0.5f, 0.0f, 0.0f), reds(target))
        // the pass changes while the block stops
        passScale = 0.25
        blockScale = null
        pipeline.execute()
        assertEquals(listOf(0.25f, 0.25f, 0.0f, 0.0f), reds(target))
    }

    @Test
    fun drawsFollowParametersOfPassesThatChangeEachExecutionAlsoAfterExecutionsTheyWereLeftOutOf() = pipelineTest {
        val target = target()
        val style = style()
        var red = 0.25
        var scale = 1.0
        var selection = intArrayOf(0, 1)
        var blockScale: Double? = null
        val pipeline = drawPipeline {
            pass(target) {
                clear(color = ColorRGBa.BLACK)
                state { blendMode = BlendMode.REPLACE }
                each {
                    projection = pixels
                    drawOnly(selection)
                    parameter("color", Vector4(red, 0.0, 0.0, 1.0))
                    parameter("scale", scale)
                }
                draw(quad, DrawPrimitive.TRIANGLES, style = style) { model = at(0); blockScale?.let { parameter("scale", it) } }
                draw(quad, DrawPrimitive.TRIANGLES, style = style) { model = at(1) }
            }
        }
        pipeline.execute()
        assertEquals(listOf(0.25f, 0.25f, 0.0f, 0.0f), reds(target))
        // one value changes
        red = 0.5
        pipeline.execute()
        assertEquals(listOf(0.5f, 0.5f, 0.0f, 0.0f), reds(target))
        // the second draw is left out while both values change twice
        selection = intArrayOf(0)
        red = 1.0
        scale = 0.5
        pipeline.execute()
        assertEquals(listOf(0.5f, 0.0f, 0.0f, 0.0f), reds(target))
        scale = 0.75
        pipeline.execute()
        assertEquals(listOf(0.75f, 0.0f, 0.0f, 0.0f), reds(target))
        selection = intArrayOf(0, 1)
        pipeline.execute()
        assertEquals(listOf(0.75f, 0.75f, 0.0f, 0.0f), reds(target))
        // a block overrides a value of the pass while the other changes, then stops
        blockScale = 0.25
        red = 0.5
        pipeline.execute()
        assertEquals(listOf(0.125f, 0.375f, 0.0f, 0.0f), reds(target))
        blockScale = null
        red = 1.0
        pipeline.execute()
        assertEquals(listOf(0.75f, 0.75f, 0.0f, 0.0f), reds(target))
    }

    @Test
    fun newPipelinesReuseThePreparedDrawsOfPipelinesBuiltBeforeWithTheirOwnValues() = pipelineTest {
        val target = target()
        val style = style()
        val material = parameterGroup { parameter("color", Vector4(0.25, 0.0, 0.0, 1.0)) }
        // a pipeline of the same draws, each time with other values of the pass, the blocks and the models
        fun build(passScale: Double, x: Int, blockColor: Vector4?) = drawPipeline {
            pass(target) {
                clear(color = ColorRGBa.BLACK)
                state { blendMode = BlendMode.REPLACE }
                each { projection = pixels; parameter("scale", passScale) }
                draw(quad, DrawPrimitive.TRIANGLES, style = style, group = material) {
                    model = at(x)
                    if (blockColor != null) parameter("color", blockColor)
                }
                // a second draw of the same style, group and state does not share the first's
                draw(quad, DrawPrimitive.TRIANGLES, style = style, group = material) { model = at(3) }
            }
        }
        val first = build(1.0, 0, Vector4(1.0, 0.0, 0.0, 1.0))
        first.execute()
        assertEquals(listOf(1f, 0f, 0f, 0.25f), reds(target))

        // the block's color of the first is not set now: the group's comes back, the pass's scale is its own
        build(2.0, 1, null).execute()
        assertEquals(listOf(0f, 0.5f, 0f, 0.5f), reds(target))

        // the first pipeline, whose draws were taken, still draws with its own values
        first.execute()
        assertEquals(listOf(1f, 0f, 0f, 0.25f), reds(target))

        // and again with other values
        build(0.5, 2, Vector4(0.5, 0.0, 0.0, 1.0)).execute()
        assertEquals(listOf(0f, 0f, 0.25f, 0.125f), reds(target))
    }

    @Test
    fun drawsInARowOfOneStyleAndGroupKeepWhatTheirOwnBlocksSet() = pipelineTest {
        val target = target()
        val style = style()
        val material = parameterGroup { parameter("color", Vector4(0.5, 0.0, 0.0, 1.0)) }
        var second = Vector4(0.25, 0.0, 0.0, 1.0)
        val pipeline = drawPipeline {
            pass(target) {
                clear(color = ColorRGBa.BLACK)
                state { blendMode = BlendMode.REPLACE }
                each { projection = pixels }
                // the group's values, then a block's color over them, then the group's again, then a block's scale
                draw(quad, DrawPrimitive.TRIANGLES, style = style, group = material) { model = at(0) }
                draw(quad, DrawPrimitive.TRIANGLES, style = style, group = material) { model = at(1); parameter("color", second) }
                draw(quad, DrawPrimitive.TRIANGLES, style = style, group = material) { model = at(2) }
                draw(quad, DrawPrimitive.TRIANGLES, style = style, group = material) { model = at(3); parameter("scale", 0.5) }
            }
        }
        pipeline.execute()
        assertEquals(listOf(0.5f, 0.25f, 0.5f, 0.25f), reds(target))
        // the values of the group and of the block change
        material.parameter("color", Vector4(1.0, 0.0, 0.0, 1.0))
        second = Vector4(0.75, 0.0, 0.0, 1.0)
        pipeline.execute()
        assertEquals(listOf(1f, 0.75f, 1f, 0.5f), reds(target))
    }

    @Test
    fun colorsAreWrittenAsLinearColorsSingleAndInArrays() = pipelineTest {
        val target = target()
        // a color of sRGB
        val srgb = ColorRGBa.fromHex("#800000")
        val style = shadeStyle {
            fragmentTransform = "x_fill = vec4(p_single.r, p_list[1].r, 0.0, 1.0);"
            parameter("single", srgb)
            parameter("list", arrayOf(ColorRGBa.BLACK, srgb))
        }
        val pipeline = drawPipeline {
            pass(target) {
                clear(color = ColorRGBa.BLACK)
                state { blendMode = BlendMode.REPLACE }
                each { projection = pixels }
                draw(quad, DrawPrimitive.TRIANGLES, style = style) { model = at(0) }
            }
        }
        pipeline.execute()
        val linear = srgb.toLinear().r.toFloat()
        val (red, green) = channels(target)[0]
        assertEquals(linear, red, 1e-4f)
        assertEquals(linear, green, 1e-4f)
    }

    @Test
    fun indexedDrawsOfTheDrawerAndOfPipelinesStartAtAnIndexWithIndicesOf16AndOf32Bits() = pipelineTest {
        // two quads, over the pixels at x = 0 and x = 1
        val quads = vertexBuffer(vertexFormat { position(3) }, 12).apply {
            put {
                for (x in 0 until 2) {
                    val x0 = x.toDouble(); val x1 = x0 + 1.0
                    write(Vector3(x0, 0.0, 0.0)); write(Vector3(x1, 0.0, 0.0)); write(Vector3(x1, 1.0, 0.0))
                    write(Vector3(x0, 0.0, 0.0)); write(Vector3(x1, 1.0, 0.0)); write(Vector3(x0, 1.0, 0.0))
                }
            }
        }
        for (type in IndexType.entries) {
            val indices = indexBuffer(12, type)
            (indices as IndexBufferWebGPU).write(IntArray(12) { it }, 12)
            val style = style()

            // the second quad only: 6 indices from index 6
            val target = target()
            drawPipeline {
                pass(target) {
                    clear(color = ColorRGBa.BLACK)
                    each { projection = pixels }
                    draw(quads, DrawPrimitive.TRIANGLES, style = style, indexBuffer = indices, first = 6, count = 6)
                }
            }.execute()
            assertEquals(listOf(0f, 1f, 0f, 0f), reds(target), "$type, pipeline")

            // the block of a draw chooses the first index, and instances start there as well
            val chosen = target()
            drawPipeline {
                pass(chosen) {
                    clear(color = ColorRGBa.BLACK)
                    each { projection = pixels }
                    draw(quads, DrawPrimitive.TRIANGLES, style = style, indexBuffer = indices) { first = 6; count = 6 }
                    draw(quads, DrawPrimitive.TRIANGLES, style = style, indexBuffer = indices, instanceCount = 1, first = 6, count = 6) { model = at(2) }
                }
            }.execute()
            assertEquals(listOf(0f, 1f, 0f, 1f), reds(chosen), "$type, pipeline blocks and instances")

            val drawn = target()
            program.drawer.isolatedWithTarget(drawn) {
                clear(ColorRGBa.BLACK)
                view = Matrix44.IDENTITY
                projection = pixels
                shadeStyle = style
                vertexBuffer(indices, listOf(quads), DrawPrimitive.TRIANGLES, 6, 6)
                model = at(2)
                vertexBufferInstances(indices, listOf(quads), emptyList(), DrawPrimitive.TRIANGLES, 1, 6, 6)
            }
            assertEquals(listOf(0f, 1f, 0f, 1f), reds(drawn), "$type, drawer")
        }
    }

    @Test
    fun stagesSeeWhatTheStagesBeforeThemWrote() = pipelineTest {
        val a = ints(64)
        val b = ints(64)
        val c = ints(64)
        val writeA = computeStyle {
            computeTransform = "uint i = gl_GlobalInvocationID.x; b_a.values[i] = int(i);"
            buffer("a", a)
        }
        val writeB = computeStyle {
            computeTransform = "uint i = gl_GlobalInvocationID.x; b_b.values[i] = 2 * int(i);"
            buffer("b", b)
        }
        val sum = computeStyle {
            computeTransform = "uint i = gl_GlobalInvocationID.x; b_c.values[i] = b_a.values[i] + b_b.values[i];"
            buffer("a", a)
            buffer("b", b)
            buffer("c", c)
        }
        computePipeline {
            stage {
                dispatch(writeA, 64)
                dispatch(writeB, 64)
            }
            stage { dispatch(sum, 64) }
        }.execute()
        assertContentEquals(IntArray(64) { 3 * it }, read(c, 64))
    }

    @Test
    fun repeatedPipelinesSeeWhatTheTimeBeforeWrote() = pipelineTest {
        val buffer = ints(16)
        buffer.write(IntArray(16))
        val double = computeStyle {
            computeTransform = "uint i = gl_GlobalInvocationID.x; b_values.values[i] = b_values.values[i] * 2 + 1;"
            buffer("values", buffer)
        }
        val pipeline = computePipeline { stage { dispatch(double, 16) } }
        pipeline.execute(5)
        assertContentEquals(IntArray(16) { 31 }, read(buffer, 16))
        pipeline.execute(0)
        assertContentEquals(IntArray(16) { 31 }, read(buffer, 16))
        computePipeline { }.execute()
    }

    @Test
    fun computeShadersAreDispatchedInPipelines() = pipelineTest {
        val shader = ComputeShader.fromCode(
            Driver.instance.shaderConfiguration(ShaderType.COMPUTE) + "\nlayout(local_size_x = 1) in;\nlayout(std430) buffer B_values { int values[]; } b_values;\nvoid main() { b_values.values[gl_GlobalInvocationID.x] += 1; }",
            "increment"
        )
        val buffer = ints(4)
        buffer.write(IntArray(4))
        shader.buffer("B_values", buffer)
        computePipeline {
            stage { dispatch(shader, 4) }
            stage { dispatch(shader, 4) }
        }.execute()
        assertContentEquals(IntArray(4) { 2 }, read(buffer, 4))
    }

    @Test
    fun dispatchesOfOneStyleUseTheirOwnParameterValues() = pipelineTest {
        val buffer = ints(8)
        buffer.write(IntArray(8) { 1 })
        val affine = computeStyle {
            computeTransform = "uint i = gl_GlobalInvocationID.x; b_values.values[i] = b_values.values[i] * p_scale + p_add;"
            buffer("values", buffer)
            parameter("scale", 1)
            parameter("add", 0)
        }
        var add = 3
        // (1 * 2 + add) * 10 + 0: the second dispatch takes add from the style, the parameters of each dispatch are
        // read when the pipeline runs
        val pipeline = computePipeline {
            stage { dispatch(affine, 8) { parameter("scale", 2); parameter("add", add) } }
            stage { dispatch(affine, 8) { parameter("scale", 10) } }
        }
        pipeline.execute()
        assertContentEquals(IntArray(8) { 50 }, read(buffer, 8))
        add = 5
        buffer.write(IntArray(8) { 1 })
        pipeline.execute()
        assertContentEquals(IntArray(8) { 70 }, read(buffer, 8))
        // the style keeps its own values
        affine.execute(8)
        assertContentEquals(IntArray(8) { 70 }, read(buffer, 8))
    }

    @Test
    fun dispatchParametersMustBeParametersOfTheStyle() = pipelineTest {
        val style = computeStyle {
            computeTransform = "p_scale;"
            parameter("scale", 1)
        }
        assertFailsWith<IllegalArgumentException> {
            computePipeline { stage { dispatch(style) { parameter("scale", 1.0) } } }.execute()
        }
        assertFailsWith<IllegalArgumentException> {
            computePipeline { stage { dispatch(style) { parameter("missing", 1) } } }.execute()
        }
    }

    @Test
    fun dispatchParameterBlocksMaySetOtherParametersEachTime() = pipelineTest {
        val buffer = ints(4)
        val affine = computeStyle {
            computeTransform = "uint i = gl_GlobalInvocationID.x; b_values.values[i] = b_values.values[i] * p_scale + p_add;"
            buffer("values", buffer)
            parameter("scale", 1)
            parameter("add", 0)
        }
        var useScale = false
        val pipeline = computePipeline {
            stage {
                dispatch(affine, 4) {
                    if (useScale) parameter("scale", 3) else parameter("add", 1)
                    // set twice, the last value is used
                    parameter("add", 2)
                }
            }
        }
        buffer.write(IntArray(4) { 1 })
        pipeline.execute()
        assertContentEquals(IntArray(4) { 3 }, read(buffer, 4))
        useScale = true
        pipeline.execute()
        assertContentEquals(IntArray(4) { 11 }, read(buffer, 4))
        // the style keeps its own values, scale 1 and add 0
        affine.execute(4)
        assertContentEquals(IntArray(4) { 11 }, read(buffer, 4))
        affine.parameter("scale", 1.0)
        assertFailsWith<IllegalArgumentException> { pipeline.execute() }
    }

    @Test
    fun takesOverWhatWasPreparedForTheDrawsOfAPipelineThatIsBuiltAgain() = runTest {
        withApplication { driver ->
            val target = target()
            val styles = List(3) { style() }
            styles[1].parameter("color", Vector4(0.5, 0.0, 0.0, 1.0))
            val material = parameterGroup { parameter("color", Vector4(0.25, 0.0, 0.0, 1.0)) }
            // 300 draws of three styles, the last quad of the third style with a group
            fun build() = drawPipeline {
                pass(target) {
                    clear(color = ColorRGBa.BLACK)
                    state { blendMode = BlendMode.REPLACE }
                    each { projection = pixels }
                    for (i in 0 until 300) {
                        val group = if (i % 3 == 2) material else null
                        draw(quad, DrawPrimitive.TRIANGLES, style = styles[i % 3], group = group) { model = at(i % 3) }
                    }
                }
            }
            fun prepares() = driver.canvas.drawPipelines?.prepares ?: 0L
            build().execute()
            // one for each style, and not one for each draw
            assertEquals(3L, prepares())
            assertEquals(listOf(1.0f, 0.5f, 0.25f, 0.0f), reds(target))
            // the pipeline is built again, as a program does that builds it every frame: nothing is prepared
            repeat(3) { build().execute() }
            assertEquals(3L, prepares())
            assertEquals(listOf(1.0f, 0.5f, 0.25f, 0.0f), reds(target))
            // a value of a style and one of the group change: the draws of that style are prepared once
            styles[0].parameter("color", Vector4(0.75, 0.0, 0.0, 1.0))
            material.parameter("color", Vector4(0.125, 0.0, 0.0, 1.0))
            val pipeline = build()
            pipeline.execute()
            assertEquals(4L, prepares())
            assertEquals(listOf(0.75f, 0.5f, 0.125f, 0.0f), reds(target))
            // and the pipeline that is kept goes on with what it has
            styles[1].parameter("color", Vector4(0.0625, 0.0, 0.0, 1.0))
            pipeline.execute()
            assertEquals(5L, prepares())
            assertEquals(listOf(0.75f, 0.0625f, 0.125f, 0.0f), reds(target))
            assertEquals(emptyList(), driver.surface.errors.take())
        }
    }

    @Test
    fun writesTheUniformsOfManyDrawsAtOnceAndRecordsAComputePipelineInOnePass() = runTest {
        withApplication { driver ->
            countCalls()
            val target = target()
            val style = style()
            // 300 draws, each with a model and a color of its own
            val pipeline = drawPipeline {
                pass(target) {
                    clear(color = ColorRGBa.BLACK)
                    each { projection = pixels }
                    for (i in 0 until 300) {
                        draw(quad, DrawPrimitive.TRIANGLES, style = style) {
                            model = at(i % 4)
                            parameter("color", Vector4((i % 5) / 4.0, 0.0, 0.0, 1.0))
                        }
                    }
                }
            }
            // the first execution makes the shader and the pipeline
            pipeline.execute()
            driver.submit()
            var writes = calls("writes")
            val styleVersion = style.valuesVersion
            pipeline.execute()
            driver.submit()
            writes = calls("writes") - writes
            assertTrue(writes <= 4, "$writes writes to buffers for 300 draws")
            // the driver executes the pipeline itself: the values of the blocks are written to the uniforms, and not
            // put on the style and taken off again for every draw
            assertEquals(0L, style.valuesVersion - styleVersion, "changes of the values of the style for 300 draws")

            val buffer = ints(16)
            buffer.write(IntArray(16))
            val add = computeStyle {
                computeTransform = "uint i = gl_GlobalInvocationID.x; b_values.values[i] = b_values.values[i] + 1;"
                buffer("values", buffer)
            }
            val compute = computePipeline {
                stage { dispatch(add, 16) }
                stage { dispatch(add, 16) }
            }
            compute.execute()
            driver.submit()
            var passes = calls("computePasses")
            compute.execute(50)
            driver.submit()
            passes = calls("computePasses") - passes
            assertEquals(1, passes, "compute passes for 100 dispatches")
            assertContentEquals(IntArray(16) { 102 }, read(buffer, 16))
            assertEquals(emptyList(), driver.surface.errors.take())
        }
    }

    @Test
    fun keepsWhatIsRecordedWhenAComputeShaderFailsOrItsParametersWriteBuffers() = runTest {
        withApplication { driver ->
            driver.device.pushErrorScope(org.graphiks.webgpu.GPUErrorFilter.Validation)
            val target = target()
            val buffer = ints(4)
            buffer.write(IntArray(4))
            // a draw that is recorded, then a compute shader that has no buffer bound: it fails, the draw stays
            program.drawer.isolatedWithTarget(target) {
                clear(ColorRGBa.RED)
            }
            val unbound = ComputeShader.fromCode(
                Driver.instance.shaderConfiguration(ShaderType.COMPUTE) + "\nlayout(local_size_x = 1) in;\nlayout(std430) buffer B_values { int values[4]; } b_values;\nvoid main() { b_values.values[gl_GlobalInvocationID.x] += 1; }",
                "unbound"
            )
            assertFailsWith<IllegalStateException> { unbound.execute(4) }
            assertEquals(listOf(1f, 1f, 1f, 1f), reds(target))

            // a pipeline of which the parameters of the second dispatch write a buffer, which submits what is recorded
            val other = ints(4)
            val add = computeStyle {
                computeTransform = "uint i = gl_GlobalInvocationID.x; b_values.values[i] = b_values.values[i] + p_add;"
                buffer("values", buffer)
                parameter("add", 1)
            }
            val pipeline = computePipeline {
                stage { dispatch(add, 4) }
                stage {
                    dispatch(add, 4) {
                        other.write(intArrayOf(7, 7, 7, 7))
                        parameter("add", 10)
                    }
                }
                stage { dispatch(add, 4) }
            }
            pipeline.execute(2)
            assertContentEquals(IntArray(4) { 24 }, read(buffer, 4))
            assertContentEquals(IntArray(4) { 7 }, read(other, 4))
            assertEquals(null, driver.device.popErrorScope().getOrThrow()?.message)
            assertEquals(emptyList(), driver.surface.errors.take())
        }
    }

    // -- what the cases of the OpenGL driver do not have

    /** two quads, over the pixels at x = 0 and x = 1 */
    private fun twoQuads() = vertexBuffer(vertexFormat { position(3) }, 12).apply {
        put {
            for (x in 0 until 2) {
                val x0 = x.toDouble(); val x1 = x0 + 1.0
                write(Vector3(x0, 0.0, 0.0)); write(Vector3(x1, 0.0, 0.0)); write(Vector3(x1, 1.0, 0.0))
                write(Vector3(x0, 0.0, 0.0)); write(Vector3(x1, 1.0, 0.0)); write(Vector3(x0, 1.0, 0.0))
            }
        }
    }

    @Test
    fun pipelinesDrawTheCommandsOfCommandBuffersAsTheDrawerDoes() = pipelineTest {
        val quads = twoQuads()
        val style = style()
        // a command for each quad, and one that draws nothing
        val commands = commandBuffer(3u)
        commands.write(listOf(command(6u, baseVertex = 0), command(0u), command(6u, baseVertex = 6)))
        val target = target()
        var count = 3
        val pipeline = drawPipeline {
            pass(target) {
                clear(color = ColorRGBa.BLACK)
                each { projection = pixels }
                drawCommands(listOf(quads), DrawPrimitive.TRIANGLES, commands, style = style) { this.count = count }
                // the third command only, two pixels further
                drawCommands(listOf(quads), DrawPrimitive.TRIANGLES, commands, 1, 2, style = style) {
                    model = at(2)
                    parameter("scale", 0.5)
                }
            }
        }
        pipeline.execute()
        assertEquals(listOf(1f, 1f, 0f, 0.5f), reds(target))
        // the first command only
        count = 1
        pipeline.execute()
        assertEquals(listOf(1f, 0f, 0f, 0.5f), reds(target))

        val drawn = target()
        program.drawer.isolatedWithTarget(drawn) {
            clear(ColorRGBa.BLACK)
            view = Matrix44.IDENTITY
            projection = pixels
            shadeStyle = style
            vertexBufferCommands(listOf(quads), emptyList(), DrawPrimitive.TRIANGLES, commands, 1)
            model = at(2)
            style.parameter("scale", 0.5)
            vertexBufferCommands(listOf(quads), emptyList(), DrawPrimitive.TRIANGLES, commands, 1, 2)
            style.parameter("scale", 1.0)
        }
        assertEquals(reds(target), reds(drawn))
    }

    @Test
    fun pipelinesFollowTexturesBuffersAndTheCodeOfTheirStyles() = pipelineTest {
        val target = target()
        val dark = colorBuffer(1, 1, 1.0, type = ColorType.FLOAT32).apply { fill(ColorRGBa(0.25, 0.0, 0.0, 1.0)) }
        val light = colorBuffer(1, 1, 1.0, type = ColorType.FLOAT32).apply { fill(ColorRGBa(0.75, 0.0, 0.0, 1.0)) }
        val values = ints(4)
        values.write(intArrayOf(2, 0, 0, 0))
        val style = shadeStyle {
            fragmentTransform = "x_fill = vec4(texture(p_map, vec2(0.5)).r * float(b_values.values[0]), 0.0, 0.0, 1.0);"
            parameter("map", dark)
            buffer("values", values)
        }
        var map = dark
        val pipeline = drawPipeline {
            pass(target) {
                clear(color = ColorRGBa.BLACK)
                state { blendMode = BlendMode.REPLACE }
                each { projection = pixels }
                // the texture of the style, and a texture that the block chooses
                draw(quad, DrawPrimitive.TRIANGLES, style = style) { model = at(0) }
                draw(quad, DrawPrimitive.TRIANGLES, style = style) { model = at(1); parameter("map", map) }
            }
        }
        pipeline.execute()
        assertEquals(listOf(0.5f, 0.5f, 0f, 0f), reds(target))
        // another texture in the block: the first draw keeps that of the style
        map = light
        pipeline.execute()
        assertEquals(listOf(0.5f, 1.5f, 0f, 0f), reds(target))
        // the buffer of the style is written again
        values.write(intArrayOf(4, 0, 0, 0))
        pipeline.execute()
        assertEquals(listOf(1f, 3f, 0f, 0f), reds(target))
        // the code of the style changes: its draws are prepared again
        style.fragmentTransform = "x_fill = vec4(texture(p_map, vec2(0.5)).r, 0.0, 0.0, 1.0);"
        pipeline.execute()
        assertEquals(listOf(0.25f, 0.75f, 0f, 0f), reds(target))
        // and another texture of the style itself
        style.parameter("map", light)
        map = dark
        pipeline.execute()
        assertEquals(listOf(0.75f, 0.25f, 0f, 0f), reds(target))
    }

    @Test
    fun pipelinesDrawInstancesWithTheAttributesOfTheirStyle() = pipelineTest {
        val target = target()
        // the instances are two pixels apart, by an attribute that the style brings
        val offsets = vertexBuffer(vertexFormat { attribute("offset", VertexElementType.FLOAT32) }, 2).apply {
            put { write(0.0f); write(2.0f) }
        }
        val style = shadeStyle {
            vertexTransform = "x_position.x += i_offset;"
            fragmentTransform = "x_fill = vec4(p_color.rgb, 1.0);"
            parameter("color", Vector4(1.0, 0.0, 0.0, 1.0))
            attributes(offsets)
        }
        val pipeline = drawPipeline {
            pass(target) {
                clear(color = ColorRGBa.BLACK)
                state { blendMode = BlendMode.REPLACE }
                each { projection = pixels }
                draw(quad, DrawPrimitive.TRIANGLES, style = style, instanceCount = 2) { model = at(1) }
            }
        }
        pipeline.execute()
        assertEquals(listOf(0f, 1f, 0f, 1f), reds(target))
    }

    @Test
    fun pipelinesDrawOnMultisampledTargetsAndOnTheCanvas() = pipelineTest {
        val style = style()
        // a multisampled target, resolved to read it
        val samples = renderTarget(4, 1, 1.0, BufferMultisample.SampleCount(4)) { colorBuffer(type = ColorType.UINT8) }
        drawPipeline {
            pass(samples) {
                clear(color = ColorRGBa.BLACK)
                each { projection = pixels }
                draw(quad, DrawPrimitive.TRIANGLES, style = style) { model = at(2) }
            }
        }.execute()
        val resolved = colorBuffer(4, 1, 1.0, type = ColorType.UINT8)
        samples.colorBuffer(0).copyTo(resolved)
        val bytes = MPPBuffer.allocate(16)
        @Suppress("UNCHECKED_CAST")
        resolved.readSuspend(bytes.dataView as ArrayBufferView<ArrayBufferLike>)
        assertEquals(listOf(0, 0, 255, 0), (0 until 4).map { bytes.dataView.getUint8(it * 4).toInt() and 0xff })

        // the canvas: the quad covers its second quarter, from the left
        val driver = Driver.instance as DriverWebGPU
        drawPipeline {
            pass(RenderTarget.active) {
                clear(color = ColorRGBa.BLACK)
                each { projection = pixels; view = Matrix44.IDENTITY }
                draw(quad, DrawPrimitive.TRIANGLES, style = style) { model = at(1) }
            }
        }.execute()
        driver.submit()
        val canvas = driver.surface.readPixels()
        fun red(eighth: Int) = canvas.color(canvas.width * eighth / 8, canvas.height / 2).r
        assertEquals(listOf(0.0, 1.0, 0.0, 0.0), listOf(red(1), red(3), red(5), red(7)))
        assertEquals(emptyList(), driver.surface.errors.take())
    }

    @Test
    fun pipelinesFollowStylesThatAreComposedOrHaveDynamicParameters() = pipelineTest {
        val target = target()
        // a style that is composed of two: its values are those of its members
        val color = shadeStyle {
            fragmentTransform = "x_fill = vec4(p_amount, 0.0, 0.0, 1.0);"
            parameter("amount", 0.25)
        }
        val scale = shadeStyle {
            fragmentTransform = "x_fill.r *= p_factor;"
            parameter("factor", 2.0)
        }
        val composed = color + scale
        val plain = style()
        // a style with a function as a parameter, of which the value changes
        val function = glslFunction<Double>("float x", "x * p_scale") { parameter("scale", 0.5) }
        val dynamic = shadeStyle {
            fragmentTransform = "x_fill = vec4(p_f(1.0), 0.0, 0.0, 1.0);"
            parameter("f", function)
        }
        var scaleOfBlock: Double? = null
        val pipeline = drawPipeline {
            pass(target) {
                clear(color = ColorRGBa.BLACK)
                state { blendMode = BlendMode.REPLACE }
                each { projection = pixels }
                draw(quad, DrawPrimitive.TRIANGLES, style = composed) { model = at(0) }
                draw(quad, DrawPrimitive.TRIANGLES, style = composed) { model = at(1) }
                draw(quad, DrawPrimitive.TRIANGLES, style = dynamic) { model = at(2) }
                // a style with plain values between them, with a value that a block sets over it
                draw(quad, DrawPrimitive.TRIANGLES, style = plain) { model = at(3); scaleOfBlock?.let { parameter("scale", it) } }
            }
        }
        pipeline.execute()
        assertEquals(listOf(0.5f, 0.5f, 0.5f, 1f), reds(target))
        // the values of the members and of the function change
        color.parameter("amount", 0.125)
        function.parameter("scale", 0.25)
        pipeline.execute()
        assertEquals(listOf(0.25f, 0.25f, 0.25f, 1f), reds(target))
        scale.parameter("factor", 4.0)
        scaleOfBlock = 0.5
        pipeline.execute()
        assertEquals(listOf(0.5f, 0.5f, 0.25f, 0.5f), reds(target))
        scaleOfBlock = null
        pipeline.execute()
        assertEquals(listOf(0.5f, 0.5f, 0.25f, 1f), reds(target))
    }

    // -- the cases of TestShadeStylePipelineGL3, but for the one with a buffer texture, which WebGPU has not

    /** the pixels of a color buffer of 32 bit floats */
    private class Floats(val data: MPPBuffer) {
        fun color(width: Int, x: Int, y: Int): Vector4 {
            val i = (y * width + x) * 16
            fun value(offset: Int) = data.dataView.getFloat32(i + offset, true).toDouble()
            return Vector4(value(0), value(4), value(8), value(12))
        }
    }

    private suspend fun pixels(buffer: ColorBuffer): Floats {
        val data = MPPBuffer.allocate(buffer.effectiveWidth * buffer.effectiveHeight * 16)
        @Suppress("UNCHECKED_CAST")
        buffer.readSuspend(data.dataView as ArrayBufferView<ArrayBufferLike>)
        return Floats(data)
    }

    private fun assertColor(expected: Vector4, actual: Vector4, name: String) {
        assertTrue((expected - actual).length < 1E-3, "$name: expected $expected, was $actual")
    }

    @Test
    fun aStyleDrawnWithTwoVertexFormatsUsesItsChangedCodeWithBoth() = pipelineTest {
        val target = renderTarget(32, 16, 1.0) { colorBuffer(type = ColorType.FLOAT32) }
        val style = shadeStyle { fragmentTransform = "x_fill = vec4(1.0, 0.0, 0.0, 1.0);" }
        fun draw() {
            program.drawer.isolatedWithTarget(target) {
                ortho(target)
                clear(ColorRGBa.TRANSPARENT)
                stroke = null
                shadeStyle = style
                circle(8.0, 8.0, 6.0)
                rectangle(18.0, 2.0, 12.0, 12.0)
            }
        }
        draw()
        // the circle is drawn first with the changed code, the rectangle must not keep the old structure
        style.fragmentTransform = "x_fill = vec4(0.0, 1.0, 0.0, 1.0);"
        draw()
        val data = pixels(target.colorBuffer(0))
        assertColor(Vector4(0.0, 1.0, 0.0, 1.0), data.color(32, 8, 8), "circle")
        assertColor(Vector4(0.0, 1.0, 0.0, 1.0), data.color(32, 24, 8), "rectangle")
        target.destroy()
    }

    @Test
    fun intValuesOfFloatParametersAreUploadedAsFloats() = pipelineTest {
        val target = renderTarget(4, 4, 1.0) { colorBuffer(type = ColorType.FLOAT32) }
        val style = shadeStyle { fragmentTransform = "x_fill = vec4(p_amount, 0.0, 0.0, 1.0);" }
        style.parameterValues["amount"] = 1
        style.parameterTypes["amount"] = "float"
        program.drawer.isolatedWithTarget(target) {
            ortho(target)
            clear(ColorRGBa.TRANSPARENT)
            stroke = null
            shadeStyle = style
            rectangle(0.0, 0.0, 4.0, 4.0)
        }
        assertColor(Vector4(1.0, 0.0, 0.0, 1.0), pixels(target.colorBuffer(0)).color(4, 1, 1), "rectangle")
        target.destroy()
    }

    @Test
    fun filtersBindArrayTextureParametersToTheirShader() = pipelineTest {
        val layers = arrayTexture(4, 4, 3, ColorFormat.RGBa, ColorType.FLOAT32)
        val colors = listOf(ColorRGBa(0.25, 0.0, 0.0, 1.0), ColorRGBa(0.0, 0.5, 0.0, 1.0), ColorRGBa(0.0, 0.0, 0.75, 1.0))
        val target = renderTarget(4, 4, 1.0) { depthBuffer() }
        for (layer in colors.indices) {
            target.detachColorAttachments()
            target.attach(layers, layer)
            program.drawer.isolatedWithTarget(target) {
                ortho(target)
                clear(ColorRGBa.BLACK)
                depthWrite = true
                depthTestPass = DepthTestPass.LESS
                fill = colors[layer]
                stroke = null
                rectangle(0.0, 0.0, 4.0, 4.0)
                // the depth buffer rejects the second rectangle at the same depth
                fill = ColorRGBa.WHITE
                rectangle(0.0, 0.0, 4.0, 4.0)
            }
        }
        target.detachColorAttachments()
        target.destroy()

        val shader = filterShaderFromCode(
            """
            #ifdef GL_ES
            precision highp float;
            precision highp sampler2DArray;
            #endif
            in vec2 v_texCoord0;
            uniform sampler2D tex0;
            uniform sampler2DArray layers;
            uniform int layer;
            out vec4 o_color;
            void main() { o_color = texture(layers, vec3(v_texCoord0, float(layer))); }
            """.trimIndent(), "array-texture-filter"
        )
        val filter = Filter(shader)
        filter.parameters["layers"] = layers
        val input = colorBuffer(4, 4, type = ColorType.FLOAT32)
        val output = colorBuffer(4, 4, type = ColorType.FLOAT32)
        for ((layer, color) in colors.withIndex()) {
            filter.parameters["layer"] = layer
            filter.apply(input, output)
            assertColor(color.toVector4(), pixels(output).color(4, 1, 1), "layer $layer")
        }
        filter.destroy()
        listOf(input, output).forEach { it.destroy() }
        layers.destroy()
    }

    @Test
    fun shadeStyleFiltersKeepTheirPaddingAndReuseTheirRenderTarget() = pipelineTest {
        val input = colorBuffer(8, 8, type = ColorType.FLOAT32)
        val target = colorBuffer(8, 8, type = ColorType.FLOAT32)
        target.fill(ColorRGBa.RED)
        val filter = ShadeStyleFilter1to1(shadeStyle { fragmentTransform = "x_fill = vec4(0.0, 1.0, 0.0, 1.0);" })
        filter.padding = 2
        repeat(3) { filter.apply(input, target) }
        val data = pixels(target)
        assertColor(Vector4(1.0, 0.0, 0.0, 1.0), data.color(8, 0, 0), "padding")
        assertColor(Vector4(0.0, 1.0, 0.0, 1.0), data.color(8, 4, 4), "inside")

        // a target of another size gets a render target of its size
        val small = colorBuffer(4, 4, type = ColorType.FLOAT32)
        filter.padding = 0
        filter.apply(input, small)
        assertColor(Vector4(0.0, 1.0, 0.0, 1.0), pixels(small).color(4, 0, 0), "small")
        filter.destroy()
        listOf(input, target, small).forEach { it.destroy() }
    }

    @Test
    fun dynamicParametersAreReadAfterTheirValuesChange() = pipelineTest {
        val target = renderTarget(4, 4, 1.0) { colorBuffer(type = ColorType.FLOAT32) }
        val function = glslFunction<Double>("float x", "x * p_scale") { parameter("scale", 0.5) }
        val style = shadeStyle {
            fragmentTransform = "x_fill = vec4(p_f(1.0), 0.0, 0.0, 1.0);"
            parameter("f", function)
        }
        suspend fun red(): Double {
            program.drawer.isolatedWithTarget(target) {
                ortho(target)
                clear(ColorRGBa.TRANSPARENT)
                stroke = null
                shadeStyle = style
                rectangle(0.0, 0.0, 4.0, 4.0)
            }
            return pixels(target.colorBuffer(0)).color(4, 1, 1).x
        }
        assertTrue(abs(red() - 0.5) < 1E-3)
        function.parameter("scale", 0.25)
        assertTrue(abs(red() - 0.25) < 1E-3)
        // another function with the same structure keeps the resolution, its value is read
        style.parameter("f", glslFunction<Double>("float x", "x * p_scale") { parameter("scale", 0.75) })
        assertTrue(abs(red() - 0.75) < 1E-3)
        target.destroy()
    }
}
