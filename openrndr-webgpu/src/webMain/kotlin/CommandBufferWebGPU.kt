package org.openrndr.webgpu

import org.graphiks.webgpu.ArrayBuffer
import org.graphiks.webgpu.GPUBuffer
import org.graphiks.webgpu.GPUBufferUsage
import org.graphiks.webgpu.GPUFeatureName
import org.graphiks.webgpu.descriptors.BufferDescriptor
import org.openrndr.draw.BufferPrimitiveType
import org.openrndr.draw.Command
import org.openrndr.draw.CommandBase
import org.openrndr.draw.CommandBuffer
import org.openrndr.draw.IndexedCommand
import org.openrndr.draw.Session
import org.openrndr.draw.ShaderStorageBuffer
import org.openrndr.draw.shaderStorageFormat
import kotlin.reflect.KClass

/** a draw command, the fields of the arguments of an indirect draw of WebGPU */
data class CommandWebGPU(
    override val vertexCount: UInt,
    override val instanceCount: UInt,
    override val baseVertex: Int,
    override val baseInstance: UInt
) : Command

/** an indexed draw command, the fields of the arguments of an indexed indirect draw of WebGPU */
data class IndexedCommandWebGPU(
    override val vertexCount: UInt,
    override val instanceCount: UInt,
    override val firstIndex: UInt,
    override val baseVertex: Int,
    override val baseInstance: UInt
) : IndexedCommand

/**
 * A buffer of draw commands, each of which is drawn with an indirect draw: WebGPU has no draw that takes several.
 *
 * A command is 4 numbers of 32 bits: the number of vertices, the number of instances, the first vertex and the first
 * instance. An indexed command is 5: the number of indices, the number of instances, the first index, the vertex
 * that index 0 is and the first instance. A compute shader can write them through [shaderStorageBufferView].
 *
 * A first instance other than 0 needs the `indirect-first-instance` feature of WebGPU. The index of an instance in a
 * shader counts from the first instance then, where `gl_InstanceID` of OpenGL counts from 0.
 */
class CommandBufferWebGPU<T : CommandBase> internal constructor(
    private val driver: DriverWebGPU,
    override val size: UInt,
    override val session: Session?,
    override val type: KClass<T>
) : CommandBuffer<T> {
    val indexed: Boolean = type == IndexedCommand::class

    /** the size of a command in bytes */
    val stride: Int = if (indexed) 20 else 16

    val buffer: GPUBuffer = driver.device.createBuffer(
        BufferDescriptor(
            maxOf(stride, size.toInt() * stride).toULong(),
            GPUBufferUsage.Indirect or GPUBufferUsage.Storage or GPUBufferUsage.CopyDst or GPUBufferUsage.CopySrc
        )
    )

    /** the commands that were written, which is not what a compute shader made of them */
    private var written: List<T> = emptyList()

    override fun write(source: List<T>) {
        require(source.size <= size.toInt()) { "the command buffer holds $size commands, ${source.size} were given" }
        val values = IntArray(source.size * stride / 4)
        for ((index, command) in source.withIndex()) {
            val at = index * stride / 4
            val baseInstance: UInt
            when (command) {
                is Command -> {
                    values[at] = command.vertexCount.toInt()
                    values[at + 1] = command.instanceCount.toInt()
                    values[at + 2] = command.baseVertex
                    values[at + 3] = command.baseInstance.toInt()
                    baseInstance = command.baseInstance
                }

                is IndexedCommand -> {
                    values[at] = command.vertexCount.toInt()
                    values[at + 1] = command.instanceCount.toInt()
                    values[at + 2] = command.firstIndex.toInt()
                    values[at + 3] = command.baseVertex
                    values[at + 4] = command.baseInstance.toInt()
                    baseInstance = command.baseInstance
                }
            }
            if (baseInstance != 0u && GPUFeatureName.IndirectFirstInstance !in driver.surface.features) {
                unsupported("a draw command with a first instance other than 0, in a browser without the indirect-first-instance feature of WebGPU")
            }
        }
        // a write happens before the draws that are recorded but not submitted yet
        driver.submit()
        if (values.isNotEmpty()) driver.device.queue.writeBuffer(buffer, 0uL, ArrayBuffer.of(values))
        written = source.toList()
    }

    /** The commands that were written last. What a compute shader wrote is not read back. */
    override fun read(): List<T> = written

    private var view: ShaderStorageBufferWebGPU? = null

    /** A shader storage buffer of the commands as unsigned integers, which shares the buffer. */
    override fun shaderStorageBufferView(): ShaderStorageBuffer = view ?: ShaderStorageBufferWebGPU(
        driver,
        shaderStorageFormat { primitive("commands", BufferPrimitiveType.UINT32, maxOf(1, size.toInt()) * stride / 4) },
        session, buffer
    ).also { view = it }

    private var destroyed = false
    override fun close() {
        if (!destroyed) {
            destroyed = true
            driver.submit()
            buffer.close()
        }
        @Suppress("UNCHECKED_CAST")
        session?.untrack(this as CommandBuffer<*>)
    }
}
