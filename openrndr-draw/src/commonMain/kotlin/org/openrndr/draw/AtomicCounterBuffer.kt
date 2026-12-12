package org.openrndr.draw

import org.openrndr.internal.Driver

@Deprecated("Atomic counter buffers have no equivalent in Vulkan and Metal, use a ShaderStorageBuffer and atomicAdd")
interface AtomicCounterBuffer: AutoCloseable {
    companion object {
        fun create(counterCount: Int) = Driver.instance.createAtomicCounterBuffer(counterCount)
    }

    fun write(data: IntArray)
    fun read(): IntArray

    /**
     * Reset all the counters to 0
     */
    fun reset()

    fun destroy()

    /**
     * The number of counters
     */
    val size: Int
}