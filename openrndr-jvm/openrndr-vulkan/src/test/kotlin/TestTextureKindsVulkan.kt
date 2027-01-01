import org.openrndr.color.ColorRGBa
import org.openrndr.draw.*
import org.openrndr.internal.Driver
import org.openrndr.internal.vulkan.DriverVulkan
import org.openrndr.math.Vector3
import org.openrndr.shape.Rectangle
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Cubemaps, array textures and volume textures: how they are sampled, drawn to and copied, the cases of
 * TestTextureKindsGL3 on the Vulkan driver
 */
class TestTextureKindsVulkan {
    private lateinit var driver: DriverVulkan
    private val volumeAttachments = true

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

    private fun vs() = Driver.instance.shaderConfiguration(ShaderType.VERTEX) + """
in vec3 a_position;
void main() { gl_Position = vec4(a_position, 1.0); }
"""

    private val screen by lazy {
        vertexBuffer(vertexFormat { position(3) }, 6).apply {
            put {
                write(Vector3(-1.0, -1.0, 0.0)); write(Vector3(1.0, -1.0, 0.0)); write(Vector3(1.0, 1.0, 0.0))
                write(Vector3(-1.0, -1.0, 0.0)); write(Vector3(1.0, 1.0, 0.0)); write(Vector3(-1.0, 1.0, 0.0))
            }
        }
    }

    /** draws [fragment] to a FLOAT32 color buffer of [width] by [height] with [textures] at units 0, 1, .. */
    private fun sample(width: Int, height: Int, fragment: String, vararg textures: Texture): (Int, Int) -> ColorRGBa {
        val shader = Shader.createFromCode(vsCode = vs(), fsCode = Driver.instance.shaderConfiguration(ShaderType.FRAGMENT) + fragment, name = "texture-test")
        textures.forEachIndexed { i, t -> shader.textureBindings[i] = t }
        val target = renderTarget(width, height, 1.0) { colorBuffer(type = ColorType.FLOAT32) }
        shader.begin()
        textures.indices.forEach { shader.uniform("p_t$it", it) }
        target.bind()
        Driver.instance.setState(DrawStyle(blendMode = BlendMode.REPLACE))
        Driver.instance.drawVertexBuffer(shader, listOf(screen), DrawPrimitive.TRIANGLES, 0, 6)
        target.unbind()
        shader.end()
        val data = ByteBuffer.allocateDirect(width * height * 16).order(ByteOrder.nativeOrder())
        target.colorBuffer(0).read(data, ColorFormat.RGBa, ColorType.FLOAT32)
        return { x, y ->
            val i = (y * width + x) * 16
            ColorRGBa(data.getFloat(i).toDouble(), data.getFloat(i + 4).toDouble(), data.getFloat(i + 8).toDouble(), data.getFloat(i + 12).toDouble())
        }
    }

    /** [width] by [height] by [layers] float RGBA pixels of [color] */
    private fun pixels(width: Int, height: Int, layers: Int = 1, color: (Int, Int, Int) -> ColorRGBa): ByteBuffer {
        val data = ByteBuffer.allocateDirect(width * height * layers * 16).order(ByteOrder.nativeOrder())
        for (l in 0 until layers) for (y in 0 until height) for (x in 0 until width) {
            val c = color(x, y, l)
            data.putFloat(c.r.toFloat()).putFloat(c.g.toFloat()).putFloat(c.b.toFloat()).putFloat(c.alpha.toFloat())
        }
        return data.flip()
    }

    /** fills [target] with [color] by drawing, the OpenGL driver can't clear attachments of textures that aren't color buffers */
    private fun fill(target: RenderTarget, color: ColorRGBa) {
        val shader = Shader.createFromCode(
            vsCode = vs(),
            fsCode = Driver.instance.shaderConfiguration(ShaderType.FRAGMENT) + "\nuniform vec4 p_color;\nout vec4 o_color;\nvoid main() { o_color = p_color; }",
            name = "fill"
        )
        shader.begin()
        shader.uniform("p_color", color)
        target.bind()
        Driver.instance.setState(DrawStyle(blendMode = BlendMode.REPLACE))
        Driver.instance.drawVertexBuffer(shader, listOf(screen), DrawPrimitive.TRIANGLES, 0, 6)
        target.unbind()
        shader.end()
    }

    private fun assertColor(expected: ColorRGBa, actual: ColorRGBa, what: String) = assertTrue(
        abs(expected.r - actual.r) < 1E-3 && abs(expected.g - actual.g) < 1E-3 && abs(expected.b - actual.b) < 1E-3 &&
                abs(expected.alpha - actual.alpha) < 1E-3,
        "$what: expected $expected, got $actual"
    )

    /** the color of texel ([x], [y]) of [side]: the side in red, the texel in green and blue */
    private fun sideColor(side: Int, x: Int, y: Int) = ColorRGBa(side / 8.0, x / 4.0 + 0.125, y / 4.0 + 0.125, 1.0)

    @Test
    fun `cubemaps are sampled by direction as in the cube map tables`() {
        val cube = cubemap(2, ColorFormat.RGBa, ColorType.FLOAT32, 1, session = null)
        cube.filter(MinifyingFilter.NEAREST, MagnifyingFilter.NEAREST)
        for (side in CubemapSide.entries) {
            cube.write(side, pixels(2, 2) { x, y, _ -> sideColor(side.ordinal, x, y) })
        }
        // pixel (side * 2 + i, j) samples texel (i, j) of the side: s and t of the texel turned into a direction by
        // the tables of the specification
        val result = sample(12, 2, """
uniform samplerCube p_t0;
out vec4 o_color;
void main() {
    int side = int(gl_FragCoord.x) / 2;
    float s = (float(int(gl_FragCoord.x) % 2) + 0.5) / 2.0 * 2.0 - 1.0;
    float t = (float(int(gl_FragCoord.y)) + 0.5) / 2.0 * 2.0 - 1.0;
    vec3 d;
    if (side == 0) d = vec3(1.0, -t, -s);
    else if (side == 1) d = vec3(-1.0, -t, s);
    else if (side == 2) d = vec3(s, 1.0, t);
    else if (side == 3) d = vec3(s, -1.0, -t);
    else if (side == 4) d = vec3(s, -t, 1.0);
    else d = vec3(-s, -t, -1.0);
    o_color = texture(p_t0, d);
}
""", cube)
        for (side in 0 until 6) for (y in 0 until 2) for (x in 0 until 2) {
            assertColor(sideColor(side, x, y), result(side * 2 + x, y), "texel ($x, $y) of side $side")
        }
    }

    @Test
    fun `sides of cubemaps are drawn to with the bottom row first`() {
        val cube = cubemap(4, ColorFormat.RGBa, ColorType.FLOAT32, 1, session = null)
        cube.filter(MinifyingFilter.NEAREST, MagnifyingFilter.NEAREST)
        val target = renderTarget(4, 4, 1.0) { cubemap(cube, CubemapSide.POSITIVE_Z) }
        fill(target, ColorRGBa.BLUE)
        // the bottom half in clip space
        val shader = Shader.createFromCode(
            vsCode = vs(),
            fsCode = Driver.instance.shaderConfiguration(ShaderType.FRAGMENT) + "\nout vec4 o_color;\nvoid main() { o_color = vec4(1.0, 0.0, 0.0, 1.0); }",
            name = "bottom"
        )
        val bottom = vertexBuffer(vertexFormat { position(3) }, 6)
        bottom.put {
            write(Vector3(-1.0, -1.0, 0.0)); write(Vector3(1.0, -1.0, 0.0)); write(Vector3(1.0, 0.0, 0.0))
            write(Vector3(-1.0, -1.0, 0.0)); write(Vector3(1.0, 0.0, 0.0)); write(Vector3(-1.0, 0.0, 0.0))
        }
        shader.begin()
        target.bind()
        Driver.instance.setState(DrawStyle(blendMode = BlendMode.REPLACE))
        Driver.instance.drawVertexBuffer(shader, listOf(bottom), DrawPrimitive.TRIANGLES, 0, 6)
        target.unbind()
        shader.end()
        val copy = colorBuffer(4, 4, 1.0, type = ColorType.FLOAT32)
        cube.copyTo(copy, CubemapSide.POSITIVE_Z)
        val result = sample(4, 4, "\nuniform sampler2D p_t0;\nout vec4 o_color;\nvoid main() { o_color = texelFetch(p_t0, ivec2(gl_FragCoord.xy), 0); }", copy)
        assertColor(ColorRGBa.RED, result(1, 0), "row 0")
        assertColor(ColorRGBa.BLUE, result(1, 3), "row 3")
    }

    @Test
    fun `array textures are sampled, drawn to and copied by layer`() {
        val array = arrayTexture(2, 2, 3, ColorFormat.RGBa, ColorType.FLOAT32, 1)
        array.filterMin = MinifyingFilter.NEAREST
        array.filterMag = MagnifyingFilter.NEAREST
        for (layer in 0 until 3) array.write(layer, pixels(2, 2) { x, y, _ -> sideColor(layer, x, y) })
        val target = renderTarget(2, 2, 1.0) { arrayTexture(array, 1) }
        fill(target, ColorRGBa.GREEN)
        val result = sample(6, 2, """
uniform sampler2DArray p_t0;
out vec4 o_color;
void main() { o_color = texelFetch(p_t0, ivec3(int(gl_FragCoord.x) % 2, int(gl_FragCoord.y), int(gl_FragCoord.x) / 2), 0); }
""", array)
        for (layer in listOf(0, 2)) for (y in 0 until 2) for (x in 0 until 2) {
            assertColor(sideColor(layer, x, y), result(layer * 2 + x, y), "texel ($x, $y) of layer $layer")
        }
        assertColor(ColorRGBa.GREEN, result(2, 0), "layer 1 is drawn to")
        val copy = colorBuffer(2, 2, 1.0, type = ColorType.FLOAT32)
        array.copyTo(2, copy)
        val copied = sample(2, 2, "\nuniform sampler2D p_t0;\nout vec4 o_color;\nvoid main() { o_color = texelFetch(p_t0, ivec2(gl_FragCoord.xy), 0); }", copy)
        assertColor(sideColor(2, 1, 0), copied(1, 0), "layer 2 is copied")
    }

    @Test
    fun `volume textures are sampled and their slices are drawn to`() {
        val volume = volumeTexture(2, 2, 3, ColorFormat.RGBa, ColorType.FLOAT32, 1)
        volume.filter(MinifyingFilter.NEAREST, MagnifyingFilter.NEAREST)
        volume.write(pixels(2, 2, 3) { x, y, z -> sideColor(z, x, y) })
        if (volumeAttachments) {
            val target = renderTarget(2, 2, 1.0) { volumeTexture(volume, 2) }
            fill(target, ColorRGBa.GREEN)
        }
        val result = sample(6, 2, """
uniform sampler3D p_t0;
out vec4 o_color;
void main() { o_color = texelFetch(p_t0, ivec3(int(gl_FragCoord.x) % 2, int(gl_FragCoord.y), int(gl_FragCoord.x) / 2), 0); }
""", volume)
        for (z in 0 until 2) for (y in 0 until 2) for (x in 0 until 2) {
            assertColor(sideColor(z, x, y), result(z * 2 + x, y), "texel ($x, $y, $z)")
        }
        if (volumeAttachments) assertColor(ColorRGBa.GREEN, result(4, 1), "slice 2 is drawn to")
    }

    @Test
    fun `mipmaps of cubemaps average each side`() {
        val cube = cubemap(2, ColorFormat.RGBa, ColorType.FLOAT32, 2, session = null)
        for (side in CubemapSide.entries) cube.write(side, pixels(2, 2) { x, y, _ -> ColorRGBa(side.ordinal / 8.0, (x + 2 * y) / 4.0, 0.0, 1.0) })
        cube.generateMipmaps()
        val result = sample(1, 1, """
uniform samplerCube p_t0;
out vec4 o_color;
void main() { o_color = textureLod(p_t0, vec3(0.0, 0.0, 1.0), 1.0); }
""", cube)
        assertColor(ColorRGBa(4 / 8.0, 1.5 / 4.0, 0.0, 1.0), result(0, 0), "level 1 of +Z")
    }

    @Test
    fun `the drawer draws layers of array textures`() {
        val texture = arrayTexture(4, 4, 3, type = ColorType.UINT8)
        texture.fill(ColorRGBa.RED, 1, 0)
        texture.fill(ColorRGBa.BLUE, 2, 0)
        val target = renderTarget(16, 8, 1.0) { colorBuffer(type = ColorType.UINT8) }
        Drawer(Driver.instance).isolatedWithTarget(target) {
            ortho(target)
            clear(ColorRGBa.GREEN)
            image(texture, 1, 0.0, 0.0, 8.0, 8.0)
            image(texture, listOf(2), listOf(Rectangle(0.0, 0.0, 4.0, 4.0) to Rectangle(8.0, 0.0, 4.0, 8.0)))
        }
        val data = ByteBuffer.allocateDirect(16 * 8 * 4)
        target.colorBuffer(0).read(data, ColorFormat.RGBa, ColorType.UINT8)
        fun pixel(x: Int) = List(3) { data.get((4 * 16 + x) * 4 + it).toInt() and 0xff }
        assertEquals(listOf(listOf(255, 0, 0), listOf(0, 0, 255), listOf(0, 255, 0)), listOf(pixel(4), pixel(10), pixel(14)))
    }
}
