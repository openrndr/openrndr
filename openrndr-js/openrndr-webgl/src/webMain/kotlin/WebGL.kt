import js.buffer.ArrayBuffer
import js.buffer.ArrayBufferView
import web.gl.GLenum

external interface WebGLRenderingFixedCompressedTexImage {
    fun compressedTexImage2D(
        target: GLenum,
        level: Int,
        internalformat: GLenum,
        width: Int,
        height: Int,
        border: Int,
        data: ArrayBufferView<ArrayBuffer>?
    )
}

/**
 * The `EXT_clip_control` extension, which sets the depth range clip space maps onto. kotlin-wrappers has no declaration
 * of it yet.
 */
external interface EXT_clip_control : JsAny {
    val LOWER_LEFT_EXT: GLenum
    val NEGATIVE_ONE_TO_ONE_EXT: GLenum
    val ZERO_TO_ONE_EXT: GLenum
    fun clipControlEXT(origin: GLenum, depth: GLenum)
}
