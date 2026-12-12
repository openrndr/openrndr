import org.openrndr.draw.*
import org.openrndr.internal.Driver
import org.openrndr.internal.gl3.DriverVersionGL
import org.openrndr.internal.gl3.glVersion
import org.openrndr.math.IntVector3
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertEquals

/** compute styles bind single sides of cubemaps and single slices of volume textures as 2D images */
class TestLayerImageBindingsGL3 : AbstractApplicationTestFixture() {
    private val compute get() = Driver.glVersion.isAtLeast(DriverVersionGL.GL_VERSION_4_3, DriverVersionGL.GLES_VERSION_3_1)

    @Test
    fun `sides and slices are written as 2D images`() {
        if (!compute) return
        val cube = cubemap(2, ColorFormat.RGBa, ColorType.FLOAT32, 1, session = null)
        val volume = volumeTexture(2, 2, 3, ColorFormat.RGBa, ColorType.FLOAT32, 1)
        val style = computeStyle {
            workGroupSize = IntVector3(2, 2, 1)
            computeTransform = """
                ivec2 p = ivec2(gl_GlobalInvocationID.xy);
                imageStore(p_side, p, vec4(0.25, 0.0, 0.0, 1.0));
                imageStore(p_slice, p, vec4(0.75, 0.0, 0.0, 1.0));
            """.trimIndent()
            image("side", CubemapLayerImageBinding(cube, CubemapSide.NEGATIVE_Z, 0, ImageAccess.WRITE))
            image("slice", VolumeTextureLayerImageBinding(volume, 2, 0, ImageAccess.WRITE))
        }
        style.execute(1, 1, 1)
        val read = colorBuffer(2, 2, 1.0, type = ColorType.FLOAT32)
        val data = ByteBuffer.allocateDirect(2 * 2 * 16).order(ByteOrder.nativeOrder())
        cube.copyTo(read, CubemapSide.NEGATIVE_Z)
        read.read(data, ColorFormat.RGBa, ColorType.FLOAT32)
        assertEquals(0.25f, data.getFloat(0))
        // OpenGL ES has no attachments of volume textures to copy from, the slice is read by a compute shader
        val result = shaderStorageBuffer(shaderStorageFormat { primitive("values", BufferPrimitiveType.FLOAT32, 2) })
        computeStyle {
            computeTransform = "b_result.values[0] = imageLoad(p_volume, ivec3(1, 1, 2)).r;"
            image("volume", volume.imageBinding(0, ImageAccess.READ))
            buffer("result", result)
        }.execute(1, 1, 1)
        val value = FloatArray(2)
        result.read(value)
        assertEquals(0.75f, value[0])
    }
}
