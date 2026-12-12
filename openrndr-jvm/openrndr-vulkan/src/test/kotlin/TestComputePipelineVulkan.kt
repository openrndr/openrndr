import org.openrndr.draw.*
import org.openrndr.internal.Driver
import org.openrndr.internal.vulkan.DriverVulkan
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith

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

    @Test
    fun `dispatches of one style use their own parameter values`() {
        if (!compute) return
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
    fun `dispatch parameters must be parameters of the style`() {
        if (!compute) return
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
    fun `dispatch parameter blocks may set other parameters each time`() {
        if (!compute) return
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
}
