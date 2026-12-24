@file:Suppress("DEPRECATION")

package org.openrndr.internal.glcommon

import io.github.oshai.kotlinlogging.KotlinLogging
import org.openrndr.draw.*
import org.openrndr.internal.Driver

private val logger = KotlinLogging.logger {  }
class ShadeStyleManagerGLCommon(
    name: String,
    val vsGenerator: (ShadeStructure) -> String,
    val tcsGenerator: ((ShadeStructure) -> String)?,
    val tesGenerator: ((ShadeStructure) -> String)?,
    val gsGenerator: ((ShadeStructure) -> String)?,
    val fsGenerator: (ShadeStructure) -> String
) : ShadeStyleManager(name), StyleManagerDispatchUniform, StyleManagerDispatchImageBindings,
    StyleManagerDispatchBufferBindings {

    override var imageIndex: Int = 0
    override var textureIndex: Int = 0
    override val uniformNames = UniformNames()

    private var defaultShader: Shader? = null
    private val shaders = mutableMapOf<ShadeStructure, Shader>()

    /** the structure and the shader of the last draw, styles are often drawn many times in a row */
    private var lastStructure: ShadeStructure? = null
    private var lastShader: Shader? = null

    /** the instance formats with the formats of the attributes of [style], [instanceFormats] when it has none */
    private fun outputInstanceFormats(style: ShadeStyle?, instanceFormats: List<VertexFormat>): List<VertexFormat> {
        val attributes = style?.attributes
        if (attributes.isNullOrEmpty()) return instanceFormats
        return instanceFormats + attributes.map { it.vertexFormat }
    }

    override fun shader(
        shadeStyle: ShadeStyle?,
        vertexFormats: List<VertexFormat>,
        instanceFormats: List<VertexFormat>
    ): Shader {
        // dynamic parameters are read through generated resolver functions
        val style = shadeStyle?.resolveDynamicParameters()

        // the configuration of the driver before the generated shader, with the extensions of the shade style enabled
        // straight after its #version line: GLSL ES takes #extension directives nowhere else
        fun String.prependConfig(type: ShaderType, structure: ShadeStructure): String {
            val config = Driver.instance.shaderConfiguration(type)
            if (structure.extensions.isEmpty()) return "$config\n$this"
            val enabled = structure.extensions.joinToString("\n") { "#extension $it : enable" }
            val lines = config.lines()
            val version = lines.indexOfFirst { it.trimStart().startsWith("#version") }
            return (lines.take(version + 1) + enabled + lines.drop(version + 1)).joinToString("\n") + "\n" + this
        }
        if (style == null) {
            return run {
                if (defaultShader == null) {
                    val outputInstanceFormats = outputInstanceFormats(null, instanceFormats)
                    logger.debug { "Creating default shader $name" }
                    val structure = structureFromShadeStyle(style, vertexFormats, outputInstanceFormats)
                    defaultShader = Shader.createFromCode(
                        vsCode = vsGenerator(structure).prependConfig(ShaderType.VERTEX, structure),
                        tcsCode = tcsGenerator?.invoke(structure)?.prependConfig(ShaderType.TESSELLATION_CONTROL, structure),
                        tesCode = tesGenerator?.invoke(structure)?.prependConfig(ShaderType.TESSELLATION_EVALUATION, structure),
                        gsCode = gsGenerator?.invoke(structure)?.prependConfig(ShaderType.GEOMETRY, structure),
                        fsCode = fsGenerator(structure).prependConfig(ShaderType.FRAGMENT, structure),
                        name = "shade-style-default:$name",
                        session = Session.root
                    )
                    logger.debug { "$name: $defaultShader" }
                }
                defaultShader ?: error("Failed to create default shader '$name'")
            }
        } else {
            return run {
                val outputInstanceFormats = outputInstanceFormats(style, instanceFormats)
                val structure = structureFromShadeStyle(style, vertexFormats, outputInstanceFormats)
                val cached = if (structure === lastStructure) lastShader else null
                val shader = cached ?: shaders.getOrPut(structure) {
                    try {
                        Shader.createFromCode(
                            vsCode = vsGenerator(structure).prependConfig(ShaderType.VERTEX, structure),
                            tcsCode = tcsGenerator?.invoke(structure)?.prependConfig(ShaderType.TESSELLATION_CONTROL, structure),
                            tesCode = tesGenerator?.invoke(structure)?.prependConfig(ShaderType.TESSELLATION_EVALUATION, structure),
                            gsCode = gsGenerator?.invoke(structure)?.prependConfig(ShaderType.GEOMETRY, structure),
                            fsCode = fsGenerator(structure).prependConfig(ShaderType.FRAGMENT, structure),
                            name = shadeStyle.name?.let { "$it:$name" } ?: "shade-style-custom:$name-${structure.hashCode()}",
                            session = Session.root
                        )
                    } catch (e: Throwable) {
                        if (ignoreShadeStyleErrors) {
                            shader(null, vertexFormats, outputInstanceFormats)
                        } else {
                            throw e
                        }
                    }
                }
                lastStructure = structure
                lastShader = shader
                shader.begin()
                dispatchBufferBindings(style, shader)
                dispatchParameters(style, shader, shader.textureBindings)
                dispatchImageBindings(style, shader)
                shader
            }
        }
    }
}