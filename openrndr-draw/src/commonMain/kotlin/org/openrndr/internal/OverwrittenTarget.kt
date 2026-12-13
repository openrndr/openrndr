package org.openrndr.internal

/**
 * A render target of a driver that can leave out loading the contents of its color attachments at the start of a
 * rendering. On GPUs that render in tiles, loading the contents of attachments that are overwritten as a whole is work
 * for nothing.
 */
interface OverwrittenTarget {
    /**
     * Tells that the draw that follows overwrites all pixels of all color attachments, without blending: their
     * contents need not be kept when the draw starts a rendering. Pixels the draw leaves out, such as those its
     * fragment shader discards, are undefined after.
     */
    fun contentsOverwritten()
}
