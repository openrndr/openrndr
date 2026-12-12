import org.openrndr.draw.*
import org.openrndr.internal.Driver
import org.openrndr.internal.vulkan.DriverVulkan
import org.openrndr.math.IntVector3
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** GPU timers and the GPU times of profiled shaders, from timestamps that are read once the GPU has finished */
class TestGpuTimersVulkan {
    private lateinit var driver: DriverVulkan

    @BeforeTest
    fun setup() {
        driver = DriverVulkan()
        Driver.driver = driver
    }

    @AfterTest
    fun teardown() {
        GpuProfile.enabled = false
        GpuProfile.gpuTime = false
        driver.close()
        Driver.driver = null
    }

    private fun busy(name: String) = computeStyle {
        this.name = name
        workGroupSize = IntVector3(64, 1, 1)
        val buffer = shaderStorageBuffer(shaderStorageFormat { primitive("values", BufferPrimitiveType.FLOAT32, 64 * 256) })
        buffer("values", buffer)
        computeTransform = "uint i = gl_GlobalInvocationID.x; float v = 0.0; for (int k = 0; k < 2000; k++) v = sin(v + float(k)); b_values.values[i] = v;"
    }

    @Test
    fun `timers measure the GPU time of the work between begin and end`() {
        val timer = gpuTimer()
        assertTrue(timer.isSupported)
        assertNull(timer.elapsedNanoseconds)
        val style = busy("busy")
        timer.time { style.execute(256, 1, 1) }
        driver.flush()
        val elapsed = timer.elapsedNanoseconds
        assertNotNull(elapsed)
        assertTrue(elapsed in 1_000..1_000_000_000, "elapsed $elapsed ns")
        timer.destroy()
    }

    @Test
    fun `profiled shaders count their dispatches and their GPU time`() {
        GpuProfile.enabled = true
        GpuProfile.gpuTime = true
        val style = busy("profiled-busy")
        repeat(3) { style.execute(256, 1, 1) }
        driver.flush()
        // the times are read when the next measurement starts or when asked for
        style.execute(1, 1, 1)
        val counters = GpuProfile.counters("profiled-busy")
        assertEquals(4L, counters.dispatches)
        assertTrue(counters.timedRuns >= 3, "timed runs ${counters.timedRuns}")
        assertTrue(counters.gpuNanoseconds > 0)
    }
}
