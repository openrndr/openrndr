package org.openrndr.draw

import org.openrndr.utils.collections.LRUCache

/**
 * A parameter of a shade style whose value is resolved in the shader: read from a texture, computed by GLSL code,
 * or a GLSL function. Shade style code reads it like any parameter, as `p_<name>`, and calls a function as
 * `p_<name>(arguments)`.
 *
 * The code of a [GlslParameter] or [GlslFunction] can call the functions of the preamble of the style and of the
 * [GlslLibrary]s it uses, the preamble can read dynamic parameters and call GLSL functions.
 *
 * Changing the texture of a [TextureParameter] or the values of the parameters of a [GlslParameter] or
 * [GlslFunction] does not recompile shaders, changing code or coordinates does.
 *
 * @see textureParameter
 * @see glslParameter
 * @see glslFunction
 */
sealed class DynamicParameter {
    /** the GLSL type of the value */
    abstract val glslType: String

    /** describes the structure of the parameter, two parameters with the same signature share shaders */
    internal abstract val signature: String

    /** the parameter type of styles that have this parameter, made once */
    internal val parameterType: String by lazy { "dynamic $signature" }

    /** the GLSL libraries the code of the parameter uses */
    open val libraries: List<GlslLibrary> get() = emptyList()
}

/**
 * An object that provides a [DynamicParameter], such as a preset that holds a [GlslFunction] and the parameters of
 * the user interface for it. A source can be set as a parameter of a style, or of a [GlslParameter] or [GlslFunction],
 * like the dynamic parameter itself. [dynamicParameter] is read when the style is used, so a source can replace its
 * dynamic parameter without setting it on the style again.
 *
 * [dynamicParameter] should return the same object until it is replaced: a different object makes the structure of
 * the style be compared again, an object with another structure makes another shader.
 *
 * ```
 * class Ripple : DynamicParameterSource {
 *     override val dynamicParameter = glslFunction<Vector2>("vec2 uv", "uv + p_amount * sin(uv.yx * 40.0)") {
 *         parameter("amount", 0.01)
 *     }
 *     var amount: Double by dynamicParameter.Parameter("amount")
 * }
 * filter.parameter("warp", Ripple())
 * ```
 */
interface DynamicParameterSource {
    /** the dynamic parameter of this source */
    val dynamicParameter: DynamicParameter
}

/** the dynamic parameter [value] is or provides, null when it is neither */
internal fun dynamicOf(value: Any?): DynamicParameter? = when (value) {
    is DynamicParameter -> value
    is DynamicParameterSource -> value.dynamicParameter
    else -> null
}

/**
 * The parameters of the code of a [GlslParameter] or [GlslFunction]
 */
internal class ParameterScope : StyleParameters {
    /** counts the changes of the structure of the parameters: their names and types */
    var structureVersion = 0L
        private set

    override var parameterValues: MutableMap<String, Any> = mutableMapOf()
    override var parameterTypes: ObservableHashmap<String, String> = ObservableHashmap(mutableMapOf()) { structureVersion++ }
    override var textureBaseIndex: Int = 0
}

/**
 * A parameter read from [texture] at [coordinate], a GLSL expression of the shade style language. By default the
 * texture covers the bounds of what is drawn, the way [Drawer.image] shows it, and in filters the input.
 */
class TextureParameter(
    val texture: ColorBuffer,
    override val glslType: String,
    val coordinate: String = DEFAULT_COORDINATE
) : DynamicParameter() {
    override val signature: String by lazy { "texture $glslType ${texture.type.colorSampling} $coordinate" }

    companion object {
        /** shows the texture over the bounds of what is drawn like [Drawer.image] does, and like the input of filters */
        const val DEFAULT_COORDINATE = "c_textureCoordinate"
    }
}

/**
 * A parameter computed by GLSL [code]: an expression, or a function body when it contains `return`. The code reads
 * its own parameters as `p_<name>`, which are set on this object and can be dynamic themselves, and can call the
 * functions of [libraries].
 */
class GlslParameter internal constructor(
    override val glslType: String,
    val code: String,
    override val libraries: List<GlslLibrary>,
    internal val scope: ParameterScope
) : DynamicParameter(), StyleParameters by scope {
    constructor(glslType: String, code: String, libraries: List<GlslLibrary> = emptyList()) :
            this(glslType, code, libraries, ParameterScope())

    override val signature: String by lazy { "glsl $glslType $code" + librariesSignature(libraries) }
}

/**
 * A parameter of type [T] read from [texture] at [coordinate]: a float reads the red channel, a vector the first
 * channels, a color all channels
 */
inline fun <reified T> textureParameter(
    texture: ColorBuffer,
    coordinate: String = TextureParameter.DEFAULT_COORDINATE
): TextureParameter = TextureParameter(texture, shadeStyleTypeToGLSL(shadeStyleType<T>()), coordinate)

/**
 * A parameter of type [T] computed by GLSL [code], an expression or a function body with `return`, that can call the
 * functions of [libraries]. [parameters] sets the parameters the code reads.
 *
 * ```
 * parameter("amount", glslParameter<Double>("0.5 + 0.5 * sin(p_time + c_boundsPosition.x * 10.0)") {
 *     parameter("time", seconds)
 * })
 * ```
 */
inline fun <reified T> glslParameter(
    code: String,
    libraries: List<GlslLibrary> = emptyList(),
    parameters: StyleParameters.() -> Unit = {}
): GlslParameter = GlslParameter(shadeStyleTypeToGLSL(shadeStyleType<T>()), code, libraries).apply(parameters)

/**
 * A GLSL function with [arguments], a GLSL parameter list such as `vec2 p, float r`, that returns a [glslType].
 * [code] is an expression or a function body with `return`, it reads its own parameters as `p_<name>`, which are set
 * on this object and can be dynamic themselves, and can call the functions of [libraries]. Shade style code calls it
 * as `p_<name>(arguments)`.
 */
class GlslFunction internal constructor(
    override val glslType: String,
    val arguments: String,
    val code: String,
    override val libraries: List<GlslLibrary>,
    internal val scope: ParameterScope
) : DynamicParameter(), StyleParameters by scope {
    constructor(glslType: String, arguments: String, code: String, libraries: List<GlslLibrary> = emptyList()) :
            this(glslType, arguments, code, libraries, ParameterScope())

    override val signature: String by lazy { "function $glslType ($arguments) $code" + librariesSignature(libraries) }

    /**
     * The GLSL types of the [arguments], without their names and precision qualifiers: `vec2 p, in highp float r[2]`
     * has the types `vec2` and `in float[2]`. With [glslType] they are the contract of the function, functions with
     * the same contract can replace each other.
     */
    val argumentTypes: List<String> by lazy { glslArgumentTypes(arguments) }

    /** does this function return [returnType] and take arguments of [argumentTypes]? */
    fun hasContract(returnType: String, vararg argumentTypes: String): Boolean =
        glslType == returnType && this.argumentTypes == argumentTypes.toList()

    /** the number of arguments */
    internal val arity: Int get() = argumentTypes.size
}

private val glslPrecisions = setOf("lowp", "mediump", "highp")

/** the types of a GLSL parameter list, see [GlslFunction.argumentTypes] */
internal fun glslArgumentTypes(arguments: String): List<String> {
    if (arguments.isBlank()) return emptyList()
    // split at the commas outside of brackets
    val parts = mutableListOf<String>()
    var depth = 0
    var start = 0
    for ((i, c) in arguments.withIndex()) {
        when (c) {
            '(', '[' -> depth++
            ')', ']' -> depth--
            ',' -> if (depth == 0) {
                parts.add(arguments.substring(start, i)); start = i + 1
            }
        }
    }
    parts.add(arguments.substring(start))
    return parts.map { part ->
        val words = part.replace("[", " [").trim().split(Regex("\\s+")).filter { it !in glslPrecisions }
        // the brackets of the type or of the name, the name is the last word that is not a bracket
        val arrays = words.filter { it.startsWith("[") }.joinToString("") { it.replace(" ", "") }
        val names = words.filter { !it.startsWith("[") }
        (if (names.size > 1) names.dropLast(1) else names).joinToString(" ") + arrays
    }
}

/**
 * A GLSL function that returns a [T], with [arguments], a GLSL parameter list such as `vec2 p`. [code] is an
 * expression or a function body with `return` that can call the functions of [libraries], [parameters] sets the
 * parameters the code reads. Shade style code calls it as `p_<name>(arguments)`, which makes shade styles that take
 * functions, such as signed distance functions:
 *
 * ```
 * parameter("shape", glslFunction<Double>("vec2 p", "length(p - 0.5) - p_radius") {
 *     parameter("radius", 0.25)
 * })
 * // in the shade style: float d = p_shape(c_boundsPosition.xy);
 * ```
 */
inline fun <reified T> glslFunction(
    arguments: String,
    code: String,
    libraries: List<GlslLibrary> = emptyList(),
    parameters: StyleParameters.() -> Unit = {}
): GlslFunction =
    GlslFunction(shadeStyleTypeToGLSL(shadeStyleType<T>()), arguments, code, libraries).apply(parameters)

/**
 * A shade style that is [original] with its dynamic parameters replaced by resolver functions and uniforms. Its
 * values are read from [original] when they are used, its structure is updated when the structure of [original]
 * changes.
 */
private class ResolvedShadeStyle(val original: ShadeStyle) : ShadeStyle() {
    /**
     * The structure version of the original with its dynamic parameters and the structure versions of their scopes,
     * dynamic parameters compare by identity. When it differs [signature] tells if the structure changed.
     */
    var versions: List<Any> = emptyList()

    override var parameterValues: MutableMap<String, Any> = ResolvedValues({ original.parameterValues }, { versions })
    override var bufferValues: MutableMap<String, Any>
        get() = original.bufferValues
        set(value) {
            original.bufferValues = value
        }
    override val imageValues: MutableMap<String, Array<out ImageBinding>> get() = original.imageValues
    override var textureBaseIndex: Int
        get() = original.textureBaseIndex
        set(value) {
            original.textureBaseIndex = value
        }

    /** the structure version and the structural signature of the original when it was resolved */
    var signature: String? = null
}

/**
 * The parameter values of a style, read by [source], with dynamic parameters expanded to the uniforms of their
 * resolvers. The names of the uniforms are made once for every [layout], an object that changes when the structure of
 * the parameters changes. Iterating the values reads them from [source], it does not copy them.
 */
internal class ResolvedValues(
    private val source: () -> Map<String, Any>,
    private val layout: () -> Any?
) : AbstractMutableMap<String, Any>() {
    /**
     * A uniform of the resolved style: the value at [path] in the source, a path through the scopes of nested dynamic
     * parameters, or the texture of the texture parameter at [path] when [texture] is true
     */
    private class Slot(val path: Array<String>, val key: String, val texture: Boolean)

    private var slots = emptyArray<Slot>()
    private var slotsLayout: Any? = Unit

    private fun slots(): Array<Slot> {
        val current = layout()
        if (current !== slotsLayout) {
            slotsLayout = current
            val result = mutableListOf<Slot>()
            fun expand(path: List<String>, prefix: String, values: Map<String, Any>) {
                for ((key, value) in values) {
                    when (val dynamic = dynamicOf(value)) {
                        is TextureParameter -> result.add(Slot((path + key).toTypedArray(), "$prefix${key}_texture", true))
                        is GlslParameter -> expand(path + key, "$prefix${key}_", dynamic.scope.parameterValues)
                        is GlslFunction -> expand(path + key, "$prefix${key}_", dynamic.scope.parameterValues)
                        null -> result.add(Slot((path + key).toTypedArray(), "$prefix$key", false))
                    }
                }
            }
            expand(emptyList(), "", source())
            slots = result.toTypedArray()
        }
        return slots
    }

    /** the value of [slot], null when it is not present */
    private fun valueOf(slot: Slot): Any? {
        var values: Map<String, Any> = source()
        val last = slot.path.size - 1
        for (i in 0 until last) {
            val scope = scopeOf(dynamicOf(values[slot.path[i]]) ?: return null) ?: return null
            values = scope.parameterValues
        }
        val value = values[slot.path[last]] ?: return null
        return if (slot.texture) (dynamicOf(value) as? TextureParameter)?.texture else value
    }

    override fun put(key: String, value: Any): Any? = error("the values of resolved shade styles are read only")

    override val size: Int get() = slots().size

    override fun isEmpty(): Boolean = size == 0

    override val entries: MutableSet<MutableMap.MutableEntry<String, Any>> =
        object : AbstractMutableSet<MutableMap.MutableEntry<String, Any>>() {
            override val size: Int get() = this@ResolvedValues.size

            override fun add(element: MutableMap.MutableEntry<String, Any>): Boolean =
                error("the values of resolved shade styles are read only")

            override fun iterator(): MutableIterator<MutableMap.MutableEntry<String, Any>> =
                object : MutableIterator<MutableMap.MutableEntry<String, Any>> {
                    private val slots = slots()
                    private var index = 0
                    private var next: MutableMap.MutableEntry<String, Any>? = null

                    override fun hasNext(): Boolean {
                        while (next == null && index < slots.size) {
                            val slot = slots[index++]
                            val value = valueOf(slot) ?: continue
                            next = ResolvedEntry(slot.key, value)
                        }
                        return next != null
                    }

                    override fun next(): MutableMap.MutableEntry<String, Any> {
                        if (!hasNext()) throw NoSuchElementException()
                        return next!!.also { next = null }
                    }

                    override fun remove() = error("the values of resolved shade styles are read only")
                }
        }
}

private class ResolvedEntry(override val key: String, override val value: Any) : MutableMap.MutableEntry<String, Any> {
    override fun setValue(newValue: Any): Any = error("the values of resolved shade styles are read only")
}

/**
 * Do [versions] equal the versions of a style with [structureVersion] and [values], see [scopeVersions]? It compares
 * without making the versions.
 */
private fun versionsMatch(versions: List<Any>, structureVersion: Long, values: Map<String, Any>): Boolean {
    if (versions.isEmpty() || (versions[0] as? Long) != structureVersion) return false
    return matchScopeVersions(versions, 1, values) == versions.size
}

/** the index in [versions] after the scope versions of [values], -1 when they differ */
private fun matchScopeVersions(versions: List<Any>, start: Int, values: Map<String, Any>): Int {
    var index = start
    for (value in values.values) {
        val dynamic = dynamicOf(value) ?: continue
        if (index >= versions.size || versions[index] !== dynamic) return -1
        index++
        val scope = scopeOf(dynamic) ?: continue
        if (index >= versions.size || (versions[index] as? Long) != scope.structureVersion) return -1
        index = matchScopeVersions(versions, index + 1, scope.parameterValues)
        if (index == -1) return -1
    }
    return index
}

/** does a style with [types] have dynamic parameters? Dynamic parameters have dynamic types. */
private fun hasDynamicTypes(types: Map<String, String>): Boolean {
    for (type in types.values) {
        if (type.startsWith("dynamic ") || type == DYNAMIC_SOURCE_TYPE) return true
    }
    return false
}

/**
 * The dynamic parameters in [values] and the structure versions of their scopes, recursively. Dynamic parameters
 * compare by identity, a parameter replaced by another with the same type but other nested parameters changes it.
 */
private fun scopeVersions(values: Map<String, Any>): List<Any> = buildList {
    for (value in values.values) {
        val dynamic = dynamicOf(value)
        if (dynamic != null) {
            add(dynamic)
            scopeOf(dynamic)?.let {
                add(it.structureVersion)
                addAll(scopeVersions(it.parameterValues))
            }
        }
    }
}

/**
 * The values of the shade style language that resolvers can read, with their GLSL types. They are passed to
 * resolvers as arguments, the `c_` values are not defined before preambles in every shader.
 */
private val contextValues = listOf(
    "c_instance" to "int",
    "c_element" to "int",
    "c_screenPosition" to "vec2",
    "c_screenSize" to "vec2",
    "c_contourPosition" to "float",
    "c_boundsPosition" to "vec3",
    "c_boundsSize" to "vec3",
    "c_textureCoordinate" to "vec2"
)

/** the parameters of the code of a GLSL parameter or function */
private fun scopeOf(value: Any): ParameterScope? = when (value) {
    is GlslParameter -> value.scope
    is GlslFunction -> value.scope
    else -> null
}

/** the code of [value] and of its nested dynamic parameters */
private fun codeOf(value: DynamicParameter): List<String> = when (value) {
    is TextureParameter -> listOf(value.coordinate)
    is GlslParameter -> listOf(value.code)
    is GlslFunction -> listOf(value.code)
} + (scopeOf(value)?.parameterValues?.values?.mapNotNull { dynamicOf(it) }?.flatMap { codeOf(it) } ?: emptyList())

/**
 * The resolver functions of a dynamic parameter, their [prototypes], the uniforms they read, and [definition] which
 * defines `p_<key>` for given context arguments
 */
private class Resolver(
    val prototypes: String,
    val functions: String,
    val uniformTypes: Map<String, String>,
    val definition: (contextArguments: List<String>) -> String
)

/**
 * Generates the resolver of the dynamic parameter [value] that is read as `p_[key]`: `r_<key>(arguments, context)`
 * with the functions it calls before it. [context] are the context values the resolver and its nested resolvers read,
 * they are the last arguments of every resolver. `p_<key>` is a macro that calls the resolver with the context
 * arguments where it is defined: the context values in shade style code, the context arguments in resolvers.
 */
private fun resolver(key: String, value: DynamicParameter, context: List<Pair<String, String>>): Resolver {
    val prototypes = StringBuilder()
    val functions = StringBuilder()
    val uniformTypes = mutableMapOf<String, String>()
    // inside resolvers the context values are arguments
    val contextRenames = context.associate { (name, _) -> name to "ctx_" + name.removePrefix("c_") }
    val contextParameters = context.map { (name, type) -> "$type ${contextRenames.getValue(name)}" }
    val contextArguments = context.map { contextRenames.getValue(it.first) }

    /** adds the function with [signature] and [body] and its prototype */
    fun function(signature: String, body: String) {
        prototypes.appendLine("$signature;")
        functions.appendLine("$signature $body")
    }

    /** the body of GLSL code: an expression is returned */
    fun body(code: String) = if (Regex("\\breturn\\b").containsMatchIn(code)) code else "return ${value.glslType}($code);"

    /**
     * Namespaces the parameters of the code with the key of this parameter. Nested dynamic parameters are macros that
     * call their resolvers with the context arguments of this resolver.
     */
    fun resolveScope(scope: ParameterScope): Map<String, String> {
        val renames = contextRenames.toMutableMap()
        for ((name, nested) in scope.parameterValues) {
            val nestedKey = "${key}_$name"
            renames["p_$name"] = "p_$nestedKey"
            val nestedDynamic = dynamicOf(nested)
            if (nestedDynamic != null) {
                val nestedResolver = resolver(nestedKey, nestedDynamic, context)
                prototypes.append(nestedResolver.prototypes)
                functions.append(nestedResolver.functions)
                functions.append(nestedResolver.definition(contextArguments))
                uniformTypes.putAll(nestedResolver.uniformTypes)
            } else {
                uniformTypes[nestedKey] = scope.parameterTypes[name] ?: error("no type for parameter '$name'")
            }
        }
        return renames
    }

    val definition: (List<String>) -> String = when (value) {
        is TextureParameter -> {
            val sampler = "${key}_texture"
            uniformTypes[sampler] = when (value.texture.type.colorSampling) {
                ColorSampling.UNSIGNED_INTEGER -> "ColorBuffer_UINT"
                ColorSampling.SIGNED_INTEGER -> "ColorBuffer_SINT"
                else -> "ColorBuffer"
            }
            val channels = when (value.glslType) {
                "float", "int", "bool" -> ".r"
                "vec2", "ivec2" -> ".rg"
                "vec3", "ivec3" -> ".rgb"
                else -> ""
            }
            val coordinate = glslRename(value.coordinate, contextRenames)
            function(
                "${value.glslType} r_$key(${contextParameters.joinToString(", ")})",
                "{ return ${value.glslType}(texture(p_$sampler, $coordinate)$channels); }"
            )
            ({ arguments -> "#define p_$key (r_$key(${arguments.joinToString(", ")}))\n" })
        }

        is GlslParameter -> {
            val code = glslRename(value.code, resolveScope(value.scope)).trim()
            function("${value.glslType} r_$key(${contextParameters.joinToString(", ")})", "{\n${body(code)}\n}")
            ({ arguments -> "#define p_$key (r_$key(${arguments.joinToString(", ")}))\n" })
        }

        is GlslFunction -> {
            val code = glslRename(value.code, resolveScope(value.scope)).trim()
            val parameters = (listOf(value.arguments).filter { it.isNotBlank() } + contextParameters).joinToString(", ")
            function("${value.glslType} r_$key($parameters)", "{\n${body(code)}\n}")
            // GLSL has no variadic macros, the macro has the arity of the function
            val macroArguments = List(value.arity) { "a$it" }
            ({ arguments ->
                if (arguments.isEmpty()) "#define p_$key r_$key\n"
                else "#define p_$key(${macroArguments.joinToString(", ")}) r_$key(${(macroArguments + arguments).joinToString(", ")})\n"
            })
        }
    }
    return Resolver(prototypes.toString(), functions.toString(), uniformTypes, definition)
}

/** does [code] read the identifier [name]? */
private fun reads(code: String?, name: String): Boolean =
    code != null && glslTokens(code).any { it.kind == GlslToken.Kind.IDENTIFIER && it.text == name }

/**
 * The resolvers of the dynamic parameters of a style and the types of the uniforms of the resolved style
 */
private class ParameterResolution(
    val uniformTypes: Map<String, String>,
    private val resolvers: Map<String, Pair<Resolver, List<String>>>
) {
    /**
     * The resolvers of the parameters that are read by [code], the code of a shader stage: their prototypes and the
     * definitions of `p_<key>`, which go before the preamble so that it can read the parameters, and their functions,
     * which go after the preamble so that they can call its functions. `p_<key>` calls the resolver with the context
     * values where it is read.
     */
    fun code(vararg code: String?): Pair<String, String> {
        val read = resolvers.filter { (key, _) -> code.any { reads(it, "p_$key") } }.values
        return read.joinToString("") { (resolver, context) -> resolver.prototypes + resolver.definition(context) } to
                read.joinToString("") { (resolver, _) -> resolver.functions }
    }
}

/**
 * Resolves the dynamic parameters in [values], plain parameters keep their [types]
 */
private fun resolveParameters(values: Map<String, Any>, types: Map<String, String>): ParameterResolution {
    val uniformTypes = mutableMapOf<String, String>()
    val resolvers = mutableMapOf<String, Pair<Resolver, List<String>>>()
    for ((key, value) in values) {
        val dynamic = dynamicOf(value)
        if (dynamic != null) {
            // the context values read anywhere in the resolver and its nested resolvers
            val code = codeOf(dynamic)
            val context = contextValues.filter { (name, _) -> code.any { reads(it, name) } }
            resolver(key, dynamic, context).also {
                resolvers[key] = it to context.map { (name, _) -> name }
                uniformTypes.putAll(it.uniformTypes)
            }
        } else {
            uniformTypes[key] = types[key] ?: error("no type for parameter '$key'")
        }
    }
    return ParameterResolution(uniformTypes, resolvers)
}

/**
 * Resolutions by the structure they were made for, so that equal shade styles made anew, for example every frame,
 * do not resolve their dynamic parameters again
 */
private val resolutionCache = LRUCache<String, Pair<Map<String, String>, List<StageCode>>>(256)

/**
 * The code that a stage gets around its preamble: [beforePreamble] are the libraries it uses, the prototypes of the
 * resolvers of the parameters it reads and the definitions of the parameters, [afterPreamble] are the resolvers
 */
private class StageCode(val beforePreamble: String, val afterPreamble: String) {
    /** the preamble with the code around it */
    fun around(preamble: String?): String? =
        if (beforePreamble.isEmpty() && afterPreamble.isEmpty()) preamble
        else beforePreamble + (preamble?.let { if (it.endsWith("\n")) it else it + "\n" } ?: "") + afterPreamble
}

/** describes the structure of parameters: their names and types, the signatures of dynamic parameters, recursively */
private fun structuralSignature(values: Map<String, Any>, types: Map<String, String>): String = buildString {
    for ((key, value) in values) {
        append(key).append('=')
        val dynamic = dynamicOf(value)
        if (dynamic != null) {
            append(dynamic.signature)
            scopeOf(dynamic)?.let { scope ->
                append('{').append(structuralSignature(scope.parameterValues, scope.parameterTypes)).append('}')
            }
        } else {
            append(types[key])
        }
        append(';')
    }
}

/** the libraries of the dynamic parameters in [values], recursively */
private fun parameterLibraries(values: Map<String, Any>): List<GlslLibrary> = buildList {
    for (value in values.values) {
        val dynamic = dynamicOf(value)
        if (dynamic != null) {
            addAll(dynamic.libraries)
            scopeOf(dynamic)?.let { addAll(parameterLibraries(it.parameterValues)) }
        }
    }
}

/**
 * The uniform types and the code of every stage that goes around its preamble: the libraries it uses and the
 * resolvers of the parameters it reads. The code of a stage is the list of code of that stage, [libraries] are the
 * libraries of the style.
 */
private fun cachedResolution(
    values: Map<String, Any>,
    types: Map<String, String>,
    libraries: List<GlslLibrary>,
    stages: List<List<String?>>
): Pair<Map<String, String>, List<StageCode>> {
    val key = buildString {
        for (stage in stages) {
            for (code in stage) append(code ?: "").append('\u0001')
            append('\u0002')
        }
        append(librariesSignature(libraries)).append('\u0002')
        append(structuralSignature(values, types))
    }
    return resolutionCache.get(key) ?: resolveParameters(values, types).let { resolution ->
        val collected = collectLibraries(libraries + parameterLibraries(values))
        val stageCode = stages.map { stage ->
            val (declarations, resolvers) = resolution.code(*stage.toTypedArray())
            StageCode(libraryCode(collected, stage + resolvers) + declarations, resolvers)
        }
        (resolution.uniformTypes to stageCode).also { resolutionCache.set(key, it) }
    }
}

/**
 * This shade style with its dynamic parameters and libraries resolved: the shade style itself when it has none,
 * otherwise a shade style that reads them through resolver functions and has the code of the libraries it uses in its
 * preambles. Shade style managers use it to make shaders.
 * @see DynamicParameter
 */
fun ShadeStyle.resolveDynamicParameters(): ShadeStyle {
    val structureVersion = structureVersion
    if (dynamicCheckVersion != structureVersion) {
        // dynamic parameters have dynamic types, the types are part of the structure
        dynamicCheckVersion = structureVersion
        hasDynamicParameters = hasDynamicTypes(parameterTypes)
    }
    if (libraries.isEmpty() && !hasDynamicParameters) {
        return this
    }
    val resolved = resolvedStyle as? ResolvedShadeStyle ?: ResolvedShadeStyle(this).also { resolvedStyle = it }
    if (versionsMatch(resolved.versions, structureVersion, parameterValues)) {
        return resolved
    }
    resolved.versions = listOf(structureVersion) + scopeVersions(parameterValues)
    // other dynamic parameters with the same structure, for example made anew every frame, keep the resolution
    val signature = "$structureVersion;" + structuralSignature(parameterValues, parameterTypes)
    if (signature == resolved.signature) {
        return resolved
    }
    resolved.signature = signature

    val (uniformTypes, stageResolvers) = cachedResolution(
        parameterValues, parameterTypes, libraries,
        listOf(listOf(vertexPreamble, vertexTransform), listOf(geometryPreamble, geometryTransform), listOf(fragmentPreamble, fragmentTransform))
    )
    resolved.parameterTypes.clear()
    resolved.parameterTypes.putAll(uniformTypes)

    resolved.vertexPreamble = stageResolvers[0].around(vertexPreamble)
    resolved.geometryPreamble = stageResolvers[1].around(geometryPreamble)
    resolved.fragmentPreamble = stageResolvers[2].around(fragmentPreamble)
    resolved.vertexTransform = vertexTransform
    resolved.geometryTransform = geometryTransform
    resolved.fragmentTransform = fragmentTransform
    resolved.extensions = extensions

    resolved.buffers.clear(); resolved.buffers.putAll(buffers)
    resolved.bufferTypes.clear(); resolved.bufferTypes.putAll(bufferTypes)
    resolved.bufferFlags.clear(); resolved.bufferFlags.putAll(bufferFlags)
    resolved.bufferAccess.clear(); resolved.bufferAccess.putAll(bufferAccess)
    resolved.imageTypes.clear(); resolved.imageTypes.putAll(imageTypes)
    resolved.imageAccess.clear(); resolved.imageAccess.putAll(imageAccess)
    resolved.imageFlags.clear(); resolved.imageFlags.putAll(imageFlags)
    resolved.imageArrayLength.clear(); resolved.imageArrayLength.putAll(imageArrayLength)
    resolved.imageBindings.clear(); resolved.imageBindings.putAll(imageBindings)
    resolved.outputs.clear(); resolved.outputs.putAll(outputs)
    resolved.attributes.clear(); resolved.attributes.addAll(attributes)
    resolved.suppressDefaultOutput = suppressDefaultOutput
    resolved.dirty = true
    return resolved
}

/**
 * This compute style with its dynamic parameters and libraries resolved: the compute style itself when it has none,
 * otherwise a compute style that reads them through resolver functions and has the code of the libraries it uses in
 * its preamble. Compute style managers use it to make compute shaders.
 *
 * Compute shaders have no shade style language values (`c_`), resolvers can read built-in values such as
 * `gl_GlobalInvocationID`, texture parameters need a coordinate.
 * @see DynamicParameter
 */
fun ComputeStyle.resolveDynamicParameters(): ComputeStyle {
    val structureVersion = structureVersion
    if (dynamicCheckVersion != structureVersion) {
        dynamicCheckVersion = structureVersion
        hasDynamicParameters = hasDynamicTypes(parameterTypes)
    }
    if (libraries.isEmpty() && !hasDynamicParameters) {
        return this
    }
    val original = this
    val resolved = resolvedStyle ?: ComputeStyle().also {
        it.parameterValues = ResolvedValues({ original.parameterValues }, { original.resolvedVersions })
        resolvedStyle = it
    }
    if (!versionsMatch(resolvedVersions, structureVersion, parameterValues)) {
        resolvedVersions = listOf(structureVersion) + scopeVersions(parameterValues)
        val signature = "$structureVersion;" + structuralSignature(parameterValues, parameterTypes)
        if (signature != resolvedSignature) {
            resolvedSignature = signature
            val (uniformTypes, stageResolvers) = cachedResolution(
                parameterValues, parameterTypes, libraries, listOf(listOf(computePreamble, computeTransform))
            )
            resolved.computePreamble = stageResolvers[0].around(computePreamble) ?: ""
            resolved.parameterTypes.clear()
            resolved.parameterTypes.putAll(uniformTypes)
            // putAll does not count as a change of the structure
            resolved.structureVersion++
        }
    }
    resolved.computeTransform = computeTransform
    resolved.workGroupSize = workGroupSize
    resolved.textureBaseIndex = textureBaseIndex
    resolved.bufferValues = bufferValues
    // the bindings are not part of the structure version, they are copied when they changed
    syncMap(resolved.buffers, buffers)
    syncMap(resolved.bufferTypes, bufferTypes)
    syncMap(resolved.bufferAccess, bufferAccess)
    syncMap(resolved.bufferFlags, bufferFlags)
    syncMap(resolved.imageBindings, imageBindings)
    syncMap(resolved.imageTypes, imageTypes)
    syncMap(resolved.imageValues, imageValues)
    syncMap(resolved.imageAccess, imageAccess)
    syncMap(resolved.imageFlags, imageFlags)
    syncMap(resolved.imageArrayLength, imageArrayLength)
    return resolved
}

/** makes [target] equal to [source] when it differs */
private fun <K, V> syncMap(target: MutableMap<K, V>, source: Map<K, V>) {
    if (target != source) {
        target.clear()
        target.putAll(source)
    }
}
