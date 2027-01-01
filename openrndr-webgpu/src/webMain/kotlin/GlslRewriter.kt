package org.openrndr.webgpu

import io.github.oshai.kotlinlogging.KotlinLogging

private val logger = KotlinLogging.logger { }

/**
 * The stage of a shader.
 *
 * @property stageName the name of the stage in messages and in the names of uniform blocks
 * @property glslangStage the number glslang knows the stage by
 */
enum class ShaderStageWebGPU(val stageName: String, val glslangStage: Int) {
    VERTEX("vertex", 0),
    FRAGMENT("fragment", 4),
    COMPUTE("compute", 5)
}

/** A uniform of a plain type, a member of the uniform block of its stage, or of its block of arrays. */
class GlslUniform(
    val type: String, val name: String, val arraySize: Int?,
    /** the value the uniform is declared with, as it is written in the shader */
    val initial: String? = null
)

/** the number of numbers in a value of the GLSL [type], null for other types than scalars, vectors and matrices */
internal fun glslComponents(type: String): Int? = when (type) {
    "float", "int", "uint", "bool" -> 1
    "vec2", "ivec2", "uvec2", "bvec2" -> 2
    "vec3", "ivec3", "uvec3", "bvec3" -> 3
    "vec4", "ivec4", "uvec4", "bvec4", "mat2" -> 4
    "mat3" -> 9
    "mat4" -> 16
    else -> null
}

/** The parts of [text] between the commas that are not inside parentheses or brackets. */
internal fun splitAtTopLevel(text: String): List<String> {
    val parts = mutableListOf<String>()
    var depth = 0
    var start = 0
    for ((index, c) in text.withIndex()) {
        when (c) {
            '(', '[', '{' -> depth++
            ')', ']', '}' -> depth--
            ',' -> if (depth == 0) {
                parts.add(text.substring(start, index))
                start = index + 1
            }
        }
    }
    parts.add(text.substring(start))
    return parts
}

private val constructorCall = Regex("""^([A-Za-z_]\w*)\s*(?:\[\s*\d*\s*\])?\s*\(([\s\S]*)\)$""")
private val numberLiteral = Regex("""^[+-]?(?:\d+\.?\d*(?:[eE][+-]?\d+)?|\.\d+(?:[eE][+-]?\d+)?)""")

/**
 * The numbers of a constant [expression] of GLSL: literals and constructors of scalars, vectors, matrices and arrays
 * of them, as `vec3(1.0, 0.5, 0.2)`, `vec4(1.0)`, `mat3(1.0)` or `float[2](0.5, 2.0)`.
 *
 * @param type the type of the value, of an element when [arraySize] is not null
 * @return the numbers of the value, those of the columns of a matrix or of the elements of an array after each other,
 * or null when the expression is something else
 */
internal fun glslConstantNumbers(type: String, expression: String, arraySize: Int? = null): List<Double>? {
    val text = expression.trim()
    val components = glslComponents(type) ?: return null
    if (arraySize != null) {
        val call = constructorCall.matchEntire(text) ?: return null
        if (call.groupValues[1] != type) return null
        val elements = splitAtTopLevel(call.groupValues[2])
        if (elements.size != arraySize) return null
        return elements.flatMap { glslConstantNumbers(type, it) ?: return null }
    }
    // the numbers of the arguments of a constructor, which can be constructors themselves
    fun numbers(text: String): List<Double>? {
        val t = text.trim()
        if (t == "true") return listOf(1.0)
        if (t == "false") return listOf(0.0)
        val call = constructorCall.matchEntire(t)
        if (call != null) {
            val inner = glslComponents(call.groupValues[1]) ?: return null
            val arguments = splitAtTopLevel(call.groupValues[2]).flatMap { numbers(it) ?: return null }
            return when {
                arguments.size == inner -> arguments
                // one number for all of a vector, or for the diagonal of a matrix
                arguments.size == 1 && call.groupValues[1].startsWith("mat") -> {
                    val n = call.groupValues[1].last().digitToInt()
                    List(inner) { if (it % (n + 1) == 0) arguments[0] else 0.0 }
                }
                arguments.size == 1 -> List(inner) { arguments[0] }
                else -> null
            }
        }
        val literal = numberLiteral.find(t) ?: return null
        // what follows the number is the suffix of a float or an unsigned integer, or nothing
        if (t.substring(literal.value.length).lowercase() !in setOf("", "f", "u", "lf")) return null
        return listOf(literal.value.toDouble())
    }
    return numbers(text)?.takeIf { it.size == components }
}

/** A sampler uniform, split into a texture and a sampler. */
class GlslTexture(val type: String, val name: String, val textureBinding: Int, val samplerBinding: Int)

/** A storage block that the shader reads, by the name of the block and that of its instance. */
class GlslStorageBlock(val blockName: String, val instanceName: String, val binding: Int, val readOnly: Boolean = true)

/**
 * An image that the shader reads or writes.
 *
 * @property format the format of the image in GLSL, as rgba8
 * @property access readonly, writeonly, or empty for both
 * @property type image2D, image2DArray, image3D, imageCube or imageCubeArray
 */
class GlslImage(val name: String, val format: String, val access: String, val binding: Int, val type: String = "image2D") {
    /** true for an image of layers: an array, and a cubemap or an array of them, of which the sides are layers */
    val layered: Boolean get() = type == "image2DArray" || type.startsWith("imageCube")
}

/** An input of the vertex stage or an output of the fragment stage. */
class GlslAttribute(val type: String, val name: String, val location: Int)

/**
 * GLSL as the translator to WGSL accepts it, and what the rewriting found.
 *
 * @property blockBinding the binding of the uniform block that holds [uniforms], when there are any
 * @property arraysBinding the binding of the storage block that holds [arrays], when there are any
 * @property attributes the inputs of a vertex shader, the outputs of a fragment shader
 */
class RewrittenGlsl(
    val source: String,
    val blockBinding: Int?,
    val uniforms: List<GlslUniform>,
    val arraysBinding: Int?,
    val arrays: List<GlslUniform>,
    val textures: List<GlslTexture>,
    val attributes: List<GlslAttribute>,
    val storageBlocks: List<GlslStorageBlock> = emptyList(),
    val images: List<GlslImage> = emptyList(),
    /** the members of the structs that the shader defines, by the name of the struct */
    val structs: Map<String, List<GlslUniform>> = emptyMap()
)

/**
 * Rewrites the GLSL that openrndr generates for OpenGL into GLSL that can be translated to WGSL.
 *
 * WebGPU has no uniforms outside of blocks, no samplers that are joined with their texture, no matrices between the
 * stages, and it wants a binding or location on everything. The shaders of openrndr leave all of that to the
 * compiler, so:
 * - the uniforms of plain types are gathered in one uniform block
 * - the uniforms that are arrays or structs are gathered in a read-only storage block: the elements of an array in a
 *   uniform block are 16 bytes apart, which WGSL only has for arrays of vec4 and larger
 * - a sampler uniform becomes a texture and a sampler, with a define of its name that joins them where it is used
 * - inputs and outputs get locations, the same ones in both stages for what goes from one to the other
 * - a matrix that goes from the vertex to the fragment stage is passed as its columns, and so is a matrix that is an
 *   input of the vertex stage
 *
 * - the vertex stage gets a uniform, [FLIP_Y_UNIFORM], with which the driver chooses which way up it draws
 * - and another, [CONVERT_DEPTH_UNIFORM], with which the driver chooses the range of depth of clip space
 * - the fragment stage reads the position of a fragment and the derivatives over y as OpenGL has them, through
 *   [FRAGMENT_Y_UNIFORM]
 * - the size of points is not written, it is one pixel in WebGPU
 * - storage blocks get a binding, and are read only in vertex and fragment shaders
 * - images get a binding
 * - what the vertex stage passes on but the fragment stage does not read is dropped: WebGPU only guarantees 16
 *   locations between the stages, and the shaders of openrndr declare more than that
 *
 * One rewriter is for one program, see [rewriteProgram].
 *
 * This works on the declarations at the top level of the source. They can go over several lines, declare several
 * names and have locations and qualifiers; what the `#ifdef`s of the shader leave out is not rewritten.
 */
class GlslRewriter {
    /** the first location of what the vertex stage passes on, by name */
    private val varyings = mutableMapOf<String, Int>()
    private var nextVarying = 0

    /** what the fragment stage reads of what the vertex stage passes on, null to keep everything */
    private var usedVaryings: Set<String>? = null

    /**
     * Rewrites the two shaders of a program.
     *
     * @param vertexFirstBinding the first binding of the vertex shader, its uniform block
     * @param fragmentFirstBinding the first binding of the fragment shader, which has to leave room for the bindings
     * of the vertex shader
     * @return the vertex shader and the fragment shader
     */
    fun rewriteProgram(
        vertexSource: String,
        fragmentSource: String,
        vertexFirstBinding: Int = 0,
        fragmentFirstBinding: Int = 100
    ): Pair<RewrittenGlsl, RewrittenGlsl> {
        val identifiers = identifier.findAll(fragmentSource).groupingBy { it.value }.eachCount()
        // an input that is read is named at least once more than in its declaration
        usedVaryings = normalise(fragmentSource).filter { it.active }.mapNotNull { inOutDeclaration.find(it.text) }
            .filter { it.groupValues[2] == "in" }.map { it.groupValues[4] }
            .filter { (identifiers[it] ?: 0) > 1 }.toSet()
        val vertex = rewrite(vertexSource, ShaderStageWebGPU.VERTEX, vertexFirstBinding)
        val fragment = rewrite(fragmentSource, ShaderStageWebGPU.FRAGMENT, fragmentFirstBinding)
        return vertex to fragment
    }

    /**
     * Rewrites a compute shader. Its storage blocks keep the access they are declared with, and can be declared on
     * more than one line.
     */
    fun rewriteCompute(source: String, firstBinding: Int = 0): RewrittenGlsl {
        // on one line, as the rest of the rewriting takes declarations
        val joined = source.replace(storageBlockSpanningLines) { it.value.replace(Regex("""\s*\n\s*"""), " ") }
        return rewrite(joined, ShaderStageWebGPU.COMPUTE, firstBinding)
    }

    /** the values that uniforms are declared with, by name */
    private val initialValues = mutableMapOf<String, String>()

    /** a line of a shader, and whether the preprocessor keeps it */
    private class Line(val text: String, val active: Boolean)

    /** the locations that inputs and outputs are declared with, by name */
    private val declaredLocations = mutableMapOf<String, Int>()

    /** the interpolation qualifiers other than flat that inputs and outputs are declared with, by name */
    private val declaredQualifiers = mutableMapOf<String, String>()

    /**
     * Brings the declarations of uniforms, inputs and outputs in the form the rewriting takes them in: one on a line,
     * without a location, an initial value or a qualifier other than flat. Lines that the preprocessor drops, as far
     * as that can be told from the `#ifdef`s of the shader, are marked and left as they are.
     */
    private fun normalise(source: String): List<Line> {
        val result = mutableListOf<Line>()
        val defined = mutableSetOf<String>()

        // of every open #if: is the code around it kept, was one of its branches kept, is this one, and is its
        // condition one that is understood here
        class Conditional(val outer: Boolean, var taken: Boolean, var active: Boolean, val known: Boolean)
        val conditionals = ArrayDeque<Conditional>()
        fun active() = conditionals.lastOrNull()?.active ?: true
        fun evaluate(condition: String): Boolean? {
            val c = condition.trim()
            definedCondition.matchEntire(c)?.let { return (it.groupValues[2] in defined) != it.groupValues[1].isNotEmpty() }
            return when (c) {
                "0" -> false
                "1" -> true
                else -> null
            }
        }

        var pending: String? = null
        var depth = 0
        for (raw in source.lines()) {
            val directive = directiveLine.find(raw)
            if (directive != null) {
                val (name, rest) = directive.destructured
                when (name) {
                    "define" -> if (active()) defined.add(rest.trim().substringBefore(' ').substringBefore('('))
                    "undef" -> if (active()) defined.remove(rest.trim())
                    "ifdef", "ifndef", "if" -> {
                        val value = when (name) {
                            "ifdef" -> rest.trim() in defined
                            "ifndef" -> rest.trim() !in defined
                            else -> evaluate(rest)
                        }
                        val outer = active()
                        // a condition that is not understood keeps all of its branches, as before
                        conditionals.addLast(Conditional(outer, value ?: true, outer && (value ?: true), value != null))
                    }

                    "elif", "else" -> conditionals.lastOrNull()?.let {
                        val value = if (name == "else") true else evaluate(rest)
                        if (!it.known || value == null) {
                            it.active = it.outer
                        } else {
                            it.active = it.outer && !it.taken && value
                            it.taken = it.taken || value
                        }
                    }

                    "endif" -> conditionals.removeLastOrNull()
                }
                result.add(Line(raw, true))
                continue
            }
            if (!active()) {
                result.add(Line(raw, false))
                continue
            }
            // a declaration that goes on on the next lines
            var line = raw
            if (pending != null) {
                line = pending + " " + raw.trim()
                pending = null
            }
            val top = depth == 0
            if (top && declarationStart.containsMatchIn(line) && !line.contains(';') && !line.contains('{')) {
                pending = line
                continue
            }
            depth += line.count { it == '{' } - line.count { it == '}' }
            val declaration = if (top) declaration.find(line) else null
            if (declaration == null) {
                result.add(Line(line, true))
                continue
            }
            val (layout, qualifiers, kind, precisionAndType, declarators) = declaration.destructured
            // images and storage blocks keep their layouts, they are rewritten as they are
            if (kind == "uniform" && (layout.isNotEmpty() || qualifiers.isNotBlank())) {
                result.add(Line(line, true))
                continue
            }
            val location = locationInLayout.find(layout)?.groupValues?.get(1)?.toInt()
            val flat = if (Regex("""\bflat\b""").containsMatchIn(qualifiers)) "flat " else ""
            val other = qualifiers.split(Regex("""\s+""")).filter { it.isNotEmpty() && it != "flat" }.joinToString(" ")
            // one line for every name that is declared, without its initial value
            splitAtTopLevel(declarators).forEachIndexed { index, declarator ->
                val name = declarator.substringBefore('=').trim()
                val bare = name.substringBefore('[').trim()
                // a uniform block has no initial values: the driver sets them
                if (kind == "uniform" && '=' in declarator) initialValues[bare] = declarator.substringAfter('=').trim()
                if (kind != "uniform") {
                    location?.let { declaredLocations[bare] = it + index }
                    if (other.isNotEmpty()) declaredQualifiers[bare] = "$other "
                }
                result.add(Line(if (kind == "uniform") "uniform $precisionAndType $name;" else "$flat$kind $precisionAndType $name;", true))
            }
        }
        pending?.let { result.add(Line(it, true)) }
        return result
    }

    private fun rewrite(originalSource: String, stage: ShaderStageWebGPU, firstBinding: Int): RewrittenGlsl {
        // what the shader reads and writes of OpenGL that WebGPU has differently or not at all
        val readsFragment = stage == ShaderStageWebGPU.FRAGMENT &&
                (fragCoord.containsMatchIn(originalSource) || originalSource.contains("dFdy"))
        val source = when (stage) {
            // the size of a point is always one pixel in WebGPU
            ShaderStageWebGPU.VERTEX -> originalSource.replace(pointSize, "or_pointSize")
            // WGSL has no position of a sample, the positions of the 4 samples of WebGPU are fixed
            ShaderStageWebGPU.FRAGMENT -> originalSource.replace(fragCoord, "or_fragCoord()")
                .replace(samplePosition, "or_samplePositions[gl_SampleID]")
            ShaderStageWebGPU.COMPUTE -> originalSource
        }
        val uniforms = mutableListOf<GlslUniform>()
        val arrays = mutableListOf<GlslUniform>()
        val textures = mutableListOf<GlslTexture>()
        val attributes = mutableListOf<GlslAttribute>()
        val storageBlocks = mutableListOf<GlslStorageBlock>()
        val images = mutableListOf<GlslImage>()
        val out = mutableListOf<String>()
        val structs = mutableMapOf<String, List<GlslUniform>>()
        /** the definition of a struct that goes on, and the lines of the definitions in [out] */
        var structText: StringBuilder? = null
        var structLines = mutableListOf<Int>()
        /** the lines in [out] of the definition of every struct, by its name */
        val structDefinitions = mutableMapOf<String, List<Int>>()
        /** why the members of a struct are not known, by its name */
        val structErrors = mutableMapOf<String, String>()
        /** where the first uniform of a struct type was declared, and whether an array uniform came before it */
        var structUniformLine = -1
        var arrayBeforeStructUniform = false
        /** the matrices the vertex stage passes on, with their number of columns */
        val splits = mutableListOf<Pair<String, Int>>()
        val blockBinding = firstBinding
        val arraysBinding = firstBinding + 1
        var binding = firstBinding + 2
        var blockLine = -1
        var depth = 0
        var location = 0

        for (normalised in normalise(source)) {
            val line = normalised.text
            if (!normalised.active) {
                out.add(line)
                continue
            }
            val top = depth == 0
            depth += line.count { it == '{' } - line.count { it == '}' }
            if (extension.containsMatchIn(line)) continue

            if (structText != null || (top && structStart.containsMatchIn(line))) {
                // the definition of a struct stays, its members are kept for the uniforms of its type
                val text = (structText ?: StringBuilder()).append(line).append('\n')
                structLines.add(out.size)
                out.add(line)
                structText = text
                if (depth == 0 && '}' in text) {
                    structDefinition.find(text.replace(comment, " "))?.let { definition ->
                        val (structName, body) = definition.destructured
                        // a struct that is not understood only matters when a uniform has it
                        try {
                            structs[structName] = structMembers(structName, body)
                        } catch (e: IllegalStateException) {
                            structErrors[structName] = e.message ?: "the struct $structName is not understood"
                        } catch (e: IllegalArgumentException) {
                            structErrors[structName] = e.message ?: "the struct $structName is not understood"
                        }
                        structDefinitions[structName] = structLines
                    }
                    structText = null
                    structLines = mutableListOf()
                }
                continue
            }

            val storageBlock = if (top) storageBlockDeclaration.find(line) else null
            if (storageBlock != null) {
                // the buffers of shade styles and compute styles, which are declared on one line. Vertex and
                // fragment shaders only read them in WebGPU, compute shaders also write them.
                val (qualifiers, blockName, body, instanceName) = storageBlock.destructured
                val readOnly = stage != ShaderStageWebGPU.COMPUTE || Regex("""\breadonly\b""").containsMatchIn(qualifiers)
                storageBlocks.add(GlslStorageBlock(blockName, instanceName, binding, readOnly))
                val access = if (readOnly) "readonly " else ""
                out.add("layout(std430, set = 0, binding = ${binding++}) ${access}buffer $blockName {$body} $instanceName;")
                continue
            }
            val image = if (top) imageDeclaration.find(line) else null
            if (image != null) {
                val (layout, before, after, type, name) = image.destructured
                // the format is what the layout has besides a binding
                val format = layout.split(",").map { it.trim() }.firstOrNull { it.isNotEmpty() && "=" !in it }
                    ?: error("the image $name has no format, as in layout(rgba8)")
                val access = (before + " " + after).split(Regex("""\s+""")).firstOrNull { it == "readonly" || it == "writeonly" } ?: ""
                images.add(GlslImage(name, format, access, binding, type))
                // WebGPU has no images of cubemaps: they are images of layers, which have the same positions, with
                // the side, or six times the cubemap plus the side, as the layer
                val declared = if (type.startsWith("imageCube")) "image2DArray" else type
                out.add("layout($format, set = 0, binding = ${binding++}) uniform $access $declared $name;")
                continue
            }
            val uniform = if (top) uniformDeclaration.find(line) else null
            val inOut = if (top) inOutDeclaration.find(line) else null
            if ((uniform != null || inOut != null) && blockLine < 0) {
                // the blocks of the uniforms go before the first declaration
                blockLine = out.size
                out.add("")
            }
            if (uniform != null) {
                val (type, typeArray, name, nameArray) = uniform.destructured
                if (opaqueType.containsMatchIn(type)) {
                    // not the cubemaps of integers: integers are read with texelFetch, which no cubemap has
                    val texture = textureTypes[type] ?: error("a $type uniform can not be drawn with WebGPU yet")
                    textures.add(GlslTexture(type, name, binding, binding + 1))
                    out.add("layout(set = 0, binding = ${binding++}) uniform $texture ${name}_texture;")
                    out.add("layout(set = 0, binding = ${binding++}) uniform sampler ${name}_sampler;")
                    out.add("#define $name $type(${name}_texture, ${name}_sampler)")
                } else {
                    val array = typeArray.ifEmpty { nameArray }
                    structErrors[type]?.let { error("the uniform $name can not be laid out: $it") }
                    if (type in structs && structUniformLine < 0) {
                        // the block of the uniforms that are arrays or structs can go here, after the struct
                        arrayBeforeStructUniform = arrays.isNotEmpty()
                        structUniformLine = out.size
                        out.add("")
                    }
                    if (array.isEmpty() && type in structs) {
                        arrays.add(GlslUniform(type, name, null))
                    } else if (array.isEmpty()) {
                        uniforms.add(GlslUniform(type, name, null, initialValues[name]))
                    } else {
                        val size = array.trim('[', ']', ' ').toIntOrNull()
                            ?: error("the size of the array uniform $name has to be a number")
                        arrays.add(GlslUniform(type, name, size, initialValues[name]))
                    }
                }
                continue
            }

            if (inOut != null) {
                val (flat, direction, type, name) = inOut.destructured
                val varying = (stage == ShaderStageWebGPU.VERTEX) == (direction == "out")
                val columns = matrixColumns[type]
                val qualifiers = declaredQualifiers[name] ?: ""
                if (!varying) {
                    // the location it is declared with, as the outputs of a fragment shader for several targets are
                    val declared = declaredLocations[name] ?: location
                    location = maxOf(location, declared + (columns ?: 1))
                    attributes.add(GlslAttribute(type, name, declared))
                    if (columns != null && direction == "in") {
                        // WebGPU has no matrices as inputs of the vertex stage: the columns are inputs, at the
                        // locations that follow each other, as a matrix has them in OpenGL
                        for (column in 0 until columns) {
                            out.add("layout(location = ${declared + column}) in vec$columns ${name}_$column;")
                        }
                        out.add("#define $name $type(${(0 until columns).joinToString(", ") { "${name}_$it" }})")
                    } else {
                        out.add("layout(location = $declared) $qualifiers$flat$direction $type $name;")
                    }
                    continue
                }
                if (stage == ShaderStageWebGPU.VERTEX && usedVaryings?.contains(name) != false) {
                    varyings[name] = nextVarying
                    nextVarying += columns ?: 1
                }
                val first = varyings[name]
                if (first == null) {
                    // the fragment stage does not read it, or the vertex stage does not write it
                    out.add("$type $name;")
                } else if (columns == null) {
                    out.add("layout(location = $first) $qualifiers$flat$direction $type $name;")
                } else {
                    for (column in 0 until columns) {
                        out.add("layout(location = ${first + column}) flat $direction vec$columns ${name}_$column;")
                    }
                    if (direction == "in") {
                        out.add("#define $name $type(${(0 until columns).joinToString(", ") { "${name}_$it" }})")
                    } else {
                        out.add("$type $name;")
                        splits.add(name to columns)
                    }
                }
                continue
            }
            out.add(line)
        }

        if (stage == ShaderStageWebGPU.VERTEX) {
            require(blockLine >= 0) { "the vertex shader has no inputs or outputs" }
            uniforms.add(GlslUniform("float", FLIP_Y_UNIFORM, null))
            uniforms.add(GlslUniform("float", CONVERT_DEPTH_UNIFORM, null))
        }
        if (readsFragment) {
            require(blockLine >= 0) { "the fragment shader has no inputs or outputs" }
            uniforms.add(GlslUniform("vec2", FRAGMENT_Y_UNIFORM, null))
        }
        // the number of layers of the array textures of which the shader asks the size
        for (texture in textures.filter { it.type.endsWith("2DArray") }) {
            if (Regex("""\btextureSize\s*\(\s*${texture.name}\s*,""").containsMatchIn(source)) {
                uniforms.add(GlslUniform("int", layersUniform(texture.name), null))
            }
        }
        // The translator only takes texelFetch from an array texture, and imageLoad and imageStore of an array image,
        // with a position that is put together where it is used, and not one that is a variable or a constant: the
        // position is put together again, with something that is not a constant in it. And it takes the width and
        // height of an array texture, but not the number of its layers: that is a uniform, which the driver sets to
        // that of the texture that is bound.
        val arrayHelpers = if (textures.none { it.type.endsWith("2DArray") } && images.none { it.layered }) "" else
            """
            ivec2 or_noConstant = ivec2(0);
            #define or_texelFetchArray(or_s, or_p, or_l) texelFetch(or_s, ivec3((or_p).xy + or_noConstant, (or_p).z), or_l)
            #define or_textureSizeArray(or_s, or_layers, or_l) ivec3(textureSize(or_s, or_l).xy, or_layers)
            #define or_imageLoadArray(or_i, or_p) imageLoad(or_i, ivec3((or_p).xy + or_noConstant, (or_p).z))
            #define or_imageStoreArray(or_i, or_p, or_v) imageStore(or_i, ivec3((or_p).xy + or_noConstant, (or_p).z), or_v)
            """.trimIndent() + "\n"
        if (blockLine < 0 && arrayHelpers.isNotEmpty()) {
            // a shader without uniforms, inputs or outputs: after its version
            val version = out.indexOfFirst { it.trimStart().startsWith("#version") }
            out.add(version + 1, arrayHelpers)
        }
        if (blockLine >= 0) {
            val arraysBlock = buildString {
                if (arrays.isNotEmpty()) {
                    appendLine("layout(std430, set = 0, binding = $arraysBinding) readonly buffer OrArrays_${stage.stageName} {")
                    for (uniform in arrays) {
                        appendLine("    ${uniform.type} ${uniform.name}${uniform.arraySize?.let { "[$it]" } ?: ""};")
                    }
                    appendLine("};")
                }
            }
            // The block of the arrays and structs goes where the first uniform of a struct type was declared: the
            // structs are defined by then, with what they are defined with. Not when an array uniform was declared
            // before it, which what lies in between can read: the block then goes with the others, and the
            // definitions of the structs it has, and of those they have, are moved in front of it.
            // Also not when a struct that the block has is defined after that place, as that of a second uniform of a
            // struct type can be.
            val needed = mutableSetOf<String>()
            fun need(type: String) {
                val members = structs[type] ?: return
                members.forEach { need(it.type) }
                needed.add(type)
            }
            arrays.forEach { need(it.type) }
            val definitions = needed.flatMap { structDefinitions[it] ?: emptyList() }
            val late = structUniformLine >= 0 && !arrayBeforeStructUniform && definitions.all { it < structUniformLine }
            if (late) out[structUniformLine] = arraysBlock
            val moved = if (late) emptyList() else {
                definitions.filter { it > blockLine }.sorted().map { index -> out[index].also { out[index] = "" } }
            }
            out[blockLine] = buildString {
                moved.forEach { appendLine(it) }
                if (uniforms.isNotEmpty()) {
                    appendLine("layout(set = 0, binding = $blockBinding) uniform OrUniforms_${stage.stageName} {")
                    for (uniform in uniforms) {
                        appendLine("    ${uniform.type} ${uniform.name};")
                    }
                    appendLine("};")
                }
                if (!late) append(arraysBlock)
                append(arrayHelpers)
                if (stage == ShaderStageWebGPU.VERTEX) {
                    appendLine("float or_pointSize;")
                }
                if (stage == ShaderStageWebGPU.FRAGMENT && samplePosition.containsMatchIn(originalSource)) {
                    appendLine("const vec2 or_samplePositions[4] = vec2[4](vec2(0.375, 0.125), vec2(0.875, 0.375), vec2(0.125, 0.625), vec2(0.625, 0.875));")
                }
                if (readsFragment) {
                    // the y of a fragment goes up from the bottom row in OpenGL and down from the top row in WebGPU
                    appendLine("vec4 or_fragCoord() {")
                    appendLine("    return vec4(gl_FragCoord.x, gl_FragCoord.y * $FRAGMENT_Y_UNIFORM.x + $FRAGMENT_Y_UNIFORM.y, gl_FragCoord.zw);")
                    appendLine("}")
                    appendLine("#define dFdy(or_value) ($FRAGMENT_Y_UNIFORM.x * dFdy(or_value))")
                }
            }
        }
        var text = out.joinToString("\n")
        for (image in images.filter { it.layered }) {
            text = text.replace(Regex("""\bimageStore\s*\(\s*${image.name}\s*,"""), "or_imageStoreArray(${image.name},")
                .replace(Regex("""\bimageLoad\s*\(\s*${image.name}\s*,"""), "or_imageLoadArray(${image.name},")
        }
        // the size of an image of a cubemap is that of a side
        for (image in images.filter { it.type == "imageCube" }) {
            text = text.replace(Regex("""\bimageSize\s*\(\s*${image.name}\s*\)"""), "imageSize(${image.name}).xy")
        }
        for (texture in textures.filter { it.type.endsWith("2DArray") }) {
            text = text.replace(Regex("""\btexelFetch\s*\(\s*${texture.name}\s*,"""), "or_texelFetchArray(${texture.name},")
                .replace(
                    Regex("""\btextureSize\s*\(\s*${texture.name}\s*,"""),
                    "or_textureSizeArray(${texture.name}, ${layersUniform(texture.name)},"
                )
        }
        if (stage == ShaderStageWebGPU.VERTEX) {
            // these go after main, also when it returns early
            require(mainFunction.containsMatchIn(text)) { "the vertex shader has no main function" }
            text = text.replace(mainFunction, "void or_main()") + buildString {
                appendLine()
                appendLine("void main() {")
                appendLine("    or_main();")
                for ((name, columns) in splits) {
                    for (column in 0 until columns) appendLine("    ${name}_$column = $name[$column];")
                }
                // the translator takes the shader for one of Vulkan, where y points down, and flips y. The shaders of
                // openrndr are written for OpenGL, where y points up as in WebGPU, so the driver undoes the flip with
                // -1 for the canvas. With 1 the flip stays, which puts the bottom row of what is drawn in the first
                // row of a texture, where OpenGL has it.
                appendLine("    gl_Position.y *= $FLIP_Y_UNIFORM;")
                // the depth of OpenGL goes from -1 to 1, that of WebGPU from 0 to 1
                appendLine("    gl_Position.z = mix(gl_Position.z, (gl_Position.z + gl_Position.w) * 0.5, $CONVERT_DEPTH_UNIFORM);")
                appendLine("}")
            }
        }
        // the names of Vulkan, where these are unsigned
        text = text.replace(instanceId, "int(gl_InstanceIndex)").replace(vertexId, "int(gl_VertexIndex)")
            .replace("main(void)", "main()")
        return RewrittenGlsl(
            text, blockBinding.takeIf { uniforms.isNotEmpty() }, uniforms,
            arraysBinding.takeIf { arrays.isNotEmpty() }, arrays, textures, attributes, storageBlocks, images, structs
        )
    }

    /** The members of the struct [structName], of which [body] is what is between its braces, without comments. */
    private fun structMembers(structName: String, body: String): List<GlslUniform> =
        body.split(';').filter { it.isNotBlank() }.flatMap { statement ->
            val member = structMember.find(statement)
                ?: error("the member of the struct $structName is not understood: ${statement.trim()}")
            val (type, typeArray, declarators) = member.destructured
            // one type can declare several members
            splitAtTopLevel(declarators).map { declarator ->
                val name = declarator.substringBefore('[').trim()
                val array = typeArray.ifEmpty { declarator.substringAfter('[', "").let { if (it.isEmpty()) "" else "[$it" } }
                val size = if (array.isEmpty()) null else array.trim('[', ']', ' ').toIntOrNull()
                    ?: error("the size of the array $name of the struct $structName has to be a number")
                require(identifier.matchEntire(name) != null) {
                    "the member of the struct $structName is not understood: ${statement.trim()}"
                }
                GlslUniform(type, name, size)
            }
        }

    companion object {
        /** the uniform that the driver sets to the number of layers of the array texture of the sampler [name] */
        fun layersUniform(name: String) = "or_layers_$name"

        /** the uniform of the vertex stage that the driver sets to -1 to draw on the canvas, to 1 for a texture */
        const val FLIP_Y_UNIFORM = "or_flipY"

        /**
         * the uniform of the vertex stage that the driver sets to 1 for a depth from -1 to 1, which the vertex stage
         * then converts, and to 0 for a depth from 0 to 1
         */
        const val CONVERT_DEPTH_UNIFORM = "or_convertDepth"

        /**
         * the uniform of the fragment stage that holds the factor and the offset that make the y of a fragment in
         * OpenGL of its y in WebGPU: -1 and the height of the canvas, 1 and 0 for a texture
         */
        const val FRAGMENT_Y_UNIFORM = "or_fragmentY"

        private val storageBlockDeclaration =
            Regex("""^\s*layout\s*\([^)]*\)\s*((?:\w+\s+)*)buffer\s+(\w+)\s*\{(.*)\}\s*(\w*)\s*;""")
        private val imageDeclaration = Regex(
            """^\s*(?:layout\s*\(([^)]*)\)\s*)?((?:readonly\s+|writeonly\s+)*)uniform\s+((?:\w+\s+)*?)(imageCubeArray|imageCube|image2DArray|image2D|image3D)\s+(\w+)\s*;"""
        )
        private val directiveLine = Regex("""^\s*#\s*(\w+)(.*)$""")
        private val definedCondition = Regex("""(!?)\s*defined\s*\(?\s*(\w+)\s*\)?""")
        private val declarationStart = Regex("""^\s*(?:layout\s*\([^)]*\)\s*)?(?:(?:flat|smooth|noperspective|centroid)\s+)*(?:uniform|in|out)\s""")
        private val declaration = Regex(
            """^\s*(?:layout\s*\(([^)]*)\)\s*)?((?:(?:flat|smooth|noperspective|centroid|readonly|writeonly)\s+)*)(uniform|in|out)\s+((?:(?:highp|mediump|lowp)\s+)?\w+(?:\s*\[[^\]]*\])?)\s+([^;{]+);"""
        )
        private val structStart = Regex("""^\s*struct\s+\w+""")
        private val structDefinition = Regex("""struct\s+(\w+)\s*\{([^}]*)\}""")
        private val structMember = Regex("""^\s*(?:(?:highp|mediump|lowp)\s+)?(\w+)\s*(\[[^\]]*\])?\s+([\s\S]+)$""")
        private val comment = Regex("""//[^\n]*|/\*[\s\S]*?\*/""")
        private val locationInLayout = Regex("""location\s*=\s*(\d+)""")
        private val storageBlockSpanningLines =
            Regex("""layout\s*\([^)]*\)\s*(?:\w+\s+)*buffer\s+\w+\s*\{[^}]*\}\s*\w*\s*;""")
        private val samplePosition = Regex("""\bgl_SamplePosition\b""")
        private val fragCoord = Regex("""\bgl_FragCoord\b""")
        private val pointSize = Regex("""\bgl_PointSize\b""")
        private val mainFunction = Regex("""\bvoid\s+main\s*\(\s*(void)?\s*\)""")

        private val identifier = Regex("""\b[A-Za-z_]\w*\b""")
        // the generators for browsers write the precision qualifiers of OpenGL ES, which mean nothing here
        private val extension = Regex("""^\s*#extension""")
        private val uniformDeclaration = Regex("""^\s*uniform\s+(?:(?:highp|mediump|lowp)\s+)?(\w+)\s*(\[[^\]]*\])?\s+(\w+)\s*(\[[^\]]*\])?\s*;""")
        private val inOutDeclaration = Regex("""^\s*(flat\s+)?(in|out)\s+(?:(?:highp|mediump|lowp)\s+)?(\w+)\s+(\w+)\s*;""")
        private val opaqueType = Regex("""^(sampler|isampler|usampler|image|iimage|uimage|texture)""")
        private val instanceId = Regex("""\bgl_InstanceID\b""")
        private val vertexId = Regex("""\bgl_VertexID\b""")
        private val matrixColumns = mapOf("mat2" to 2, "mat3" to 3, "mat4" to 4)
        private val textureTypes = mapOf(
            "sampler2D" to "texture2D",
            "sampler3D" to "texture3D",
            "samplerCube" to "textureCube",
            "samplerCubeArray" to "textureCubeArray",
            "sampler2DArray" to "texture2DArray",
            "isampler2D" to "itexture2D",
            "usampler2D" to "utexture2D",
            "isampler2DArray" to "itexture2DArray",
            "usampler2DArray" to "utexture2DArray",
            "isampler3D" to "itexture3D",
            "usampler3D" to "utexture3D",
            "sampler2DMS" to "texture2DMS"
        )
    }
}

/**
 * Where the uniforms of a block are in it: in a uniform block with the layout std140, or in a storage block with the
 * layout std430.
 *
 * @param structs the members of the structs that uniforms can have as their type, by the name of the struct
 */
class UniformBlockLayoutWebGPU(
    uniforms: List<GlslUniform>, std430: Boolean = false, structs: Map<String, List<GlslUniform>> = emptyMap()
) {
    /**
     * A uniform that is a number, a vector, a matrix or an array of them, at its place in the block. The members of a
     * struct are such uniforms, with names as `light.color` and `lights[1].color`.
     *
     * @property offset where it starts, in bytes
     * @property stride the distance in bytes between its elements when it is an array, or 0
     */
    class Leaf(val uniform: GlslUniform, val offset: Int, val stride: Int)

    /** the offsets of the uniforms of the block, by name */
    val offsets: Map<String, Int>

    /** the distance in bytes between the elements of the uniforms that are arrays */
    val strides: Map<String, Int>
    val leaves: List<Leaf>
    val size: Int

    init {
        val offsets = mutableMapOf<String, Int>()
        val strides = mutableMapOf<String, Int>()
        val leaves = mutableListOf<Leaf>()
        fun roundUp(value: Int, to: Int) = (value + to - 1) / to * to

        // the alignment and the size of a value of a type
        fun typeLayout(type: String): Pair<Int, Int> = when (type) {
            "float", "int", "uint", "bool" -> 4 to 4
            "vec2", "ivec2", "uvec2", "bvec2" -> 8 to 8
            "vec3", "ivec3", "uvec3", "bvec3" -> 16 to 12
            "vec4", "ivec4", "uvec4", "bvec4" -> 16 to 16
            "mat2" -> if (std430) 8 to 16 else 16 to 32
            "mat3" -> 16 to 48
            "mat4" -> 16 to 64
            else -> {
                val members = structs[type] ?: error("no layout for a uniform of type $type")
                var end = 0
                var alignment = 4
                for (member in members) {
                    var (memberAlignment, memberSize) = typeLayout(member.type)
                    if (member.arraySize != null) {
                        if (!std430) memberAlignment = 16
                        memberSize = roundUp(memberSize, memberAlignment) * member.arraySize
                    }
                    end = roundUp(end, memberAlignment) + memberSize
                    alignment = maxOf(alignment, memberAlignment)
                }
                // a struct is aligned as a vec4 in a uniform block
                if (!std430) alignment = roundUp(alignment, 16)
                alignment to roundUp(end, alignment)
            }
        }

        /** Places [uniform] at or after [from], and gives where it ends. */
        fun place(uniform: GlslUniform, from: Int, prefix: String, top: Boolean): Int {
            var (alignment, size) = typeLayout(uniform.type)
            var stride = 0
            if (uniform.arraySize != null) {
                // in a uniform block the elements of an array are aligned as a vec4
                if (!std430) alignment = 16
                stride = roundUp(size, alignment)
                size = stride * uniform.arraySize
            }
            val offset = roundUp(from, alignment)
            val name = prefix + uniform.name
            if (top) {
                offsets[name] = offset
                if (uniform.arraySize != null) strides[name] = stride
            }
            val members = structs[uniform.type]
            if (members == null) {
                leaves.add(Leaf(GlslUniform(uniform.type, name, uniform.arraySize, uniform.initial), offset, stride))
            } else {
                // the members of the struct, of every element when it is an array
                for (element in 0 until (uniform.arraySize ?: 1)) {
                    var at = offset + element * stride
                    val elementName = if (uniform.arraySize != null) "$name[$element]." else "$name."
                    for (member in members) at = place(member, at, elementName, false)
                }
            }
            return offset + size
        }

        var offset = 0
        for (uniform in uniforms) offset = place(uniform, offset, "", true)
        this.offsets = offsets
        this.strides = strides
        this.leaves = leaves
        size = maxOf(16, (offset + 15) / 16 * 16)
    }
}
