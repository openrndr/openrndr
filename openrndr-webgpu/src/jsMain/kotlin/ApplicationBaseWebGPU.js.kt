package org.openrndr.webgpu

import org.openrndr.Application
import org.openrndr.ApplicationBase
import org.openrndr.Configuration
import org.openrndr.Program
import org.openrndr.applicationBaseFunc

// Sets [applicationBaseFunc] when the module is loaded, as the WebGL module does. This module depends on that one,
// so it is initialized after it and its application base is the one that stays.
@OptIn(ExperimentalStdlibApi::class, ExperimentalJsExport::class)
@EagerInitialization
@JsExport
val applicationBaseWebGPUInitializer = object {
    init {
        applicationBaseFunc = ::ApplicationBaseWebGPU
    }
}

actual class ApplicationBaseWebGPU actual constructor() : ApplicationBase() {
    actual override fun build(program: Program, configuration: Configuration): Application {
        // makes sure the initializer is not removed as dead code
        applicationBaseWebGPUInitializer
        return ApplicationWebGPU(program, configuration)
    }
}
