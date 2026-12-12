@file:Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")

package org.openrndr.internal.gl3

import io.github.oshai.kotlinlogging.KotlinLogging
import org.openrndr.draw.*
import org.openrndr.internal.Driver

private val logger = KotlinLogging.logger {}

interface ShaderBufferBindingsGL3 : ShaderBufferBindings, ShaderUniformsGL3 {
    val ssbo: Int

    val ssboResourceIndices: MutableMap<String, Int>

    fun resourceIndex(name: String): Int = ssboResourceIndices.getOrPut(name) {
        val resourceIndex = glGetProgramResourceIndex(programObject, GL_SHADER_STORAGE_BLOCK, name)
        if (resourceIndex == -1) {
            logger.warn {
                "no resource index for buffer '${name}'"
            }
        }
        resourceIndex
    }

    fun createSSBO(): Int {
        return if ((Driver.glVersion >= DriverVersionGL.GL_VERSION_4_3 && Driver.glType == DriverTypeGL.GL) ||
            (Driver.glVersion >= DriverVersionGL.GLES_VERSION_3_1 && Driver.glType == DriverTypeGL.GLES)
        ) {
            glGenBuffers()
        } else {
            -1
        }
    }

    override fun buffer(name: String, vertexBuffer: VertexBuffer) {
        buffer(name, vertexBuffer.shaderStorageBufferView())
    }

    /**
     * The binding points of the buffers by name, a binding point is fixed when the program is linked
     */
    val bufferBindingIndices: MutableMap<String, Int>

    /** the binding point of the shader storage block [name], -1 when it has none */
    fun shaderStorageBindingIndex(name: String): Int = bufferBindingIndices.getOrPut(name) {
        val resourceIndex = resourceIndex(name)
        if (resourceIndex == -1) {
            -1
        } else {
            val result = IntArray(1)
            glGetProgramResourceiv(
                programObject,
                GL_SHADER_STORAGE_BLOCK,
                resourceIndex,
                intArrayOf(GL_BUFFER_BINDING),
                intArrayOf(1),
                result
            )
            if (result[0] == -1) {
                logger.warn { "no binding index for '${name}'" }
            }
            result[0]
        }
    }

    /** counts a buffer bind, or a skipped one when not [bound], while profiling */
    private fun countBind(bound: Boolean) {
        if (GpuProfile.enabled) {
            if (bound) profileCounters.bufferBinds++ else profileCounters.bufferBindsSkipped++
        }
    }

    override fun buffer(name: String, indexBuffer: IndexBuffer) {
        require(ssbo != -1)
        val bindingIndex = shaderStorageBindingIndex(name)
        if (bindingIndex != -1) {
            indexBuffer as IndexBufferGL3
            val bound = (Driver.instance as DriverGL3).contextState()
                .bindBufferBase(GL_SHADER_STORAGE_BUFFER, bindingIndex, indexBuffer, indexBuffer.buffer)
            countBind(bound)
        }
    }

    override fun buffer(name: String, shaderStorageBuffer: ShaderStorageBuffer) {
        require(ssbo != -1)
        val bindingIndex = shaderStorageBindingIndex(name)
        if (bindingIndex != -1) {
            shaderStorageBuffer as ShaderStorageBufferGL43
            val bound = (Driver.instance as DriverGL3).contextState()
                .bindBufferBase(GL_SHADER_STORAGE_BUFFER, bindingIndex, shaderStorageBuffer, shaderStorageBuffer.buffer)
            countBind(bound)
        }
    }

    /** the binding point of the atomic counter [name], -1 when it has none */
    fun atomicCounterBindingIndex(name: String): Int = bufferBindingIndices.getOrPut(name) {
        if (name !in this.uniforms.keys) {
            val uniformCount = glGetProgrami(programObject, GL_ACTIVE_UNIFORMS)

            val index = (0 until uniformCount).indexOfFirst {
                val uniformName = glGetActiveUniformName(programObject, it)
                uniformName == name
            }
            uniforms[name] = index
        }

        val uniformIndex = uniformIndex(name)

        if (uniformIndex != -1) {
            val uniformIndices = intArrayOf(uniformIndex)
            val result = IntArray(1)
            glGetActiveUniformsiv(
                programObject, uniformIndices,
                GL_UNIFORM_ATOMIC_COUNTER_BUFFER_INDEX, result
            )
            val bufferIndex = result[0]
            if (bufferIndex != -1) {
                val bindingIndex = glGetActiveAtomicCounterBufferi(
                    programObject, bufferIndex,
                    GL_ATOMIC_COUNTER_BUFFER_BINDING
                )
                if (bindingIndex == -1) {
                    logger.warn { "no binding point for '$name'" }
                }
                bindingIndex
            } else {
                logger.warn { "no atomic counter buffer for '$name'" }
                -1
            }
        } else {
            logger.warn { "no uniform for '$name'" }
            -1
        }
    }

    override fun buffer(name: String, counterBuffer: AtomicCounterBuffer) {
        require(ssbo != -1)
        val bindingIndex = atomicCounterBindingIndex(name)
        if (bindingIndex != -1) {
            counterBuffer as AtomicCounterBufferGL42
            val bound = (Driver.instance as DriverGL3).contextState()
                .bindBufferBase(GL_ATOMIC_COUNTER_BUFFER, bindingIndex, counterBuffer, counterBuffer.buffer)
            countBind(bound)
        }
    }
}
