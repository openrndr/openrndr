import kotlinx.coroutines.test.runTest
import org.graphiks.webgpu.ArrayBuffer
import org.graphiks.webgpu.GPUBufferUsage
import org.graphiks.webgpu.GPUDevice
import org.graphiks.webgpu.GPUErrorFilter
import org.graphiks.webgpu.GPUVertexFormat
import org.graphiks.webgpu.GPUVertexStepMode
import org.graphiks.webgpu.descriptors.BindGroupDescriptor
import org.graphiks.webgpu.descriptors.BindGroupEntry
import org.graphiks.webgpu.descriptors.BufferBinding
import org.graphiks.webgpu.descriptors.BufferDescriptor
import org.graphiks.webgpu.descriptors.ColorTargetState
import org.graphiks.webgpu.descriptors.FragmentState
import org.graphiks.webgpu.descriptors.RenderPipelineDescriptor
import org.graphiks.webgpu.descriptors.ShaderModuleDescriptor
import org.graphiks.webgpu.descriptors.VertexAttribute
import org.graphiks.webgpu.descriptors.VertexBufferLayout
import org.graphiks.webgpu.descriptors.VertexState
import org.openrndr.color.ColorRGBa
import org.openrndr.webgpu.GlslAttribute
import org.openrndr.webgpu.GlslRewriter
import org.openrndr.webgpu.glslConstantNumbers
import org.openrndr.webgpu.RewrittenGlsl
import org.openrndr.webgpu.ShaderStageWebGPU
import org.openrndr.webgpu.ShaderTranslatorGlslangNaga
import org.openrndr.webgpu.SurfaceWebGPU
import org.openrndr.webgpu.UniformBlockLayoutWebGPU
import web.dom.document
import web.html.HTMLCanvasElement
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The rectangle shader that openrndr generates as GLSL, translated to WGSL in the browser and drawn with WebGPU.
 */
class TestGeneratedShaderWebGPU {
    @BeforeTest
    fun canvas() = useOffscreenCanvasWhereNeeded()


    private fun assertColor(expected: ColorRGBa, actual: ColorRGBa) {
        assertEquals(expected.r, actual.r, 1.0 / 255.0)
        assertEquals(expected.g, actual.g, 1.0 / 255.0)
        assertEquals(expected.b, actual.b, 1.0 / 255.0)
        assertEquals(expected.alpha, actual.alpha, 1.0 / 255.0)
    }

    private fun floats(type: String) = when (type) {
        "float" -> 1
        "vec2" -> 2
        "vec3" -> 3
        "vec4" -> 4
        else -> error("no vertex format for $type")
    }

    private fun bufferLayout(attributes: List<GlslAttribute>, stepMode: GPUVertexStepMode): VertexBufferLayout {
        var offset = 0
        val vertexAttributes = attributes.map {
            val format = when (floats(it.type)) {
                1 -> GPUVertexFormat.Float32
                2 -> GPUVertexFormat.Float32x2
                3 -> GPUVertexFormat.Float32x3
                else -> GPUVertexFormat.Float32x4
            }
            VertexAttribute(format, offset.toULong(), it.location.toUInt()).also { _ -> offset += floats(it.type) * 4 }
        }
        return VertexBufferLayout(offset.toULong(), vertexAttributes, stepMode)
    }

    private fun buffer(device: GPUDevice, data: FloatArray, usage: GPUBufferUsage) =
        device.createBuffer(BufferDescriptor((data.size * 4).toULong(), usage or GPUBufferUsage.CopyDst)).also {
            device.queue.writeBuffer(it, 0uL, ArrayBuffer.of(data))
        }

    /** the uniform block of a stage, with the values of [uniforms] by name, the other uniforms are zero */
    private fun uniformData(shader: RewrittenGlsl, uniforms: Map<String, FloatArray>): FloatArray {
        val layout = UniformBlockLayoutWebGPU(shader.uniforms)
        val data = FloatArray(layout.size / 4)
        for (uniform in shader.uniforms) {
            uniforms[uniform.name]?.copyInto(data, layout.offsets.getValue(uniform.name) / 4)
        }
        return data
    }

    @Test
    fun rewritesTheGeneratedShaders() {
        val (vertex, fragment) = GlslRewriter().rewriteProgram(generatedRectangleVertexShader, generatedRectangleFragmentShader)

        assertEquals(
            listOf("a_position", "a_normal", "a_texCoord0", "i_offset", "i_dimensions", "i_rotation", "i_fill", "i_stroke", "i_strokeWeight"),
            vertex.attributes.map { it.name }
        )
        assertEquals(listOf("o_color"), fragment.attributes.map { it.name })
        assertEquals(0, vertex.blockBinding)
        assertEquals(100, fragment.blockBinding)
        assertTrue("u_projectionMatrix" in vertex.uniforms.map { it.name })
        // five matrices, two floats and a vec2, two floats
        val layout = UniformBlockLayoutWebGPU(vertex.uniforms)
        assertEquals(320, layout.offsets["u_contentScale"])
        assertEquals(328, layout.offsets["u_viewDimensions"])
        assertEquals(352, layout.size)
        // nothing is left for the compiler to place
        for (source in listOf(vertex.source, fragment.source)) {
            assertTrue(source.lines().none { it.startsWith("uniform ") || it.startsWith("in ") || it.startsWith("out ") })
        }
        // what the fragment shader does not read is not passed on, which leaves less than the 16 locations of WebGPU
        assertTrue("\nvec3 v_worldNormal;" in vertex.source)
        assertTrue("\nvec3 v_worldNormal;" in fragment.source)
        assertTrue("out vec4 vi_fill;" in vertex.source)
        assertTrue(Regex("""layout\(location = (\d+)\) (flat )?out""").findAll(vertex.source).count() <= 16)
    }

    @Test
    fun passesMatricesBetweenTheStagesAsColumns() {
        val (vertex, fragment) = GlslRewriter().rewriteProgram(
            """
            in vec3 a_position;
            flat out mat4 v_matrix;
            void main() {
                v_matrix = mat4(1.0);
                gl_Position = vec4(a_position, 1.0);
            }
            """.trimIndent(),
            """
            flat in mat4 v_matrix;
            out vec4 o_color;
            void main() {
                o_color = v_matrix[0];
            }
            """.trimIndent()
        )
        assertTrue("layout(location = 3) flat out vec4 v_matrix_3;" in vertex.source)
        assertTrue("    or_main();\n    v_matrix_0 = v_matrix[0];" in vertex.source)
        assertTrue("    v_matrix_3 = v_matrix[3];\n    gl_Position.y *= or_flipY;\n" in vertex.source)
        assertTrue("layout(location = 3) flat in vec4 v_matrix_3;" in fragment.source)
        assertTrue("#define v_matrix mat4(v_matrix_0, v_matrix_1, v_matrix_2, v_matrix_3)" in fragment.source)
    }

    @Test
    fun rewritesDeclarationsInOtherForms() {
        val (vertex, fragment) = GlslRewriter().rewriteProgram(
            """
            #define OR_IN_OUT
            #ifdef OR_IN_OUT
            in vec3 a_position;
            #else
            attribute vec3 a_position;
            #endif
            layout(location = 3) in vec2 a_texCoord0; // with a comment
            uniform mat4 projection,
                view;
            noperspective out vec2 v_texCoord0;
            out float v_a, v_b;
            void main() {
                v_texCoord0 = a_texCoord0;
                v_a = 1.0; v_b = 2.0;
                gl_Position = projection * view * vec4(a_position, 1.0);
            }
            """.trimIndent(),
            """
            #define OR_IN_OUT
            #ifdef OR_IN_OUT
            noperspective in vec2 v_texCoord0;
            #else
            varying vec2 v_texCoord0;
            #endif
            in float v_a, v_b;
            #ifdef SOMETHING_ELSE
            uniform vec3 tint;
            #else
            uniform vec4 tint;
            #endif
            uniform float gain = 2.0, offsets[3];
            layout(location = 1) out vec4 o_normal;
            layout(location = 0) out vec4 o_color;
            void main() {
                o_color = vec4(v_texCoord0, v_a + v_b, 1.0) * tint * gain + offsets[0];
                o_normal = vec4(0.0);
            }
            """.trimIndent()
        )
        // the branch the preprocessor keeps, the location that is declared, both names of a declaration
        assertEquals(mapOf("a_position" to 0, "a_texCoord0" to 3), vertex.attributes.associate { it.name to it.location })
        assertEquals(listOf("projection", "view"), vertex.uniforms.map { it.name }.take(2))
        assertTrue("layout(location = 0) noperspective out vec2 v_texCoord0;" in vertex.source)
        assertTrue("layout(location = 1) out float v_a;" in vertex.source)
        assertTrue("layout(location = 2) out float v_b;" in vertex.source)
        assertTrue("attribute vec3 a_position;" in vertex.source)

        assertEquals(mapOf("o_normal" to 1, "o_color" to 0), fragment.attributes.associate { it.name to it.location })
        assertEquals(listOf("tint" to "vec4", "gain" to "float"), fragment.uniforms.map { it.name to it.type })
        assertEquals(listOf("offsets" to 3), fragment.arrays.map { it.name to it.arraySize })
        assertTrue("layout(location = 0) noperspective in vec2 v_texCoord0;" in fragment.source)
        assertTrue("layout(location = 2) in float v_b;" in fragment.source)
        // what the preprocessor drops is left alone
        assertTrue("uniform vec3 tint;" in fragment.source)
        assertTrue("varying vec2 v_texCoord0;" in fragment.source)
    }

    @Test
    fun rewritesUniformsWithInitialValuesAndOfBooleanVectors() {
        val (_, fragment) = GlslRewriter().rewriteProgram(
            """
            in vec3 a_position;
            void main() {
                gl_Position = vec4(a_position, 1.0);
            }
            """.trimIndent(),
            """
            uniform vec3 tint = vec3(1.0, 0.5, 0.2), shade;
            uniform bvec2 mask;
            uniform uvec3 counts;
            out vec4 o_color;
            void main() {
                o_color = vec4(mask.x ? tint : shade, float(counts.x));
            }
            """.trimIndent()
        )
        // the commas of the initial value do not end the declaration of a name
        assertEquals(listOf("tint", "shade", "mask", "counts"), fragment.uniforms.map { it.name })
        val layout = UniformBlockLayoutWebGPU(fragment.uniforms)
        assertEquals(listOf(0, 16, 32, 48), fragment.uniforms.map { layout.offsets.getValue(it.name) })
    }

    @Test
    fun laysOutUniformsOfStructs() {
        val (_, fragment) = GlslRewriter().rewriteProgram(
            """
            in vec3 a_position;
            void main() {
                gl_Position = vec4(a_position, 1.0);
            }
            """.trimIndent(),
            """
            out vec4 o_color;
            uniform float gain;
            struct Light {
                vec4 color;
                float gain;
                float weights[2];
            };
            struct Scene { Light light; vec3 offset; };
            uniform Light lights[2];
            uniform Scene scene;
            void main() {
                o_color = lights[1].color * scene.light.gain * gain + vec4(scene.offset, lights[0].weights[1]);
            }
            """.trimIndent()
        )
        assertEquals(listOf("vec4 color", "float gain", "float weights[2]"), fragment.structs.getValue("Light").map {
            "${it.type} ${it.name}" + (it.arraySize?.let { size -> "[$size]" } ?: "")
        })
        assertEquals(listOf("Light light", "vec3 offset"), fragment.structs.getValue("Scene").map { "${it.type} ${it.name}" })
        // uniforms of structs are in the storage block, with the arrays
        assertEquals(listOf("gain"), fragment.uniforms.map { it.name })
        assertEquals(listOf("lights", "scene"), fragment.arrays.map { it.name })
        // the structs are defined before the block that has them, which is where the first declaration was
        assertTrue(fragment.source.indexOf("struct Scene") < fragment.source.indexOf("OrArrays_fragment"))
        assertTrue("Light lights[2];" in fragment.source && "Scene scene;" in fragment.source)

        val layout = UniformBlockLayoutWebGPU(fragment.arrays, true, fragment.structs)
        assertEquals(
            listOf(
                "lights[0].color 0", "lights[0].gain 16", "lights[0].weights 20",
                "lights[1].color 32", "lights[1].gain 48", "lights[1].weights 52",
                "scene.light.color 64", "scene.light.gain 80", "scene.light.weights 84", "scene.offset 96"
            ),
            layout.leaves.map { "${it.uniform.name} ${it.offset}" }
        )
        assertEquals(mapOf("lights" to 0, "scene" to 64), layout.offsets)
        assertEquals(112, layout.size)
    }

    @Test
    fun readsStructsThatAreWrittenInOtherWays() {
        val (_, fragment) = GlslRewriter().rewriteProgram(
            """
            in vec3 a_position;
            void main() {
                gl_Position = vec4(a_position, 1.0);
            }
            """.trimIndent(),
            """
            out vec4 o_color;
            uniform float gain;
            #define COUNT 2
            // a struct that no uniform has, defined with something that is defined after the first uniform
            struct Ray { vec3 origin; float hits[COUNT]; };
            struct Light {
                vec3 position; // in world space
                /* the color,
                   linear */
                vec3 color;
                float near, far;
                float weights[2], bias;
            };
            uniform Light light;
            void main() {
                Ray ray;
                ray.hits[1] = light.far;
                o_color = vec4(light.color * gain, ray.hits[1] + light.weights[1] + light.bias);
            }
            """.trimIndent()
        )
        assertEquals(
            listOf("vec3 position", "vec3 color", "float near", "float far", "float weights[2]", "float bias"),
            fragment.structs.getValue("Light").map { "${it.type} ${it.name}" + (it.arraySize?.let { size -> "[$size]" } ?: "") }
        )
        val layout = UniformBlockLayoutWebGPU(fragment.arrays, true, fragment.structs)
        assertEquals(
            listOf("light.position 0", "light.color 16", "light.near 28", "light.far 32", "light.weights 36", "light.bias 44"),
            layout.leaves.map { "${it.uniform.name} ${it.offset}" }
        )
        // no definition is moved: the block of the struct uniforms is where the first of them was declared
        val source = fragment.source
        assertTrue(source.indexOf("#define COUNT 2") < source.indexOf("struct Ray"))
        assertTrue(source.indexOf("struct Light") < source.indexOf("OrArrays_fragment"))
        assertTrue(source.indexOf("OrUniforms_fragment") < source.indexOf("#define COUNT 2"))

        // a second struct that is defined after the first uniform of a struct type: its definition is in front of
        // the block that has both uniforms
        val (_, two) = GlslRewriter().rewriteProgram(
            "in vec3 a_position;\nvoid main() { gl_Position = vec4(a_position, 1.0); }",
            """
            out vec4 o_color;
            struct Light { vec3 color; };
            uniform Light light;
            struct Material { float gloss; };
            uniform Material material;
            void main() { o_color = vec4(light.color, material.gloss); }
            """.trimIndent()
        )
        assertTrue(two.source.indexOf("struct Material") < two.source.indexOf("OrArrays_fragment"))
        assertTrue(two.source.indexOf("struct Light") < two.source.indexOf("OrArrays_fragment"))

        // a member that is not understood fails, and so does an array of which the size is not a number
        for (member in listOf("float values[COUNT];", "float a = 1.0;")) {
            assertFailsWith<IllegalStateException> {
                GlslRewriter().rewriteProgram(
                    "in vec3 a_position;\nvoid main() { gl_Position = vec4(a_position, 1.0); }",
                    "out vec4 o_color;\nstruct Broken { $member };\nuniform Broken broken;\nvoid main() { o_color = vec4(1.0); }"
                )
            }
        }
    }

    @Test
    fun readsTheInitialValuesOfUniforms() {
        val (_, fragment) = GlslRewriter().rewriteProgram(
            """
            in vec3 a_position;
            void main() {
                gl_Position = vec4(a_position, 1.0);
            }
            """.trimIndent(),
            """
            uniform vec3 tint = vec3(1.0, 0.5, 0.2), shade;
            uniform float weights[2] = float[2](0.5, 2.0);
            out vec4 o_color;
            void main() {
                o_color = vec4(tint + shade, weights[0]);
            }
            """.trimIndent()
        )
        assertEquals(listOf("vec3(1.0, 0.5, 0.2)", null), fragment.uniforms.map { it.initial })
        assertEquals(listOf("float[2](0.5, 2.0)"), fragment.arrays.map { it.initial })

        assertEquals(listOf(1.0, 0.5, 0.2), glslConstantNumbers("vec3", "vec3(1.0, 0.5, 0.2)"))
        assertEquals(listOf(0.5, 2.0), glslConstantNumbers("float", "float[2](0.5, 2.0)", 2))
        assertEquals(listOf(0.25, 0.25, 0.25, 0.25), glslConstantNumbers("vec4", "vec4(.25f)"))
        assertEquals(listOf(1.0, 2.0, 3.0, 4.0), glslConstantNumbers("vec4", "vec4(vec2(1, 2), 3.0, 4e0)"))
        assertEquals(listOf(2.0, 0.0, 0.0, 0.0, 2.0, 0.0, 0.0, 0.0, 2.0), glslConstantNumbers("mat3", "mat3(2.0)"))
        assertEquals(listOf(1.0, 0.0), glslConstantNumbers("bvec2", "bvec2(true, false)"))
        assertEquals(listOf(-3.0), glslConstantNumbers("int", "-3"))
        assertEquals(listOf(7.0), glslConstantNumbers("uint", "7u"))
        // what is not a constant of literals
        assertNull(glslConstantNumbers("float", "sqrt(2.0)"))
        assertNull(glslConstantNumbers("vec3", "vec3(1.0, 2.0)"))
        assertNull(glslConstantNumbers("float", "PI"))
    }

    @Test
    fun drawsWithTheGeneratedRectangleShader() = runTest {
        val width = 100
        val height = 80
        val canvas = document.createElement("canvas") as HTMLCanvasElement
        canvas.width = width
        canvas.height = height
        document.body.appendChild(canvas)
        val surface = SurfaceWebGPU.create(canvas)
        val device = surface.device

        // WebGPU reports what it rejects to the device, not to the call
        device.pushErrorScope(GPUErrorFilter.Validation)

        val (vertex, fragment) = GlslRewriter().rewriteProgram(generatedRectangleVertexShader, generatedRectangleFragmentShader)
        val translator = ShaderTranslatorGlslangNaga.load()
        val vertexModule = device.createShaderModule(
            ShaderModuleDescriptor(translator.translate(vertex.source, ShaderStageWebGPU.VERTEX))
        )
        val fragmentModule = device.createShaderModule(
            ShaderModuleDescriptor(translator.translate(fragment.source, ShaderStageWebGPU.FRAGMENT))
        )

        val pipeline = device.createRenderPipeline(
            RenderPipelineDescriptor(
                vertex = VertexState(
                    module = vertexModule,
                    entryPoint = "main",
                    buffers = listOf(
                        bufferLayout(vertex.attributes.filter { it.name.startsWith("a_") }, GPUVertexStepMode.Vertex),
                        bufferLayout(vertex.attributes.filter { it.name.startsWith("i_") }, GPUVertexStepMode.Instance)
                    )
                ),
                fragment = FragmentState(
                    targets = listOf(ColorTargetState(surface.format)),
                    module = fragmentModule,
                    entryPoint = "main"
                )
            )
        )

        // a unit quad: position, normal, texture coordinate
        val quad = listOf(0f to 0f, 0f to 1f, 1f to 0f, 1f to 0f, 0f to 1f, 1f to 1f).flatMap { (x, y) ->
            listOf(x, y, 0f, 0f, 0f, 1f, x, y)
        }.toFloatArray()
        // offset, dimensions, rotation, fill, stroke, stroke weight
        val instances = floatArrayOf(
            10f, 20f, 0f, 30f, 40f, 0f, 1f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 0f,
            60f, 0f, 0f, 40f, 10f, 0f, 0f, 1f, 0f, 1f, 0f, 0f, 0f, 0f, 0f
        )
        val quadBuffer = buffer(device, quad, GPUBufferUsage.Vertex)
        val instanceBuffer = buffer(device, instances, GPUBufferUsage.Vertex)

        val identity = floatArrayOf(1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f)
        // pixels with the origin in the top-left corner to clip space with y up, as the projections of openrndr
        val projection = floatArrayOf(
            2f / width, 0f, 0f, 0f,
            0f, -2f / height, 0f, 0f,
            0f, 0f, 0f, 0f,
            -1f, 1f, 0.5f, 1f
        )
        val uniforms = mapOf(
            "u_modelNormalMatrix" to identity,
            "u_modelMatrix" to identity,
            "u_viewNormalMatrix" to identity,
            "u_viewMatrix" to identity,
            "u_projectionMatrix" to projection,
            "u_contentScale" to floatArrayOf(1f),
            "u_modelViewScalingFactor" to floatArrayOf(1f),
            "u_viewDimensions" to floatArrayOf(width.toFloat(), height.toFloat()),
            "u_strokeAlignment" to floatArrayOf(0.5f),
            "u_miterLimit" to floatArrayOf(4f),
            // the canvas
            "or_flipY" to floatArrayOf(-1f),
            "or_fragmentY" to floatArrayOf(-1f, height.toFloat())
            // u_smooth is 0 for hard edges, u_lineJoin and u_paintOrder are 0
        )
        val vertexUniforms = buffer(device, uniformData(vertex, uniforms), GPUBufferUsage.Uniform)
        val fragmentUniforms = buffer(device, uniformData(fragment, uniforms), GPUBufferUsage.Uniform)
        val bindGroup = device.createBindGroup(
            BindGroupDescriptor(
                layout = pipeline.getBindGroupLayout(0u),
                entries = listOf(
                    BindGroupEntry(vertex.blockBinding!!.toUInt(), BufferBinding(vertexUniforms)),
                    BindGroupEntry(fragment.blockBinding!!.toUInt(), BufferBinding(fragmentUniforms))
                )
            )
        )

        val clear = ColorRGBa(0.0, 0.0, 0.0, 1.0)
        val red = ColorRGBa(1.0, 0.0, 0.0, 1.0)
        val green = ColorRGBa(0.0, 1.0, 0.0, 1.0)
        surface.pass(clear) { pass ->
            pass.setPipeline(pipeline)
            pass.setBindGroup(0u, bindGroup)
            pass.setVertexBuffer(0u, quadBuffer)
            pass.setVertexBuffer(1u, instanceBuffer)
            pass.draw(6u, 2u)
        }
        val pixels = surface.readPixels()
        assertNull(device.popErrorScope().getOrThrow()?.message)
        assertColor(red, pixels.color(10, 20))
        assertColor(red, pixels.color(39, 59))
        assertColor(clear, pixels.color(9, 20))
        assertColor(clear, pixels.color(10, 19))
        assertColor(clear, pixels.color(40, 59))
        assertColor(clear, pixels.color(39, 60))
        assertColor(green, pixels.color(99, 0))
        assertColor(green, pixels.color(60, 9))
        assertColor(clear, pixels.color(59, 0))
        assertColor(clear, pixels.color(99, 10))
        surface.close()
    }
}
