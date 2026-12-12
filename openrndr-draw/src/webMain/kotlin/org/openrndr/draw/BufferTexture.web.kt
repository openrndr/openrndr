package org.openrndr.draw

@Deprecated("Buffer textures have no equivalent in Metal, use a ShaderStorageBuffer or a ColorBuffer")
actual abstract class BufferTexture: Texture, AutoCloseable {
    actual abstract val session: Session?
    actual abstract val shadow: BufferTextureShadow
    actual abstract val format: ColorFormat
    actual abstract val type: ColorType
    actual abstract val elementCount: Int
    actual abstract fun destroy()
}