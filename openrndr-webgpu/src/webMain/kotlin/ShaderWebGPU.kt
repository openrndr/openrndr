@file:Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")

package org.openrndr.webgpu

import org.graphiks.webgpu.GPURenderPassEncoder
import org.graphiks.webgpu.GPUShaderStage
import org.graphiks.webgpu.descriptors.ShaderModuleDescriptor
import org.openrndr.draw.*

/**
 * A vertex and a fragment shader that are written in GLSL and translated to WGSL.
 */
class ShaderWebGPU private constructor(
    driver: DriverWebGPU,
    val vertex: RewrittenGlsl,
    val fragment: RewrittenGlsl,
    name: String,
    override val session: Session?
) : BindingsWebGPU(driver, name, listOf(vertex to GPUShaderStage.Vertex, fragment to GPUShaderStage.Fragment)), Shader {

    private constructor(driver: DriverWebGPU, stages: Pair<RewrittenGlsl, RewrittenGlsl>, name: String, session: Session?) :
            this(driver, stages.first, stages.second, name, session)

    constructor(driver: DriverWebGPU, vertexSource: String, fragmentSource: String, name: String, session: Session?) :
            this(driver, GlslRewriter().rewriteProgram(vertexSource, fragmentSource), name, session)

    val vertexModule = device.createShaderModule(
        ShaderModuleDescriptor(driver.translator.translate(vertex.source, ShaderStageWebGPU.VERTEX), label = "$name vertex")
    )
    val fragmentModule = device.createShaderModule(
        ShaderModuleDescriptor(driver.translator.translate(fragment.source, ShaderStageWebGPU.FRAGMENT), label = "$name fragment")
    )

    /** the locations of the inputs of the vertex shader by name */
    val attributeLocations: Map<String, Int> = vertex.attributes.associate { it.name to it.location }

    /** Binds the uniforms as they are now, the textures and the buffers, for the next draw of [pass]. */
    fun bind(pass: GPURenderPassEncoder) {
        val (bindGroup, offsets) = bindGroup()
        pass.setBindGroup(0u, bindGroup, offsets)
    }

    override val types: Set<ShaderType> = setOf(ShaderType.VERTEX, ShaderType.FRAGMENT)

    override fun begin() {
    }

    override fun end() {
    }

    override fun createBlock(blockName: String): UniformBlock? = null
    override fun blockLayout(blockName: String): UniformBlockLayout? = null

    override fun block(blockName: String, block: UniformBlock) {
        unsupported("uniform blocks of shade styles")
    }

    override fun destroy() {
        driver.forget(this)
        destroyBindings()
        vertexModule.close()
        fragmentModule.close()
        session?.untrack(this)
    }
}
