import org.openrndr.color.ColorRGBa
import org.openrndr.draw.*
import org.openrndr.internal.Driver
import org.openrndr.internal.vulkan.DriverVulkan
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Draw threads and resource threads, whose work runs on the main thread between frames with the Vulkan driver. Without
 * an application the test calls processMainThreadWork, as the loop of the application does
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

    @Test
    fun `draw threads draw with their own drawer`() {
        val cb = colorBuffer(4, 4, type = ColorType.UINT8)
        val finished = AtomicBoolean(false)
        val dt = drawThread()
        // launched from another thread, as programs do
        thread {
            dt.launch {
                val rt = renderTarget(4, 4, 1.0) { colorBuffer(cb) }
                dt.drawer.isolatedWithTarget(rt) {
                    ortho(rt)
                    clear(ColorRGBa.PINK)
                }
                rt.detachColorAttachments()
                rt.destroy()
                finished.set(true)
            }
        }.join()
        assertTrue(!finished.get(), "the work waits for the main thread")
        driver.processMainThreadWork()
        assertTrue(finished.get())
        val data = ByteBuffer.allocateDirect(4 * 4 * 4)
        cb.read(data, ColorFormat.RGBa, ColorType.UINT8)
        assertEquals(255, data.get(0).toInt() and 0xff)
    }

    @Test
    fun `resource threads run on the main thread`() {
        var made: ColorBuffer? = null
        thread { driver.createResourceThread(null) { made = colorBuffer(2, 2) } }.join()
        driver.processMainThreadWork()
        assertEquals(2, made?.width)
    }
}
