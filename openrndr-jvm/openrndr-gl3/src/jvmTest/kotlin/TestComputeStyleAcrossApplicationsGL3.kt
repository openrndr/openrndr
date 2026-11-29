import org.openrndr.draw.*
import org.openrndr.internal.Driver
import org.openrndr.internal.gl3.DriverVersionGL
import org.openrndr.internal.gl3.glVersion
import kotlin.test.Test
import kotlin.test.assertContentEquals

/**
 * The default compute style manager makes the shaders of each application in its own context. Each test runs in a new
 * application, with the EGL backend in a new context: `./gradlew -Popenrndr.test.backend=egl`.
 */
class TestComputeStyleAcrossApplicationsGL3 : AbstractApplicationTestFixture() {
    private fun run() {
        if (!Driver.glVersion.isAtLeast(DriverVersionGL.GL_VERSION_4_3, DriverVersionGL.GLES_VERSION_3_1)) return
        val buffer = shaderStorageBuffer(shaderStorageFormat { primitive("values", BufferPrimitiveType.FLOAT32, 4) })
        val style = computeStyle {
            workGroupSize = org.openrndr.math.IntVector3(4, 1, 1)
            computeTransform = "b_values.values[gl_GlobalInvocationID.x] = 3.0;"
            buffer("values", buffer)
        }
        style.execute(1, 1, 1)
        val result = FloatArray(4)
        buffer.read(result)
        assertContentEquals(FloatArray(4) { 3.0f }, result)
        buffer.destroy()
    }
    @Test
    fun `the first application runs a compute style`() = run()

    @Test
    fun `a second application runs the same compute style`() = run()

    @Test
    fun `a third application runs the same compute style`() = run()
}
