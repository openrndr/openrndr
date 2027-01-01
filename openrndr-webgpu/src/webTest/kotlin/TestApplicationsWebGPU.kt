import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import org.openrndr.Configuration
import org.openrndr.ProgramImplementation
import org.openrndr.color.ColorRGBa
import org.openrndr.draw.ColorBuffer
import org.openrndr.draw.ProgramRenderTarget
import org.openrndr.draw.RenderTarget
import org.openrndr.draw.Session
import org.openrndr.draw.colorBuffer
import js.buffer.ArrayBufferView
import js.buffer.ArrayBufferLike
import org.openrndr.utils.buffer.MPPBuffer
import org.openrndr.math.Vector3
import org.openrndr.draw.vertexFormat
import org.openrndr.draw.vertexBuffer
import org.openrndr.draw.ColorType
import org.openrndr.draw.DrawPrimitive
import org.openrndr.draw.drawPipeline
import org.openrndr.draw.shadeStyle
import org.openrndr.draw.DrawPipeline
import org.openrndr.internal.Driver
import org.openrndr.internal.shareGroupID
import org.openrndr.internal.releaseShareGroup
import org.openrndr.draw.colorBufferPool
import kotlinx.coroutines.yield
import org.openrndr.launch
import org.openrndr.draw.isolatedWithTarget
import org.openrndr.draw.renderTarget
import org.graphiks.webgpu.GPUErrorFilter
import org.openrndr.webgpu.ApplicationWebGPU
import org.openrndr.webgpu.SurfaceWebGPU
import web.dom.ElementId
import web.dom.document
import web.html.HTMLCanvasElement
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Several WebGPU applications on one page, each with a canvas of its own.
 */
class TestApplicationsWebGPU {
    @BeforeTest
    fun canvas() = useOffscreenCanvasWhereNeeded()

    private fun createCanvas(id: String): HTMLCanvasElement {
        document.getElementById(ElementId(id))?.remove()
        val canvas = document.createElement("canvas") as HTMLCanvasElement
        canvas.id = ElementId(id)
        canvas.setAttribute("style", "width: 100px; height: 60px")
        document.body.appendChild(canvas)
        return canvas
    }

    @Test
    fun drawsOnlyTheCanvasesThatAreInView() = runTest {
        val frames = IntArray(3)
        val minimized = IntArray(3)
        // the second and third canvas are far below what is seen, the third one is drawn anyway
        val applications = List(3) { index ->
            val canvas = createCanvas("openrndr-canvas-$index")
            if (index > 0) canvas.setAttribute("style", "position: absolute; top: 20000px; width: 100px; height: 60px")
            val program = ProgramImplementation()
            program.extend { frames[index]++ }
            ApplicationWebGPU(program, Configuration().apply {
                canvasId = "openrndr-canvas-$index"
                drawOutOfView = index == 2
            })
        }
        try {
            for ((index, application) in applications.withIndex()) {
                application.setup()
                application.program.window.minimized.listen { minimized[index]++ }
            }
            // the browser says which canvases are in view a moment after it is asked
            repeat(5) { nextFrame() }
            applications.forEach { it.loop() }
            val before = frames.copyOf()
            repeat(5) { nextFrame() }
            assertTrue(frames[0] > before[0], "the canvas in view is drawn")
            assertEquals(before[1], frames[1], "the canvas out of view is not drawn")
            assertTrue(frames[2] > before[2], "the canvas out of view that asks for it is drawn")
            assertEquals(listOf(0, 1, 0), minimized.toList())
            Session.root.end()
        } finally {
            applications.forEach { it.close() }
            closeDriver()
        }
    }

    @Test
    fun destroysWhatAProgramMadeWhenItsApplicationIsClosed() = runTest {
        val made = arrayOfNulls<ColorBuffer>(2)
        val frames = IntArray(2)
        val applications = List(2) { index ->
            createCanvas("openrndr-canvas-$index")
            val program = ProgramImplementation()
            program.extend {
                if (made[index] == null) made[index] = colorBuffer(8, 8)
                frames[index]++
                program.drawer.clear(if (index == 0) ColorRGBa.RED else ColorRGBa.GREEN)
                program.drawer.fill = ColorRGBa.WHITE
                program.drawer.circle(20.0, 20.0, 5.0)
                // text, of which the images of the font are of the application too
                program.drawer.text("text", 10.0, 50.0)
            }
            ApplicationWebGPU(program, Configuration().apply { canvasId = "openrndr-canvas-$index" })
        }
        try {
            applications.forEach { it.setup() }
            val driver = applications[0].driver!!
            applications.forEach { it.loop() }
            repeat(3) { nextFrame() }
            assertTrue(frames.all { it > 0 })
            // what each program and its drawer made is in the session of its application
            val sessions = applications.map { it.session!! }
            assertTrue(sessions[0] !== sessions[1])
            for (index in 0..1) {
                assertTrue(made[index] in sessions[index].colorBuffers, "the color buffer of program $index")
                assertTrue(sessions[index].vertexBuffers.isNotEmpty() && sessions[index].shaders.isNotEmpty())
            }

            // closing the second application destroys what it made, the first one draws on, text included
            applications[1].close()
            assertEquals(
                listOf(0, 0, 0),
                listOf(sessions[1].colorBuffers.size, sessions[1].vertexBuffers.size, sessions[1].shaders.size)
            )
            assertTrue(made[0] in sessions[0].colorBuffers)
            driver.device.pushErrorScope(GPUErrorFilter.Validation)
            val before = frames[0]
            repeat(3) { nextFrame() }
            assertTrue(frames[0] > before)
            assertEquals(null, driver.device.popErrorScope().getOrThrow()?.message)
            assertEquals(emptyList(), driver.surface.errors.take())
            assertFalse(driver.closed)

            // the other way around: the application that drew text first is closed, from a listener of its own
            // program in the middle of its frame, and a new one that came after it draws on
            createCanvas("openrndr-canvas-2")
            val program = ProgramImplementation()
            var third = 0
            program.extend {
                third++
                program.drawer.clear(ColorRGBa.BLUE)
                program.drawer.text("text", 10.0, 50.0)
            }
            val lateApplication = ApplicationWebGPU(program, Configuration().apply { canvasId = "openrndr-canvas-2" })
            lateApplication.setup()
            lateApplication.loop()
            repeat(3) { nextFrame() }
            // what openrndr keeps per canvas without a session is dropped with the canvas: its pool of color buffers
            val pool = applications[0].turn { colorBufferPool() }
            assertSame(pool, applications[0].turn { colorBufferPool() })
            releaseShareGroup(applications[0].turn { Driver.instance.shareGroupID })
            assertTrue(pool !== applications[0].turn { colorBufferPool() })

            // a coroutine of the program that waits, and one that is delayed: both are cancelled when the application
            // is closed, and end
            var ended = 0
            val waiting = applications[0].program.launch {
                try {
                    while (true) yield()
                } finally {
                    ended++
                }
            }
            val delayed = applications[0].program.launch {
                try {
                    delay(3_600_000)
                } finally {
                    ended++
                }
            }
            repeat(2) { nextFrame() }
            val firstFrames = frames[0]
            // closed by a coroutine of its own program; a coroutine that is queued behind it does not run anymore
            var ranAfterClose = false
            applications[0].program.launch { applications[0].close() }
            val late = applications[0].program.launch { ranAfterClose = true }
            driver.device.pushErrorScope(GPUErrorFilter.Validation)
            val thirdBefore = third
            repeat(4) { nextFrame() }
            // the closed program was not drawn again, not in the frame in which it was closed either
            assertEquals(firstFrames, frames[0])
            assertFalse(ranAfterClose)
            assertEquals(2, ended, "the coroutines of the closed program ended")
            assertTrue(waiting.isCancelled && waiting.isCompleted && delayed.isCompleted && late.isCompleted)
            // one that is launched after the close ends at once as well
            assertTrue(applications[0].program.launch { ranAfterClose = true }.isCompleted)
            assertFalse(ranAfterClose)
            assertTrue(third > thirdBefore)
            assertEquals(null, driver.device.popErrorScope().getOrThrow()?.message)
            assertEquals(emptyList(), driver.surface.errors.take())
            assertFalse(driver.closed)
            lateApplication.close()
            assertTrue(driver.closed)
        } finally {
            applications.forEach { it.close() }
            closeDriver()
        }
    }

    @Test
    fun keepsTheDrawPipelinesOfAProgramWhenAnotherApplicationIsClosed() = runTest {
        val results = arrayOfNulls<RenderTarget>(2)
        val applications = List(2) { index ->
            createCanvas("openrndr-canvas-$index")
            val program = ProgramImplementation()
            var pipeline: DrawPipeline? = null
            program.extend {
                // the same pipeline in both programs: their styles are equal, so the draws get the same shader. It
                // has an array, which is in a buffer of the shader that ends with the shader
                val made = pipeline ?: run {
                    val target = renderTarget(4, 4, 1.0) { colorBuffer(type = ColorType.UINT8) }
                    results[index] = target
                    val triangle = vertexBuffer(vertexFormat { position(3) }, 3)
                    triangle.put { write(Vector3(-1.0, -1.0, 0.0)); write(Vector3(3.0, -1.0, 0.0)); write(Vector3(-1.0, 3.0, 0.0)) }
                    drawPipeline {
                        pass(target) {
                            clear(color = ColorRGBa.BLACK)
                            state {
                                fill = ColorRGBa.WHITE
                                shadeStyle = shadeStyle {
                                    fragmentTransform = "x_fill.rgb = vec3(p_levels[1]);"
                                    parameter("levels", doubleArrayOf(0.0, 1.0))
                                }
                            }
                            draw(triangle, DrawPrimitive.TRIANGLES)
                        }
                    }.also { pipeline = it }
                }
                made.execute()
            }
            ApplicationWebGPU(program, Configuration().apply { canvasId = "openrndr-canvas-$index" })
        }
        try {
            applications.forEach { it.setup() }
            val driver = applications[0].driver!!
            val shadersBefore = applications.map { it.session!!.statistics.shaders }
            applications.forEach { it.loop() }
            repeat(3) { nextFrame() }
            // the shader of the pipeline of a program is of that program: it does not end with another program
            for (index in applications.indices) {
                assertEquals(shadersBefore[index] + 1, applications[index].session!!.statistics.shaders)
            }
            // the first program, which executed its pipeline first, is closed: the second goes on
            applications[0].close()
            driver.device.pushErrorScope(GPUErrorFilter.Validation)
            repeat(3) { nextFrame() }
            val bytes = MPPBuffer.allocate(4 * 4 * 4)
            @Suppress("UNCHECKED_CAST")
            results[1]!!.colorBuffer(0).readSuspend(bytes.dataView as ArrayBufferView<ArrayBufferLike>)
            assertEquals(255, bytes.dataView.getUint8(0).toInt() and 0xff)
            assertEquals(null, driver.device.popErrorScope().getOrThrow()?.message)
            assertEquals(emptyList(), driver.surface.errors.take())
        } finally {
            applications.forEach { it.close() }
            closeDriver()
        }
    }

    @Test
    fun dropsWhatAProgramDrawsAfterItClosedItsApplication() = runTest {
        var close = false
        val applications = List(2) { index ->
            createCanvas("openrndr-canvas-$index")
            val program = ProgramImplementation()
            lateinit var application: ApplicationWebGPU
            program.extend {
                if (index == 0) {
                    program.drawer.clear(ColorRGBa.RED)
                    if (close) {
                        // closes its own application in the middle of its frame, and draws on
                        application.close()
                        program.drawer.clear(ColorRGBa.WHITE)
                        // something that sends what is recorded to the GPU at once
                        colorBuffer(8, 8).fill(ColorRGBa.RED)
                        program.drawer.circle(50.0, 30.0, 40.0)
                        val target = renderTarget(8, 8) { colorBuffer() }
                        program.drawer.isolatedWithTarget(target) { clear(ColorRGBa.WHITE) }
                        program.drawer.clear(ColorRGBa.WHITE)
                    }
                } else {
                    // does not clear: what another program left on this canvas would stay
                    program.drawer.fill = ColorRGBa.GREEN
                    program.drawer.stroke = null
                    program.drawer.rectangle(0.0, 0.0, 10.0, 10.0)
                }
            }
            ApplicationWebGPU(program, Configuration().apply { canvasId = "openrndr-canvas-$index" }).also { application = it }
        }
        try {
            applications.forEach { it.setup() }
            val driver = applications[0].driver!!
            applications.forEach { it.loop() }
            repeat(3) { nextFrame() }
            close = true
            repeat(4) { nextFrame() }
            assertFalse(driver.closed)
            // the canvas of the second program has its own square, and nothing of the first program
            val previous = driver.makeCurrent(applications[1].canvasState!!)
            applications[1].program.drawer.rectangle(0.0, 0.0, 10.0, 10.0)
            driver.submit()
            val pixels = applications[1].surface!!.readPixels()
            driver.makeCurrent(previous)
            val scale = applications[1].program.window.contentScale
            val inside = pixels.color((5 * scale).toInt(), (5 * scale).toInt())
            val outside = pixels.color((50 * scale).toInt(), (30 * scale).toInt())
            assertEquals(1.0, inside.g, 0.01)
            assertEquals(0.0, outside.r + outside.g + outside.b, 0.01)
            assertEquals(emptyList(), driver.surface.errors.take())
        } finally {
            applications.forEach { it.close() }
            closeDriver()
        }
    }

    @Test
    fun submitsWhatAProgramOutOfViewRecorded() = runTest {
        val canvas = createCanvas("openrndr-canvas-0")
        canvas.setAttribute("style", "position: absolute; top: 20000px; width: 100px; height: 60px")
        val program = ProgramImplementation()
        val application = ApplicationWebGPU(program, Configuration().apply { canvasId = "openrndr-canvas-0" })
        try {
            application.setup()
            repeat(5) { nextFrame() }
            application.loop()
            val driver = application.driver!!
            // a coroutine of the program that draws on a render target in every frame, also out of view
            val target = renderTarget(16, 16) { colorBuffer() }
            var rounds = 0
            program.launch {
                while (rounds < 1000) {
                    program.drawer.isolatedWithTarget(target) { clear(ColorRGBa.RED) }
                    rounds++
                    yield()
                }
            }
            val submitsBefore = driver.submitCount
            repeat(6) { nextFrame() }
            assertTrue(rounds >= 3, "the coroutine ran $rounds times")
            // what it recorded was sent in the frames, not kept until the canvas is in view
            assertTrue(driver.submitCount - submitsBefore >= 3, "${driver.submitCount - submitsBefore} submits")
            Session.root.end()
        } finally {
            application.close()
            closeDriver()
        }
    }

    @Test
    fun keepsTheDeviceWhenASurfaceIsClosedTwice() = runTest {
        createCanvas("openrndr-canvas-0")
        val application = ApplicationWebGPU(ProgramImplementation(), Configuration().apply { canvasId = "openrndr-canvas-0" })
        try {
            application.setup()
            val driver = application.driver!!
            // a second canvas that is taken away again, and of which the surface is then closed once more
            val surface = SurfaceWebGPU.create(createCanvas("openrndr-canvas-1"), driver.surface)
            driver.removeCanvas(driver.addCanvas(surface))
            surface.close()
            driver.device.pushErrorScope(GPUErrorFilter.Validation)
            application.program.drawer.clear(ColorRGBa.RED)
            driver.submit()
            val pixels = driver.surface.readPixels()
            assertEquals(null, driver.device.popErrorScope().getOrThrow()?.message)
            assertEquals(1.0, pixels.color(50, 30).r, 0.01)
            assertFalse(driver.closed)
            Session.root.end()
        } finally {
            application.close()
            closeDriver()
        }
    }

    @Test
    fun setsUpProgramsThatWaitNextToEachOther() = runTest {
        val gates = List(2) { CompletableDeferred<Unit>() }
        val reached = BooleanArray(2)
        val targets = arrayOfNulls<RenderTarget>(2)
        val colors = listOf(ColorRGBa.RED, ColorRGBa.GREEN)
        val applications = colors.mapIndexed { index, color ->
            createCanvas("openrndr-canvas-$index")
            val program = object : ProgramImplementation() {
                override suspend fun setup() {
                    reached[index] = true
                    // as a program that waits for an image
                    gates[index].await()
                    // the canvas of this program is the one that is drawn on after the wait
                    targets[index] = RenderTarget.active
                    drawer.clear(color)
                }
            }
            ApplicationWebGPU(program, Configuration().apply { canvasId = "openrndr-canvas-$index" })
        }
        try {
            val setups = applications.map { async { it.setup() } }
            // both programs are waiting in their set up: the second one did not wait for the first one to finish
            withContext(Dispatchers.Default) { withTimeout(10_000) { while (!reached.all { it }) delay(10) } }
            // they go on in the other order
            gates[1].complete(Unit)
            setups[1].await()
            gates[0].complete(Unit)
            setups[0].await()
            assertTrue(targets[0] !== targets[1])
            assertSame(applications[0].program, (targets[0] as ProgramRenderTarget).program)
            assertSame(applications[1].program, (targets[1] as ProgramRenderTarget).program)

            // what each set up drew is on its own canvas
            val driver = applications[0].driver!!
            for ((index, application) in applications.withIndex()) {
                val previous = driver.makeCurrent(application.canvasState!!)
                application.program.drawer.clear(colors[index])
                driver.submit()
                val pixels = application.surface!!.readPixels()
                driver.makeCurrent(previous)
                assertEquals(1.0, if (index == 0) pixels.color(50, 30).r else pixels.color(50, 30).g, 0.01)
            }
            assertEquals(emptyList(), driver.surface.errors.take())
            Session.root.end()
        } finally {
            applications.forEach { it.close() }
            closeDriver()
        }
    }

    @Test
    fun drawsTwoApplicationsOnTheirOwnCanvasWithOneDriver() = runTest {
        var shared: ColorBuffer? = null
        var made = false
        val frames = IntArray(2)
        val colors = listOf(ColorRGBa.RED, ColorRGBa.GREEN)
        val applications = colors.mapIndexed { index, color ->
            createCanvas("openrndr-canvas-$index")
            val program = ProgramImplementation()
            program.extend {
                // made by the first program, drawn by the second
                if (index == 0 && !made) {
                    made = true
                    shared = colorBuffer(16, 16).also { it.fill(ColorRGBa.BLUE) }
                }
                frames[index]++
                program.drawer.clear(color)
                if (index == 1) shared?.let { program.drawer.image(it, 0.0, 0.0, 20.0, 20.0) }
            }
            ApplicationWebGPU(program, Configuration().apply { canvasId = "openrndr-canvas-$index" })
        }
        try {
            // set up at the same time, as the applications of a page are
            applications.map { async { it.setup() } }.awaitAll()
            val driver = applications[0].driver!!
            assertSame(driver, applications[1].driver)

            applications[0].loop()
            var pixels = applications[0].surface!!.readPixels()
            assertEquals(1.0, pixels.color(50, 30).r, 0.01)
            assertEquals(0.0, pixels.color(50, 30).g, 0.01)

            applications[1].loop()
            pixels = applications[1].surface!!.readPixels()
            assertEquals(1.0, pixels.color(50, 30).g, 0.01)
            assertEquals(0.0, pixels.color(50, 30).r, 0.01)
            assertEquals(1.0, pixels.color(5, 5).b, 0.01)
            assertEquals(0.0, pixels.color(5, 5).g, 0.01)

            // both keep drawing, frame after frame
            val before = frames.copyOf()
            repeat(3) { nextFrame() }
            assertTrue(frames[0] > before[0] && frames[1] > before[1])

            // the second application draws on when the first one is gone; without the color buffer that the first one
            // made, which is destroyed with it
            shared = null
            nextFrame()
            applications[0].close()
            assertFalse(driver.closed)
            val previous = driver.makeCurrent(applications[1].canvasState!!)
            applications[1].program.drawer.clear(ColorRGBa.BLUE)
            driver.submit()
            pixels = applications[1].surface!!.readPixels()
            driver.makeCurrent(previous)
            assertEquals(1.0, pixels.color(50, 30).b, 0.01)
            assertEquals(0.0, pixels.color(50, 30).g, 0.01)
            assertEquals(emptyList(), driver.surface.errors.take())

            Session.root.end()
            applications[1].close()
            assertTrue(driver.closed)
        } finally {
            applications.forEach { it.close() }
            closeDriver()
        }
    }
}
