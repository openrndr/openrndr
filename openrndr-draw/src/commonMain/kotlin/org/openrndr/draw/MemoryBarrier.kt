package org.openrndr.draw

/**
 * The kinds of memory accesses that wait for the writes of earlier compute shaders and shaders that write to
 * images, buffers or atomic counters, see [ComputeShader.execute] and [org.openrndr.internal.Driver.memoryBarrier]
 * @since 0.5.1
 */
enum class MemoryBarrier {
    /** vertex attributes read from vertex buffers */
    VERTEX_ATTRIBUTE_ARRAY,

    /** indices read from index buffers */
    ELEMENT_ARRAY,

    /** uniform buffers */
    UNIFORM,

    /** textures sampled by shaders */
    TEXTURE_FETCH,

    /** images loaded and stored by shaders */
    SHADER_IMAGE_ACCESS,

    /** commands read from command buffers by indirect draws and dispatches */
    COMMAND,

    /** buffers read and written by the CPU, by copies and by clears */
    BUFFER_UPDATE,

    /** textures read and written by the CPU, by copies and by clears */
    TEXTURE_UPDATE,

    /** render targets drawn to */
    FRAMEBUFFER,

    /** atomic counters */
    ATOMIC_COUNTER,

    /** shader storage buffers read and written by shaders */
    SHADER_STORAGE;

    companion object {
        /** every kind of memory access, what [ComputeShader.execute] waits for by default */
        val ALL: Set<MemoryBarrier> = entries.toSet()

        /** no memory access, for dispatches that are followed by a single [org.openrndr.internal.Driver.memoryBarrier] */
        val NONE: Set<MemoryBarrier> = emptySet()
    }
}
