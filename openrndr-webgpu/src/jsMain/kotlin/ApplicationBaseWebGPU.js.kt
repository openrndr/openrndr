package org.openrndr.webgpu

import org.openrndr.Application
import org.openrndr.ApplicationBase
import org.openrndr.Configuration
import org.openrndr.Program
import org.openrndr.preferredApplicationBaseFunc

// Sets [preferredApplicationBaseFunc] when the module is loaded, so that programs are drawn with WebGPU whether this
// module or the WebGL module, which sets applicationBaseFunc, is initialized last.
@OptIn(ExperimentalStdlibApi::class, ExperimentalJsExport::class)
@EagerInitialization
@JsExport
val applicationBaseWebGPUInitializer = object {
    init {
        preferredApplicationBaseFunc = ::ApplicationBaseWebGPU
    }
}

actual class ApplicationBaseWebGPU actual constructor() : ApplicationBase() {
    actual override fun build(program: Program, configuration: Configuration): Application {
        // makes sure the initializer is not removed as dead code
        applicationBaseWebGPUInitializer
        return ApplicationWebGPU(program, configuration)
    }
}
