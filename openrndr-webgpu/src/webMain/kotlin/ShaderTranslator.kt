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
private external interface Translators : JsAny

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
 * The two modules are about 4 MB together (1.4 MB compressed), [load] fetches them.
 */
class ShaderTranslatorGlslangNaga private constructor(private val translators: Translators) : ShaderTranslator {

    override fun translate(glsl: String, stage: ShaderStageWebGPU): String {
        return try {
            translateGlsl(translators, glsl, stage.glslangStage).toString()
        } catch (e: Throwable) {
            error("the ${stage.stageName} shader does not translate to WGSL: ${e.message}")
        }
    }

    companion object {
        suspend fun load(): ShaderTranslatorGlslangNaga = ShaderTranslatorGlslangNaga(importTranslators().await())
    }
}
