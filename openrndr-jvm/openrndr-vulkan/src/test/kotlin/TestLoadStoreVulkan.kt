import org.openrndr.color.ColorRGBa
import org.openrndr.draw.*
import org.openrndr.internal.Driver
import org.openrndr.internal.vulkan.DriverVulkan
import org.openrndr.math.Vector3
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * the switches that leave out loads of the targets of filters and stores of depth buffers nothing reads, see
 * DriverVulkan.beginRendering
 */
class TestLoadStoreVulkan {
    private lateinit var driver: DriverVulkan

    @BeforeTest
    fun setup() {
        System.setProperty("org.openrndr.vulkan.discard_loads", "true")
        System.setProperty("org.openrndr.vulkan.discard_depth_stores", "true")
        driver = DriverVulkan()
        Driver.driver = driver
    }

    @AfterTest
    fun teardown() {
        driver.close()
        Driver.driver = null
        System.clearProperty("org.openrndr.vulkan.discard_loads")
        System.clearProperty("org.openrndr.vulkan.discard_depth_stores")
    }

    private fun red(buffer: ColorBuffer, x: Int = 0): Float {
        val data = ByteBuffer.allocateDirect(buffer.width * buffer.height * 16).order(ByteOrder.nativeOrder())
        buffer.read(data, ColorFormat.RGBa, ColorType.FLOAT32)
        return data.getFloat(x * 16)
    }

    private val halve by lazy {
        Filter(filterShaderFromCode(
            """
            uniform sampler2D tex0;
            in vec2 v_texCoord0;
            out vec4 o_color;
            void main() { o_color = texture(tex0, v_texCoord0) * 0.5; }
            """.trimIndent(), "halve"
        ))
    }

    @Test
    fun `filters don't load their targets, and clipped filters keep what they leave out`() {
        val source = colorBuffer(4, 4, 1.0, type = ColorType.FLOAT32).apply { fill(ColorRGBa(1.0, 0.0, 0.0, 1.0)) }
        val target = colorBuffer(4, 4, 1.0, type = ColorType.FLOAT32).apply { fill(ColorRGBa(0.25, 0.0, 0.0, 1.0)) }
        val before = driver.counts.loadsDiscarded
        halve.apply(source, target)
        assertEquals(before + 1, driver.counts.loadsDiscarded)
        assertEquals(0.5f, red(target))
        // a clipped filter keeps the pixels outside of its clip, its target is loaded
        target.fill(ColorRGBa(0.25, 0.0, 0.0, 1.0))
        halve.apply(source, target, org.openrndr.shape.Rectangle(2.0, 0.0, 2.0, 4.0))
        assertEquals(before + 1, driver.counts.loadsDiscarded)
        assertEquals(0.25f, red(target, 0))
        assertEquals(0.5f, red(target, 3))
    }

    private val quad by lazy {
        vertexBuffer(vertexFormat { position(3) }, 6).apply {
            put {
                write(Vector3(-1.0, -1.0, 0.0)); write(Vector3(1.0, -1.0, 0.0)); write(Vector3(1.0, 1.0, 0.0))
                write(Vector3(-1.0, -1.0, 0.0)); write(Vector3(1.0, 1.0, 0.0)); write(Vector3(-1.0, 1.0, 0.0))
            }
        }
    }

    /** clears [target] and draws a quad with the depth test on, as a pass of shadow casters */
    private fun render(drawer: Drawer, target: RenderTarget, clear: Boolean = true, z: Double = 0.0, red: Double = 1.0) {
        drawer.isolatedWithTarget(target) {
            if (clear) drawer.clear(ColorRGBa.BLACK)
            drawer.ortho(-1.0, 1.0, -1.0, 1.0, -1.0, 1.0)
            drawer.depthWrite = true
            drawer.depthTestPass = DepthTestPass.LESS_OR_EQUAL
            drawer.shadeStyle = shadeStyle { fragmentTransform = "x_fill = vec4(p_red, 0.0, 0.0, 1.0);"; parameter("red", red) }
            drawer.translate(0.0, 0.0, z)
            drawer.vertexBuffer(quad, DrawPrimitive.TRIANGLES)
        }
        driver.recorder.submit()
    }

    @Test
    fun `depth buffers that are cleared each rendering and never read are not stored after a while`() {
        val drawer = Drawer(driver)
        val target = renderTarget(4, 4, 1.0) { colorBuffer(type = ColorType.FLOAT32); depthBuffer() }
        repeat(8) { render(drawer, target) }
        assertEquals(0, driver.counts.depthStoresDiscarded)
        repeat(4) { render(drawer, target) }
        assertEquals(4, driver.counts.depthStoresDiscarded)
        assertEquals(1f, red(target.colorBuffer(0)))
    }

    @Test
    fun `depth buffers that later renderings test against or that are sampled stay stored`() {
        val drawer = Drawer(driver)
        val tested = renderTarget(4, 4, 1.0) { colorBuffer(type = ColorType.FLOAT32); depthBuffer() }
        repeat(12) {
            render(drawer, tested, z = 0.5)
            // a second rendering without a clear, behind the first: the depth of the first keeps it out
            render(drawer, tested, clear = false, z = -0.5, red = 0.25)
            assertEquals(1f, red(tested.colorBuffer(0)))
        }
        val sampled = renderTarget(4, 4, 1.0) { colorBuffer(type = ColorType.FLOAT32); depthBuffer() }
        val shown = renderTarget(4, 4, 1.0) { colorBuffer(type = ColorType.FLOAT32) }
        val showDepth = shadeStyle {
            fragmentTransform = "x_fill = vec4(texture(p_depth, vec2(0.5)).r, 0.0, 0.0, 1.0);"
            parameter("depth", sampled.depthBuffer!!)
        }
        repeat(12) {
            render(drawer, sampled)
            drawer.isolatedWithTarget(shown) {
                drawer.ortho(-1.0, 1.0, -1.0, 1.0, -1.0, 1.0)
                drawer.shadeStyle = showDepth
                drawer.vertexBuffer(quad, DrawPrimitive.TRIANGLES)
            }
            driver.recorder.submit()
            // the depth of the quad at z = 0 of clip space from -1 to 1
            assertEquals(0.5f, red(shown.colorBuffer(0)), 0.01f)
        }
        assertEquals(0, driver.counts.depthStoresDiscarded)
    }
}
