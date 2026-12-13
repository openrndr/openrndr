import org.openrndr.color.ColorRGBa
import org.openrndr.draw.*
import org.openrndr.internal.Driver
import org.openrndr.internal.vulkan.DriverVulkan
import org.openrndr.math.Vector3
import org.openrndr.math.Vector4
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** draw pipelines on the Vulkan driver, the cases of TestDrawPipelineGL3 */
class TestDrawPipelineVulkan {
    private lateinit var driver: DriverVulkan

    @BeforeTest
    fun setup() {
        driver = DriverVulkan()
        Driver.driver = driver
    }

    @AfterTest
    fun teardown() {
        driver.close()
        Driver.driver = null
    }

    /** a quad over one pixel of a target of 4 by 1, at x = 0 */
    private val quad by lazy {
        vertexBuffer(vertexFormat { position(3) }, 6).apply {
            put {
                write(Vector3(0.0, 0.0, 0.0)); write(Vector3(1.0, 0.0, 0.0)); write(Vector3(1.0, 1.0, 0.0))
                write(Vector3(0.0, 0.0, 0.0)); write(Vector3(1.0, 1.0, 0.0)); write(Vector3(0.0, 1.0, 0.0))
            }
        }
    }

    /** pixels in a target of 4 by 1: the view is the identity, the projection maps x 0..4 and y 0..1 */
    private val pixels = org.openrndr.math.transforms.ortho(0.0, 4.0, 0.0, 1.0, -1.0, 1.0)

    private fun target() = renderTarget(4, 1, 1.0) { colorBuffer(type = ColorType.FLOAT32) }

    private fun style() = shadeStyle {
        // the scale leaves alpha at 1, the drawer premultiplies the color by alpha
        fragmentTransform = "x_fill = vec4(p_color.rgb * p_scale, 1.0);"
        parameter("color", Vector4(1.0, 0.0, 0.0, 1.0))
        parameter("scale", 1.0)
    }

    /** the red channels of the 4 pixels of [target] */
    private fun reds(target: RenderTarget): List<Float> {
        val data = ByteBuffer.allocateDirect(4 * 16).order(ByteOrder.nativeOrder())
        target.colorBuffer(0).read(data, ColorFormat.RGBa, ColorType.FLOAT32)
        return (0 until 4).map { data.getFloat(it * 16) }
    }

    private fun at(x: Int) = org.openrndr.math.transforms.transform { translate(x.toDouble(), 0.0, 0.0) }

    @Test
    fun `draws take the values of the style, their group, the pass and their block, in that order`() {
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
    fun `draws and passes are skipped and change their cull test and instance count`() {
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

    /** a per instance attribute the instanced draws need, the shader uses c_instance */
    private val instanceIndices by lazy {
        vertexBuffer(vertexFormat { attribute("unused", VertexElementType.FLOAT32) }, 4).apply {
            put { repeat(4) { write(0.0f) } }
        }
    }

    @Test
    fun `parameter groups share their textures and values between draws`() {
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
    fun `parameters a block set before and not now get the values of the group or the style back`() {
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
    fun `passes draw only the draws their block selects, in that order, without running the blocks of the others`() {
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
    fun `draws follow the view, projection and model of each execution, also when they are new objects of equal values`() {
        val target = target()
        val style = style()
        var x = 0
        var shift = 0.0
        val pipeline = drawPipeline {
            pass(target) {
                clear(color = ColorRGBa.BLACK)
                state { blendMode = BlendMode.REPLACE }
                each {
                    projection = org.openrndr.math.transforms.ortho(0.0, 4.0, 0.0, 1.0, -1.0, 1.0)
                    view = org.openrndr.math.transforms.transform { translate(shift, 0.0, 0.0) }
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
    fun `colors are written as linear colors, single and in arrays`() {
        val target = target()
        val srgb = ColorRGBa(0.5, 0.0, 0.0, 1.0, org.openrndr.color.Linearity.SRGB)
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
        val data = ByteBuffer.allocateDirect(4 * 16).order(ByteOrder.nativeOrder())
        target.colorBuffer(0).read(data, ColorFormat.RGBa, ColorType.FLOAT32)
        val linear = srgb.toLinear().r.toFloat()
        assertEquals(linear, data.getFloat(0), 1e-4f)
        assertEquals(linear, data.getFloat(4), 1e-4f)
    }

    @Test
    fun `parameters of passes follow each execution, under those of blocks and back to the style's`() {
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
    fun `draws are prepared again only when the values or the structure of their styles change`() {
        val target = target()
        val style = style()
        val material = parameterGroup { parameter("color", Vector4(0.25, 0.0, 0.0, 1.0)) }
        var scale = 1.0
        val pipeline = drawPipeline {
            pass(target) {
                clear(color = ColorRGBa.BLACK)
                state { blendMode = BlendMode.REPLACE }
                each { projection = pixels; parameter("scale", scale) }
                draw(quad, DrawPrimitive.TRIANGLES, style = style, group = material) { model = at(0) }
            }
        }
        pipeline.execute()
        val prepared = driver.counts.drawsPreparedAgain
        // values of blocks and groups and equal values set on the style don't prepare the draw again
        scale = 0.5
        material.parameter("color", Vector4(0.5, 0.0, 0.0, 1.0))
        style.parameter("scale", 1.0)
        pipeline.execute()
        assertEquals(prepared, driver.counts.drawsPreparedAgain)
        assertEquals(listOf(0.25f, 0.0f, 0.0f, 0.0f), reds(target))
        // a changed value of the style does
        style.parameter("scale", 0.75)
        pipeline.execute()
        assertEquals(prepared + 1, driver.counts.drawsPreparedAgain)
        assertEquals(listOf(0.25f, 0.0f, 0.0f, 0.0f), reds(target))
    }

    @Test
    fun `draws follow parameters of passes that change each execution, also after executions they were left out of`() {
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
    fun `new pipelines reuse the prepared draws of pipelines built before, with their own values`() {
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
        driver.recorder.submit()

        val reused = driver.counts.drawsPreparedReused
        // the block's color of the first is not set now: the group's comes back, the pass's scale is its own
        build(2.0, 1, null).execute()
        assertEquals(2, driver.counts.drawsPreparedReused - reused)
        assertEquals(listOf(0f, 0.5f, 0f, 0.5f), reds(target))
        driver.recorder.submit()

        // the first pipeline, whose draws were taken, still draws with its own values
        first.execute()
        assertEquals(listOf(1f, 0f, 0f, 0.25f), reds(target))
        driver.recorder.submit()

        // and again with other values
        build(0.5, 2, Vector4(0.5, 0.0, 0.0, 1.0)).execute()
        assertEquals(listOf(0f, 0f, 0.25f, 0.125f), reds(target))
    }

    @Test
    fun `kept pipelines executed in turn keep their prepared draws`() {
        val target = target()
        val style = style()
        fun build(x: Int) = drawPipeline {
            pass(target) {
                clear(color = ColorRGBa.BLACK)
                each { projection = pixels }
                draw(quad, DrawPrimitive.TRIANGLES, style = style) { model = at(x) }
            }
        }
        val a = build(0)
        a.execute(); driver.recorder.submit()
        // b's draw takes a's prepared draw, a's draw is prepared again once
        val b = build(1)
        repeat(2) { b.execute(); driver.recorder.submit(); a.execute(); driver.recorder.submit() }
        val new = driver.counts.drawsPreparedNew
        repeat(4) {
            b.execute(); driver.recorder.submit()
            assertEquals(listOf(0f, 1f, 0f, 0f), reds(target))
            a.execute(); driver.recorder.submit()
            assertEquals(listOf(1f, 0f, 0f, 0f), reds(target))
        }
        assertEquals(new, driver.counts.drawsPreparedNew)
    }

    @Test
    fun `draws in a row of one style and group keep what their own blocks set`() {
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
    fun `indexed draws of the drawer and of pipelines start at an index, with indices of 16 and of 32 bits`() {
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
            val data = ByteBuffer.allocateDirect(12 * type.sizeInBytes).order(ByteOrder.nativeOrder())
            repeat(12) { if (type == IndexType.INT16) data.putShort(it.toShort()) else data.putInt(it) }
            indices.write(data.flip() as ByteBuffer)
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
            Drawer(driver).isolatedWithTarget(drawn) {
                clear(ColorRGBa.BLACK)
                view = org.openrndr.math.Matrix44.IDENTITY
                projection = pixels
                shadeStyle = style
                vertexBuffer(indices, listOf(quads), DrawPrimitive.TRIANGLES, 6, 6)
                model = at(2)
                vertexBufferInstances(indices, listOf(quads), emptyList(), DrawPrimitive.TRIANGLES, 1, 6, 6)
            }
            assertEquals(listOf(0f, 1f, 0f, 1f), reds(drawn), "$type, drawer")
        }
    }
}
