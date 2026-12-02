import org.openrndr.color.ColorRGBa
import org.openrndr.draw.*
import org.openrndr.internal.Driver
import org.openrndr.internal.gl3.DriverVersionGL
import org.openrndr.internal.gl3.glVersion
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * While profiling, the work of each shader is counted under the name of the style that made it
 */
class TestGpuProfileGL3 : AbstractApplicationTestFixture() {
    private val compute get() = Driver.glVersion.isAtLeast(DriverVersionGL.GL_VERSION_4_3, DriverVersionGL.GLES_VERSION_3_1)

    @BeforeTest
    fun enable() {
        GpuProfile.enabled = true
        GpuProfile.reset()
    }

    @AfterTest
    fun disable() {
        GpuProfile.enabled = false
        GpuProfile.reset()
    }

    @Test
    fun `dispatches, binds and uploads of a named compute style are counted`() {
        if (!compute) return
        val buffer = shaderStorageBuffer(shaderStorageFormat { primitive("values", BufferPrimitiveType.INT32, 4) })
        buffer.write(IntArray(4))
        val style = computeStyle {
            name = "test-profile-increment"
            computeTransform = "uint i = gl_GlobalInvocationID.x; b_values.values[i] += p_step;"
            buffer("values", buffer)
            parameter("step", 1)
        }
        repeat(3) { style.execute(4, 1, 1, setOf(MemoryBarrier.SHADER_STORAGE)) }
        style.parameter("step", 2)
        style.execute(4, 1, 1, setOf(MemoryBarrier.BUFFER_UPDATE))
        val result = IntArray(4).also { buffer.read(it) }
        assertEquals(5, result[0])

        val counters = GpuProfile.byName.getValue("test-profile-increment")
        assertEquals(4, counters.dispatches)
        assertEquals(1, counters.bufferBinds)
        assertEquals(3, counters.bufferBindsSkipped)
        assertEquals(2, counters.uniformUploads)
        assertEquals(2, counters.uniformUploadsSkipped)
        assertTrue("test-profile-increment" in GpuProfile.report())
        buffer.destroy()
    }

    @Test
    fun `draws of a named shade style are counted`() {
        val target = renderTarget(16, 16, 1.0) { colorBuffer() }
        val style = shadeStyle {
            name = "test-profile-tint"
            fragmentTransform = "x_fill.rgb *= p_tint.rgb;"
            parameter("tint", ColorRGBa.RED)
        }
        program.drawer.isolatedWithTarget(target) {
            ortho(target)
            shadeStyle = style
            repeat(2) { rectangle(0.0, 0.0, 8.0, 8.0) }
        }
        val counters = GpuProfile.byName.entries.single { it.key.startsWith("test-profile-tint:") }.value
        assertEquals(2, counters.draws)
        assertTrue(GpuProfile.total.draws >= 2)
        target.colorBuffer(0).destroy()
        target.destroy()
    }

    @Test
    fun `the GPU time of a named compute style is measured`() {
        if (!compute) return
        GpuProfile.gpuTime = true
        try {
            val buffer = shaderStorageBuffer(shaderStorageFormat { primitive("values", BufferPrimitiveType.FLOAT32, 1024) })
            val style = computeStyle {
                name = "test-profile-timed"
                computeTransform = "uint i = gl_GlobalInvocationID.x; b_values.values[i] = sin(b_values.values[i]);"
                buffer("values", buffer)
            }
            repeat(8) { style.execute(1024, 1, 1, setOf(MemoryBarrier.SHADER_STORAGE)) }
            Driver.instance.finish()
            // results are read when the next measurement begins
            style.execute(1024, 1, 1)
            val counters = GpuProfile.byName.getValue("test-profile-timed")
            assertEquals(9, counters.dispatches)
            assertTrue(counters.timedRuns in 1..8, "timed runs: ${counters.timedRuns}")
            assertTrue("gpu µs/runs" in GpuProfile.report())
            buffer.destroy()
        } finally {
            GpuProfile.gpuTime = false
        }
    }

    @Test
    fun `nothing is counted when profiling is off`() {
        GpuProfile.enabled = false
        val target = renderTarget(16, 16, 1.0) { colorBuffer() }
        program.drawer.isolatedWithTarget(target) {
            ortho(target)
            rectangle(0.0, 0.0, 8.0, 8.0)
        }
        assertTrue(GpuProfile.total.isEmpty)
        target.colorBuffer(0).destroy()
        target.destroy()
    }
}
