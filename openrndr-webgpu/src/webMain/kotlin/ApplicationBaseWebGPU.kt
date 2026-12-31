package org.openrndr.webgpu

import org.openrndr.Application
import org.openrndr.ApplicationBase
import org.openrndr.Configuration
import org.openrndr.Program

/**
 * Builds the applications of programs that are drawn with WebGPU. With this module in a build, `application { }`
 * uses it.
 */
expect class ApplicationBaseWebGPU() : ApplicationBase {
    override fun build(program: Program, configuration: Configuration): Application
}
