import org.openrndr.draw.ColorBuffer
import org.openrndr.draw.ColorFormat
import org.openrndr.draw.ColorType
import org.openrndr.draw.ShadeStyle
import org.openrndr.draw.ShadeStyleFilter
import org.openrndr.draw.colorBuffer
import org.openrndr.draw.glslParameter
import org.openrndr.draw.resolveDynamicParameters
import org.openrndr.draw.shadeStyle
import org.openrndr.internal.gl3.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Shade styles list the GLSL extensions their code uses, the stages enable them straight after `#version`: GLSL ES
 * takes `#extension` directives nowhere else, and the preambles of a shade style come after declarations
 */
class TestShadeStyleExtensionsGL3 : AbstractApplicationTestFixture() {
    private val size = 4
    private val buffers = mutableListOf<ColorBuffer>()

    @AfterTest
    fun destroyBuffers() {
        buffers.forEach { it.destroy() }
        buffers.clear()
    }

    private fun target() = colorBuffer(size, size, 1.0, ColorFormat.RGBa, ColorType.FLOAT32).also { buffers += it }

    /** the red channel of the result of filtering with [style] */
    private fun filter(style: ShadeStyle): List<Double> {
        val source = target()
        val target = target()
        ShadeStyleFilter(style).apply(source, target)
        val data = ByteBuffer.allocateDirect(size * size * 16).order(ByteOrder.nativeOrder())
        target.read(data)
        return List(size * size) { data.getFloat(it * 16).toDouble() }
    }

    private fun assertValues(expected: Double, actual: List<Double>) {
        for ((index, value) in actual.withIndex()) {
            assertTrue(abs(expected - value) < 1E-4, "value $index: expected $expected, was $value")
        }
    }

    /** conservative depth is an extension of OpenGL ES and of OpenGL before 4.2, with a name for each */
    private val conservativeDepth = listOf("GL_EXT_conservative_depth", "GL_ARB_conservative_depth")

    @Test
    fun `the code of a shade style uses the extensions it lists`() {
        val style = shadeStyle {
            extensions = conservativeDepth
            fragmentPreamble = "layout(depth_less) out highp float gl_FragDepth;"
            fragmentTransform = "x_fill = vec4(0.5, 0.0, 0.0, 1.0); gl_FragDepth = gl_FragCoord.z;"
        }
        assertValues(0.5, filter(style))
    }

    @Test
    fun `an extension the driver does not know is not an error`() {
        val style = shadeStyle {
            extensions = listOf("GL_OPENRNDR_no_such_extension")
            fragmentTransform = "x_fill = vec4(0.25, 0.0, 0.0, 1.0);"
        }
        assertValues(0.25, filter(style))
    }

    @Test
    fun `a composition has the extensions of its members`() {
        val depth = shadeStyle {
            extensions = conservativeDepth
            fragmentPreamble = "layout(depth_less) out highp float gl_FragDepth;"
            fragmentTransform = "gl_FragDepth = gl_FragCoord.z;"
        }
        val red = shadeStyle {
            extensions = listOf("GL_EXT_conservative_depth", "GL_OPENRNDR_no_such_extension")
            fragmentTransform = "x_fill = vec4(0.75, 0.0, 0.0, 1.0);"
        }
        val composed = depth + red
        assertValues(0.75, filter(composed))
        assertEquals(conservativeDepth + "GL_OPENRNDR_no_such_extension", composed.extensions)
    }

    @Test
    fun `a shade style with dynamic parameters keeps its extensions`() {
        val style = shadeStyle {
            extensions = conservativeDepth
            fragmentPreamble = "layout(depth_less) out highp float gl_FragDepth;"
            fragmentTransform = "x_fill = vec4(p_level, 0.0, 0.0, 1.0); gl_FragDepth = gl_FragCoord.z;"
            parameter("level", glslParameter<Double>("0.125"))
        }
        assertEquals(conservativeDepth, style.resolveDynamicParameters().extensions)
        assertValues(0.125, filter(style))
    }

    @Test
    fun `only names are taken as extensions`() {
        assertFailsWith<IllegalArgumentException> {
            shadeStyle { extensions = listOf("GL_EXT_conservative_depth : require") }
        }
        assertFailsWith<IllegalArgumentException> { shadeStyle { extensions = listOf("") } }
    }
}
