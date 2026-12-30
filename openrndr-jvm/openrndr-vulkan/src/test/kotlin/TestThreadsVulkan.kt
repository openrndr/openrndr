import kotlinx.coroutines.delay
import org.openrndr.color.ColorRGBa
import org.openrndr.draw.*
import org.openrndr.internal.Driver
import org.openrndr.internal.vulkan.DriverVulkan
import org.openrndr.math.Vector3
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Draw threads and resource threads, which record on threads of their own with the Vulkan driver, at the same time as
 * the thread that made the driver. What they make is handed over after a finish, as with the OpenGL driver: the cases
 * of TestThreadsGL3.
 */
class TestThreadsVulkan {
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

    private fun pixel(cb: ColorBuffer, x: Int = 0, y: Int = 0): List<Int> {
        val data = ByteBuffer.allocateDirect(cb.width * cb.height * 4)
        cb.read(data, ColorFormat.RGBa, ColorType.UINT8)
        val i = (y * cb.width + x) * 4
        return List(4) { data.get(i + it).toInt() and 0xff }
    }

    /** runs [work] on [dt] and waits for it, an exception of the work fails the test */
    private fun <T> on(dt: DrawThread, work: suspend () -> T): T {
        val result = AtomicReference<Result<T>>()
        val done = CountDownLatch(1)
        dt.launch {
            result.set(runCatching { work() })
            done.countDown()
        }
        assertTrue(done.await(60, TimeUnit.SECONDS), "the draw thread finished its work")
        return result.get().getOrThrow()
    }

    private fun ints(count: Int) = shaderStorageBuffer(shaderStorageFormat {
        primitive("values", BufferPrimitiveType.INT32, count)
    })

    private val addStyle
        get() = computeStyle {
            computeTransform = "b_values.values[gl_GlobalInvocationID.x] += p_add;"
            workGroupSize = org.openrndr.math.IntVector3(8, 1, 1)
        }

    @Test
    fun `draw threads draw on their own thread with their own drawer and context`() {
        val cb = colorBuffer(4, 4, type = ColorType.UINT8)
        val mainContext = driver.contextID
        val dt = drawThread()
        val (thread, context) = on(dt) {
            val rt = renderTarget(4, 4, 1.0) { colorBuffer(cb) }
            dt.drawer.isolatedWithTarget(rt) {
                ortho(rt)
                clear(ColorRGBa.PINK)
            }
            rt.detachColorAttachments()
            rt.destroy()
            driver.finish()
            Thread.currentThread() to driver.contextID
        }
        assertNotEquals(Thread.currentThread(), thread)
        assertNotEquals(mainContext, context)
        assertEquals(mainContext, driver.contextID)
        assertEquals(255, pixel(cb)[0])
    }

    @Test
    fun `resource threads make resources on their own thread`() {
        val made = AtomicReference<ColorBuffer>()
        val thread = AtomicReference<Thread>()
        val done = CountDownLatch(1)
        driver.createResourceThread(null) {
            val cb = colorBuffer(2, 2, type = ColorType.UINT8)
            cb.fill(ColorRGBa.WHITE)
            driver.finish()
            thread.set(Thread.currentThread())
            made.set(cb)
            done.countDown()
        }
        assertTrue(done.await(30, TimeUnit.SECONDS))
        assertNotEquals(Thread.currentThread(), thread.get())
        assertEquals(listOf(255, 255, 255, 255), pixel(made.get()))
        made.get().destroy()
    }

    @Test
    fun `a draw thread has a target of one pixel when none is bound`() {
        val dt = drawThread()
        val sizes = on(dt) {
            val active = RenderTarget.active
            // made without a content scale, which is that of the active target
            val rt = renderTarget(4, 4) { colorBuffer() }
            dt.drawer.clear(ColorRGBa.PINK)
            driver.finish()
            listOf(active.width, active.height, rt.width).also { rt.destroy() }
        }
        assertEquals(listOf(1, 1, 4), sizes)
    }

    @Test
    fun `compute, buffers and textures of a draw thread are used by the main thread after a finish`() {
        val dt = drawThread()
        class Scene(val vertices: VertexBuffer, val texture: ColorBuffer, val values: ShaderStorageBuffer)

        val scene = on(dt) {
            val values = ints(64)
            values.write(IntArray(64) { it })
            val style = addStyle
            style.buffer("values", values)
            repeat(50) {
                style.parameter("add", 2)
                style.execute(8, 1, 1)
            }
            // read back on the thread that dispatched
            assertContentEquals(IntArray(64) { it + 100 }, IntArray(64).also { values.read(it) })

            val vertices = vertexBuffer(vertexFormat { position(3) }, 3)
            vertices.put {
                write(Vector3(-1.0, -1.0, 0.0)); write(Vector3(3.0, -1.0, 0.0)); write(Vector3(-1.0, 3.0, 0.0))
            }
            // a texture that is drawn to and gets mipmaps on the draw thread
            val texture = colorBuffer(16, 16, type = ColorType.UINT8, levels = 5)
            val rt = renderTarget(16, 16, 1.0) { colorBuffer(texture) }
            dt.drawer.isolatedWithTarget(rt) {
                clear(ColorRGBa.BLACK)
                shadeStyle = shadeStyle { fragmentTransform = "x_fill = vec4(0.0, 1.0, 0.0, 1.0);" }
                vertexBuffer(vertices, DrawPrimitive.TRIANGLES)
            }
            rt.detachColorAttachments()
            rt.destroy()
            texture.generateMipmaps()
            driver.finish()
            Scene(vertices, texture, values)
        }

        // the main thread draws with the vertex buffer and the texture, with its own drawer
        val drawer = Drawer(driver)
        val target = renderTarget(8, 8, 1.0) { colorBuffer(type = ColorType.UINT8) }
        drawer.isolatedWithTarget(target) {
            clear(ColorRGBa.BLACK)
            shadeStyle = shadeStyle {
                fragmentTransform = "x_fill = texture(p_image, vec2(0.5)) + vec4(0.0, 0.0, 1.0, 0.0);"
                parameter("image", scene.texture)
            }
            vertexBuffer(scene.vertices, DrawPrimitive.TRIANGLES)
        }
        assertEquals(listOf(0, 255, 255, 255), pixel(target.colorBuffer(0), 4, 4))
        // and goes on with the buffer the draw thread dispatched on, and destroys what the thread made
        val style = addStyle
        style.buffer("values", scene.values)
        style.parameter("add", 1)
        style.execute(8, 1, 1)
        assertContentEquals(IntArray(64) { it + 101 }, IntArray(64).also { scene.values.read(it) })
        scene.vertices.destroy()
        scene.texture.destroy()
        scene.values.destroy()
        target.destroy()
    }

    @Test
    fun `the main thread draws frames while a draw thread dispatches and reads back`() {
        val dt = drawThread()
        val running = AtomicBoolean(true)
        val rounds = AtomicInteger()
        val failure = AtomicReference<Throwable>()
        val done = CountDownLatch(1)
        dt.launch {
            try {
                val values = ints(64)
                values.write(IntArray(64))
                val style = addStyle
                style.buffer("values", values)
                var expected = 0
                while (running.get()) {
                    repeat(20) {
                        style.parameter("add", 1)
                        style.execute(8, 1, 1)
                    }
                    expected += 20
                    val read = IntArray(64).also { values.read(it) }
                    check(read.all { it == expected }) { "read ${read[0]} after $expected dispatches" }
                    // other buffers and textures come and go
                    val cb = colorBuffer(32, 32, type = ColorType.UINT8, levels = 3)
                    cb.fill(ColorRGBa.RED)
                    cb.generateMipmaps()
                    val rt = renderTarget(32, 32, 1.0) { colorBuffer(type = ColorType.UINT8) }
                    dt.drawer.isolatedWithTarget(rt) {
                        ortho(rt)
                        clear(ColorRGBa.BLACK)
                        image(cb)
                        fill = ColorRGBa.WHITE
                        circle(16.0, 16.0, 8.0)
                    }
                    val data = ByteBuffer.allocateDirect(32 * 32 * 4)
                    rt.colorBuffer(0).read(data, ColorFormat.RGBa, ColorType.UINT8)
                    check(data.get(0).toInt() and 0xff == 255) { "the corner is red" }
                    rt.destroy()
                    cb.destroy()
                    rounds.incrementAndGet()
                }
                values.destroy()
                driver.finish()
            } catch (e: Throwable) {
                failure.set(e)
            } finally {
                done.countDown()
            }
        }

        val drawer = Drawer(driver)
        val target = renderTarget(64, 64, 1.0) {
            colorBuffer(type = ColorType.UINT8)
            depthBuffer()
        }
        var frames = 0
        val start = System.nanoTime()
        while (System.nanoTime() - start < 2_000_000_000L && failure.get() == null) {
            drawer.isolatedWithTarget(target) {
                ortho(target)
                clear(ColorRGBa.BLACK)
                stroke = null
                fill = ColorRGBa.BLUE
                for (i in 0 until 20) circle(32.0, 32.0, 2.0 + i % 5)
            }
            assertEquals(255, pixel(target.colorBuffer(0), 32, 32)[2], "frame $frames")
            frames++
        }
        running.set(false)
        assertTrue(done.await(60, TimeUnit.SECONDS), "the draw thread ended its work")
        assertNull(failure.get(), failure.get()?.stackTraceToString())
        assertTrue(frames > 10, "$frames frames")
        assertTrue(rounds.get() > 2, "${rounds.get()} rounds")
        println("frames=$frames rounds=${rounds.get()}")
    }

    @Test
    fun `frames go on during a long job of a draw thread`() {
        val dt = drawThread()
        val jobDone = AtomicBoolean(false)
        val done = CountDownLatch(1)
        val failure = AtomicReference<Throwable>()
        dt.launch {
            try {
                val values = ints(1 shl 16)
                val style = computeStyle {
                    computeTransform = "for (int i = 0; i < 2000; ++i) b_values.values[gl_GlobalInvocationID.x] += i & 1;"
                    workGroupSize = org.openrndr.math.IntVector3(64, 1, 1)
                }
                style.buffer("values", values)
                val start = System.nanoTime()
                while (System.nanoTime() - start < 1_000_000_000L) {
                    repeat(10) { style.execute(1024, 1, 1) }
                    driver.finish()
                }
                values.destroy()
            } catch (e: Throwable) {
                failure.set(e)
            } finally {
                jobDone.set(true)
                done.countDown()
            }
        }
        val drawer = Drawer(driver)
        val target = renderTarget(64, 64, 1.0) { colorBuffer(type = ColorType.UINT8) }
        var frames = 0
        var longest = 0L
        while (!jobDone.get()) {
            val frameStart = System.nanoTime()
            drawer.isolatedWithTarget(target) {
                ortho(target)
                clear(ColorRGBa.PINK)
                circle(32.0, 32.0, 16.0)
            }
            driver.finish()
            longest = maxOf(longest, System.nanoTime() - frameStart)
            frames++
            Thread.sleep(5)
        }
        assertTrue(done.await(60, TimeUnit.SECONDS))
        assertNull(failure.get(), failure.get()?.stackTraceToString())
        println("frames during the job: $frames, longest ${longest / 1_000_000} ms")
        // a software device runs the job on the processors that draw the frames
        val expected = if (driver.device.softwareDevice) 0 else 20
        assertTrue(frames > expected, "$frames frames during a job of a second")
    }

    @Test
    fun `delays of a draw thread don't keep its thread`() {
        val dt = drawThread()
        val order = java.util.Collections.synchronizedList(mutableListOf<String>())
        val done = CountDownLatch(2)
        dt.launch {
            order += "a1"
            delay(100)
            order += "a2"
            done.countDown()
        }
        dt.launch {
            order += "b"
            done.countDown()
        }
        assertTrue(done.await(10, TimeUnit.SECONDS))
        assertEquals(listOf("a1", "b", "a2"), order.toList())
    }

    @Test
    fun `the driver closes with draw threads at work`() {
        val dt = drawThread()
        val started = CountDownLatch(1)
        dt.launch {
            val values = ints(64)
            val style = addStyle
            style.buffer("values", values)
            style.parameter("add", 1)
            started.countDown()
            repeat(100) { style.execute(8, 1, 1) }
        }
        assertTrue(started.await(30, TimeUnit.SECONDS))
        // teardown closes the driver, which waits for the work the thread is at
    }
}
