import org.openrndr.color.ColorRGBa
import org.openrndr.draw.*
import org.openrndr.internal.Driver
import org.openrndr.internal.vulkan.CacheVulkan
import org.openrndr.internal.vulkan.DriverVulkan
import org.openrndr.internal.vulkan.ShaderCompilerVulkan
import org.openrndr.math.Vector3
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** SPIR-V and the data of the pipeline cache are kept between runs and read again */
class TestCacheVulkan {
    private val before = CacheVulkan.directory
    private lateinit var directory: File

    @BeforeTest
    fun setup() {
        directory = Files.createTempDirectory("openrndr-vulkan-cache").toFile()
        CacheVulkan.directory = directory
    }

    @AfterTest
    fun teardown() {
        CacheVulkan.directory = before
        directory.deleteRecursively()
    }

    private val source = """
        #version 450
        uniform vec4 p_color;
        out vec4 o_color;
        void main() { o_color = p_color; }
    """.trimIndent()

    private fun bytes(buffer: java.nio.ByteBuffer) = ByteArray(buffer.remaining()).also { buffer.duplicate().get(it) }

    @Test
    fun `SPIR-V is read from the cache instead of compiled again`() {
        val first = ShaderCompilerVulkan().use { compiler ->
            compiler.compile(source, ShaderType.FRAGMENT, "first").also { assertEquals(1, compiler.compiles) }
        }
        ShaderCompilerVulkan().use { compiler ->
            val second = compiler.compile(source, ShaderType.FRAGMENT, "second")
            assertEquals(0, compiler.compiles)
            assertEquals(1, compiler.cacheHits)
            assertTrue(bytes(first).contentEquals(bytes(second)))
            // other sources and other types of shader are compiled
            compiler.compile(source.replace("p_color", "p_other"), ShaderType.FRAGMENT, "other")
            assertEquals(1, compiler.compiles)
        }
    }

    @Test
    fun `SPIR-V that isn't SPIR-V is compiled again`() {
        ShaderCompilerVulkan().use { it.compile(source, ShaderType.FRAGMENT, "first") }
        val files = directory.resolve("spirv").listFiles()!!
        assertEquals(1, files.size)
        files[0].writeBytes(ByteArray(64) { 1 })
        ShaderCompilerVulkan().use { compiler ->
            compiler.compile(source, ShaderType.FRAGMENT, "again")
            assertEquals(1, compiler.compiles)
        }
    }

    @Test
    fun `nothing is cached when caching is off`() {
        CacheVulkan.directory = null
        ShaderCompilerVulkan().use { it.compile(source, ShaderType.FRAGMENT, "first") }
        ShaderCompilerVulkan().use { compiler ->
            compiler.compile(source, ShaderType.FRAGMENT, "second")
            assertEquals(1, compiler.compiles)
        }
        assertTrue(directory.listFiles()!!.isEmpty())
    }

    private fun drawWithNewDriver(): Int {
        val driver = DriverVulkan()
        Driver.driver = driver
        try {
            val read = driver.device.pipelineCacheReadSize
            val target = renderTarget(8, 8, 1.0) { colorBuffer() }
            val quad = vertexBuffer(vertexFormat { position(3) }, 3).apply {
                put { write(Vector3(-1.0, -1.0, 0.0)); write(Vector3(3.0, -1.0, 0.0)); write(Vector3(-1.0, 3.0, 0.0)) }
            }
            val drawer = Drawer(driver)
            drawer.isolatedWithTarget(target) {
                drawer.shadeStyle = shadeStyle { fragmentTransform = "x_fill = vec4(1.0, 0.0, 0.0, 1.0);" }
                drawer.vertexBuffer(quad, DrawPrimitive.TRIANGLES)
            }
            val pixels = target.colorBuffer(0).shadow.apply { download() }
            assertEquals(ColorRGBa.RED.r, pixels[4, 4].r, 0.01)
            return read
        } finally {
            driver.close()
            Driver.driver = null
        }
    }

    @Test
    fun `the data of the pipeline cache is kept when the driver closes and read by the next`() {
        assertEquals(0, drawWithNewDriver())
        val kept = directory.resolve("pipelines").listFiles()!!
        assertEquals(1, kept.size)
        assertTrue(kept[0].length() > 0)
        // lavapipe keeps no pipelines, the data it gives is 20 bytes of a header of 32, which is not read
        val size = kept[0].length().toInt()
        assertEquals(if (size >= 32) size else 0, drawWithNewDriver())
    }

    @Test
    fun `data of another device is not read`() {
        drawWithNewDriver()
        val kept = directory.resolve("pipelines").listFiles()!!.single()
        val data = kept.readBytes()
        // the vendor in the header
        data[8] = (data[8] + 1).toByte()
        kept.writeBytes(data)
        assertEquals(0, drawWithNewDriver())
    }
}
