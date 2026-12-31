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
    suspend fun translate(glsl: String, stage: ShaderStageWebGPU): String
}

/** glslang and naga, as loaded by [importTranslators] */
private external interface Translators : JsAny

private fun importTranslators(): Promise<Translators> = js(
    """Promise.all([import('glslang-wasm'), import('naga-wasm')]).then(function (modules) {
        return Promise.all([modules[0].createGlslang(), modules[1].init()]).then(function (loaded) {
            var translators = {};
            translators.glslang = loaded[0];
            translators.naga = modules[1];
            return translators;
        });
    })"""
)

private fun translateGlsl(translators: Translators, source: String, stage: String): Promise<JsString> = js(
    """(function () {
        var options = {};
        options.stage = stage;
        options.client = 'vulkan';
        options.spirvVersion = '1.0';
        return translators.glslang.compile(source, options).then(function (result) {
            if (!result.spirv) {
                throw new Error(result.log);
            }
            var input = {};
            input.from = 'spirv';
            input.to = 'wgsl';
            input.source = result.spirv;
            return translators.naga.translate(input);
        });
    })()"""
)

/**
 * Translates GLSL to SPIR-V with glslang and SPIR-V to WGSL with naga, both as WebAssembly.
 *
 * The two modules are about 4 MB together (1.4 MB compressed). They are loaded when the first shader is translated.
 */
class ShaderTranslatorGlslangNaga : ShaderTranslator {
    private var translators: Translators? = null

    override suspend fun translate(glsl: String, stage: ShaderStageWebGPU): String {
        val translators = translators ?: importTranslators().await().also { translators = it }
        return try {
            translateGlsl(translators, glsl, stage.stageName).await().toString()
        } catch (e: Throwable) {
            error("the ${stage.stageName} shader does not translate to WGSL: ${e.message}")
        }
    }
}
