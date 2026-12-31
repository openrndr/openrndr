package org.openrndr.internal

/**
 * Implemented by drivers whose contexts do not all share resources, such as the WebGL driver, which has a context per
 * canvas
 */
interface ShareGroups {
    /**
     * The share group of the current context
     */
    val shareGroupID: Long
}

/**
 * Identifies the group of contexts that share resources: resources created in a context can be used in every context
 * of its share group. The contexts of a JVM application share their resources, every WebGL context, one per canvas,
 * is its own share group. Caches of resources are kept per share group.
 */
val Driver.shareGroupID: Long
    get() = (this as? ShareGroups)?.shareGroupID ?: 0L

private val shareGroupReleases = mutableListOf<(Long) -> Unit>()

/**
 * Has [release] called with the id of a share group that is gone, see [releaseShareGroup]. What keeps something per
 * share group registers here, to drop it.
 */
fun onShareGroupReleased(release: (shareGroupID: Long) -> Unit) {
    shareGroupReleases.add(release)
}

/**
 * Drops what openrndr keeps for the share group [shareGroupID]: the pool of color buffers and the quad of filters,
 * and the entries of fonts and shade style filters. A driver calls this when a share group is gone while the driver
 * stays, as when one of several canvases is closed.
 */
fun releaseShareGroup(shareGroupID: Long) {
    shareGroupReleases.forEach { it(shareGroupID) }
}
