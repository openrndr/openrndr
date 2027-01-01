@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

import js.buffer.ArrayBufferLike
import js.buffer.ArrayBufferView
import kotlinx.coroutines.test.runTest
import org.graphiks.webgpu.GPUBufferUsage
import org.graphiks.webgpu.GPUErrorFilter
import org.graphiks.webgpu.descriptors.BufferDescriptor
import org.openrndr.Configuration
import org.openrndr.WindowMultisample
import org.openrndr.ProgramImplementation
import org.openrndr.color.ColorRGBa
import org.openrndr.draw.ShaderType
import org.openrndr.draw.Shader
import org.openrndr.draw.BufferAlignment
import org.openrndr.draw.BufferMultisample
import org.openrndr.draw.BufferPrimitiveType
import org.openrndr.draw.ChannelMask
import org.openrndr.draw.ColorBuffer
import org.openrndr.draw.ColorFormat
import org.openrndr.draw.ColorType
import org.openrndr.draw.ComputeShader
import org.openrndr.draw.CubemapSide
import org.openrndr.draw.CullTestPass
import org.openrndr.draw.DepthRange
import org.openrndr.draw.DepthTestPass
import org.openrndr.draw.DrawPrimitive
import org.openrndr.draw.ImageAccess
import org.openrndr.draw.IndexType
import org.openrndr.draw.indexBuffer
import org.openrndr.webgpu.IndexBufferWebGPU
import org.openrndr.draw.Drawer
import org.openrndr.draw.VolumeTextureImageBinding
import org.openrndr.draw.ArrayTextureImageBinding
import org.openrndr.draw.CubemapLayerImageBinding
import org.openrndr.draw.arrayTexture
import org.openrndr.draw.indexedCommand
import org.openrndr.draw.indexedCommandBuffer
import org.openrndr.draw.command
import org.openrndr.draw.commandBuffer
import org.openrndr.draw.DepthFormat
import org.openrndr.draw.parameter
import org.openrndr.draw.Struct
import org.openrndr.draw.Filter
import org.openrndr.draw.MagnifyingFilter
import org.openrndr.draw.MinifyingFilter
import org.openrndr.draw.RenderTarget
import org.openrndr.draw.colorBuffer
import org.openrndr.draw.computeStyle
import org.openrndr.draw.execute
import org.openrndr.draw.cubemap
import org.openrndr.draw.filterShaderFromCode
import org.openrndr.draw.imageBinding
import org.openrndr.draw.VolumeTextureLayerImageBinding
import org.openrndr.draw.loadImageSuspend
import org.openrndr.draw.isolated
import org.openrndr.draw.isolatedWithTarget
import org.openrndr.draw.renderTarget
import org.openrndr.draw.Session
import org.openrndr.draw.StencilOperation
import org.openrndr.draw.StencilTest
import org.openrndr.draw.VertexElementType
import org.openrndr.draw.shadeStyle
import org.openrndr.draw.shaderStorageBuffer
import org.openrndr.draw.shaderStorageFormat
import org.openrndr.draw.vertexBuffer
import org.openrndr.draw.vertexFormat
import org.openrndr.filter.color.Copy
import org.openrndr.filter.color.Delinearize
import org.openrndr.filter.color.HybridLogGamma
import org.openrndr.filter.color.Linearize
import org.openrndr.internal.Driver
import org.openrndr.math.Matrix44
import org.openrndr.math.Vector2
import org.openrndr.math.transforms.translate
import org.openrndr.math.Vector3
import org.openrndr.math.Vector4
import org.openrndr.shape.Circle
import org.openrndr.shape.IntRectangle
import org.openrndr.shape.Rectangle
import org.openrndr.utils.buffer.MPPBuffer
import org.openrndr.webgpu.ApplicationWebGPU
import org.openrndr.webgpu.DriverWebGPU
import org.openrndr.webgpu.ArrayCubemapWebGPU
import org.openrndr.webgpu.VertexBufferWebGPU
import org.openrndr.webgpu.VolumeTextureWebGPU
import org.openrndr.webgpu.PixelsWebGPU
import org.openrndr.webgpu.ShaderStorageBufferWebGPU
import web.dom.ElementId
import web.dom.document
import web.gl.TexImageSource
import web.html.HTMLCanvasElement
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.test.assertNull

/** a canvas of which the left half is red and the right half is transparent */
@OptIn(kotlin.js.ExperimentalWasmJsInterop::class)
private fun halfTransparentCanvas(width: Int, height: Int): JsAny = js(
    """(function () {
        var canvas = document.createElement('canvas');
        canvas.width = width;
        canvas.height = height;
        var context = canvas.getContext('2d');
        context.fillStyle = '#ff0000';
        context.fillRect(0, 0, width / 2, height);
        return canvas;
    })()"""
)

private fun paintedCanvas(width: Int, height: Int): JsAny = js(
    """(function () {
        var canvas = document.createElement('canvas');
        canvas.width = width;
        canvas.height = height;
        var context = canvas.getContext('2d');
        context.fillStyle = '#ff0000';
        context.fillRect(0, 0, width, height / 2);
        context.fillStyle = '#0000ff';
        context.fillRect(0, height / 2, width, height / 2);
        return canvas;
    })()"""
)

private class TestLight : Struct<TestLight>() {
    var color by field<ColorRGBa>()
    var gain by field<Double>()
    var weights by arrayField<Double>(2)
}

private class TestScene : Struct<TestScene>() {
    var light by field<TestLight>()
    var offset by field<Vector3>()
}

/**
 * The drawer of a program on the WebGPU driver.
 */
class TestDrawerWebGPU {
    @BeforeTest
    fun canvas() = useOffscreenCanvasWhereNeeded()


    private val clear = ColorRGBa(0.0, 0.0, 0.0, 1.0)
    private val red = ColorRGBa(1.0, 0.0, 0.0, 1.0)
    private val green = ColorRGBa(0.0, 1.0, 0.0, 1.0)
    private val blue = ColorRGBa(0.0, 0.0, 1.0, 1.0)

    /**
     * Sets up an application on a canvas of 200 by 100, draws a frame with [draw] and gives the pixels of the canvas
     * to [check], which looks them up in the coordinates of the drawer.
     */
    private fun frame(draw: Drawer.() -> Unit, check: ((Int, Int) -> ColorRGBa) -> Unit) = runTest {
        runFrame(draw, check = check)
    }

    /** As [frame], for tests that draw more than one frame, each with an application of its own. */
    private suspend fun runFrame(
        draw: Drawer.() -> Unit,
        prepare: suspend () -> Unit = {},
        check: ((Int, Int) -> ColorRGBa) -> Unit
    ) {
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
            // WebGPU reports what it rejects to the device, not to the call
            driver.device.pushErrorScope(GPUErrorFilter.Validation)
            prepare()

            @Suppress("DEPRECATION")
            program.drawer.reset()
            program.drawer.ortho()
            program.drawer.draw()
            driver.submit()
            val pixels: PixelsWebGPU = driver.surface.readPixels()
            assertNull(driver.device.popErrorScope().getOrThrow()?.message)

            val scale = program.window.contentScale
            assertEquals((200 * scale).toInt(), pixels.width)
            assertEquals((100 * scale).toInt(), pixels.height)
            // the center of the pixel of the drawer
            check { x, y -> pixels.color(((x + 0.5) * scale).toInt(), ((y + 0.5) * scale).toInt()) }
        } finally {
            Session.root.end()
            closeDriver()
        }
    }

    private fun assertColor(expected: ColorRGBa, actual: ColorRGBa) {
        assertEquals(expected.r, actual.r, 1.5 / 255.0)
        assertEquals(expected.g, actual.g, 1.5 / 255.0)
        assertEquals(expected.b, actual.b, 1.5 / 255.0)
        assertEquals(expected.alpha, actual.alpha, 1.5 / 255.0)
    }

    @Test
    fun clears() = frame({
        clear(blue)
    }) { color ->
        assertColor(blue, color(0, 0))
        assertColor(blue, color(199, 99))
    }

    @Test
    fun drawsRectangles() = frame({
        clear(clear)
        stroke = null
        fill = red
        rectangle(10.0, 20.0, 30.0, 40.0)
        // a second draw with the same buffers and other vertices
        fill = green
        rectangle(160.0, 0.0, 40.0, 10.0)
    }) { color ->
        assertColor(red, color(11, 21))
        assertColor(red, color(38, 58))
        assertColor(clear, color(8, 21))
        assertColor(clear, color(11, 18))
        assertColor(clear, color(41, 58))
        assertColor(clear, color(38, 61))
        // the origin is in the top-left corner
        assertColor(green, color(198, 1))
        assertColor(green, color(161, 8))
        assertColor(clear, color(158, 1))
        assertColor(clear, color(198, 11))
    }

    @Test
    fun drawsManyRectanglesInOneSubmission() = runTest {
        var submits = 0L
        runFrame({
            clear(clear)
            stroke = null
            val driver = Driver.instance as DriverWebGPU
            val before = driver.submitCount
            // 200 draws that each write the same buffers and set the same uniforms, each with its own color
            for (i in 0 until 200) {
                fill = ColorRGBa((i % 2).toDouble(), ((i / 2) % 2).toDouble(), ((i / 4) % 2).toDouble(), 1.0)
                rectangle((i % 20) * 10.0, (i / 20) * 10.0, 10.0, 10.0)
            }
            submits = driver.submitCount - before
        }) { color ->
            for (i in 0 until 200) {
                val expected = ColorRGBa((i % 2).toDouble(), ((i / 2) % 2).toDouble(), ((i / 4) % 2).toDouble(), 1.0)
                assertColor(expected, color((i % 20) * 10 + 5, (i / 20) * 10 + 5))
            }
        }
        assertEquals(0L, submits, "the draws of a frame are submitted together")
    }

    @Test
    fun fillsShapesWithIndices() = runTest {
        var submits = 0L
        runFrame({
            clear(clear)
            stroke = null
            val driver = Driver.instance as DriverWebGPU
            val before = driver.submitCount
            // the fills of shapes are drawn with index buffers, which are written for every draw
            fill = red
            shape(Circle(50.0, 50.0, 30.0).shape)
            fill = green
            shape(Circle(150.0, 50.0, 30.0).shape)
            fill = blue
            contour(Rectangle(90.0, 40.0, 20.0, 20.0).contour)
            submits = driver.submitCount - before
        }) { color ->
            assertColor(red, color(50, 50))
            assertColor(green, color(150, 50))
            assertColor(blue, color(100, 50))
            assertColor(clear, color(100, 10))
            assertColor(clear, color(10, 10))
        }
        assertEquals(0L, submits, "the draws of a frame are submitted together")
    }

    @Test
    fun drawsACircle() = frame({
        clear(clear)
        stroke = null
        fill = green
        circle(100.0, 50.0, 30.0)
    }) { color ->
        assertColor(green, color(100, 50))
        assertColor(green, color(100, 22))
        assertColor(green, color(128, 50))
        assertColor(clear, color(100, 18))
        assertColor(clear, color(132, 50))
        // outside of the circle, inside of its bounds
        assertColor(clear, color(72, 22))
    }

    @Test
    fun drawsWithAShadeStyle() = frame({
        clear(clear)
        stroke = null
        fill = red
        shadeStyle = shadeStyle {
            fragmentTransform = "x_fill.rgb = vec3(p_amount, c_boundsPosition.x > 0.5 ? 1.0 : 0.0, 0.0);"
            parameter("amount", 0.0)
        }
        rectangle(Rectangle(0.0, 0.0, 200.0, 100.0))
    }) { color ->
        assertColor(clear, color(50, 50))
        assertColor(green, color(150, 50))
    }

    @Test
    fun drawsWithArrayParameters() = frame({
        clear(clear)
        stroke = null
        fill = red
        shadeStyle = shadeStyle {
            fragmentTransform = """
                float sum = 0.0;
                for (int i = 0; i < 5; ++i) { sum += p_weights[i]; }
                x_fill.rgb = vec3(p_weights[1], sum, p_offsets[2].y);
            """.trimIndent()
            parameter("weights", doubleArrayOf(0.25, 0.0, 0.25, 0.25, 0.25))
            parameter("offsets", arrayOf(Vector2(0.0, 0.0), Vector2(0.0, 0.0), Vector2(0.0, 1.0)))
        }
        rectangle(Rectangle(0.0, 0.0, 200.0, 100.0))
    }) { color ->
        assertColor(ColorRGBa(0.0, 1.0, 1.0, 1.0), color(100, 50))
    }

    /** a color buffer of 2 by 2: red and green in its first row, blue and white in its second */
    private fun quadrants() = colorBuffer(2, 2).apply {
        val bytes = MPPBuffer.allocate(16)
        for (color in listOf(red, green, blue, ColorRGBa.WHITE)) {
            for (value in listOf(color.r, color.g, color.b, 1.0)) bytes.put((value * 255).toInt().toByte())
        }
        bytes.rewind()
        write(bytes, ColorFormat.RGBa, ColorType.UINT8, 0, 0, 2, 2, 0)
        filter(MinifyingFilter.NEAREST, MagnifyingFilter.NEAREST)
    }

    @Test
    fun readsColorBuffers() = runTest {
        @Suppress("UNCHECKED_CAST")
        suspend fun ColorBuffer.bytes(level: Int = 0): List<Int> {
            val levelWidth = maxOf(1, effectiveWidth shr level)
            val levelHeight = maxOf(1, effectiveHeight shr level)
            val target = MPPBuffer.allocate(levelWidth * levelHeight * 4)
            readSuspend(target.dataView as ArrayBufferView<ArrayBufferLike>, 0, 0, levelWidth, levelHeight, level)
            // as unsigned bytes, on both targets
            return List(levelWidth * levelHeight * 4) { target.dataView.getUint8(it).toInt() and 0xff }
        }
        runFrame({ clear(clear) }, prepare = {
            // what was written
            assertEquals(
                listOf(255, 0, 0, 255, 0, 255, 0, 255, 0, 0, 255, 255, 255, 255, 255, 255), quadrants().bytes()
            )
            // a level of the mipmaps: the average of the four pixels in linear values, encoded as sRGB
            val mipmapped = colorBuffer(2, 2, levels = 2)
            quadrants().copyTo(mipmapped)
            mipmapped.generateMipmaps()
            assertEquals(listOf(188, 188, 188, 255), mipmapped.bytes(1))
            // what was drawn: the first row is the bottom row
            val target = renderTarget(3, 2) { colorBuffer() }
            val drawer = Drawer(Driver.instance)
            drawer.isolatedWithTarget(target) {
                ortho(target)
                clear(blue)
                stroke = null
                fill = red
                rectangle(0.0, 0.0, 1.0, 1.0)
            }
            assertEquals(
                listOf(0, 0, 255, 255, 0, 0, 255, 255, 0, 0, 255, 255, 255, 0, 0, 255, 0, 0, 255, 255, 0, 0, 255, 255),
                target.colorBuffer(0).bytes()
            )
        }) { }
    }

    @Test
    fun samplesAndDrawsOnVolumeTextures() = runTest {
        var volume: VolumeTextureWebGPU? = null
        runFrame({
            clear(clear)
            val made = Driver.instance.createVolumeTexture(4, 4, 2, ColorFormat.RGBa, ColorType.UINT8, 1, Session.active)
                    as VolumeTextureWebGPU
            volume = made
            // red in the first layer, green in the second one
            val pixels = MPPBuffer.allocate(4 * 4 * 2 * 4)
            for (layer in 0 until 2) repeat(16) {
                listOf(if (layer == 0) 255 else 0, if (layer == 1) 255 else 0, 0, 255).forEach { pixels.put(it.toByte()) }
            }
            pixels.rewind()
            made.write(pixels)
            made.filter(MinifyingFilter.NEAREST, MagnifyingFilter.NEAREST)
            fun sample(z: Double, x: Double) {
                shadeStyle = shadeStyle {
                    fragmentTransform = "x_fill = texture(p_volume, vec3(0.5, 0.5, p_z));"
                    parameter("volume", made)
                    parameter("z", z)
                }
                rectangle(x, 0.0, 50.0, 100.0)
            }
            stroke = null
            sample(0.25, 0.0)
            sample(0.75, 50.0)
            // the second layer is drawn on: blue, with a white left half
            val target = renderTarget(4, 4) { volumeTexture(made, 1) }
            isolatedWithTarget(target) {
                ortho(target)
                clear(blue)
                shadeStyle = null
                fill = ColorRGBa.WHITE
                rectangle(0.0, 0.0, 2.0, 4.0)
            }
            shadeStyle = shadeStyle {
                fragmentTransform = "x_fill = texture(p_volume, vec3(c_boundsPosition.x, 0.5, 0.75));"
                parameter("volume", made)
            }
            rectangle(100.0, 0.0, 100.0, 100.0)
        }, prepare = {}) { color ->
            assertColor(red, color(25, 50))
            assertColor(green, color(75, 50))
            assertColor(ColorRGBa.WHITE, color(120, 50))
            assertColor(blue, color(180, 50))
        }
        assertTrue(volume != null)
    }

    @Test
    fun makesTheMipmapsOfAVolumeTexture() = runTest {
        runFrame({ clear(clear) }, prepare = {
            // four layers of 4 by 4: two red ones and two blue ones, of which the second level has a red layer and a
            // blue one, and the third level one pixel that is half red and half blue
            val volume = Driver.instance.createVolumeTexture(4, 4, 4, ColorFormat.RGBa, ColorType.UINT8, 3, Session.active)
                    as VolumeTextureWebGPU
            for (layer in 0 until 4) volume.fill(if (layer < 2) red else blue, layer)
            volume.generateMipmaps()
            @Suppress("UNCHECKED_CAST")
            suspend fun pixel(layer: Int, level: Int): List<Int> {
                val size = 4 shr level
                val copy = colorBuffer(size, size)
                volume.copyTo(copy, layer, level, 0)
                val bytes = MPPBuffer.allocate(size * size * 4)
                copy.readSuspend(bytes.dataView as ArrayBufferView<ArrayBufferLike>)
                return List(4) { bytes.dataView.getUint8(it).toInt() and 0xff }
            }
            assertEquals(listOf(255, 0, 0, 255), pixel(0, 1))
            assertEquals(listOf(0, 0, 255, 255), pixel(1, 1))
            // integers are not averaged
            val integers = Driver.instance.createVolumeTexture(2, 2, 2, ColorFormat.RGBa, ColorType.UINT8_INT, 2, Session.active)
            assertFailsWith<IllegalStateException> { integers.generateMipmaps() }
            val smallest = pixel(0, 2)
            assertTrue(smallest[0] in 126..129 && smallest[2] in 126..129 && smallest[1] == 0, "half red, half blue: $smallest")
        }) { }
    }

    @Test
    fun copiesALayerOfAVolumeTexture() = runTest {
        runFrame({ clear(clear) }, prepare = {
            val volume = Driver.instance.createVolumeTexture(2, 2, 3, ColorFormat.RGBa, ColorType.UINT8, 1, Session.active)
                    as VolumeTextureWebGPU
            volume.fill(red, 0)
            volume.fill(green, 1)
            volume.fill(blue, 2)
            val layer = colorBuffer(2, 2)
            val bytes = MPPBuffer.allocate(16)
            volume.copyTo(layer, 1)
            @Suppress("UNCHECKED_CAST")
            layer.readSuspend(bytes.dataView as ArrayBufferView<ArrayBufferLike>)
            assertEquals(listOf(0, 255, 0, 255), List(4) { bytes.dataView.getUint8(it).toInt() and 0xff })
            volume.copyTo(layer, 2)
            @Suppress("UNCHECKED_CAST")
            layer.readSuspend(bytes.dataView as ArrayBufferView<ArrayBufferLike>)
            assertEquals(listOf(0, 0, 255, 255), List(4) { bytes.dataView.getUint8(12 + it).toInt() and 0xff })
        }) { }
    }

    @Test
    fun samplesAndDrawsOnArrayCubemaps() = frame({
        clear(clear)
        val cubes = Driver.instance.createArrayCubemap(2, 2, ColorFormat.RGBa, ColorType.UINT8, 1, Session.active)
                as ArrayCubemapWebGPU
        // the first cubemap is red, the second one green with a blue side that is drawn on through a render target
        for (side in CubemapSide.entries) {
            cubes.fill(red, side, 0)
            cubes.fill(green, side, 1)
        }
        val target = renderTarget(2, 2) { arrayCubemap(cubes, CubemapSide.POSITIVE_X, 1) }
        isolatedWithTarget(target) { clear(blue) }
        // the second cubemap, copied to a cubemap
        val cube = cubemap(2)
        cubes.copyTo(1, cube)

        stroke = null
        fun sample(direction: Vector3, layer: Int, x: Double) {
            shadeStyle = shadeStyle {
                fragmentTransform = "x_fill = texture(p_cubes, vec4(p_direction, float(p_layer)));"
                parameter("cubes", cubes)
                parameter("direction", direction)
                parameter("layer", layer)
            }
            rectangle(x, 0.0, 40.0, 100.0)
        }
        sample(Vector3.UNIT_X, 0, 0.0)
        sample(Vector3.UNIT_X, 1, 40.0)
        sample(-Vector3.UNIT_X, 1, 80.0)
        shadeStyle = shadeStyle {
            fragmentTransform = "x_fill = texture(p_cube, c_boundsPosition.x < 0.5 ? vec3(1.0, 0.0, 0.0) : vec3(0.0, 1.0, 0.0));"
            parameter("cube", cube)
        }
        rectangle(120.0, 0.0, 80.0, 100.0)
    }) { color ->
        assertColor(red, color(20, 50))
        assertColor(blue, color(60, 50))
        assertColor(green, color(100, 50))
        assertColor(blue, color(140, 50))
        assertColor(green, color(180, 50))
    }

    @Test
    fun drawsTheCommandsOfACommandBuffer() = frame({
        clear(clear)
        stroke = null
        // three squares of 20 by 20 in one vertex buffer, at x 10, 60 and 110
        val squares = vertexBuffer(vertexFormat { position(3) }, 18)
        squares.put {
            for (square in 0 until 3) {
                val x = 10.0 + square * 50.0
                for ((dx, dy) in listOf(0 to 0, 0 to 20, 20 to 0, 20 to 0, 0 to 20, 20 to 20)) {
                    write(Vector3(x + dx, 10.0 + dy, 0.0))
                }
            }
        }
        // the first and the third square, each a command; the second command of the buffer is left out of the draw
        val commands = commandBuffer(3u)
        commands.write(listOf(command(6u, baseVertex = 0), command(6u, baseVertex = 6), command(6u, baseVertex = 12)))
        assertEquals(3, commands.read().size)
        fill = red
        vertexBufferCommands(listOf(squares), emptyList(), DrawPrimitive.TRIANGLES, commands, 1, 0)
        fill = green
        vertexBufferCommands(listOf(squares), emptyList(), DrawPrimitive.TRIANGLES, commands, 1, 2)

        // with indices: two squares of four vertices each, lower on the canvas, drawn by two commands at once
        val corners = vertexBuffer(vertexFormat { position(3) }, 8)
        corners.put {
            for (square in 0 until 2) {
                val x = 10.0 + square * 100.0
                for ((dx, dy) in listOf(0 to 0, 0 to 20, 20 to 0, 20 to 20)) write(Vector3(x + dx, 60.0 + dy, 0.0))
            }
        }
        val indices = indexBuffer(6, IndexType.INT32)
        (indices as IndexBufferWebGPU).write(intArrayOf(0, 1, 2, 2, 1, 3), 6)
        val indexedCommands = indexedCommandBuffer(2u)
        indexedCommands.write(
            listOf(indexedCommand(6u, baseVertex = 0, firstIndex = 0u), indexedCommand(6u, baseVertex = 4, firstIndex = 0u))
        )
        fill = blue
        vertexBufferCommands(indices, listOf(corners), emptyList(), DrawPrimitive.TRIANGLES, indexedCommands, 2)
    }) { color ->
        assertColor(red, color(20, 20))
        assertColor(clear, color(70, 20))
        assertColor(green, color(120, 20))
        assertColor(blue, color(20, 70))
        assertColor(blue, color(120, 70))
        assertColor(clear, color(70, 70))
    }

    @Test
    fun drawsIndexedCommandsFromAVertexThatWasNotWrittenAgain() = frame({
        clear(clear)
        stroke = null
        // two squares of four vertices each, at x 10 and at x 110, and the indices of one square
        val corners = vertexBuffer(vertexFormat { position(3) }, 8)
        fun square(x: Double, first: Int) = corners.put(first) {
            for ((dx, dy) in listOf(0 to 0, 0 to 20, 20 to 0, 20 to 20)) write(Vector3(x + dx, 10.0 + dy, 0.0))
        }
        square(10.0, 0)
        square(110.0, 4)
        val indices = indexBuffer(6, IndexType.INT32)
        (indices as IndexBufferWebGPU).write(intArrayOf(0, 1, 2, 2, 1, 3), 6)
        fill = red
        vertexBuffer(indices, listOf(corners), DrawPrimitive.TRIANGLES)
        // the first square is written again while its draw is recorded, lower on the canvas; a command then draws
        // the second square, of which the vertices are not among the ones that were written
        corners.put(0) {
            for ((dx, dy) in listOf(0 to 0, 0 to 20, 20 to 0, 20 to 20)) write(Vector3(10.0 + dx, 60.0 + dy, 0.0))
        }
        val commands = indexedCommandBuffer(1u)
        commands.write(listOf(indexedCommand(6u, baseVertex = 4, firstIndex = 0u)))
        fill = blue
        vertexBufferCommands(indices, listOf(corners), emptyList(), DrawPrimitive.TRIANGLES, commands, 1)
    }) { color ->
        assertColor(red, color(20, 20))
        assertColor(blue, color(120, 20))
        assertColor(clear, color(20, 70))
    }

    @Test
    fun drawsIndicesThatAComputeShaderWrote() = frame({
        clear(clear)
        stroke = null
        // two squares: one on the left, one on the right
        val squares = vertexBuffer(vertexFormat { position(3) }, 8)
        squares.put {
            for (x in listOf(10.0, 110.0)) {
                for ((dx, dy) in listOf(0 to 0, 0 to 20, 20 to 0, 20 to 20)) write(Vector3(x + dx, 10.0 + dy, 0.0))
            }
        }
        val indices = indexBuffer(6, IndexType.INT32)
        fun square() = (indices as IndexBufferWebGPU).write(intArrayOf(0, 1, 2, 2, 1, 3), 6)
        // the square on the left, drawn
        square()
        fill = red
        vertexBuffer(indices, listOf(squares), DrawPrimitive.TRIANGLES)
        // the indices are written again while that draw is recorded, and a compute shader moves them to the square
        // on the right: it has to read the indices that were written last
        square()
        val shader = ComputeShader.fromCode(
            """
            #version 450
            layout(local_size_x = 6) in;
            layout(std430, binding = 0) buffer B_indices { uint indices[]; } b_indices;
            void main() {
                b_indices.indices[gl_GlobalInvocationID.x] += 4u;
            }
            """.trimIndent(), "indices"
        )
        shader.buffer("b_indices", indices)
        shader.execute(1)
        fill = green
        vertexBuffer(indices, listOf(squares), DrawPrimitive.TRIANGLES)
    }) { color ->
        assertColor(red, color(20, 20))
        assertColor(green, color(120, 20))
        assertColor(clear, color(70, 20))
    }

    @Test
    fun readsBackTheVerticesAndIndicesThatAComputeShaderWrote() = runTest {
        runFrame({ clear(clear) }, prepare = {
            val vertices = vertexBuffer(vertexFormat(BufferAlignment.STD430) { position(3); textureCoordinate(2) }, 2)
                    as VertexBufferWebGPU
            vertices.put {
                for (x in listOf(1.0, 2.0)) {
                    write(Vector3(x, 0.5, 0.0)); write(0.0f); write(Vector2.ZERO); write(0.0f); write(0.0f)
                }
            }
            val indices = indexBuffer(3, IndexType.INT16) as IndexBufferWebGPU
            indices.write(intArrayOf(5, 6, 7), 3)
            val shader = ComputeShader.fromCode(
                """
                #version 450
                layout(local_size_x = 1) in;
                struct Vertex { vec3 position; vec2 texCoord0; };
                layout(std430, binding = 0) buffer B_vertices { Vertex vertex[]; } b_vertices;
                layout(std430, binding = 1) buffer B_indices { uint indices[]; } b_indices;
                void main() {
                    b_vertices.vertex[1].position.x += 10.0;
                    b_indices.indices[2] = b_indices.indices[0] * 2u;
                }
                """.trimIndent(), "read-back"
            )
            shader.buffer("b_vertices", vertices)
            shader.buffer("b_indices", indices)
            shader.execute(1)
            // a vertex is 8 floats: the position, and the texture coordinate at the fifth
            val floats = FloatArray(16)
            vertices.readSuspend(floats)
            assertEquals(listOf(1.0f, 0.5f, 12.0f, 0.5f), listOf(floats[0], floats[1], floats[8], floats[9]))
            // a vertex buffer of a format that shaders can not read, of 3 floats a vertex, with the second vertex only
            // in the stream of the driver when it is read
            val plain = vertexBuffer(vertexFormat { position(3) }, 2) as VertexBufferWebGPU
            plain.put { write(Vector3(1.0, 2.0, 3.0)); write(Vector3(4.0, 5.0, 6.0)) }
            val second = FloatArray(3)
            plain.readSuspend(second, 12)
            assertEquals(listOf(4.0f, 5.0f, 6.0f), second.toList())
            val ints = IntArray(3)
            indices.readSuspend(ints)
            assertEquals(listOf(5, 6, 10), ints.toList())
            val last = IntArray(1)
            indices.readSuspend(last, 2)
            assertEquals(10, last[0])
        }) { color ->
            assertColor(clear, color(50, 50))
        }
    }

    @Test
    fun drawsCommandsThatAComputeShaderWrote() = frame({
        clear(clear)
        stroke = null
        val square = vertexBuffer(vertexFormat { position(3) }, 6)
        square.put {
            for ((dx, dy) in listOf(0 to 0, 0 to 20, 20 to 0, 20 to 0, 0 to 20, 20 to 20)) {
                write(Vector3(10.0 + dx, 10.0 + dy, 0.0))
            }
        }
        // a command that draws nothing until a compute shader gives it its 6 vertices and 1 instance
        val commands = commandBuffer(1u)
        commands.write(listOf(command(0u, instanceCount = 0u)))
        val shader = ComputeShader.fromCode(
            """
            #version 450
            layout(local_size_x = 1) in;
            layout(std430, binding = 0) buffer B_commands { uint commands[4]; } b_commands;
            void main() {
                b_commands.commands[0] = 6u;
                b_commands.commands[1] = 1u;
            }
            """.trimIndent(), "commands"
        )
        shader.buffer("b_commands", commands.shaderStorageBufferView())
        shader.execute(1)
        fill = red
        vertexBufferCommands(listOf(square), emptyList(), DrawPrimitive.TRIANGLES, commands, 1)
    }) { color ->
        assertColor(red, color(20, 20))
        assertColor(clear, color(70, 20))
    }

    @Test
    fun readsIntegersFromTexturesOfIntegers() = frame({
        clear(clear)
        stroke = null
        fun bytes(vararg values: Int) = MPPBuffer.allocate(values.size).also { buffer ->
            values.forEach { buffer.put(it.toByte()) }
            buffer.rewind()
        }
        // every rectangle is white when its shader reads the integers that were written

        // one channel of unsigned 16 bit integers: 300 and 7
        val shorts = colorBuffer(2, 1, format = ColorFormat.R, type = ColorType.UINT16_INT)
        shorts.write(bytes(300 and 0xff, 300 shr 8, 7, 0), ColorFormat.R, ColorType.UINT16_INT, 0, 0, 2, 1, 0)
        shadeStyle = shadeStyle {
            fragmentTransform = """
                uint a = texelFetch(p_values, ivec2(0, 0), 0).r;
                uint b = texelFetch(p_values, ivec2(1, 0), 0).r;
                x_fill = vec4(a == 300u ? 1.0 : 0.0, b == 7u ? 1.0 : 0.0, 1.0, 1.0);
            """.trimIndent()
            parameter("values", shorts)
        }
        rectangle(0.0, 0.0, 40.0, 100.0)

        // two channels of signed 32 bit integers: -5 and 9
        val ints = colorBuffer(1, 1, format = ColorFormat.RG, type = ColorType.SINT32_INT)
        ints.write(bytes(0xfb, 0xff, 0xff, 0xff, 9, 0, 0, 0), ColorFormat.RG, ColorType.SINT32_INT, 0, 0, 1, 1, 0)
        shadeStyle = shadeStyle {
            fragmentTransform = """
                ivec2 v = texelFetch(p_values, ivec2(0, 0), 0).rg;
                x_fill = vec4(v.x == -5 ? 1.0 : 0.0, v.y == 9 ? 1.0 : 0.0, 1.0, 1.0);
            """.trimIndent()
            parameter("values", ints)
        }
        rectangle(50.0, 0.0, 40.0, 100.0)

        // the second layer of an array texture of unsigned bytes, copied from a color buffer; at a position that is a
        // constant and at one that is a variable
        val layer = colorBuffer(1, 1, type = ColorType.UINT8_INT)
        layer.write(bytes(5, 6, 7, 8), ColorFormat.RGBa, ColorType.UINT8_INT, 0, 0, 1, 1, 0)
        val layers = arrayTexture(1, 1, 2, type = ColorType.UINT8_INT)
        layer.copyTo(layers, 1)
        shadeStyle = shadeStyle {
            fragmentTransform = """
                uvec4 v = texelFetch(p_layers, ivec3(0, 0, 1), 0);
                ivec3 position = ivec3(0, 0, p_layer);
                uvec4 w = texelFetch( p_layers , position, 0);
                // its size, with the number of its layers
                ivec3 size = textureSize(p_layers, 0);
                x_fill = vec4(v.x == 5u ? 1.0 : 0.0, v.y == 6u && v.z == 7u ? 1.0 : 0.0, w == v && v.w == 8u ? 1.0 : 0.0, 1.0);
                if (size != ivec3(1, 1, 2)) x_fill.rgb = vec3(0.0);
            """.trimIndent()
            parameter("layers", layers)
            parameter("layer", 1)
        }
        rectangle(150.0, 0.0, 40.0, 100.0)

        // the second layer of a volume texture of signed bytes
        val volume = Driver.instance.createVolumeTexture(1, 1, 2, ColorFormat.RGBa, ColorType.SINT8_INT, 1, Session.active)
                as VolumeTextureWebGPU
        volume.write(bytes(0, 0, 0, 0, 0xff, 2, 0xfd, 4))
        shadeStyle = shadeStyle {
            fragmentTransform = """
                ivec4 v = texelFetch(p_volume, ivec3(0, 0, 1), 0);
                x_fill = vec4(v.x == -1 ? 1.0 : 0.0, v.y == 2 && v.z == -3 ? 1.0 : 0.0, v.w == 4 ? 1.0 : 0.0, 1.0);
            """.trimIndent()
            parameter("volume", volume)
        }
        rectangle(100.0, 0.0, 40.0, 100.0)
    }) { color ->
        for (x in listOf(20, 70, 120, 170)) assertColor(ColorRGBa.WHITE, color(x, 50))
        assertColor(clear, color(45, 50))
    }

    @Test
    fun copiesAndWritesVertexBuffers() = frame({
        clear(clear)
        stroke = null
        val format = vertexFormat { position(3) }
        // a triangle that is copied to another buffer, which is drawn
        val triangle = vertexBuffer(format, 3)
        triangle.put { write(Vector3(10.0, 10.0, 0.0)); write(Vector3(60.0, 10.0, 0.0)); write(Vector3(10.0, 60.0, 0.0)) }
        val copy = vertexBuffer(format, 3)
        triangle.copyTo(copy)
        fill = red
        vertexBuffer(copy, DrawPrimitive.TRIANGLES)
        // a triangle that is written from a buffer of bytes, from the second float of it on
        val floats = MPPBuffer.allocate(10 * 4)
        floats.putFloat(-1.0f)
        for (value in listOf(110.0, 10.0, 0.0, 160.0, 10.0, 0.0, 110.0, 60.0, 0.0)) floats.putFloat(value.toFloat())
        floats.rewind()
        val written = vertexBuffer(format, 3)
        written.write(floats, 0, 4, 36)
        fill = green
        vertexBuffer(written, DrawPrimitive.TRIANGLES)
    }) { color ->
        assertColor(red, color(20, 20))
        assertColor(green, color(120, 20))
        assertColor(clear, color(80, 20))
    }

    @Test
    fun copiesDepthBuffers() = frame({
        clear(clear)
        stroke = null
        // a near rectangle on the left half of a render target
        val first = renderTarget(200, 100) { colorBuffer(); depthBuffer() }
        isolatedWithTarget(first) {
            ortho(first)
            clear(ColorRGBa.BLACK)
            depthWrite = true
            depthTestPass = DepthTestPass.LESS_OR_EQUAL
            translate(0.0, 0.0, -0.2)
            fill = red
            rectangle(0.0, 0.0, 100.0, 100.0)
        }
        // its depth, copied to another render target: a rectangle that is further away only shows on the right
        val second = renderTarget(200, 100) { colorBuffer(); depthBuffer() }
        first.depthBuffer!!.copyTo(second.depthBuffer!!)
        // the color only, the depth is what was copied
        second.clearColor(0, ColorRGBa.BLACK)
        isolatedWithTarget(second) {
            ortho(second)
            depthWrite = true
            depthTestPass = DepthTestPass.LESS_OR_EQUAL
            translate(0.0, 0.0, -0.6)
            fill = green
            rectangle(0.0, 0.0, 200.0, 100.0)
        }
        image(second.colorBuffer(0))
    }) { color ->
        assertColor(ColorRGBa.BLACK, color(50, 50))
        assertColor(green, color(150, 50))
    }

    @Test
    fun writesAnImageOfTheBrowserToASideOfACubemap() = frame({
        clear(clear)
        stroke = null
        // an image that is smaller than the side it is written to
        cubemap(16).write(
            CubemapSide.POSITIVE_X, halfTransparentCanvas(4, 4).unsafeCast<TexImageSource>(), ColorFormat.RGBa,
            ColorType.UINT8, 2, 2, 0
        )
        val cube = cubemap(4)
        for (side in CubemapSide.entries) {
            cube.write(side, halfTransparentCanvas(4, 4).unsafeCast<TexImageSource>(), ColorFormat.RGBa, ColorType.UINT8, 0, 0, 0)
        }
        cube.filter(MinifyingFilter.NEAREST, MagnifyingFilter.NEAREST)
        // the left half of the canvas that was written is red, the right half is transparent
        shadeStyle = shadeStyle {
            fragmentTransform = "x_fill = texture(p_cube, vec3(1.0, 0.0, c_boundsPosition.x * 1.6 - 0.8));"
            parameter("cube", cube)
        }
        rectangle(0.0, 0.0, 200.0, 100.0)
    }) { color ->
        val left = color(20, 50)
        val right = color(180, 50)
        // one half of the side is red and the other is not drawn
        assertTrue((left.r > 0.9) != (right.r > 0.9), "$left and $right")
    }

    @Test
    fun drawsWithParametersThatAreStructs() = frame({
        fun light(color: ColorRGBa, gain: Double, weight: Double) = TestLight().also {
            it.color = color
            it.gain = gain
            it.weights = arrayOf(0.0, weight)
        }
        val scene = TestScene()
        scene.light = light(red, 0.5, 0.0)
        scene.offset = Vector3(0.0, 0.0, 1.0)
        clear(clear)
        stroke = null
        fill = ColorRGBa.WHITE
        shadeStyle = shadeStyle {
            // red from the struct in the struct, green from the second struct of the array, blue from the vector
            // after the struct
            fragmentTransform = """
                x_fill = vec4(
                    p_scene.light.color.r * p_scene.light.gain * 2.0 + p_lights[0].color.r,
                    p_lights[1].color.g * p_lights[1].weights[1] + p_lights[0].weights[1],
                    p_scene.offset.z, 1.0);
            """.trimIndent()
            parameter("scene", scene)
            parameter("lights", arrayOf(light(blue, 1.0, 0.0), light(green, 1.0, 1.0)))
        }
        rectangle(0.0, 0.0, 100.0, 100.0)
    }) { pixel ->
        assertColor(ColorRGBa(1.0, 1.0, 1.0, 1.0), pixel(50, 50))
        assertColor(clear, pixel(150, 50))
    }

    @Test
    fun startsUniformsAtTheValueTheyAreDeclaredWith() = frame({
        clear(clear)
        stroke = null
        fill = ColorRGBa.WHITE
        shadeStyle = shadeStyle {
            fragmentPreamble = """
                uniform vec4 tint = vec4(0.0, 1.0, 0.0, 1.0);
                uniform float gain = 0.5, weights[2] = float[2](0.25, 1.0);
                uniform mat3 turn = mat3(0.0, 1.0, 0.0, 1.0, 0.0, 0.0, 0.0, 0.0, 1.0);
                uniform ivec2 steps = ivec2(1, 3);
                uniform vec3 set = vec3(1.0);
                uniform uint all = 4294967295u;
            """.trimIndent()
            // red from the matrix, green from the tint and the gain, blue from the array and the integers
            fragmentTransform = """
                vec3 turned = turn * vec3(0.0, 1.0, 0.0);
                x_fill = vec4(turned.x, tint.g * gain * 2.0, weights[0] * float(steps.y + steps.x), tint.a);
                x_fill.rgb *= set;
                // an unsigned integer above the largest signed one
                if (all != 4294967295u) x_fill.rgb = vec3(0.0);
            """.trimIndent()
        }
        rectangle(0.0, 0.0, 100.0, 100.0)
    }) { pixel ->
        assertColor(ColorRGBa(1.0, 1.0, 1.0, 1.0), pixel(50, 50))
        assertColor(clear, pixel(150, 50))
    }

    @Test
    fun keepsColorBuffersWithoutAlphaOpaque() = runTest {
        @Suppress("UNCHECKED_CAST")
        suspend fun ColorBuffer.bytes(perPixel: Int): List<Int> {
            val target = MPPBuffer.allocate(effectiveWidth * effectiveHeight * perPixel)
            readSuspend(target.dataView as ArrayBufferView<ArrayBufferLike>)
            return List(effectiveWidth * effectiveHeight * perPixel) { target.dataView.getUint8(it).toInt() and 0xff }
        }
        var drawn: ColorBuffer? = null
        runFrame({
            clear(clear)
            // on a transparent canvas the alpha of what is drawn shows
            drawn?.let { image(it, 0.0, 0.0, 200.0, 100.0) }
        }, prepare = {
            // three bytes for a pixel, written and read
            val rgb = colorBuffer(2, 1, format = ColorFormat.RGB)
            val pixels = MPPBuffer.allocate(6)
            listOf(255, 0, 0, 0, 128, 255).forEach { pixels.put(it.toByte()) }
            pixels.rewind()
            rgb.write(pixels, ColorFormat.RGB, ColorType.UINT8, 0, 0, 2, 1, 0)
            assertEquals(listOf(255, 0, 0, 0, 128, 255), rgb.bytes(3))
            // its alpha is 1 where it has four channels
            val rgba = colorBuffer(2, 1)
            rgb.copyTo(rgba)
            assertEquals(listOf(255, 0, 0, 255, 0, 128, 255, 255), rgba.bytes(4))

            // what is copied to it, filled in it or drawn on it leaves no alpha other than 1
            val transparent = colorBuffer(2, 1)
            transparent.fill(ColorRGBa(0.0, 1.0, 0.0, 0.0))
            transparent.copyTo(rgb)
            rgb.copyTo(rgba)
            assertEquals(listOf(0, 255, 0, 255, 0, 255, 0, 255), rgba.bytes(4))
            rgb.fill(ColorRGBa(0.0, 0.0, 1.0, 0.25))
            rgb.copyTo(rgba)
            assertEquals(listOf(0, 0, 255, 255, 0, 0, 255, 255), rgba.bytes(4))

            val target = renderTarget(8, 8) { colorBuffer(ColorFormat.RGB, ColorType.UINT8) }
            Drawer(Driver.instance).isolatedWithTarget(target) {
                ortho(target)
                clear(ColorRGBa(1.0, 0.0, 0.0, 0.0))
                fill = ColorRGBa(0.0, 0.0, 1.0, 0.5)
                stroke = null
                rectangle(0.0, 0.0, 4.0, 8.0)
            }
            val copy = colorBuffer(8, 8)
            target.colorBuffer(0).copyTo(copy)
            val bytes = copy.bytes(4)
            // blended over the red in the left half, red in the right half, opaque in both
            assertEquals(255, bytes[3])
            assertEquals(255, bytes[7 * 4 + 3])
            assertTrue(bytes[2] > 100 && bytes[0] > 100, "blue over red: ${bytes.take(4)}")
            assertEquals(listOf(255, 0, 0, 255), bytes.subList(7 * 4, 8 * 4))
            drawn = target.colorBuffer(0)
        }) { pixel ->
            assertEquals(1.0, pixel(150, 50).alpha, 0.01)
            assertEquals(1.0, pixel(150, 50).r, 0.01)
            assertEquals(1.0, pixel(50, 50).alpha, 0.01)
        }
    }

    @Test
    fun keepsColorBuffersWithoutAlphaOpaqueWhenImagesAndLayersGoToThem() = runTest {
        @Suppress("UNCHECKED_CAST")
        suspend fun ColorBuffer.alphas(): List<Int> {
            val rgba = colorBuffer(effectiveWidth, effectiveHeight)
            copyTo(rgba)
            val target = MPPBuffer.allocate(effectiveWidth * effectiveHeight * 4)
            rgba.readSuspend(target.dataView as ArrayBufferView<ArrayBufferLike>)
            return List(effectiveWidth * effectiveHeight) { target.dataView.getUint8(it * 4 + 3).toInt() and 0xff }
        }
        runFrame({ clear(clear) }, prepare = {
            // an image of the browser with transparent pixels
            val fromImage = colorBuffer(4, 2, format = ColorFormat.RGB)
            fromImage.write(halfTransparentCanvas(4, 2).unsafeCast<TexImageSource>())
            assertEquals(List(8) { 255 }, fromImage.alphas())
            // a layer of an array texture, a side of a cubemap and a layer of a volume texture, all transparent
            val transparent = ColorRGBa(0.0, 1.0, 0.0, 0.0)
            val layers = arrayTexture(2, 2, 1)
            layers.fill(transparent, 0)
            val fromLayer = colorBuffer(2, 2, format = ColorFormat.RGB)
            layers.copyTo(0, fromLayer)
            assertEquals(List(4) { 255 }, fromLayer.alphas())
            val volume = Driver.instance.createVolumeTexture(2, 2, 2, ColorFormat.RGBa, ColorType.UINT8, 1, Session.active)
                    as VolumeTextureWebGPU
            volume.fill(transparent, 1)
            val fromVolume = colorBuffer(2, 2, format = ColorFormat.RGB)
            volume.copyTo(fromVolume, 1)
            assertEquals(List(4) { 255 }, fromVolume.alphas())
        }) { }
    }

    @Test
    fun writesTheLayersOfAVolumeTextureFromALayerOn() = runTest {
        runFrame({ clear(clear) }, prepare = {
            val volume = Driver.instance.createVolumeTexture(1, 1, 4, ColorFormat.RGBa, ColorType.UINT8, 1, Session.active)
                    as VolumeTextureWebGPU
            // the two last layers, without saying how many
            val pixels = MPPBuffer.allocate(8)
            listOf(10, 20, 30, 255, 40, 50, 60, 255).forEach { pixels.put(it.toByte()) }
            pixels.rewind()
            volume.write(pixels, layer = 2)
            val layer = colorBuffer(1, 1)
            val bytes = MPPBuffer.allocate(4)
            volume.copyTo(layer, 3)
            @Suppress("UNCHECKED_CAST")
            layer.readSuspend(bytes.dataView as ArrayBufferView<ArrayBufferLike>)
            assertEquals(listOf(40, 50, 60, 255), List(4) { bytes.dataView.getUint8(it).toInt() and 0xff })
            assertFailsWith<IllegalArgumentException> { volume.write(pixels, layer = 3, layerCount = 2) }

            // bytes of another type than that of the buffer are not written as they are
            val floats = colorBuffer(1, 1, type = ColorType.FLOAT16)
            assertFailsWith<IllegalArgumentException> {
                floats.write(MPPBuffer.allocate(8), ColorFormat.RGBa, ColorType.UINT16, 0, 0, 1, 1, 0)
            }
        }) { }
    }

    @Test
    fun keepsWhatWasDrawnOnTheCanvasInEarlierFrames() = runTest {
        for (multisample in listOf(WindowMultisample.Disabled, WindowMultisample.SampleCount(4))) {
            val configuration = Configuration()
            configuration.multisample = multisample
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
                val drawer = program.drawer
                fun frame(color: ColorRGBa, x: Double, clearFirst: Boolean) {
                    @Suppress("DEPRECATION")
                    drawer.reset()
                    drawer.ortho()
                    if (clearFirst) drawer.clear(clear)
                    drawer.stroke = null
                    drawer.fill = color
                    drawer.rectangle(x, 0.0, 50.0, 100.0)
                    driver.submit()
                }
                frame(red, 0.0, true)
                nextFrame()
                // a frame that does not clear: the red of the first frame is still there
                frame(green, 100.0, false)
                val pixels = driver.surface.readPixels()
                val scale = program.window.contentScale
                fun color(x: Int, y: Int) = pixels.color(((x + 0.5) * scale).toInt(), ((y + 0.5) * scale).toInt())
                assertColor(red, color(25, 50))
                assertColor(green, color(125, 50))
                assertColor(clear, color(75, 50))
                assertEquals(emptyList(), driver.surface.errors.take())
            } finally {
                Session.root.end()
                closeDriver()
            }
        }
    }

    @Test
    fun copiesColorBuffersScaledAndInParts() = runTest {
        @Suppress("UNCHECKED_CAST")
        suspend fun ColorBuffer.pixel(x: Int, y: Int): List<Int> {
            val target = MPPBuffer.allocate(effectiveWidth * effectiveHeight * 4)
            readSuspend(target.dataView as ArrayBufferView<ArrayBufferLike>)
            return List(4) { target.dataView.getUint8((y * effectiveWidth + x) * 4 + it).toInt() and 0xff }
        }
        runFrame({ clear(clear) }, prepare = {
            val r = listOf(255, 0, 0, 255)
            val g = listOf(0, 255, 0, 255)
            val b = listOf(0, 0, 255, 255)
            val w = listOf(255, 255, 255, 255)
            // to twice the size: every pixel becomes four
            val twice = colorBuffer(4, 4)
            quadrants().copyTo(
                twice, sourceRectangle = IntRectangle(0, 0, 2, 2), targetRectangle = IntRectangle(0, 0, 4, 4),
                filter = MagnifyingFilter.NEAREST
            )
            assertEquals(listOf(r, r, g, g), listOf(twice.pixel(0, 0), twice.pixel(1, 1), twice.pixel(2, 0), twice.pixel(3, 1)))
            assertEquals(listOf(b, w), listOf(twice.pixel(1, 2), twice.pixel(3, 3)))
            // to another format
            val floats = colorBuffer(2, 2, type = ColorType.UINT8)
            quadrants().copyTo(floats)
            assertEquals(listOf(g, b), listOf(floats.pixel(1, 0), floats.pixel(0, 1)))
            // a part: the pixel on the right of the top row, which is white, on the lower right quarter of a blue
            // target. The rectangles have their origin in the top-left corner, the pixels are read bottom row first
            val target = colorBuffer(4, 4)
            target.fill(blue)
            quadrants().copyTo(
                target, sourceRectangle = IntRectangle(1, 0, 1, 1), targetRectangle = IntRectangle(2, 2, 2, 2),
                filter = MagnifyingFilter.NEAREST
            )
            assertEquals(listOf(b, b, b, b), listOf(target.pixel(0, 0), target.pixel(1, 2), target.pixel(2, 2), target.pixel(3, 3)))
            assertEquals(listOf(w, w), listOf(target.pixel(2, 0), target.pixel(3, 1)))
            // without rectangles nothing is scaled: what both have is copied, from the bottom-left corner
            val larger = colorBuffer(4, 4)
            larger.fill(blue)
            quadrants().copyTo(larger)
            assertEquals(listOf(r, g, b, w), listOf(larger.pixel(0, 0), larger.pixel(1, 0), larger.pixel(0, 1), larger.pixel(1, 1)))
            assertEquals(listOf(b, b), listOf(larger.pixel(2, 0), larger.pixel(0, 2)))
        }) { }
    }

    @Test
    fun writesACanvasToAColorBuffer() = frame({
        clear(clear)
        // a canvas of the browser of which the top half is red and the bottom half blue
        val source = paintedCanvas(8, 4)
        val image = colorBuffer(8, 4)
        image.write(source.unsafeCast<TexImageSource>())
        image.filter(MinifyingFilter.NEAREST, MagnifyingFilter.NEAREST)
        image(image, 0.0, 0.0, 200.0, 100.0)
    }) { color ->
        // upright, as it is on the canvas
        assertColor(red, color(100, 20))
        assertColor(blue, color(100, 80))
    }

    @Test
    fun drawsAnImage() = frame({
        clear(clear)
        // the first row of a color buffer is its bottom row, as in OpenGL
        image(quadrants(), 0.0, 0.0, 200.0, 100.0)
    }) { color ->
        assertColor(blue, color(50, 25))
        assertColor(ColorRGBa.WHITE, color(150, 25))
        assertColor(red, color(50, 75))
        assertColor(green, color(150, 75))
    }

    @Test
    fun drawsAFlippedImage() = frame({
        clear(clear)
        // as a loaded image, of which the first row is the top row
        image(quadrants().apply { flipV = true }, 0.0, 0.0, 200.0, 100.0)
    }) { color ->
        assertColor(red, color(50, 25))
        assertColor(green, color(150, 25))
        assertColor(blue, color(50, 75))
        assertColor(ColorRGBa.WHITE, color(150, 75))
    }

    @Test
    fun samplesAColorBufferInAShadeStyle() = frame({
        clear(clear)
        stroke = null
        fill = red
        shadeStyle = shadeStyle {
            fragmentTransform = "x_fill = texture(p_image, vec2(0.75, 0.25));"
            parameter("image", quadrants())
        }
        rectangle(Rectangle(0.0, 0.0, 200.0, 100.0))
    }) { color ->
        assertColor(green, color(100, 50))
    }

    @Test
    fun drawsOnARenderTarget() = frame({
        val target = renderTarget(100, 50) {
            colorBuffer()
        }
        isolatedWithTarget(target) {
            ortho(target)
            clear(blue)
            stroke = null
            fill = red
            // the top-left quarter
            rectangle(0.0, 0.0, 50.0, 25.0)
            // clipped to the bottom-right quarter
            drawStyle.clip = Rectangle(50.0, 25.0, 50.0, 25.0)
            fill = green
            rectangle(0.0, 0.0, 100.0, 50.0)
        }
        clear(clear)
        target.colorBuffer(0).filter(MinifyingFilter.NEAREST, MagnifyingFilter.NEAREST)
        image(target.colorBuffer(0), 0.0, 0.0, 200.0, 100.0)
    }) { color ->
        assertColor(red, color(50, 25))
        assertColor(blue, color(150, 25))
        assertColor(blue, color(50, 75))
        assertColor(green, color(150, 75))
    }

    /** two rectangles that overlap, the red one in front */
    private fun Drawer.overlapping(redFirst: Boolean) {
        stroke = null
        depthWrite = true
        depthTestPass = DepthTestPass.LESS_OR_EQUAL
        val rectangles = listOf(Triple(red, -0.2, 0.0), Triple(green, -0.6, 50.0))
        for ((color, z, x) in if (redFirst) rectangles else rectangles.reversed()) {
            isolated {
                // the orthographic projection looks down the negative z axis
                translate(0.0, 0.0, z)
                fill = color
                rectangle(x, 0.0, 100.0, 100.0)
            }
        }
    }

    @Test
    fun testsDepthOnTheCanvas() = runTest {
        for (redFirst in listOf(true, false)) runFrame({
            clear(clear)
            overlapping(redFirst)
        }) { color ->
            assertColor(red, color(25, 50))
            assertColor(red, color(75, 50))
            assertColor(green, color(125, 50))
            assertColor(clear, color(175, 50))
        }
    }

    @Test
    fun testsDepthOnARenderTarget() = runTest {
        for (redFirst in listOf(true, false)) runFrame({
            val target = renderTarget(200, 100) {
                colorBuffer()
                depthBuffer()
            }
            isolatedWithTarget(target) {
                ortho(target)
                clear(clear)
                overlapping(redFirst)
            }
            clear(blue)
            image(target.colorBuffer(0))
        }) { color ->
            assertColor(red, color(25, 50))
            assertColor(red, color(75, 50))
            assertColor(green, color(125, 50))
            assertColor(clear, color(175, 50))
        }
    }

    /** a color buffer of 4 by 4 of which every byte but alpha is 128 */
    private fun gray() = colorBuffer(4, 4).apply {
        val bytes = MPPBuffer.allocate(4 * 4 * 4)
        repeat(4 * 4) {
            repeat(3) { bytes.put(128.toByte()) }
            bytes.put(255.toByte())
        }
        bytes.rewind()
        write(bytes, ColorFormat.RGBa, ColorType.UINT8, 0, 0, 4, 4, 0)
    }

    private val gray128 = ColorRGBa(128 / 255.0, 128 / 255.0, 128 / 255.0, 1.0)
    private val gray55 = ColorRGBa(55 / 255.0, 55 / 255.0, 55 / 255.0, 1.0)

    @Test
    fun appliesAFilterOfOpenrndrFilter() = runTest {
        // an image is shown as it is stored
        runFrame({
            clear(clear)
            image(gray(), 0.0, 0.0, 200.0, 100.0)
        }) { color -> assertColor(gray128, color(100, 50)) }
        // the linear value of sRGB 128 is 0.2158, or 55 of 255
        runFrame({
            val source = gray()
            val result = colorBuffer(4, 4)
            Linearize().apply(source, result)
            clear(clear)
            image(result, 0.0, 0.0, 200.0, 100.0)
        }) { color ->
            assertColor(gray55, color(100, 50))
            assertColor(gray55, color(5, 5))
            assertColor(gray55, color(195, 95))
        }
    }

    @Test
    fun appliesTheOtherFiltersOfOpenrndrFilter() = frame({
        val source = gray()
        val delinearized = colorBuffer(4, 4)
        val copied = colorBuffer(4, 4)
        val logGamma = colorBuffer(4, 4)
        Delinearize().apply(source, delinearized)
        Copy().apply(delinearized, copied)
        HybridLogGamma().apply(source, logGamma)
        clear(clear)
        image(copied, 0.0, 0.0, 100.0, 100.0)
        image(logGamma, 100.0, 0.0, 100.0, 100.0)
    }) { color ->
        // sRGB 128 is 0.2158 linear, which delinearized is 0.5020, and that is shown as 128 of 255 by an sRGB
        // color buffer that holds it as a linear value: 188
        assertColor(ColorRGBa(188 / 255.0, 188 / 255.0, 188 / 255.0, 1.0), color(50, 50))
        // something is drawn by the other filter, without an error of WebGPU
        assertEquals(true, color(150, 50).r > 0.1)
    }

    @Test
    fun appliesAFilterWithParameters() = frame({
        val filter = Filter(
            filterShaderFromCode(
                """
                in vec2 v_texCoord0;
                uniform sampler2D tex0;
                uniform float gain;
                uniform vec4 tint;
                out vec4 o_color;
                void main() {
                    // the left half of the input
                    vec4 c = texture(tex0, v_texCoord0);
                    o_color = v_texCoord0.x < 0.5 ? vec4(c.rgb * gain, 1.0) : tint;
                }
                """.trimIndent(), "test-filter"
            )
        )
        filter.parameters["gain"] = 0.0
        filter.parameters["tint"] = ColorRGBa(0.0, 1.0, 0.0, 1.0)
        val result = colorBuffer(4, 4)
        filter.apply(quadrants(), result)
        clear(blue)
        result.filter(MinifyingFilter.NEAREST, MagnifyingFilter.NEAREST)
        image(result, 0.0, 0.0, 200.0, 100.0)
    }) { color ->
        assertColor(clear, color(25, 50))
        assertColor(green, color(175, 50))
    }

    /** a PNG of 2 by 2: red and green in its top row, blue and white in its bottom row */
    private val quadrantsPng = "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAIAAAACCAYAAABytg0kAAAAEklEQVR4nGP4z8DwHwyBNBgAAEnICff5q7YNAAAAAElFTkSuQmCC"

    @Test
    fun drawsALoadedImage() = runTest {
        lateinit var image: ColorBuffer
        runFrame({
            clear(clear)
            image.filter(MinifyingFilter.NEAREST, MagnifyingFilter.NEAREST)
            image(image, 0.0, 0.0, 200.0, 100.0)
        }, prepare = {
            // with mipmaps, which are generated
            image = loadImageSuspend(quadrantsPng)
            assertEquals(2, image.levels)
        }) { color ->
            assertColor(red, color(50, 25))
            assertColor(green, color(150, 25))
            assertColor(blue, color(50, 75))
            assertColor(ColorRGBa.WHITE, color(150, 75))
        }
    }

    @Test
    fun generatesMipmaps() = frame({
        clear(clear)
        val image = colorBuffer(2, 2, levels = 2)
        val bytes = MPPBuffer.allocate(16)
        for (color in listOf(red, green, blue, ColorRGBa.WHITE)) {
            for (value in listOf(color.r, color.g, color.b, 1.0)) bytes.put((value * 255).toInt().toByte())
        }
        bytes.rewind()
        image.write(bytes, ColorFormat.RGBa, ColorType.UINT8_SRGB, 0, 0, 2, 2, 0)
        image.generateMipmaps()
        image.filter(MinifyingFilter.LINEAR_MIPMAP_NEAREST, MagnifyingFilter.LINEAR)
        // drawn on one pixel, for which the second level is sampled: the average of the four pixels, which is half
        // of each of red, green and blue in linear values, and 188 of 255 when encoded as sRGB
        val pixel = 1.0 / RenderTarget.active.contentScale
        image(image, 0.0, 0.0, pixel, pixel)
    }) { color ->
        val expected = ColorRGBa(188 / 255.0, 188 / 255.0, 188 / 255.0, 1.0)
        assertColor(expected, color(0, 0))
        assertColor(clear, color(2, 2))
    }

    @Test
    fun drawsText() = frame({
        clear(clear)
        fill = ColorRGBa.WHITE
        // with the default font, the baseline at y 60
        text("HHHH", 40.0, 60.0)
    }) { color ->
        fun lit(xs: IntRange, ys: IntRange) = ys.sumOf { y -> xs.count { x -> color(x, y).r > 0.5 } }
        // the stems and bars of the letters, above the baseline and right of the start
        val glyphs = lit(40..120, 40..60)
        assertEquals(true, glyphs in 40..800, "$glyphs pixels of the text are lit")
        assertEquals(0, lit(0..199, 62..99), "below the baseline")
        assertEquals(0, lit(0..38, 0..99), "left of the text")
        assertEquals(0, lit(0..199, 0..30), "above the text")
    }

    /** a circle in the stencil buffer, and a rectangle over all of the target that is only drawn where the circle is */
    private fun Drawer.masked() {
        stroke = null
        fill = clear
        drawStyle.stencil.stencilFunc(StencilTest.ALWAYS, 1, 0xff)
        drawStyle.stencil.stencilOp(StencilOperation.KEEP, StencilOperation.KEEP, StencilOperation.REPLACE)
        circle(100.0, 50.0, 30.0)
        fill = red
        drawStyle.stencil.stencilFunc(StencilTest.EQUAL, 1, 0xff)
        drawStyle.stencil.stencilOp(StencilOperation.KEEP, StencilOperation.KEEP, StencilOperation.KEEP)
        rectangle(0.0, 0.0, 200.0, 100.0)
    }

    @Test
    fun testsStencilOnTheCanvas() = frame({
        clear(clear)
        masked()
    }) { color ->
        assertColor(red, color(100, 50))
        assertColor(red, color(100, 25))
        assertColor(clear, color(100, 15))
        assertColor(clear, color(60, 50))
        assertColor(clear, color(10, 10))
    }

    @Test
    fun testsStencilOnARenderTarget() = frame({
        val target = renderTarget(200, 100) {
            colorBuffer()
            depthBuffer()
        }
        isolatedWithTarget(target) {
            ortho(target)
            clear(clear)
            masked()
        }
        clear(blue)
        image(target.colorBuffer(0))
    }) { color ->
        assertColor(red, color(100, 50))
        assertColor(red, color(100, 25))
        assertColor(clear, color(100, 15))
        assertColor(clear, color(60, 50))
        assertColor(clear, color(10, 10))
    }

    @Test
    fun multisamplesARenderTarget() = runTest {
        // a triangle with hard, slanted edges, drawn on a render target and resolved
        fun Drawer.triangle(multisample: BufferMultisample) {
            val target = renderTarget(200, 100, multisample = multisample) {
                colorBuffer()
                depthBuffer()
            }
            val resolved = renderTarget(200, 100) {
                colorBuffer()
                depthBuffer()
            }
            val vertices = vertexBuffer(vertexFormat { position(3) }, 3)
            vertices.put {
                write(Vector3(10.0, 10.0, 0.0))
                write(Vector3(190.0, 30.0, 0.0))
                write(Vector3(10.0, 90.0, 0.0))
            }
            isolatedWithTarget(target) {
                ortho(target)
                clear(clear)
                fill = red
                vertexBuffer(vertices, DrawPrimitive.TRIANGLES)
            }
            target.resolveTo(resolved)
            clear(blue)
            resolved.colorBuffer(0).filter(MinifyingFilter.NEAREST, MagnifyingFilter.NEAREST)
            image(resolved.colorBuffer(0))
        }

        fun partlyCovered(color: (Int, Int) -> ColorRGBa) =
            (0 until 100).sumOf { y -> (0 until 200).count { x -> color(x, y).r in 0.1..0.9 } }

        var without = -1
        var with = -1
        runFrame({ triangle(BufferMultisample.Disabled) }) { color ->
            assertColor(red, color(40, 50))
            assertColor(clear, color(150, 80))
            without = partlyCovered(color)
        }
        runFrame({ triangle(BufferMultisample.SampleCount(4)) }) { color ->
            assertColor(red, color(40, 50))
            assertColor(clear, color(150, 80))
            with = partlyCovered(color)
        }
        assertEquals(0, without, "pixels are covered or not without multisampling")
        assertEquals(true, with > 50, "$with pixels on the edges are partly covered with multisampling")
    }

    @Test
    fun masksChannels() = frame({
        clear(clear)
        stroke = null
        fill = ColorRGBa.WHITE
        drawStyle.channelWriteMask = ChannelMask(red = false, green = true, blue = false, alpha = true)
        rectangle(0.0, 0.0, 200.0, 100.0)
    }) { color ->
        assertColor(green, color(100, 50))
    }

    private fun solid(color: ColorRGBa, pixels: Int) = MPPBuffer.allocate(pixels * 4).apply {
        repeat(pixels) {
            for (value in listOf(color.r, color.g, color.b, 1.0)) put((value * 255).toInt().toByte())
        }
        rewind()
    }

    @Test
    fun samplesACubemap() = frame({
        clear(clear)
        val cube = cubemap(2, levels = 2)
        val colors = listOf(red, green, blue, ColorRGBa.WHITE, ColorRGBa(1.0, 1.0, 0.0, 1.0), ColorRGBa(0.0, 1.0, 1.0, 1.0))
        for (side in CubemapSide.entries) {
            cube.write(side, solid(colors[side.ordinal], 4), ColorFormat.RGBa, ColorType.UINT8_SRGB, 0, 0, 2, 2, 0)
        }
        cube.generateMipmaps()
        stroke = null
        shadeStyle = shadeStyle {
            // the left half looks along x, the right half down y
            fragmentTransform = """
                vec3 direction = c_boundsPosition.x < 0.5 ? vec3(1.0, 0.0, 0.0) : vec3(0.0, -1.0, 0.0);
                x_fill = texture(p_cube, direction);
            """.trimIndent()
            parameter("cube", cube)
        }
        rectangle(0.0, 0.0, 200.0, 100.0)
    }) { color ->
        assertColor(red, color(50, 50))
        assertColor(ColorRGBa.WHITE, color(150, 50))
    }

    @Test
    fun samplesAndDrawsOnAnArrayTexture() = frame({
        val layers = arrayTexture(20, 10, 3)
        layers.fill(red, 0, 0)
        layers.fill(green, 1, 0)
        // the third layer is drawn on
        val target = renderTarget(20, 10) {
            arrayTexture(layers, 2)
        }
        isolatedWithTarget(target) {
            ortho(target)
            clear(blue)
            stroke = null
            fill = ColorRGBa.WHITE
            rectangle(0.0, 0.0, 10.0, 10.0)
        }
        clear(clear)
        stroke = null
        layers.filterMin = MinifyingFilter.NEAREST
        layers.filterMag = MagnifyingFilter.NEAREST
        shadeStyle = shadeStyle {
            // three columns, one for every layer
            fragmentTransform = """
                float layer = floor(c_boundsPosition.x * 3.0);
                x_fill = texture(p_layers, vec3(fract(c_boundsPosition.x * 3.0), 0.5, layer));
            """.trimIndent()
            parameter("layers", layers)
        }
        rectangle(0.0, 0.0, 180.0, 100.0)
    }) { color ->
        assertColor(red, color(30, 50))
        assertColor(green, color(90, 50))
        assertColor(ColorRGBa.WHITE, color(135, 50))
        assertColor(blue, color(165, 50))
    }

    @Test
    fun samplesAFloatColorBuffer() = frame({
        clear(clear)
        // values above 1, which 8 bit color buffers do not hold
        val image = colorBuffer(2, 2, format = ColorFormat.RGBa, type = ColorType.FLOAT32)
        val floats = MPPBuffer.allocate(2 * 2 * 4 * 4)
        repeat(4) {
            for (value in listOf(4.0f, 2.0f, 0.0f, 1.0f)) floats.putFloat(value)
        }
        floats.rewind()
        image.write(floats, ColorFormat.RGBa, ColorType.FLOAT32, 0, 0, 2, 2, 0)
        stroke = null
        shadeStyle = shadeStyle {
            fragmentTransform = "x_fill = vec4(texture(p_image, vec2(0.5)).rgb * 0.25, 1.0);"
            parameter("image", image)
        }
        rectangle(0.0, 0.0, 200.0, 100.0)
    }) { color ->
        // a quarter of 4 and of 2: 1 and a half, which is 188 of 255 as sRGB
        assertColor(ColorRGBa(1.0, 188 / 255.0, 0.0, 1.0), color(100, 50))
    }

    @Test
    fun readsAShaderStorageBufferInAShadeStyle() = runTest {
        lateinit var storage: ShaderStorageBufferWebGPU
        runFrame({
            clear(clear)
            storage = shaderStorageBuffer(shaderStorageFormat {
                primitive("colors", BufferPrimitiveType.VECTOR4_FLOAT32, 2)
            }) as ShaderStorageBufferWebGPU
            storage.write(floatArrayOf(1f, 0f, 0f, 1f, 0f, 1f, 0f, 1f))
            stroke = null
            shadeStyle = shadeStyle {
                fragmentTransform = "x_fill = b_palette.colors[c_boundsPosition.x < 0.5 ? 0 : 1];"
                buffer("palette", storage)
            }
            rectangle(0.0, 0.0, 200.0, 100.0)
        }, prepare = {}) { color ->
            assertColor(red, color(50, 50))
            assertColor(green, color(150, 50))
        }
    }

    @Test
    fun readsAShaderStorageBufferBack() = runTest {
        runFrame({ clear(clear) }, prepare = {
            val storage = shaderStorageBuffer(shaderStorageFormat {
                primitive("values", BufferPrimitiveType.FLOAT32, 6)
            }) as ShaderStorageBufferWebGPU
            storage.write(floatArrayOf(1f, 2f, 3f, 4f, 5f, 6f))
            storage.write(floatArrayOf(40f, 50f), 12)
            val all = FloatArray(6)
            storage.readSuspend(all)
            assertEquals(listOf(1f, 2f, 3f, 40f, 50f, 6f), all.toList())
            val part = FloatArray(2)
            storage.readSuspend(part, 8)
            assertEquals(listOf(3f, 40f), part.toList())
        }) { }
    }

    @Test
    fun computesWithShaderStorageBuffers() = runTest {
        lateinit var output: ShaderStorageBufferWebGPU
        runFrame({
            clear(clear)
            val format = shaderStorageFormat { primitive("values", BufferPrimitiveType.VECTOR4_FLOAT32, 4) }
            val input = shaderStorageBuffer(format)
            output = shaderStorageBuffer(format) as ShaderStorageBufferWebGPU
            input.write(FloatArray(16) { it.toFloat() })
            val shader = ComputeShader.fromCode(
                """
                #version 450
                layout(local_size_x = 2) in;
                uniform float scale;
                uniform vec4 offset;
                layout(std430, binding = 0) readonly buffer B_input {
                    vec4 values[4];
                } b_input;
                layout(std430, binding = 1) buffer B_output { vec4 values[4]; } b_output;
                void main() {
                    uint i = gl_GlobalInvocationID.x;
                    b_output.values[i] = b_input.values[i] * scale + offset;
                }
                """.trimIndent(), "scale"
            )
            shader.uniform("scale", 0.125)
            shader.uniform("offset", Vector4(0.0, 0.0, 0.0, 0.5))
            shader.buffer("B_input", input)
            shader.buffer("B_output", output)
            shader.execute(2)
            // a draw reads what was computed: the third element is 8, 9, 10 and 11 times an eighth, and a half more
            // for alpha
            stroke = null
            shadeStyle = shadeStyle {
                fragmentTransform = "x_fill = vec4(b_computed.values[2].x, 0.0, 0.0, 1.0);"
                buffer("computed", output)
            }
            rectangle(0.0, 0.0, 200.0, 100.0)
        }, prepare = {}) { color ->
            assertColor(red, color(100, 50))
        }
    }

    @Test
    fun computesAnImage() = frame({
        // not sRGB, which shaders can not write as an image
        val image = colorBuffer(16, 8, type = ColorType.UINT8)
        val shader = ComputeShader.fromCode(
            """
            #version 450
            layout(local_size_x = 8, local_size_y = 8) in;
            layout(rgba8) uniform writeonly image2D target;
            uniform vec4 left;
            void main() {
                ivec2 p = ivec2(gl_GlobalInvocationID.xy);
                imageStore(target, p, p.x < 8 ? left : vec4(0.0, 1.0, 0.0, 1.0));
            }
            """.trimIndent(), "halves"
        )
        shader.uniform("left", Vector4(1.0, 0.0, 0.0, 1.0))
        shader.image("target", 0, image.imageBinding(0, ImageAccess.WRITE))
        shader.execute(2, 1)
        clear(clear)
        image.filter(MinifyingFilter.NEAREST, MagnifyingFilter.NEAREST)
        image(image, 0.0, 0.0, 200.0, 100.0)
    }) { color ->
        assertColor(red, color(50, 50))
        assertColor(green, color(150, 50))
    }

    @Test
    fun computesASideOfACubemap() = frame({
        val cube = cubemap(8, type = ColorType.UINT8)
        for (side in CubemapSide.entries) cube.write(side, MPPBuffer.allocate(8 * 8 * 4), ColorFormat.RGBa, ColorType.UINT8, 0, 0, 8, 8, 0)
        val shader = ComputeShader.fromCode(
            """
            #version 450
            layout(local_size_x = 8, local_size_y = 8) in;
            layout(rgba8) uniform writeonly image2D target;
            void main() {
                imageStore(target, ivec2(gl_GlobalInvocationID.xy), vec4(0.0, 1.0, 0.0, 1.0));
            }
            """.trimIndent(), "side"
        )
        shader.image("target", 0, CubemapLayerImageBinding(cube, CubemapSide.POSITIVE_Y, 0, ImageAccess.WRITE))
        shader.execute(1, 1)
        clear(clear)
        stroke = null
        // the side that was computed on the left, another side on the right
        shadeStyle = shadeStyle {
            fragmentTransform = "x_fill = vec4(texture(p_cube, c_boundsPosition.x < 0.5 ? vec3(0.0, 1.0, 0.0) : vec3(1.0, 0.0, 0.0)).rgb, 1.0);"
            parameter("cube", cube)
        }
        rectangle(0.0, 0.0, 200.0, 100.0)
    }) { color ->
        assertColor(green, color(50, 50))
        assertColor(clear, color(150, 50))
    }

    @Test
    fun readsAVertexBufferInAShadeStyleAsItWasWhenTheDrawWasRecorded() = frame({
        clear(clear)
        stroke = null
        val points = vertexBuffer(vertexFormat(BufferAlignment.STD430) { position(3); textureCoordinate(2) }, 1)
        fun point(x: Double) = points.put {
            write(Vector3(x, 0.0, 0.0)); write(0.0f); write(Vector2.ZERO); write(0.0f); write(0.0f)
        }
        val style = shadeStyle {
            fragmentTransform = "x_fill = vec4(b_points.vertex[0].position.x, 0.0, 1.0 - b_points.vertex[0].position.x, 1.0);"
            buffer("points", points)
        }
        // two rectangles in one frame, with the vertex written again in between
        point(1.0)
        shadeStyle = style
        rectangle(0.0, 0.0, 100.0, 100.0)
        point(0.0)
        rectangle(100.0, 0.0, 100.0, 100.0)
    }) { color ->
        assertColor(red, color(50, 50))
        assertColor(blue, color(150, 50))
    }

    @Test
    fun computesAllSidesOfACubemapAndOfAnArrayOfCubemaps() = frame({
        val cube = cubemap(4, type = ColorType.UINT8)
        val cubes = Driver.instance.createArrayCubemap(4, 2, ColorFormat.RGBa, ColorType.UINT8, 1, Session.active)
                as ArrayCubemapWebGPU
        // the side +x red and the side +y green, and in the second cubemap of the array +x blue; the size of the
        // image of a cubemap is that of a side
        val shader = ComputeShader.fromCode(
            """
            #version 450
            layout(local_size_x = 4, local_size_y = 4, local_size_z = 6) in;
            layout(rgba8) uniform writeonly imageCube cube;
            layout(rgba8) uniform writeonly imageCubeArray cubes;
            void main() {
                ivec3 p = ivec3(gl_GlobalInvocationID);
                ivec2 size = imageSize(cube);
                vec4 color = size != ivec2(4) ? vec4(1.0) : p.z == 0 ? vec4(1.0, 0.0, 0.0, 1.0) : p.z == 2 ? vec4(0.0, 1.0, 0.0, 1.0) : vec4(0.0, 0.0, 0.0, 1.0);
                imageStore(cube, p, color);
                imageStore(cubes, p, color);
                imageStore(cubes, ivec3(p.xy, p.z + 6), p.z == 0 ? vec4(0.0, 0.0, 1.0, 1.0) : color);
            }
            """.trimIndent(), "cubes"
        )
        shader.image("cube", 0, cube.imageBinding(0, ImageAccess.WRITE))
        shader.image("cubes", 1, cubes.imageBinding(0, ImageAccess.WRITE))
        shader.execute(1, 1, 1)
        clear(clear)
        stroke = null
        // four columns: +x and +y of the cubemap, +x of the first and of the second cubemap of the array
        shadeStyle = shadeStyle {
            fragmentTransform = """
                float column = floor(c_boundsPosition.x * 4.0);
                x_fill = column == 0.0 ? texture(p_cube, vec3(1.0, 0.0, 0.0))
                    : column == 1.0 ? texture(p_cube, vec3(0.0, 1.0, 0.0))
                    : texture(p_cubes, vec4(1.0, 0.0, 0.0, column - 2.0));
            """.trimIndent()
            parameter("cube", cube)
            parameter("cubes", cubes)
        }
        rectangle(0.0, 0.0, 200.0, 100.0)
    }) { color ->
        assertColor(red, color(25, 50))
        assertColor(green, color(75, 50))
        assertColor(red, color(125, 50))
        assertColor(blue, color(175, 50))
    }

    @Test
    fun refusesAnImageOfOneLayerOfAVolumeTexture() = frame({
        val volume = Driver.instance.createVolumeTexture(4, 4, 2, ColorFormat.RGBa, ColorType.UINT8, 1, Session.active)
        val shader = ComputeShader.fromCode(
            """
            #version 450
            layout(local_size_x = 4, local_size_y = 4) in;
            layout(rgba8) uniform writeonly image2D slice;
            void main() {
                imageStore(slice, ivec2(gl_GlobalInvocationID.xy), vec4(1.0));
            }
            """.trimIndent(), "slice"
        )
        val failure = runCatching {
            shader.image("slice", 0, VolumeTextureLayerImageBinding(volume, 1, 0, ImageAccess.WRITE))
        }.exceptionOrNull()
        assertTrue(failure?.message?.contains("image3D") == true, "${failure?.message}")
        clear(clear)
    }) { color ->
        assertColor(clear, color(50, 50))
    }

    @Test
    fun computesTheLayersOfAnArrayTextureAndOfAVolumeTexture() = frame({
        // every layer gets a color of its own: red, green
        val layers = arrayTexture(4, 4, 2, type = ColorType.UINT8)
        val volume = Driver.instance.createVolumeTexture(4, 4, 2, ColorFormat.RGBa, ColorType.UINT8, 1, Session.active)
                as VolumeTextureWebGPU
        val shader = ComputeShader.fromCode(
            """
            #version 450
            layout(local_size_x = 4, local_size_y = 4, local_size_z = 2) in;
            layout(rgba8) uniform writeonly image2DArray layers;
            layout(rgba8) uniform writeonly image3D volume;
            void main() {
                ivec3 p = ivec3(gl_GlobalInvocationID);
                vec4 color = p.z == 0 ? vec4(1.0, 0.0, 0.0, 1.0) : vec4(0.0, 1.0, 0.0, 1.0);
                imageStore(layers, p, color);
                imageStore(volume, p, color.grba);
            }
            """.trimIndent(), "layers"
        )
        shader.image("layers", 0, ArrayTextureImageBinding(layers, 0, ImageAccess.WRITE))
        shader.image("volume", 1, VolumeTextureImageBinding(volume, 0, ImageAccess.WRITE))
        shader.execute(1, 1, 1)
        clear(clear)
        stroke = null
        volume.filter(MinifyingFilter.NEAREST, MagnifyingFilter.NEAREST)
        // the layers of the array texture on the left half, those of the volume texture on the right half
        shadeStyle = shadeStyle {
            fragmentTransform = """
                float layer = fract(c_boundsPosition.x * 2.0) < 0.5 ? 0.0 : 1.0;
                x_fill = c_boundsPosition.x < 0.5
                    ? texture(p_layers, vec3(0.5, 0.5, layer))
                    : texture(p_volume, vec3(0.5, 0.5, layer * 0.5 + 0.25));
            """.trimIndent()
            parameter("layers", layers)
            parameter("volume", volume)
        }
        rectangle(0.0, 0.0, 200.0, 100.0)
    }) { color ->
        assertColor(red, color(25, 50))
        assertColor(green, color(75, 50))
        // the volume texture got the colors with red and green swapped
        assertColor(green, color(125, 50))
        assertColor(red, color(175, 50))
    }

    @Test
    fun drawsPointsOfOnePixel() = frame({
        clear(clear)
        // two points far apart, each inside a pixel: also on a canvas with twice the pixels
        val points = vertexBuffer(vertexFormat { position(3) }, 2)
        points.put { write(Vector3(50.75, 50.75, 0.0)); write(Vector3(150.75, 20.75, 0.0)) }
        fill = red
        vertexBuffer(points, DrawPrimitive.POINTS)
    }) { color ->
        // on a canvas with more pixels than the drawer has a point covers a part of a pixel of the drawer: what is
        // around it stays as it was cleared
        assertColor(red, color(50, 50))
        assertColor(red, color(150, 20))
        assertColor(clear, color(53, 50))
        assertColor(clear, color(50, 53))
        assertColor(clear, color(100, 50))
    }

    @Test
    fun drawsWithAnIndexBufferOf16BitIndices() = frame({
        clear(clear)
        stroke = null
        val corners = vertexBuffer(vertexFormat { position(3) }, 4)
        corners.put {
            for ((dx, dy) in listOf(0 to 0, 0 to 20, 20 to 0, 20 to 20)) write(Vector3(10.0 + dx, 10.0 + dy, 0.0))
        }
        val indices = indexBuffer(6, IndexType.INT16)
        (indices as IndexBufferWebGPU).write(intArrayOf(0, 1, 2, 2, 1, 3), 6)
        fill = red
        vertexBuffer(indices, listOf(corners), DrawPrimitive.TRIANGLES)
    }) { color ->
        assertColor(red, color(20, 20))
        assertColor(red, color(27, 27))
        assertColor(clear, color(50, 20))
    }

    @Test
    fun executesComputeStyles() = runTest {
        runFrame({ clear(clear) }, prepare = {
            fun ints(count: Int) = shaderStorageBuffer(shaderStorageFormat {
                primitive("values", BufferPrimitiveType.INT32, count)
            }) as ShaderStorageBufferWebGPU

            // nothing waits in between, each dispatch reads what the one before wrote
            val buffer = ints(64)
            buffer.write(IntArray(64))
            val increment = computeStyle {
                computeTransform = "uint i = gl_GlobalInvocationID.x; b_values.values[i] = b_values.values[i] * 2 + p_add;"
                buffer("values", buffer)
                parameter("add", 1)
            }
            repeat(5) { increment.execute(64, 1, 1) }
            val values = IntArray(64)
            buffer.readSuspend(values)
            assertEquals(List(64) { 31 }, values.toList())

            // buffers that are swapped between runs are bound
            val a = ints(4)
            val b = ints(4)
            a.write(intArrayOf(1, 2, 3, 4))
            b.write(IntArray(4))
            val style = computeStyle {
                computeTransform = "uint i = gl_GlobalInvocationID.x; b_target.values[i] = b_source.values[i] + 1;"
                buffer("source", a)
                buffer("target", b)
            }
            style.execute(4, 1, 1)
            val four = IntArray(4)
            b.readSuspend(four)
            assertEquals(listOf(2, 3, 4, 5), four.toList())
            style.buffer("source", b)
            style.buffer("target", a)
            style.execute(4, 1, 1)
            a.readSuspend(four)
            assertEquals(listOf(3, 4, 5, 6), four.toList())
        }) { }
    }

    @Test
    fun writesAShaderStorageBufferWithAWriter() = runTest {
        runFrame({ clear(clear) }, prepare = {
            // a float after a vec3 shares its 16 bytes, an array of structs is padded to the alignment of the struct
            val storage = shaderStorageBuffer(shaderStorageFormat {
                primitive("time", BufferPrimitiveType.FLOAT32)
                struct("Particle", "particles", 2) {
                    primitive("position", BufferPrimitiveType.VECTOR3_FLOAT32)
                    primitive("age", BufferPrimitiveType.FLOAT32)
                    primitive("id", BufferPrimitiveType.INT32)
                }
            }) as ShaderStorageBufferWebGPU
            storage.put {
                write(0.5f)
                write(Vector3(1.0, 2.0, 3.0)); write(4.0f); write(7)
                write(Vector3(5.0, 6.0, 7.0)); write(8.0f); write(9)
            }
            assertEquals(80, storage.format.size)
            val floats = FloatArray(20)
            storage.readSuspend(floats)
            // time at 0, the first particle at 16: position, age at 28, id at 32; the second particle at 48
            assertEquals(0.5f, floats[0])
            assertEquals(listOf(1f, 2f, 3f, 4f), floats.slice(4..7))
            assertEquals(listOf(5f, 6f, 7f, 8f), floats.slice(12..15))
            val ints = IntArray(20)
            storage.readSuspend(ints)
            assertEquals(7, ints[8])
            assertEquals(9, ints[16])
        }) { }
    }

    @Test
    fun computesTheVerticesOfAVertexBuffer() = frame({
        clear(clear)
        // a triangle that covers nothing: its vertices are zero until a compute shader moves them. The format is
        // padded to the std430 layout that shaders see a buffer in.
        val vertices = vertexBuffer(vertexFormat(BufferAlignment.STD430) { position(3); textureCoordinate(2) }, 3)
        val style = computeStyle {
            computeTransform = """
                uint i = gl_GlobalInvocationID.x;
                vec2 corners[3] = vec2[3](vec2(0.0, 0.0), vec2(200.0, 0.0), vec2(0.0, 100.0));
                b_vertices.vertex[i].position = vec3(corners[i], 0.0);
            """.trimIndent()
            buffer("vertices", vertices)
        }
        style.execute(3, 1, 1)
        fill = red
        vertexBuffer(vertices, DrawPrimitive.TRIANGLES)
    }) { color ->
        // the triangle covers the top-left half of the canvas
        assertColor(red, color(20, 20))
        assertColor(red, color(150, 10))
        assertColor(clear, color(190, 90))
    }

    @Test
    fun computesVerticesThatWereWrittenAfterADraw() = frame({
        clear(clear)
        val vertices = vertexBuffer(vertexFormat(BufferAlignment.STD430) { position(3); textureCoordinate(2) }, 3)
        fun triangle(y: Double) = vertices.put {
            for ((px, py) in listOf(0.0 to y, 50.0 to y, 0.0 to y + 50.0)) {
                write(Vector3(px, py, 0.0)); write(0.0f); write(Vector2.ZERO); write(0.0f); write(0.0f)
            }
        }
        // a triangle in the lower left, drawn
        triangle(50.0)
        fill = red
        vertexBuffer(vertices, DrawPrimitive.TRIANGLES)
        // one in the upper left that is written while the draw of the first one is recorded, and moved to the right
        // by a compute shader before it is drawn: the shader has to see the vertices that were written last
        triangle(0.0)
        val style = computeStyle {
            computeTransform = "b_vertices.vertex[gl_GlobalInvocationID.x].position.x += 100.0;"
            buffer("vertices", vertices)
        }
        style.execute(3, 1, 1)
        fill = green
        vertexBuffer(vertices, DrawPrimitive.TRIANGLES)
    }) { color ->
        assertColor(red, color(10, 60))
        assertColor(green, color(110, 10))
        assertColor(clear, color(10, 10))
        assertColor(clear, color(110, 60))
    }

    @Test
    fun endsWhatASessionMade() = runTest {
        runFrame({ clear(clear) }, prepare = {
            val driver = Driver.instance
            val session = Session.active.fork()
            driver.createColorBuffer(4, 4, 1.0, ColorFormat.RGBa, ColorType.UINT8, BufferMultisample.Disabled, 1, session)
            driver.createDepthBuffer(4, 4, DepthFormat.DEPTH24_STENCIL8, BufferMultisample.Disabled, session)
            driver.createRenderTarget(4, 4, 1.0, BufferMultisample.Disabled, session)
            driver.createDynamicVertexBuffer(vertexFormat { position(3) }, 3, session)
            driver.createCubemap(4, ColorFormat.RGBa, ColorType.UINT8, 1, session)
            driver.createArrayTexture(4, 4, 2, ColorFormat.RGBa, ColorType.UINT8, 1, session)
            assertEquals(
                listOf(1, 1, 1, 1, 1, 1),
                listOf(
                    session.colorBuffers.size, session.depthBuffers.size, session.renderTargets.size,
                    session.vertexBuffers.size, session.cubemaps.size, session.arrayTextures.size
                )
            )
            // the end of the session destroys them, which takes them out of it
            Session.endActive()
            assertEquals(
                listOf(0, 0, 0, 0, 0, 0),
                listOf(
                    session.colorBuffers.size, session.depthBuffers.size, session.renderTargets.size,
                    session.vertexBuffers.size, session.cubemaps.size, session.arrayTextures.size
                )
            )
        }) { }
    }

    @Test
    fun readsWhatWasComputed() = runTest {
        runFrame({ clear(clear) }, prepare = {
            val format = shaderStorageFormat { primitive("values", BufferPrimitiveType.FLOAT32, 8) }
            val buffer = shaderStorageBuffer(format) as ShaderStorageBufferWebGPU
            buffer.write(FloatArray(8) { it.toFloat() })
            val shader = ComputeShader.fromCode(
                """
                #version 450
                layout(local_size_x = 4) in;
                uniform int add;
                layout(std430, binding = 0) buffer B_values { float values[8]; } b_values;
                void main() {
                    b_values.values[gl_GlobalInvocationID.x] += float(add) + float(gl_GlobalInvocationID.x);
                }
                """.trimIndent(), "add"
            )
            shader.uniform("add", 10)
            shader.buffer("b_values", buffer)
            // twice, each over the 8 values in 2 groups of 4
            shader.execute(2)
            shader.uniform("add", 100)
            shader.execute(2)
            val values = FloatArray(8)
            buffer.readSuspend(values)
            assertEquals(List(8) { it * 3f + 110f }, values.toList())
        }) { }
    }

    @Test
    fun drawsInstancesWithMatrixAndIntegerAttributes() = frame({
        clear(clear)
        // a square of 10 by 10 that every instance moves with a matrix of its own, and colors by its index
        val square = vertexBuffer(vertexFormat { position(3) }, 6)
        square.put {
            for ((x, y) in listOf(0 to 0, 0 to 10, 10 to 0, 10 to 0, 0 to 10, 10 to 10)) {
                write(Vector3(x.toDouble(), y.toDouble(), 0.0))
            }
        }
        val instances = vertexBuffer(vertexFormat {
            attribute("transform", VertexElementType.MATRIX44_FLOAT32)
            attribute("index", VertexElementType.INT32)
        }, 2)
        instances.put {
            write(Matrix44.translate(20.0, 30.0, 0.0)); write(0)
            write(Matrix44.translate(120.0, 60.0, 0.0)); write(1)
        }
        shadeStyle = shadeStyle {
            vertexTransform = "x_modelMatrix = x_modelMatrix * i_transform;"
            fragmentTransform = "x_fill = vi_index == 1 ? vec4(0.0, 1.0, 0.0, 1.0) : vec4(1.0, 0.0, 0.0, 1.0);"
        }
        vertexBufferInstances(listOf(square), listOf(instances), DrawPrimitive.TRIANGLES, 2)
    }) { color ->
        assertColor(red, color(25, 35))
        assertColor(green, color(125, 65))
        assertColor(clear, color(5, 5))
        assertColor(clear, color(35, 35))
        assertColor(clear, color(125, 35))
    }

    @Test
    fun reportsWhatWebGPURejects() = runTest {
        runFrame({ clear(clear) }, prepare = {
            val driver = Driver.instance as DriverWebGPU
            // out of the scope that catches errors in these tests
            assertNull(driver.device.popErrorScope().getOrThrow()?.message)
            // a buffer can not be mapped for reading and for writing
            driver.device.createBuffer(BufferDescriptor(8uL, GPUBufferUsage.MapRead or GPUBufferUsage.MapWrite))
            // the error arrives a moment later
            driver.device.queue.onSubmittedWorkDone().getOrThrow()
            driver.enableErrorChecking()
            val failure = runCatching { driver.submit() }.exceptionOrNull()
            assertEquals(true, failure?.message?.contains("WebGPU rejected") == true, "the failure was $failure")
            // and is reported once
            driver.submit()
            driver.device.pushErrorScope(GPUErrorFilter.Validation)
        }) { }
    }

    @Test
    fun buildsRenderTargetsWithDepthFirstOrDepthOnly() = frame({
        // the depth buffer is cleared when it is attached, before there is a color buffer
        val depthFirst = renderTarget(20, 10) {
            depthBuffer()
            colorBuffer()
        }
        val depthOnly = renderTarget(20, 10) {
            depthBuffer()
        }
        isolatedWithTarget(depthOnly) {
            ortho(depthOnly)
            stroke = null
            depthWrite = true
            depthTestPass = DepthTestPass.LESS_OR_EQUAL
            rectangle(0.0, 0.0, 10.0, 10.0)
        }
        isolatedWithTarget(depthFirst) {
            ortho(depthFirst)
            clear(blue)
        }
        clear(clear)
        image(depthFirst.colorBuffer(0), 0.0, 0.0, 200.0, 100.0)
    }) { color ->
        assertColor(blue, color(100, 50))
    }

    @Test
    fun drawsOnATargetWithMoreAttachmentsThanTheShaderHasOutputs() = frame({
        val target = renderTarget(20, 10) {
            colorBuffer("color")
            colorBuffer("normals", type = ColorType.FLOAT16)
            depthBuffer()
        }
        target.clearColor(1, ColorRGBa(0.0, 1.0, 0.0, 1.0))
        isolatedWithTarget(target) {
            ortho(target)
            stroke = null
            fill = red
            // the default shader of the drawer has one output
            rectangle(0.0, 0.0, 20.0, 10.0)
        }
        clear(clear)
        image(target.colorBuffer(0), 0.0, 0.0, 100.0, 100.0)
        image(target.colorBuffer(1), 100.0, 0.0, 100.0, 100.0)
    }) { color ->
        assertColor(red, color(50, 50))
        // the second attachment is left as it was
        assertColor(green, color(150, 50))
    }

    @Test
    fun drawsLineLoopsAndInstancesFromAnOffset() = frame({
        clear(clear)
        // a line loop, which is drawn as a line strip with indices
        val loop = vertexBuffer(vertexFormat { position(3) }, 4)
        loop.put {
            // through the middle of pixels, also of those of a canvas with twice the pixels: a line along the edge
            // of a pixel lights the pixel on either side when the canvas is not multisampled
            for ((x, y) in listOf(20 to 20, 80 to 20, 80 to 80, 20 to 80)) write(Vector3(x + 0.75, y + 0.75, 0.0))
        }
        fill = ColorRGBa.WHITE
        vertexBuffer(loop, DrawPrimitive.LINE_LOOP)

        // the second and third of three instances: the index of an instance in the shader starts at 0, as in OpenGL
        val bar = vertexBuffer(vertexFormat { position(3) }, 6)
        bar.put {
            for ((x, y) in listOf(0.0 to -1.0, 0.0 to 1.0, 0.1 to -1.0, 0.1 to -1.0, 0.0 to 1.0, 0.1 to 1.0)) {
                write(Vector3(x, y, 0.0))
            }
        }
        val instances = vertexBuffer(vertexFormat { attribute("offset", VertexElementType.VECTOR3_FLOAT32) }, 3)
        instances.put {
            write(Vector3(0.1, 0.0, 0.0)); write(Vector3(0.3, 0.0, 0.0)); write(Vector3(0.5, 0.0, 0.0))
        }
        val shader = Shader.createFromCode(
            vsCode = Driver.instance.shaderConfiguration(ShaderType.VERTEX) + "\n" + """
                in vec3 a_position;
                in vec3 i_offset;
                flat out int v_instance;
                void main() {
                    v_instance = gl_InstanceID;
                    gl_Position = vec4(a_position + i_offset, 1.0);
                }
            """.trimIndent(),
            fsCode = Driver.instance.shaderConfiguration(ShaderType.FRAGMENT) + "\n" + """
                flat in int v_instance;
                out vec4 o_color;
                void main() {
                    o_color = v_instance == 0 ? vec4(1.0, 0.0, 0.0, 1.0) : vec4(0.0, 1.0, 0.0, 1.0);
                }
            """.trimIndent(),
            name = "instances"
        )
        Driver.instance.setState(drawStyle)
        Driver.instance.drawInstances(shader, listOf(bar), listOf(instances), DrawPrimitive.TRIANGLES, 0, 6, 1, 2)
    }) { color ->
        // the closing edge of the loop, from the last vertex back to the first
        assertEquals(true, color(20, 50).r > 0.3, "the closing edge of the line loop")
        assertEquals(true, color(50, 20).r > 0.3, "the first edge of the line loop")
        assertColor(clear, color(50, 50))
        // the first instance, at 110 to 120, is not drawn, the second is the first of the draw
        assertColor(clear, color(115, 50))
        assertColor(red, color(135, 50))
        assertColor(green, color(155, 50))
    }

    @Test
    fun drawsIndicesFromAnOffsetInIndices() = frame({
        clear(clear)
        // two bars, the second is drawn: its indices start at the fourth index
        val bars = vertexBuffer(vertexFormat { position(3) }, 6)
        bars.put {
            for ((x, y) in listOf(10 to 0, 30 to 0, 10 to 100, 110 to 0, 130 to 0, 110 to 100)) {
                write(Vector3(x.toDouble(), y.toDouble(), 0.0))
            }
        }
        val indices = indexBuffer(6, IndexType.INT32)
        (indices as IndexBufferWebGPU).write(IntArray(6) { it }, 6)
        fill = red
        vertexBuffer(indices, listOf(bars), DrawPrimitive.TRIANGLES, 3, 3)
    }) { color ->
        assertColor(clear, color(13, 10))
        assertColor(red, color(113, 10))
    }

    @Test
    fun drawsLinesThatAreNotSmoothOnAMultisampledTarget() = frame({
        // the shader of these lines reads the position of each sample, which WGSL does not have
        val target = renderTarget(200, 100, multisample = BufferMultisample.SampleCount(4)) {
            colorBuffer()
            depthBuffer()
        }
        val resolved = colorBuffer(200, 100)
        isolatedWithTarget(target) {
            ortho(target)
            clear(clear)
            drawStyle.smooth = false
            stroke = red
            strokeWeight = 10.0
            lineSegment(20.0, 50.0, 180.0, 50.0)
        }
        target.colorBuffer(0).copyTo(resolved)
        clear(clear)
        image(resolved)
    }) { color ->
        assertColor(red, color(100, 50))
        assertColor(clear, color(100, 20))
    }

    @Test
    fun keepsDepthWhenTheColorOfTheCanvasIsCleared() = frame({
        clear(clear)
        stroke = null
        depthWrite = true
        depthTestPass = DepthTestPass.LESS_OR_EQUAL
        isolated {
            translate(0.0, 0.0, -0.2)
            fill = red
            rectangle(0.0, 0.0, 100.0, 100.0)
        }
        // the color only: what is drawn behind the red rectangle afterwards stays hidden where it was
        RenderTarget.active.clearColor(0, blue)
        isolated {
            translate(0.0, 0.0, -0.6)
            fill = green
            rectangle(0.0, 0.0, 200.0, 100.0)
        }
    }) { color ->
        assertColor(blue, color(50, 50))
        assertColor(green, color(150, 50))
    }

    @Test
    fun sizesShaderStorageBuffersForTheLayoutOfShaders() = runTest {
        runFrame({ clear(clear) }, prepare = {
            // the elements of an array of vec3 are 16 bytes apart in a shader
            val storage = shaderStorageBuffer(shaderStorageFormat {
                primitive("positions", BufferPrimitiveType.VECTOR3_FLOAT32, 4)
            }) as ShaderStorageBufferWebGPU
            assertEquals(64, storage.size)
            storage.put { repeat(4) { write(Vector3(it + 1.0, 0.0, 0.0)) } }
            val floats = FloatArray(16)
            storage.readSuspend(floats)
            assertEquals(listOf(1f, 2f, 3f, 4f), listOf(floats[0], floats[4], floats[8], floats[12]))
        }) { }
    }

    @Test
    fun convertsTheDepthRange() = runTest {
        // in front of z 0, where the depth of clip space is negative: -0.5 of -1 to 1
        val draw: Drawer.(DepthRange) -> Unit = { range ->
            clear(clear)
            stroke = null
            fill = red
            drawStyle.depthRange = range
            translate(0.0, 0.0, 0.5)
            rectangle(0.0, 0.0, 200.0, 100.0)
        }
        runFrame({ draw(DepthRange.MINUS_ONE_TO_ONE) }) { color -> assertColor(red, color(100, 50)) }
        // with a depth from 0 to 1 that is in front of the near plane
        runFrame({ draw(DepthRange.ZERO_TO_ONE) }) { color -> assertColor(clear, color(100, 50)) }
    }

    @Test
    fun cullsTheSameFacesOnTheCanvasAndOnARenderTarget() = runTest {
        val shown = mutableMapOf<String, Boolean>()
        for (cull in listOf(CullTestPass.FRONT, CullTestPass.BACK)) {
            runFrame({
                clear(clear)
                stroke = null
                fill = red
                cullTestPass = cull
                rectangle(0.0, 0.0, 200.0, 100.0)
            }) { color -> shown["canvas $cull"] = color(100, 50).r > 0.5 }
            runFrame({
                val target = renderTarget(200, 100) {
                    colorBuffer()
                }
                isolatedWithTarget(target) {
                    ortho(target)
                    clear(clear)
                    stroke = null
                    fill = red
                    cullTestPass = cull
                    rectangle(0.0, 0.0, 200.0, 100.0)
                }
                clear(clear)
                image(target.colorBuffer(0))
            }) { color -> shown["target $cull"] = color(100, 50).r > 0.5 }
        }
        // one side of the rectangle is shown, and it is the same side on both
        assertEquals(shown["canvas FRONT"], shown["target FRONT"], shown.toString())
        assertEquals(shown["canvas BACK"], shown["target BACK"], shown.toString())
        assertEquals(true, shown["canvas FRONT"] != shown["canvas BACK"], shown.toString())
    }

    @Test
    fun clipsToARectangle() = frame({
        clear(clear)
        stroke = null
        fill = red
        drawStyle.clip = Rectangle(50.0, 25.0, 100.0, 50.0)
        rectangle(0.0, 0.0, 200.0, 100.0)
    }) { color ->
        assertColor(red, color(51, 26))
        assertColor(red, color(148, 73))
        assertColor(clear, color(48, 26))
        assertColor(clear, color(51, 23))
        assertColor(clear, color(151, 73))
        assertColor(clear, color(148, 76))
    }
}
