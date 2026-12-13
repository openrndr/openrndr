import org.openrndr.color.ColorRGBa
import org.openrndr.draw.*
import org.openrndr.internal.Driver
import org.openrndr.internal.vulkan.DriverVulkan
import org.openrndr.math.Vector2
import org.openrndr.math.Vector3
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Textures are bound to units and sampled as in OpenGL: the bottom row of a color buffer is at v = 0, samplers use the
 * filters and wrap modes of their color buffers and the units sampler uniforms choose
 */
class TestTexturesVulkan {
    private lateinit var driver: DriverVulkan
    private val size = 32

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

    private val vertexShader = """
        #version 450
        in vec3 a_position;
        void main() { gl_Position = vec4(a_position, 1.0); }
    """.trimIndent()

    /** samples p_a at the position of the pixel times p_scale, adds p_b when p_useB is set */
    private val fragmentShader = """
        #version 450
        uniform sampler2D p_a;
        uniform sampler2D p_b;
        uniform vec2 p_size;
        uniform float p_scale;
        uniform int p_useB;
        out vec4 o_color;
        void main() {
            vec2 uv = gl_FragCoord.xy / p_size * p_scale;
            o_color = p_useB == 1 ? texture(p_b, uv) : texture(p_a, uv);
        }
    """.trimIndent()

    private fun shader() = Shader.createFromCode(vsCode = vertexShader, fsCode = fragmentShader, name = "textures").apply {
        uniform("p_size", Vector2(size.toDouble(), size.toDouble()))
        uniform("p_scale", 1.0)
        uniform("p_useB", 0)
    }

    private val screen by lazy {
        vertexBuffer(vertexFormat { position(3) }, 6).apply {
            put {
                write(Vector3(-1.0, -1.0, 0.0)); write(Vector3(1.0, -1.0, 0.0)); write(Vector3(1.0, 1.0, 0.0))
                write(Vector3(-1.0, -1.0, 0.0)); write(Vector3(1.0, 1.0, 0.0)); write(Vector3(-1.0, 1.0, 0.0))
            }
        }
    }

    /** a 2x2 texture with red and green in the bottom row and blue and white in the top row */
    private fun checker(filter: MagnifyingFilter = MagnifyingFilter.NEAREST): ColorBuffer {
        val texture = colorBuffer(2, 2, type = ColorType.FLOAT32)
        val data = ByteBuffer.allocateDirect(2 * 2 * 16).order(ByteOrder.nativeOrder())
        listOf(ColorRGBa.RED, ColorRGBa.GREEN, ColorRGBa.BLUE, ColorRGBa.WHITE).forEach {
            data.putFloat(it.r.toFloat()).putFloat(it.g.toFloat()).putFloat(it.b.toFloat()).putFloat(it.alpha.toFloat())
        }
        data.flip()
        texture.writeBuffer(data)
        texture.filter(if (filter == MagnifyingFilter.NEAREST) MinifyingFilter.NEAREST else MinifyingFilter.LINEAR, filter)
        return texture
    }

    private fun target() = renderTarget(size, size, 1.0) { colorBuffer(type = ColorType.FLOAT32) }

    private fun draw(target: RenderTarget, shader: Shader) {
        target.bind()
        driver.setState(DrawStyle(blendMode = BlendMode.REPLACE))
        driver.drawVertexBuffer(shader, listOf(screen), DrawPrimitive.TRIANGLES, 0, 6)
        target.unbind()
    }

    private fun pixels(colorBuffer: ColorBuffer): (Int, Int) -> ColorRGBa {
        val data = ByteBuffer.allocateDirect(size * size * 16).order(ByteOrder.nativeOrder())
        colorBuffer.read(data, ColorFormat.RGBa, ColorType.FLOAT32)
        return { x, y ->
            val i = (y * size + x) * 16
            ColorRGBa(data.getFloat(i).toDouble(), data.getFloat(i + 4).toDouble(), data.getFloat(i + 8).toDouble(), data.getFloat(i + 12).toDouble())
        }
    }

    private fun assertColor(expected: ColorRGBa, actual: ColorRGBa, what: String) {
        assertTrue(
            abs(expected.r - actual.r) < 1E-3 && abs(expected.g - actual.g) < 1E-3 &&
                    abs(expected.b - actual.b) < 1E-3 && abs(expected.alpha - actual.alpha) < 1E-3,
            "$what: expected $expected, got $actual"
        )
    }

    @Test
    fun `the bottom row of a texture is at v = 0`() {
        val target = target()
        val shader = shader()
        shader.textureBindings[0] = checker()
        draw(target, shader)
        val pixel = pixels(target.colorBuffer(0))
        assertColor(ColorRGBa.RED, pixel(8, 8), "bottom left")
        assertColor(ColorRGBa.GREEN, pixel(24, 8), "bottom right")
        assertColor(ColorRGBa.BLUE, pixel(8, 24), "top left")
        assertColor(ColorRGBa.WHITE, pixel(24, 24), "top right")
    }

    @Test
    fun `samplers follow the filters and wrap modes of the color buffer`() {
        val target = target()
        val shader = shader()
        val texture = checker(MagnifyingFilter.LINEAR)
        shader.textureBindings[0] = texture
        draw(target, shader)
        val center = pixels(target.colorBuffer(0))(size / 2, size / 2)
        assertTrue(center.r in 0.2..0.8 && center.g in 0.2..0.8 && center.b in 0.2..0.8, "linear filtering mixes texels: $center")

        // at twice the scale, x = 1.28 repeats to 0.28, in the first texel, and clamps to the second
        texture.filter(MinifyingFilter.NEAREST, MagnifyingFilter.NEAREST)
        shader.uniform("p_scale", 2.0)
        texture.wrapU = WrapMode.REPEAT
        draw(target, shader)
        assertColor(ColorRGBa.RED, pixels(target.colorBuffer(0))(20, 4), "repeated")
        texture.wrapU = WrapMode.CLAMP_TO_EDGE
        draw(target, shader)
        assertColor(ColorRGBa.GREEN, pixels(target.colorBuffer(0))(20, 4), "clamped")
    }

    @Test
    fun `sampler uniforms choose the units`() {
        val target = target()
        val shader = shader()
        val red = colorBuffer(1, 1, type = ColorType.FLOAT32).apply { fill(ColorRGBa.RED) }
        val green = colorBuffer(1, 1, type = ColorType.FLOAT32).apply { fill(ColorRGBa.GREEN) }
        shader.textureBindings[0] = red
        shader.textureBindings[1] = green
        shader.uniform("p_a", 1)
        shader.uniform("p_b", 0)
        draw(target, shader)
        assertColor(ColorRGBa.GREEN, pixels(target.colorBuffer(0))(16, 16), "p_a samples unit 1")
        shader.uniform("p_useB", 1)
        draw(target, shader)
        assertColor(ColorRGBa.RED, pixels(target.colorBuffer(0))(16, 16), "p_b samples unit 0")
    }

    @Test
    fun `unbound samplers sample opaque black`() {
        val target = target()
        target.bind(); driver.clear(ColorRGBa.WHITE); target.unbind()
        draw(target, shader())
        assertColor(ColorRGBa.BLACK, pixels(target.colorBuffer(0))(16, 16), "unbound")
    }

    @Test
    fun `what is rendered to a texture is sampled`() {
        val source = target()
        val result = target()
        val shader = shader()
        shader.textureBindings[0] = source.colorBuffer(0)
        source.bind(); driver.clear(ColorRGBa.RED); source.unbind()
        draw(result, shader)
        val first = pixels(result.colorBuffer(0))(16, 16)
        // rendered to again and sampled again, in one submission
        source.bind(); driver.clear(ColorRGBa.GREEN); source.unbind()
        draw(result, shader)
        assertColor(ColorRGBa.RED, first, "first")
        assertColor(ColorRGBa.GREEN, pixels(result.colorBuffer(0))(16, 16), "second")
    }

    @Test
    fun `depth buffers are sampled`() {
        val source = renderTarget(size, size, 1.0) {
            colorBuffer(type = ColorType.FLOAT32)
            depthBuffer(DepthFormat.DEPTH32F)
        }
        source.bind(); driver.clear(ColorRGBa.BLACK); source.unbind()
        val depthShader = Shader.createFromCode(
            vsCode = "#version 450\nin vec3 a_position;\nvoid main() { gl_Position = vec4(a_position.xy, 0.25, 1.0); }",
            fsCode = "#version 450\nout vec4 o_color;\nvoid main() { o_color = vec4(1.0); }",
            name = "depth"
        )
        source.bind()
        driver.setState(DrawStyle(depthWrite = true, depthTestPass = DepthTestPass.ALWAYS))
        driver.drawVertexBuffer(depthShader, listOf(screen), DrawPrimitive.TRIANGLES, 0, 6)
        source.unbind()

        val result = target()
        val shader = shader()
        shader.textureBindings[0] = source.depthBuffer!!
        draw(result, shader)
        // clip space z of 0.25 in OpenGL's range of -1..1 is a depth of 0.625
        assertColor(ColorRGBa(0.625, 0.0, 0.0, 1.0), pixels(result.colorBuffer(0))(16, 16), "depth")
    }

    @Test
    fun `sampling a buffer of the render target that is drawn to fails`() {
        val target = target()
        val shader = shader()
        shader.textureBindings[0] = target.colorBuffer(0)
        assertFailsWith<IllegalArgumentException> { draw(target, shader) }
        target.unbind()
    }

    /** a quad over x from [x0] to [x1] of clip space at [z], all of y */
    private fun quad(x0: Double, x1: Double, z: Double) = vertexBuffer(vertexFormat { position(3) }, 6).apply {
        put {
            write(Vector3(x0, -1.0, z)); write(Vector3(x1, -1.0, z)); write(Vector3(x1, 1.0, z))
            write(Vector3(x0, -1.0, z)); write(Vector3(x1, 1.0, z)); write(Vector3(x0, 1.0, z))
        }
    }

    /**
     * Draws that don't write depth test against the depth buffer of their target and sample it, as OpenGL allows:
     * the rendering reads the depth buffer then, and writes it again for the draws that write depth
     */
    @Test
    fun `draws that don't write depth test against the depth buffer they sample`() {
        for (format in listOf(DepthFormat.DEPTH32F, DepthFormat.DEPTH32F_STENCIL8)) {
            val target = renderTarget(size, size, 1.0) { colorBuffer(type = ColorType.FLOAT32); depthBuffer(format) }
            val depth = target.depthBuffer!!
            val drawer = Drawer(driver)
            val writes = shadeStyle { fragmentTransform = "x_fill = vec4(0.0, 1.0, 0.0, 1.0);" }
            // red is the depth the draw tests against, sampled where the test passes
            val samples = shadeStyle {
                fragmentTransform = "x_fill = vec4(texelFetch(p_depth, ivec2(gl_FragCoord.xy), 0).r, 0.0, 1.0, 1.0);"
                parameter("depth", depth)
            }
            fun draw(style: ShadeStyle, vertices: VertexBuffer, depthWrite: Boolean, test: DepthTestPass) {
                drawer.view = org.openrndr.math.Matrix44.IDENTITY
                drawer.projection = org.openrndr.math.Matrix44.IDENTITY
                drawer.drawStyle.blendMode = BlendMode.REPLACE
                drawer.drawStyle.depthWrite = depthWrite
                drawer.drawStyle.depthTestPass = test
                drawer.shadeStyle = style
                drawer.vertexBuffer(vertices, DrawPrimitive.TRIANGLES)
            }
            drawer.isolatedWithTarget(target) {
                drawer.clear(ColorRGBa.BLACK)
                // the left half at clip z 0.25, a depth of 0.625, the right half stays at the cleared 1
                draw(writes, quad(-1.0, 0.0, 0.25), true, DepthTestPass.ALWAYS)
                // behind the left half, before the right
                draw(samples, quad(-1.0, 1.0, 0.75), false, DepthTestPass.LESS_OR_EQUAL)
            }
            assertColor(ColorRGBa(0.0, 1.0, 0.0, 1.0), pixels(target.colorBuffer(0))(4, 16), "$format: the left half fails the test")
            assertColor(ColorRGBa(1.0, 0.0, 1.0, 1.0), pixels(target.colorBuffer(0))(28, 16), "$format: the right half samples the cleared depth")

            drawer.isolatedWithTarget(target) {
                // depth is written again, the right half at clip z 0, a depth of 0.5, then sampled by a draw before both
                draw(writes, quad(0.0, 1.0, 0.0), true, DepthTestPass.ALWAYS)
                draw(samples, quad(-1.0, 1.0, -0.5), false, DepthTestPass.LESS_OR_EQUAL)
            }
            assertColor(ColorRGBa(0.625, 0.0, 1.0, 1.0), pixels(target.colorBuffer(0))(4, 16), "$format: the left half")
            assertColor(ColorRGBa(0.5, 0.0, 1.0, 1.0), pixels(target.colorBuffer(0))(28, 16), "$format: the right half, written again")

            drawer.isolatedWithTarget(target) {
                draw(samples, quad(-1.0, 1.0, -0.5), false, DepthTestPass.LESS_OR_EQUAL)
                // a clear between draws that sample
                target.clearDepth(1.0, 0)
                draw(samples, quad(-1.0, 1.0, -0.5), false, DepthTestPass.LESS_OR_EQUAL)
            }
            assertColor(ColorRGBa(1.0, 0.0, 1.0, 1.0), pixels(target.colorBuffer(0))(4, 16), "$format: the depth after the clear")
        }
    }

    @Test
    fun `a draw that writes depth can't sample the depth buffer it writes`() {
        val target = renderTarget(size, size, 1.0) { colorBuffer(type = ColorType.FLOAT32); depthBuffer(DepthFormat.DEPTH32F) }
        val drawer = Drawer(driver)
        assertFailsWith<IllegalArgumentException> {
            drawer.isolatedWithTarget(target) {
                drawer.drawStyle.depthWrite = true
                drawer.drawStyle.depthTestPass = DepthTestPass.LESS_OR_EQUAL
                drawer.shadeStyle = shadeStyle {
                    fragmentTransform = "x_fill = vec4(texelFetch(p_depth, ivec2(gl_FragCoord.xy), 0).r);"
                    parameter("depth", target.depthBuffer!!)
                }
                drawer.vertexBuffer(quad(-1.0, 1.0, 0.0), DrawPrimitive.TRIANGLES)
            }
        }
    }
}
