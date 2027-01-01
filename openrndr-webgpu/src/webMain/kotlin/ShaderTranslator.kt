@file:OptIn(ExperimentalWasmJsInterop::class)

package org.openrndr.webgpu

import js.promise.Promise
import js.promise.await
import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.JsAny
import kotlin.js.JsString
import kotlin.js.js

/** Translates the GLSL of openrndr, after [GlslRewriter], to the WGSL that WebGPU takes. */
interface ShaderTranslator {
    /** @throws IllegalStateException when the source does not compile, with the messages of the compiler */
    fun translate(glsl: String, stage: ShaderStageWebGPU): String
}

/** the module of glslang and naga, as loaded by [importTranslators] */
internal external interface Translators : JsAny

// 'glslang-wasm-module' is the Emscripten module of the glslang-wasm package, which the package itself only gives
// through functions that return promises. webpack.config.d/glslang.js has the alias for it.
private fun importTranslators(): Promise<Translators> = js(
    """Promise.all([import('glslang-wasm-module'), import('naga-wasm')]).then(function (modules) {
        var options = {};
        options.print = function () {};
        options.printErr = function () {};
        return Promise.all([modules[0].default(options), modules[1].init()]).then(function (loaded) {
            if (!loaded[0]._initialize()) {
                throw new Error('glslang initialization failed');
            }
            loaded[0].resolveInclude = function () { return 0; };
            var translators = {};
            translators.glslang = loaded[0];
            translators.naga = modules[1];
            return translators;
        });
    })"""
)

// the arguments of _check are those of the compile function of glslang-wasm: the Vulkan client, no default version or
// includes, SPIR-V 1.0, which is what naga reads
private fun now(): Double = js("performance.now()")

// the storage of the session can be switched off or full, the translations are then made again
private fun sessionGet(key: String): String? =
    js("(function () { try { return globalThis.sessionStorage.getItem(key); } catch (e) { return null; } })()")

private fun sessionSet(key: String, value: String): Unit =
    js("{ try { globalThis.sessionStorage.setItem(key, value); } catch (e) { } }")

private fun translateGlsl(translators: Translators, source: String, stage: Int): JsString = js(
    """(function () {
        var glslang = translators.glslang;
        var sourcePointer = glslang.stringToNewUTF8(source);
        var emptyPointer = glslang.stringToNewUTF8('');
        var log = glslang.UTF8ToString(
            glslang._check(sourcePointer, emptyPointer, stage, 2, 100, 1, 0, emptyPointer, 0, 65536, 0, 0, 1, 0)
        );
        glslang._free(sourcePointer);
        glslang._free(emptyPointer);
        var length = glslang._spirvLength();
        if (!length) {
            throw new Error(log);
        }
        var start = glslang._spirvData() / 4;
        var input = {};
        input.from = 'spirv';
        input.to = 'wgsl';
        input.source = glslang.HEAPU32.slice(start, start + length);
        return translators.naga.translate(input);
    })()"""
)

/**
 * Translates GLSL to SPIR-V with glslang and SPIR-V to WGSL with naga, both as WebAssembly.
 *
 * The two modules are about 4 MB together (1.4 MB compressed), [load] fetches them. Translations are kept in the
 * session storage of the page, so that a page that is loaded again does not translate its shaders again.
 */
class ShaderTranslatorGlslangNaga private constructor(private val translators: Translators) : ShaderTranslator {

    /** how many shaders were translated, and how many milliseconds that took, for measurements */
    var translationCount = 0
        private set
    var translationTime = 0.0
        private set

    /** how many translations were taken from the session of the page, for measurements */
    var cachedCount = 0
        private set

    /**
     * the key under which the translation of [glsl] is kept in the session of the page: two hashes and the length of
     * the source, which is also kept with the translation and compared
     */
    private fun cacheKey(glsl: String, stage: ShaderStageWebGPU): String {
        var hash = 2166136261u
        for (c in glsl) hash = (hash xor c.code.toUInt()) * 16777619u
        return "openrndr-wgsl-2:${stage.stageName}:${glsl.length}:${glsl.hashCode()}:$hash"
    }

    override fun translate(glsl: String, stage: ShaderStageWebGPU): String {
        val start = now()
        // translating takes tens of milliseconds for a shader, a page that is loaded again has it done already
        val key = cacheKey(glsl, stage)
        sessionGet(key)?.let {
            cachedCount++
            translationTime += now() - start
            return it
        }
        return try {
            val wgsl = translateGlsl(translators, glsl, stage.glslangStage).toString()
            // GLSL has derivatives, and the texture lookups that use them, in branches that not all fragments take.
            // WGSL rejects them there unless it is told not to.
            val relaxed = if (stage == ShaderStageWebGPU.FRAGMENT) "diagnostic(off, derivative_uniformity);\n$wgsl" else wgsl
            relaxed.also { sessionSet(key, it) }
        } catch (e: Throwable) {
            error("the ${stage.stageName} shader does not translate to WGSL: ${e.message}")
        } finally {
            translationCount++
            translationTime += now() - start
        }
    }

    /** the modules of the translators, which all translators of a page share */
    internal val modules: JsAny get() = translators

    /** The translators that are being fetched, see [begin]. */
    class Pending internal constructor(private val promise: Promise<Translators>) {
        suspend fun await(): ShaderTranslatorGlslangNaga = try {
            ShaderTranslatorGlslangNaga(promise.await())
        } catch (e: Throwable) {
            // they are fetched again the next time
            if (loading === promise) loading = null
            throw e
        }
    }

    companion object {
        /**
         * the modules of the translators of the page, or the promise of them: they are made once, every driver of
         * the page translates with the same ones. A module of glslang has memory of its own that is not given back.
         */
        private var loading: Promise<Translators>? = null

        suspend fun load(): ShaderTranslatorGlslangNaga = begin().await()

        /** Starts to fetch the translators, to wait for them later: while the device of WebGPU is requested. */
        fun begin(): Pending = Pending(loading ?: importTranslators().also { loading = it })
    }
}
