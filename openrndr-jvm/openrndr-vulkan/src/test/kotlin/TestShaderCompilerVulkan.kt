import org.openrndr.draw.ShaderType
import org.openrndr.internal.vulkan.ResourceKind
import org.openrndr.internal.vulkan.ShaderCompilationException
import org.openrndr.internal.vulkan.ShaderCompilerVulkan
import org.openrndr.internal.vulkan.reflect
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * GLSL as openrndr writes it, with uniforms outside of blocks and without bindings and locations, compiles to SPIR-V
 * and reflection tells where its uniforms, textures and inputs ended up
 */
class TestShaderCompilerVulkan {
    private val compiler = ShaderCompilerVulkan()

    @AfterTest
    fun close() = compiler.close()

    private val vertexShader = """
        #version 330 core
        in vec3 a_position;
        in vec2 a_texCoord0;
        uniform mat4 u_viewMatrix;
        uniform vec4 p_tint;
        uniform float p_scale;
        uniform sampler2D p_image;
        out vec2 v_texCoord0;
        void main() {
            v_texCoord0 = a_texCoord0 + texture(p_image, vec2(0.0)).xy * float(gl_VertexID + gl_InstanceID);
            gl_Position = u_viewMatrix * vec4(a_position * p_scale, 1.0) * p_tint.x;
        }
    """.trimIndent()

    private val fragmentShader = """
        #version 450
        in vec2 v_texCoord0;
        uniform vec4 p_tint;
        uniform sampler2D p_image;
        uniform sampler2D p_other;
        out vec4 o_color;
        void main() { o_color = texture(p_image, v_texCoord0) * texture(p_other, v_texCoord0) * p_tint; }
    """.trimIndent()

    @Test
    fun `loose uniforms are gathered in the default uniform block`() {
        val reflection = reflect(compiler.compile(vertexShader, ShaderType.VERTEX, "vertex"))
        val block = reflection.uniformBlocks.single()
        assertEquals("gl_DefaultUniformBlock", block.name)
        // std140 offsets, in the order of declaration
        assertEquals(0, block.members.getValue("u_viewMatrix").offset)
        assertEquals(64, block.members.getValue("p_tint").offset)
        assertEquals(80, block.members.getValue("p_scale").offset)
        assertEquals(84, block.size)
    }

    @Test
    fun `textures and inputs get bindings and locations`() {
        val vertex = reflect(compiler.compile(vertexShader, ShaderType.VERTEX, "vertex"))
        val image = vertex.resources.single()
        assertEquals("p_image" to ResourceKind.SAMPLED_IMAGE, image.name to image.kind)
        assertEquals(setOf(0, 1), vertex.inputs.map { it.location }.toSet())

        val fragment = reflect(compiler.compile(fragmentShader, ShaderType.FRAGMENT, "fragment"))
        val bindings = fragment.resources.map { it.binding } + fragment.uniformBlocks.map { it.binding }
        assertEquals(bindings.size, bindings.toSet().size, "bindings within a stage are unique: $fragment")
    }

    @Test
    fun `errors name the shader`() {
        val e = assertFailsWith<ShaderCompilationException> {
            compiler.compile("#version 450\nvoid main() { undefined(); }", ShaderType.FRAGMENT, "broken")
        }
        assertEquals("broken", e.name)
    }

    @Test
    fun `image atomics are found in SPIR-V`() {
        val atomic = "#version 450\nlayout(local_size_x = 1) in;\nlayout(r32ui) uniform uimage2D p_c;\nvoid main() { imageAtomicAdd(p_c, ivec2(0), 1u); }"
        val store = "#version 450\nlayout(local_size_x = 1) in;\nlayout(r32ui) uniform uimage2D p_c;\nvoid main() { imageStore(p_c, ivec2(0), uvec4(1u)); }"
        assertTrue(org.openrndr.internal.vulkan.usesImageAtomics(compiler.compile(atomic, ShaderType.COMPUTE, "atomic")))
        assertFalse(org.openrndr.internal.vulkan.usesImageAtomics(compiler.compile(store, ShaderType.COMPUTE, "store")))
    }

    @Test
    fun `source larger than the LWJGL stack compiles`() {
        // the stack of LWJGL holds 64 KiB by default, the source is not to pass through it
        val functions = (0 until 4000).joinToString("\n") { "float f$it(float x) { return x * 0.5 + $it.0; }" }
        // main comes last and calls the last function, so all of the source has to arrive
        val source = "#version 450\n$functions\nout vec4 o_color;\nvoid main() { o_color = vec4(f3999(1.0)); }\n"
        assertTrue(source.length > 128 * 1024, "the source is ${source.length} bytes")
        ShaderCompilerVulkan(cached = false).use { uncached ->
            val spirv = uncached.compile(source, ShaderType.FRAGMENT, "large")
            assertEquals(0x07230203, spirv.getInt(0))
            // the errors of a large shader are reported as those of a small one
            val error = assertFailsWith<ShaderCompilationException> {
                uncached.compile(source.replace("f3999(1.0)", "missing(1.0)"), ShaderType.FRAGMENT, "large-broken")
            }
            assertTrue("missing" in error.message!!, error.message)
        }
    }

    @Test
    fun `geometry shaders are rejected`() {
        assertFailsWith<IllegalArgumentException> {
            @Suppress("DEPRECATION")
            compiler.compile("#version 450\nvoid main() {}", ShaderType.GEOMETRY, "geometry")
        }
    }
}
