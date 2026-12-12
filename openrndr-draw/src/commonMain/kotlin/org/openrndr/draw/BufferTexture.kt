package org.openrndr.draw

/**
 * Represents a texture buffer residing in the GPU.
 * Buffer textures provide a mechanism for storing structured data
 * that can be accessed in shaders as a one-dimensional texture.
 */
@Deprecated("Buffer textures have no equivalent in Metal, use a ShaderStorageBuffer or a ColorBuffer")
expect abstract class BufferTexture: Texture, AutoCloseable {
    abstract val session: Session?
    abstract val shadow: BufferTextureShadow
    abstract val format: ColorFormat
    abstract val type: ColorType
    abstract val elementCount: Int

    abstract fun destroy()

}