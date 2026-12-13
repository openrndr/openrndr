package org.openrndr.internal.vulkan

import org.openrndr.draw.*
import kotlin.reflect.KClass

/** a draw command of the Vulkan backend, the fields of VkDrawIndirectCommand */
data class CommandVulkan(
    override val vertexCount: UInt,
    override val instanceCount: UInt,
    override val baseVertex: Int,
    override val baseInstance: UInt
) : Command

/** an indexed draw command of the Vulkan backend, the fields of VkDrawIndexedIndirectCommand */
data class IndexedCommandVulkan(
    override val vertexCount: UInt,
    override val instanceCount: UInt,
    override val firstIndex: UInt,
    override val baseVertex: Int,
    override val baseInstance: UInt
) : IndexedCommand

/**
 * A buffer of [size] draw commands of the Vulkan backend: 4 32-bit integers a command, 5 for indexed commands, as in
 * OpenGL. It is a storage buffer, compute shaders can write the commands.
 */
class CommandBufferVulkan<T : CommandBase>(
    driver: DriverVulkan,
    override val size: UInt,
    override val session: Session?,
    override val type: KClass<T>
) : CommandBuffer<T> {
    /** the 32-bit integers of a command */
    val commandInts = if (type == IndexedCommand::class) 5 else 4

    /** the commands as a storage buffer */
    val storage = (size.toInt() * commandInts).let { ints ->
        // in the builder size is the size of the format
        ShaderStorageBufferVulkan(driver, shaderStorageFormat { primitive("commands", BufferPrimitiveType.UINT32, ints) }, null)
    }

    override fun write(source: List<T>) {
        require(source.size.toUInt() <= size) { "${source.size} commands are written to a buffer of $size commands" }
        val ints = IntArray(source.size * commandInts)
        source.forEachIndexed { i, command ->
            val o = i * commandInts
            when (command) {
                is Command -> {
                    ints[o] = command.vertexCount.toInt(); ints[o + 1] = command.instanceCount.toInt()
                    ints[o + 2] = command.baseVertex; ints[o + 3] = command.baseInstance.toInt()
                }

                is IndexedCommand -> {
                    ints[o] = command.vertexCount.toInt(); ints[o + 1] = command.instanceCount.toInt()
                    ints[o + 2] = command.firstIndex.toInt(); ints[o + 3] = command.baseVertex
                    ints[o + 4] = command.baseInstance.toInt()
                }
            }
        }
        if (ints.isNotEmpty()) storage.write(ints)
    }

    @Suppress("UNCHECKED_CAST")
    override fun read(): List<T> {
        val ints = IntArray(size.toInt() * commandInts)
        storage.read(ints)
        return List(size.toInt()) { i ->
            val o = i * commandInts
            if (commandInts == 5) {
                IndexedCommandVulkan(ints[o].toUInt(), ints[o + 1].toUInt(), ints[o + 2].toUInt(), ints[o + 3], ints[o + 4].toUInt())
            } else {
                CommandVulkan(ints[o].toUInt(), ints[o + 1].toUInt(), ints[o + 2], ints[o + 3].toUInt())
            }
        } as List<T>
    }

    override fun shaderStorageBufferView(): ShaderStorageBuffer = storage

    override fun close() {
        session?.untrack(this)
        storage.destroy()
    }
}
