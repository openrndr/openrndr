import org.openrndr.color.ColorRGBa
import org.openrndr.draw.*
import org.openrndr.internal.Driver
import org.openrndr.internal.vulkan.DriverVulkan
import org.openrndr.math.IntVector3
import org.openrndr.math.Vector3
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * What OpenGL ES can't do and TestTextureKindsVulkan doesn't cover: arrays of cubemaps, drawing to all layers at once,
 * textures of all kinds bound as images and samplers of all kinds that nothing is bound to
 */
class TestLayeredTexturesVulkan {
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

    private val screen by lazy {
        vertexBuffer(vertexFormat { position(3) }, 6).apply {
            put {
                write(Vector3(-1.0, -1.0, 0.0)); write(Vector3(1.0, -1.0, 0.0)); write(Vector3(1.0, 1.0, 0.0))
                write(Vector3(-1.0, -1.0, 0.0)); write(Vector3(1.0, 1.0, 0.0)); write(Vector3(-1.0, 1.0, 0.0))
            }
        }
    }

    private fun draw(target: RenderTarget, shader: Shader, instances: Int = 1) {
        target.bind()
        driver.setState(DrawStyle(blendMode = BlendMode.REPLACE))
        driver.drawInstances(shader, listOf(screen), emptyList(), DrawPrimitive.TRIANGLES, 0, 6, 0, instances)
        target.unbind()
    }

    /** draws [fragment] to a FLOAT32 color buffer of [width] by 1 with [texture] at unit 0 */
    private fun sample(width: Int, fragment: String, texture: Texture?): (Int) -> ColorRGBa {
        val shader = Shader.createFromCode(
            vsCode = "#version 450\nin vec3 a_position;\nvoid main() { gl_Position = vec4(a_position, 1.0); }",
            fsCode = "#version 450\n$fragment", name = "sample"
        )
        if (texture != null) shader.textureBindings[0] = texture
        shader.uniform("p_t0", 0)
        val target = renderTarget(width, 1, 1.0) { colorBuffer(type = ColorType.FLOAT32) }
        draw(target, shader)
        val data = ByteBuffer.allocateDirect(width * 16).order(ByteOrder.nativeOrder())
        target.colorBuffer(0).read(data, ColorFormat.RGBa, ColorType.FLOAT32)
        return { x -> ColorRGBa(data.getFloat(x * 16).toDouble(), data.getFloat(x * 16 + 4).toDouble(), data.getFloat(x * 16 + 8).toDouble(), data.getFloat(x * 16 + 12).toDouble()) }
    }

    private fun solid(size: Int, color: ColorRGBa, layers: Int = 1): ByteBuffer {
        val data = ByteBuffer.allocateDirect(size * size * layers * 16).order(ByteOrder.nativeOrder())
        repeat(size * size * layers) {
            data.putFloat(color.r.toFloat()).putFloat(color.g.toFloat()).putFloat(color.b.toFloat()).putFloat(color.alpha.toFloat())
        }
        return data.flip()
    }

    private fun assertColor(expected: ColorRGBa, actual: ColorRGBa, what: String) = assertTrue(
        abs(expected.r - actual.r) < 1E-3 && abs(expected.g - actual.g) < 1E-3 && abs(expected.b - actual.b) < 1E-3 &&
                abs(expected.alpha - actual.alpha) < 1E-3,
        "$what: expected $expected, got $actual"
    )

    private fun layerColor(layer: Int) = ColorRGBa(layer / 16.0, 0.5, 1.0, 1.0)

    @Test
    fun `arrays of cubemaps are sampled by cube and direction`() {
        val cubes = arrayCubemap(2, 2, ColorFormat.RGBa, ColorType.FLOAT32, 1)
        for (layer in 0 until 2) for (side in CubemapSide.entries) {
            cubes.write(side, layer, solid(2, layerColor(layer * 6 + side.ordinal)))
        }
        // +X of cube 0, -Z of cube 1
        val result = sample(2, """
uniform samplerCubeArray p_t0;
out vec4 o_color;
void main() { o_color = int(gl_FragCoord.x) == 0 ? texture(p_t0, vec4(1.0, 0.0, 0.0, 0.0)) : texture(p_t0, vec4(0.0, 0.0, -1.0, 1.0)); }
""", cubes)
        assertColor(layerColor(0), result(0), "+X of cube 0")
        assertColor(layerColor(11), result(1), "-Z of cube 1")
        val copy = cubemap(2, ColorFormat.RGBa, ColorType.FLOAT32, 1, session = null)
        cubes.copyTo(1, copy)
        val copied = sample(1, "uniform samplerCube p_t0;\nout vec4 o_color;\nvoid main() { o_color = texture(p_t0, vec3(0.0, -1.0, 0.0)); }", copy)
        assertColor(layerColor(9), copied(0), "-Y of the copied cube")
    }

    @Test
    fun `vertex shaders draw to all layers with gl_Layer`() {
        val array = arrayTexture(4, 4, 3, ColorFormat.RGBa, ColorType.FLOAT32, 1)
        val target = renderTarget(4, 4, 1.0) { arrayTexture(array, 0) }
        // a layered target of all three layers, each instance draws to its own layer
        val layeredTarget = renderTarget(4, 4, 1.0) {}
        layeredTarget.attachLayered(array, 0)
        val shader = Shader.createFromCode(
            vsCode = "#version 450\n#extension GL_ARB_shader_viewport_layer_array : require\nin vec3 a_position;\nflat out int v_layer;\nvoid main() { gl_Position = vec4(a_position, 1.0); gl_Layer = gl_InstanceIndex; v_layer = gl_InstanceIndex; }",
            fsCode = "#version 450\nflat in int v_layer;\nout vec4 o_color;\nvoid main() { o_color = vec4(float(v_layer) / 16.0, 0.5, 1.0, 1.0); }",
            name = "layers"
        )
        draw(layeredTarget, shader, instances = 3)
        val read = colorBuffer(4, 4, type = ColorType.FLOAT32)
        for (layer in 0 until 3) {
            array.copyTo(layer, read)
            val data = ByteBuffer.allocateDirect(4 * 4 * 16).order(ByteOrder.nativeOrder())
            read.read(data, ColorFormat.RGBa, ColorType.FLOAT32)
            assertColor(layerColor(layer), ColorRGBa(data.getFloat(0).toDouble(), data.getFloat(4).toDouble(), data.getFloat(8).toDouble(), data.getFloat(12).toDouble()), "layer $layer")
        }
        target.destroy()
    }

    @Test
    fun `textures of all kinds are written by compute shaders as images`() {
        val array = arrayTexture(2, 2, 2, ColorFormat.RGBa, ColorType.FLOAT32, 1)
        val volume = volumeTexture(2, 2, 2, ColorFormat.RGBa, ColorType.FLOAT32, 1)
        val cube = cubemap(2, ColorFormat.RGBa, ColorType.FLOAT32, 1, session = null)
        val style = computeStyle {
            workGroupSize = IntVector3(2, 2, 2)
            computeTransform = """
                ivec3 p = ivec3(gl_GlobalInvocationID);
                imageStore(p_array, p, vec4(float(p.z) / 16.0, 0.5, 1.0, 1.0));
                imageStore(p_volume, p, vec4(float(p.z + 2) / 16.0, 0.5, 1.0, 1.0));
                imageStore(p_cube, ivec3(p.xy, p.z + 4), vec4(float(p.z + 4) / 16.0, 0.5, 1.0, 1.0));
            """.trimIndent()
            image("array", array.imageBinding(0, ImageAccess.WRITE))
            image("volume", volume.imageBinding(0, ImageAccess.WRITE))
            image("cube", cube.imageBinding(0, ImageAccess.WRITE))
        }
        style.execute(1, 1, 1)
        val read = colorBuffer(2, 2, type = ColorType.FLOAT32)
        fun first(): ColorRGBa {
            val data = ByteBuffer.allocateDirect(2 * 2 * 16).order(ByteOrder.nativeOrder())
            read.read(data, ColorFormat.RGBa, ColorType.FLOAT32)
            return ColorRGBa(data.getFloat(0).toDouble(), data.getFloat(4).toDouble(), data.getFloat(8).toDouble(), data.getFloat(12).toDouble())
        }
        array.copyTo(1, read)
        assertColor(layerColor(1), first(), "layer 1 of the array texture")
        volume.copyTo(read, 1)
        assertColor(layerColor(3), first(), "slice 1 of the volume texture")
        cube.copyTo(read, CubemapSide.POSITIVE_Z)
        assertColor(layerColor(4), first(), "+Z of the cubemap")
    }

    /**
     * Textures get the usage images need when they are first bound as one, their image is replaced then: what was
     * written to their layers before is kept, and a render target a layer is attached to draws to the new image
     */
    @Test
    fun `textures that were written keep their layers when they are first bound as images`() {
        val array = arrayTexture(2, 2, 2, ColorFormat.RGBa, ColorType.FLOAT32, 1)
        val volume = volumeTexture(2, 2, 2, ColorFormat.RGBa, ColorType.FLOAT32, 1)
        val cube = cubemap(2, ColorFormat.RGBa, ColorType.FLOAT32, 1, session = null)
        for (layer in 0 until 2) {
            array.write(layer, solid(2, layerColor(layer)), ColorFormat.RGBa, ColorType.FLOAT32, 0)
            volume.write(layer, solid(2, layerColor(layer + 2)), ColorFormat.RGBa, ColorType.FLOAT32, 0)
        }
        for (side in CubemapSide.entries) cube.write(side, solid(2, layerColor(side.ordinal + 4)), ColorFormat.RGBa, ColorType.FLOAT32, 0)
        val target = renderTarget(2, 2, 1.0) { arrayTexture(array, 0) }

        // halves the blue of all layers
        computeStyle {
            workGroupSize = IntVector3(2, 2, 1)
            computeTransform = """
                ivec2 p = ivec2(gl_GlobalInvocationID.xy);
                for (int z = 0; z < 2; z++) {
                    imageStore(p_array, ivec3(p, z), imageLoad(p_array, ivec3(p, z)) * vec4(1.0, 1.0, 0.5, 1.0));
                    imageStore(p_volume, ivec3(p, z), imageLoad(p_volume, ivec3(p, z)) * vec4(1.0, 1.0, 0.5, 1.0));
                }
                for (int z = 0; z < 6; z++) {
                    imageStore(p_cube, ivec3(p, z), imageLoad(p_cube, ivec3(p, z)) * vec4(1.0, 1.0, 0.5, 1.0));
                }
            """.trimIndent()
            image("array", array.imageBinding(0, ImageAccess.READ_WRITE))
            image("volume", volume.imageBinding(0, ImageAccess.READ_WRITE))
            image("cube", cube.imageBinding(0, ImageAccess.READ_WRITE))
        }.execute(1, 1, 1)

        val read = colorBuffer(2, 2, type = ColorType.FLOAT32)
        fun first(): ColorRGBa {
            val data = ByteBuffer.allocateDirect(2 * 2 * 16).order(ByteOrder.nativeOrder())
            read.read(data, ColorFormat.RGBa, ColorType.FLOAT32)
            return ColorRGBa(data.getFloat(0).toDouble(), data.getFloat(4).toDouble(), data.getFloat(8).toDouble(), data.getFloat(12).toDouble())
        }
        fun halved(layer: Int) = layerColor(layer).copy(b = 0.5)
        array.copyTo(1, read)
        assertColor(halved(1), first(), "layer 1 of the array texture")
        volume.copyTo(read, 1)
        assertColor(halved(3), first(), "slice 1 of the volume texture")
        cube.copyTo(read, CubemapSide.NEGATIVE_Z)
        assertColor(halved(4 + CubemapSide.NEGATIVE_Z.ordinal), first(), "-Z of the cubemap")

        // the render target draws to layer 0 of the new image
        val red = Shader.createFromCode(
            vsCode = "#version 450\nin vec3 a_position;\nvoid main() { gl_Position = vec4(a_position, 1.0); }",
            fsCode = "#version 450\nout vec4 o_color;\nvoid main() { o_color = vec4(1.0, 0.0, 0.0, 1.0); }", name = "red"
        )
        draw(target, red)
        array.copyTo(0, read)
        assertColor(ColorRGBa(1.0, 0.0, 0.0, 1.0), first(), "layer 0 of the array texture, drawn to")
        array.copyTo(1, read)
        assertColor(halved(1), first(), "layer 1 of the array texture, after the draw")
    }

    @Test
    fun `samplers of all kinds sample black when nothing is bound`() {
        val samplers = listOf("sampler2DArray" to "vec3(0.5)", "samplerCube" to "vec3(1.0, 0.0, 0.0)", "sampler3D" to "vec3(0.5)", "samplerCubeArray" to "vec4(1.0, 0.0, 0.0, 0.0)")
        for ((type, coordinate) in samplers) {
            val result = sample(1, "uniform $type p_t0;\nout vec4 o_color;\nvoid main() { o_color = texture(p_t0, $coordinate); }", null)
            assertColor(ColorRGBa.BLACK, result(0), type)
        }
    }

    @Test
    fun `layers of volume textures are drawn to all at once`() {
        val volume = volumeTexture(2, 2, 3, ColorFormat.RGBa, ColorType.FLOAT32, 1)
        volume.fill(ColorRGBa.TRANSPARENT)
        val target = renderTarget(2, 2, 1.0) {}
        target.attachLayered(volume, 0)
        val shader = Shader.createFromCode(
            vsCode = "#version 450\n#extension GL_ARB_shader_viewport_layer_array : require\nin vec3 a_position;\nflat out int v_layer;\nvoid main() { gl_Position = vec4(a_position, 1.0); gl_Layer = gl_InstanceIndex; v_layer = gl_InstanceIndex; }",
            fsCode = "#version 450\nflat in int v_layer;\nout vec4 o_color;\nvoid main() { o_color = vec4(float(v_layer) / 16.0, 0.5, 1.0, 1.0); }",
            name = "slices"
        )
        draw(target, shader, instances = 3)
        val data = ByteBuffer.allocateDirect(2 * 2 * 16).order(ByteOrder.nativeOrder())
        volume.read(2, data)
        assertColor(layerColor(2), ColorRGBa(data.getFloat(0).toDouble(), data.getFloat(4).toDouble(), data.getFloat(8).toDouble(), data.getFloat(12).toDouble()), "slice 2")
    }

    @Test
    fun `single sides of cubemaps and slices of volumes are written as 2D images`() {
        val cube = cubemap(2, ColorFormat.RGBa, ColorType.FLOAT32, 1, session = null)
        val volume = volumeTexture(2, 2, 3, ColorFormat.RGBa, ColorType.FLOAT32, 1)
        // compute styles have no bindings of sides and slices, compute shaders do
        val shader = ComputeShader.fromCode(
            """
            #version 450
            layout(local_size_x = 2, local_size_y = 2) in;
            layout(rgba32f) uniform writeonly image2D p_side;
            layout(rgba32f) uniform writeonly image2D p_slice;
            void main() {
                ivec2 p = ivec2(gl_GlobalInvocationID.xy);
                imageStore(p_side, p, vec4(5.0 / 16.0, 0.5, 1.0, 1.0));
                imageStore(p_slice, p, vec4(7.0 / 16.0, 0.5, 1.0, 1.0));
            }
            """.trimIndent(), "sides-and-slices"
        )
        shader.image("p_side", 0, CubemapLayerImageBinding(cube, CubemapSide.NEGATIVE_Z, 0, ImageAccess.WRITE))
        shader.image("p_slice", 1, VolumeTextureLayerImageBinding(volume, 2, 0, ImageAccess.WRITE))
        shader.execute(1, 1, 1)
        val read = colorBuffer(2, 2, type = ColorType.FLOAT32)
        val data = ByteBuffer.allocateDirect(2 * 2 * 16).order(ByteOrder.nativeOrder())
        cube.copyTo(read, CubemapSide.NEGATIVE_Z)
        read.read(data, ColorFormat.RGBa, ColorType.FLOAT32)
        assertColor(layerColor(5), ColorRGBa(data.getFloat(0).toDouble(), data.getFloat(4).toDouble(), data.getFloat(8).toDouble(), data.getFloat(12).toDouble()), "-Z side")
        volume.read(2, data)
        assertColor(layerColor(7), ColorRGBa(data.getFloat(0).toDouble(), data.getFloat(4).toDouble(), data.getFloat(8).toDouble(), data.getFloat(12).toDouble()), "slice 2")
    }
}
