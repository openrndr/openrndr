package org.openrndr.internal.gl3

/**
 * Copies [size] bytes from [sourceOffset] in buffer [source] of [sourceSize] bytes to [targetOffset] in buffer
 * [target] of [targetSize] bytes on the GPU
 */
internal fun copyBufferGL3(
    source: Int, sourceSize: Int, sourceOffset: Int,
    target: Int, targetSize: Int, targetOffset: Int,
    size: Int
) {
    require(sourceOffset >= 0 && size >= 0 && sourceOffset + size <= sourceSize) {
        "can't copy $size bytes from offset $sourceOffset, the source holds $sourceSize bytes"
    }
    require(targetOffset >= 0 && targetOffset + size <= targetSize) {
        "can't copy $size bytes to offset $targetOffset, the target holds $targetSize bytes"
    }
    if (size == 0) return
    require(source != target || sourceOffset + size <= targetOffset || targetOffset + size <= sourceOffset) {
        "the source and target ranges of a copy within a buffer can not overlap"
    }
    glBindBuffer(GL_COPY_READ_BUFFER, source)
    glBindBuffer(GL_COPY_WRITE_BUFFER, target)
    glCopyBufferSubData(GL_COPY_READ_BUFFER, GL_COPY_WRITE_BUFFER, sourceOffset.toLong(), targetOffset.toLong(), size.toLong())
    checkGLErrors { "failed to copy $size bytes between buffers" }
    glBindBuffer(GL_COPY_READ_BUFFER, 0)
    glBindBuffer(GL_COPY_WRITE_BUFFER, 0)
}
