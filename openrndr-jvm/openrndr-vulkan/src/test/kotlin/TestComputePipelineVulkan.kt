import org.openrndr.draw.*
import org.openrndr.internal.Driver
import org.openrndr.internal.vulkan.DriverVulkan
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals

/**
 * Compute pipelines on the Vulkan driver, which records the dispatches of a stage without barriers between them, the
 * cases of TestComputePipelineGL3
 */
class TestComputePipelineVulkan {
    private lateinit var driver: DriverVulkan
    private val compute = true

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

    private fun ints(count: Int) = shaderStorageBuffer(shaderStorageFormat {
        primitive("values", BufferPrimitiveType.INT32, count)
    })

    private fun read(buffer: ShaderStorageBuffer, count: Int) = IntArray(count).also { buffer.read(it) }

    @Test
    fun `stages see what the stages before them wrote`() {
        if (!compute) return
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
    fun `repeated pipelines see what the time before wrote`() {
        if (!compute) return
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
    fun `compute shaders are dispatched in pipelines`() {
        if (!compute) return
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
}
