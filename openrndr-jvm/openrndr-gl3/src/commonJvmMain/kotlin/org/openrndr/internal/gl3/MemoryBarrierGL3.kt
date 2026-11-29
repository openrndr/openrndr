package org.openrndr.internal.gl3

import org.openrndr.draw.MemoryBarrier

/** the bits of glMemoryBarrier for the kinds of memory access in this set */
internal fun Set<MemoryBarrier>.glBarrierBits(): Int {
    if (size == MemoryBarrier.entries.size) return GL_ALL_BARRIER_BITS
    var bits = 0
    for (barrier in this) {
        bits = bits or when (barrier) {
            MemoryBarrier.VERTEX_ATTRIBUTE_ARRAY -> GL_VERTEX_ATTRIB_ARRAY_BARRIER_BIT
            MemoryBarrier.ELEMENT_ARRAY -> GL_ELEMENT_ARRAY_BARRIER_BIT
            MemoryBarrier.UNIFORM -> GL_UNIFORM_BARRIER_BIT
            MemoryBarrier.TEXTURE_FETCH -> GL_TEXTURE_FETCH_BARRIER_BIT
            MemoryBarrier.SHADER_IMAGE_ACCESS -> GL_SHADER_IMAGE_ACCESS_BARRIER_BIT
            MemoryBarrier.COMMAND -> GL_COMMAND_BARRIER_BIT
            MemoryBarrier.BUFFER_UPDATE -> GL_BUFFER_UPDATE_BARRIER_BIT
            MemoryBarrier.TEXTURE_UPDATE -> GL_TEXTURE_UPDATE_BARRIER_BIT
            MemoryBarrier.FRAMEBUFFER -> GL_FRAMEBUFFER_BARRIER_BIT
            MemoryBarrier.ATOMIC_COUNTER -> GL_ATOMIC_COUNTER_BARRIER_BIT
            MemoryBarrier.SHADER_STORAGE -> GL_SHADER_STORAGE_BARRIER_BIT
        }
    }
    return bits
}

/** waits for the kinds of memory access in [barriers], does nothing for an empty set */
internal fun memoryBarrierGL3(barriers: Set<MemoryBarrier>) {
    if (barriers.isEmpty()) return
    glMemoryBarrier(barriers.glBarrierBits())
    debugGLErrors { "failed to set a memory barrier for $barriers" }
}
