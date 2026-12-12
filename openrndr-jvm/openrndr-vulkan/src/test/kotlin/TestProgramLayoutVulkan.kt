import org.openrndr.draw.ShaderType
import org.openrndr.internal.vulkan.*
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals

/**
 * Stages compiled one by one get colliding bindings and locations, the program layout makes them agree
 */
class TestProgramLayoutVulkan {
    private val compiler = ShaderCompilerVulkan()

    @AfterTest
    fun close() = compiler.close()

    private val vertexShader = """
        #version 450
        in vec2 a_position;
        uniform mat4 u_viewMatrix;
        uniform sampler2D p_vertexOnly;
        uniform sampler2D p_shared;
        out vec2 v_a;
        out vec4 v_b;
        void main() {
            v_a = a_position;
            v_b = texture(p_vertexOnly, a_position) + texture(p_shared, a_position);
            gl_Position = u_viewMatrix * vec4(a_position, 0.0, 1.0);
        }
    """.trimIndent()

    // declares the inputs in another order than the vertex shader declares its outputs
    private val fragmentShader = """
        #version 450
        in vec4 v_b;
        in vec2 v_a;
        uniform vec4 p_tint;
        uniform sampler2D p_fragmentOnly;
        uniform sampler2D p_shared;
        out vec4 o_color;
        void main() { o_color = v_b * texture(p_fragmentOnly, v_a) * texture(p_shared, v_a) * p_tint; }
    """.trimIndent()

    private fun layout(fragment: String = fragmentShader) = ProgramLayoutVulkan(
        listOf(
            StageCode(ShaderType.VERTEX, compiler.compile(vertexShader, ShaderType.VERTEX, "vertex")),
            StageCode(ShaderType.FRAGMENT, compiler.compile(fragment, ShaderType.FRAGMENT, "fragment"))
        )
    )

    @Test
    fun `every resource gets a binding of its own and shared resources one binding`() {
        val layout = layout()
        val bindings = layout.bindings.map { it.binding }
        assertEquals(bindings.size, bindings.toSet().size, "${layout.bindings}")
        assertEquals(setOf(ShaderType.VERTEX, ShaderType.FRAGMENT), layout.bindings.single { it.name == "p_shared" }.stages)

        val vertexBlock = layout.defaultUniformBlockBinding(ShaderType.VERTEX)
        val fragmentBlock = layout.defaultUniformBlockBinding(ShaderType.FRAGMENT)
        assertNotEquals(vertexBlock, fragmentBlock)
        assertEquals(setOf("u_viewMatrix"), layout.defaultUniformBlocks.getValue(ShaderType.VERTEX).members.keys)
        assertEquals(setOf("p_tint"), layout.defaultUniformBlocks.getValue(ShaderType.FRAGMENT).members.keys)
    }

    @Test
    fun `the SPIR-V is changed to the bindings and locations of the layout`() {
        val layout = layout()
        for (stage in layout.stages) {
            for (resource in stage.reflection.resources) {
                assertEquals(layout.binding(resource.name), resource.binding, "${stage.type} ${resource.name}")
            }
            assertEquals(layout.defaultUniformBlockBinding(stage.type), stage.reflection.uniformBlocks.single().binding)
        }
        val outputs = layout.stages.first { it.type == ShaderType.VERTEX }.reflection.outputs.associate { it.name to it.location }
        val inputs = layout.stages.first { it.type == ShaderType.FRAGMENT }.reflection.inputs.associate { it.name to it.location }
        assertEquals(outputs, inputs)
    }

    @Test
    fun `reading what the stage before doesn't write fails`() {
        val fragment = fragmentShader.replace("in vec2 v_a;", "in vec2 v_a;\nin float v_missing;")
            .replace("* p_tint;", "* p_tint * v_missing;")
        assertFailsWith<IllegalStateException> { layout(fragment) }
    }
}
