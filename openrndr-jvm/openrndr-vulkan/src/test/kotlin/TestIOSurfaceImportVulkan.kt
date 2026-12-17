import org.lwjgl.system.JNI
import org.lwjgl.system.MemoryStack.stackPush
import org.lwjgl.system.MemoryUtil.memByteBuffer
import org.lwjgl.system.MemoryUtil.memGetAddress
import org.lwjgl.system.macosx.MacOSXLibrary
import org.openrndr.draw.*
import org.openrndr.internal.Driver
import org.openrndr.internal.vulkan.DriverVulkan
import org.openrndr.math.Vector2
import org.openrndr.math.Vector3
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * IOSurfaces are imported as color buffers that sample the IOSurface itself: the planes of NV12, P010 and BGRA pixel
 * buffers, as the decoders of VideoToolbox make them. The first row of a plane is the row read first.
 */
class TestIOSurfaceImportVulkan {
    private lateinit var driver: DriverVulkan
    private val mac = System.getProperty("os.name").lowercase().contains("mac")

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

    /** a pixel buffer of CoreVideo that is backed by an IOSurface */
    private class PixelBuffer(val width: Int, val height: Int, pixelFormat: Int) : AutoCloseable {
        private val coreFoundation = MacOSXLibrary.create("/System/Library/Frameworks/CoreFoundation.framework/CoreFoundation")
        private val coreVideo = MacOSXLibrary.create("/System/Library/Frameworks/CoreVideo.framework/CoreVideo")
        private fun cf(name: String) = coreFoundation.getFunctionAddress(name)
        private fun cv(name: String) = coreVideo.getFunctionAddress(name)

        private val pixelBuffer: Long
        val ioSurface: Long

        init {
            val attributes = dictionary()
            val surfaceProperties = dictionary()
            JNI.invokePPPV(
                attributes, memGetAddress(cv("kCVPixelBufferIOSurfacePropertiesKey")), surfaceProperties,
                cf("CFDictionarySetValue")
            )
            pixelBuffer = stackPush().use { stack ->
                val out = stack.mallocPointer(1)
                val result = JNI.invokePPPPPPP(
                    0L, width.toLong(), height.toLong(), pixelFormat.toLong(), attributes, out.address(),
                    cv("CVPixelBufferCreate")
                )
                check(result.toInt() == 0) { "CVPixelBufferCreate failed: $result" }
                out[0]
            }
            JNI.invokePV(surfaceProperties, cf("CFRelease"))
            JNI.invokePV(attributes, cf("CFRelease"))
            ioSurface = JNI.invokePP(pixelBuffer, cv("CVPixelBufferGetIOSurface"))
            check(ioSurface != 0L) { "the pixel buffer has no IOSurface" }
        }

        private fun dictionary() = JNI.invokePPPPP(
            0L, 0L, cf("kCFTypeDictionaryKeyCallBacks"), cf("kCFTypeDictionaryValueCallBacks"),
            cf("CFDictionaryCreateMutable")
        )

        /** writes the rows of [plane], of [bytesPerPixel] bytes a pixel, with the bytes [value] gives for x, y and byte */
        fun write(plane: Int, planeWidth: Int, planeHeight: Int, bytesPerPixel: Int, planar: Boolean = true, value: (Int, Int, Int) -> Int) {
            JNI.invokePPP(pixelBuffer, 0L, cv("CVPixelBufferLockBaseAddress"))
            val base: Long
            val bytesPerRow: Int
            if (planar) {
                base = JNI.invokePPP(pixelBuffer, plane.toLong(), cv("CVPixelBufferGetBaseAddressOfPlane"))
                bytesPerRow = JNI.invokePPP(pixelBuffer, plane.toLong(), cv("CVPixelBufferGetBytesPerRowOfPlane")).toInt()
            } else {
                base = JNI.invokePP(pixelBuffer, cv("CVPixelBufferGetBaseAddress"))
                bytesPerRow = JNI.invokePP(pixelBuffer, cv("CVPixelBufferGetBytesPerRow")).toInt()
            }
            val bytes = memByteBuffer(base, bytesPerRow * planeHeight)
            for (y in 0 until planeHeight) for (x in 0 until planeWidth) for (b in 0 until bytesPerPixel) {
                bytes.put(y * bytesPerRow + x * bytesPerPixel + b, value(x, y, b).toByte())
            }
            JNI.invokePPP(pixelBuffer, 0L, cv("CVPixelBufferUnlockBaseAddress"))
        }

        override fun close() = JNI.invokePV(pixelBuffer, cf("CFRelease"))
    }

    private fun fourCC(code: String) = code.fold(0) { value, c -> (value shl 8) or c.code }

    private fun read(colorBuffer: ColorBuffer): ByteBuffer {
        val size = colorBuffer.width * colorBuffer.height * colorBuffer.format.componentCount * colorBuffer.type.componentSize
        return ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder()).also { colorBuffer.read(it) }
    }

    private val vertexShader = """
        #version 450
        in vec3 a_position;
        void main() { gl_Position = vec4(a_position, 1.0); }
    """.trimIndent()

    private val fragmentShader = """
        #version 450
        uniform sampler2D p_luma;
        uniform sampler2D p_chroma;
        uniform vec2 p_size;
        out vec4 o_color;
        void main() {
            vec2 uv = gl_FragCoord.xy / p_size;
            o_color = vec4(texture(p_luma, uv).r, texture(p_chroma, uv).rg, 1.0);
        }
    """.trimIndent()

    private val screen by lazy {
        vertexBuffer(vertexFormat { position(3) }, 6).apply {
            put {
                write(Vector3(-1.0, -1.0, 0.0)); write(Vector3(1.0, -1.0, 0.0)); write(Vector3(1.0, 1.0, 0.0))
                write(Vector3(-1.0, -1.0, 0.0)); write(Vector3(1.0, 1.0, 0.0)); write(Vector3(-1.0, 1.0, 0.0))
            }
        }
    }

    /** the planes drawn at the size of the chroma plane, luma in red and chroma in green and blue, as bytes */
    private fun sampled(luma: ColorBuffer, chroma: ColorBuffer): ByteBuffer {
        luma.filter(MinifyingFilter.NEAREST, MagnifyingFilter.NEAREST)
        chroma.filter(MinifyingFilter.NEAREST, MagnifyingFilter.NEAREST)
        val target = renderTarget(chroma.width, chroma.height, 1.0) { colorBuffer(type = ColorType.UINT8) }
        val shader = Shader.createFromCode(vsCode = vertexShader, fsCode = fragmentShader, name = "planes")
        shader.uniform("p_size", Vector2(chroma.width.toDouble(), chroma.height.toDouble()))
        shader.textureBindings[0] = luma
        shader.textureBindings[1] = chroma
        shader.uniform("p_luma", 0)
        shader.uniform("p_chroma", 1)
        target.bind()
        driver.setState(DrawStyle(blendMode = BlendMode.REPLACE))
        driver.drawVertexBuffer(shader, listOf(screen), DrawPrimitive.TRIANGLES, 0, 6)
        target.unbind()
        return read(target.colorBuffer(0))
    }

    @Test
    fun `the planes of an NV12 IOSurface are imported and sampled without a copy`() {
        if (!mac) return
        val importer = assertNotNull((driver as IOSurfaceImporterFactory).createIOSurfaceImporter())
        PixelBuffer(16, 8, fourCC("420v")).use { buffer ->
            buffer.write(0, 16, 8, 1) { x, y, _ -> 16 + x * 8 + y }
            buffer.write(1, 8, 4, 2) { x, y, b -> if (b == 0) 32 + x * 16 else 64 + y * 32 }

            val luma = assertNotNull(importer.import(buffer.ioSurface, 0))
            val chroma = assertNotNull(importer.import(buffer.ioSurface, 1))
            assertEquals(listOf(16, 8, ColorFormat.R, ColorType.UINT8), listOf(luma.width, luma.height, luma.format, luma.type))
            assertEquals(listOf(8, 4, ColorFormat.RG, ColorType.UINT8), listOf(chroma.width, chroma.height, chroma.format, chroma.type))
            assertSame(luma, importer.import(buffer.ioSurface, 0), "a plane is imported once")
            assertNull(importer.import(buffer.ioSurface, 2), "NV12 has two planes")

            val lumaBytes = read(luma)
            val chromaBytes = read(chroma)
            for (y in 0 until 8) for (x in 0 until 16) {
                assertEquals(16 + x * 8 + y, lumaBytes.get(y * 16 + x).toInt() and 0xff, "luma at $x, $y")
            }
            for (y in 0 until 4) for (x in 0 until 8) {
                assertEquals(32 + x * 16, chromaBytes.get((y * 8 + x) * 2).toInt() and 0xff, "cb at $x, $y")
                assertEquals(64 + y * 32, chromaBytes.get((y * 8 + x) * 2 + 1).toInt() and 0xff, "cr at $x, $y")
            }

            // the luma texel at the centre of chroma texel (x, y) is (2x + 1, 2y + 1)
            val drawn = sampled(luma, chroma)
            for (y in 0 until 4) for (x in 0 until 8) {
                val i = (y * 8 + x) * 4
                assertEquals(16 + (2 * x + 1) * 8 + 2 * y + 1, drawn.get(i).toInt() and 0xff, "sampled luma at $x, $y")
                assertEquals(32 + x * 16, drawn.get(i + 1).toInt() and 0xff, "sampled cb at $x, $y")
                assertEquals(64 + y * 32, drawn.get(i + 2).toInt() and 0xff, "sampled cr at $x, $y")
            }

            // the color buffers are the IOSurface: what is written to it later is sampled, without importing again
            driver.flush()
            buffer.write(0, 16, 8, 1) { x, y, _ -> 255 - x * 8 - y }
            buffer.write(1, 8, 4, 2) { x, y, b -> if (b == 0) 200 - x * 16 else 250 - y * 32 }
            val again = sampled(luma, chroma)
            for (y in 0 until 4) for (x in 0 until 8) {
                val i = (y * 8 + x) * 4
                assertEquals(255 - (2 * x + 1) * 8 - 2 * y - 1, again.get(i).toInt() and 0xff, "luma written later at $x, $y")
                assertEquals(200 - x * 16, again.get(i + 1).toInt() and 0xff, "cb written later at $x, $y")
                assertEquals(250 - y * 32, again.get(i + 2).toInt() and 0xff, "cr written later at $x, $y")
            }
            importer.close()
        }
    }

    @Test
    fun `the planes of a P010 IOSurface are imported with 16 bit samples`() {
        if (!mac) return
        val importer = assertNotNull((driver as IOSurfaceImporterFactory).createIOSurfaceImporter())
        PixelBuffer(16, 8, fourCC("x420")).use { buffer ->
            // 10 bit samples in the most significant bits, little endian
            buffer.write(0, 16, 8, 2) { x, y, b -> ((64 + x * 40 + y) shl 6 shr (8 * b)) and 0xff }
            buffer.write(1, 8, 4, 4) { x, y, b -> ((if (b < 2) 100 + x * 100 else 200 + y * 200) shl 6 shr (8 * (b % 2))) and 0xff }
            val luma = assertNotNull(importer.import(buffer.ioSurface, 0))
            val chroma = assertNotNull(importer.import(buffer.ioSurface, 1))
            assertEquals(listOf(ColorFormat.R, ColorType.UINT16), listOf(luma.format, luma.type))
            assertEquals(listOf(ColorFormat.RG, ColorType.UINT16), listOf(chroma.format, chroma.type))
            val lumaSamples = read(luma).asShortBuffer()
            val chromaSamples = read(chroma).asShortBuffer()
            for (y in 0 until 8) for (x in 0 until 16) {
                assertEquals((64 + x * 40 + y) shl 6, lumaSamples.get(y * 16 + x).toInt() and 0xffff, "luma at $x, $y")
            }
            for (y in 0 until 4) for (x in 0 until 8) {
                assertEquals((100 + x * 100) shl 6, chromaSamples.get((y * 8 + x) * 2).toInt() and 0xffff, "cb at $x, $y")
                assertEquals((200 + y * 200) shl 6, chromaSamples.get((y * 8 + x) * 2 + 1).toInt() and 0xffff, "cr at $x, $y")
            }
            importer.close()
        }
    }

    @Test
    fun `a BGRA IOSurface is imported`() {
        if (!mac) return
        val importer = assertNotNull((driver as IOSurfaceImporterFactory).createIOSurfaceImporter())
        PixelBuffer(8, 4, fourCC("BGRA")).use { buffer ->
            buffer.write(0, 8, 4, 4, planar = false) { x, y, b -> listOf(x * 16, y * 32, 77, 255)[b] }
            val color = assertNotNull(importer.import(buffer.ioSurface, 0))
            assertEquals(listOf(8, 4, ColorFormat.BGRa, ColorType.UINT8), listOf(color.width, color.height, color.format, color.type))
            val bytes = ByteBuffer.allocateDirect(8 * 4 * 4).order(ByteOrder.nativeOrder())
            color.read(bytes, ColorFormat.RGBa, ColorType.UINT8)
            for (y in 0 until 4) for (x in 0 until 8) {
                val i = (y * 8 + x) * 4
                assertEquals(
                    listOf(77, y * 32, x * 16, 255), List(4) { bytes.get(i + it).toInt() and 0xff }, "red, green, blue and alpha at $x, $y"
                )
            }
            importer.close()
        }
    }

    @Test
    fun `actions run when the GPU has finished the work that samples an IOSurface`() {
        if (!mac) return
        val importer = assertNotNull((driver as IOSurfaceImporterFactory).createIOSurfaceImporter())
        PixelBuffer(16, 8, fourCC("420v")).use { buffer ->
            val luma = assertNotNull(importer.import(buffer.ioSurface, 0))
            val chroma = assertNotNull(importer.import(buffer.ioSurface, 1))
            luma.filter(MinifyingFilter.NEAREST, MagnifyingFilter.NEAREST)
            chroma.filter(MinifyingFilter.NEAREST, MagnifyingFilter.NEAREST)
            val target = renderTarget(8, 4, 1.0) { colorBuffer() }
            val shader = Shader.createFromCode(vsCode = vertexShader, fsCode = fragmentShader, name = "planes")
            shader.textureBindings[0] = luma
            shader.textureBindings[1] = chroma
            shader.uniform("p_luma", 0)
            shader.uniform("p_chroma", 1)
            shader.uniform("p_size", Vector2(8.0, 4.0))
            target.bind()
            driver.setState(DrawStyle(blendMode = BlendMode.REPLACE))
            driver.drawVertexBuffer(shader, listOf(screen), DrawPrimitive.TRIANGLES, 0, 6)
            target.unbind()

            var ran = false
            importer.runWhenGpuFinished { ran = true }
            assertTrue(!ran, "the draw is recorded, not finished")
            driver.flush()
            importer.update()
            assertTrue(ran, "the action ran after the GPU finished")

            // closing runs what is pending
            var ranOnClose = false
            target.bind()
            driver.drawVertexBuffer(shader, listOf(screen), DrawPrimitive.TRIANGLES, 0, 6)
            target.unbind()
            importer.runWhenGpuFinished { ranOnClose = true }
            importer.close()
            assertTrue(ranOnClose, "closing waits for the GPU")
        }
    }
}
