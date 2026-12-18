package org.openrndr.draw

/**
 * A queue family of a Vulkan device that work made outside of the driver can be submitted to
 * @param index the index of the queue family
 * @param queueCount the number of queues of the family that were created with the device
 * @param flags the `VkQueueFlagBits` of the family that the queues may be used for
 * @param videoCodecOperations the `VkVideoCodecOperationFlagBitsKHR` of the family, of video queue families
 * @since openrndr 0.5.1
 */
class VulkanQueueFamily(val index: Int, val queueCount: Int, val flags: Int, val videoCodecOperations: Int)

/**
 * Shares the Vulkan device of a driver with code outside of the driver, such as a video decoder, and imports the
 * images that code makes on the device as color buffers that sample the images directly, without copying them.
 *
 * Images are used in turns with the code that made them, which keeps them in sync with a timeline semaphore per image:
 * [acquire] makes the work that follows wait until the image is ready, [release] signals the image is free again
 * after that work.
 *
 * Importers are created by drivers that implement [VulkanImageImporterFactory]. [lockQueue] and [unlockQueue] can be
 * called on any thread, all other functions must be called on the thread that draws.
 * @since openrndr 0.5.1
 */
interface VulkanImageImporter : AutoCloseable {
    /** the `VkInstance`, of Vulkan 1.3 or later */
    val instance: Long

    /** the `VkPhysicalDevice` */
    val physicalDevice: Long

    /** the `VkDevice` */
    val device: Long

    /** the address of `vkGetInstanceProcAddr` of the Vulkan library the device was made with */
    val getInstanceProcAddr: Long

    /** the instance extensions that were enabled */
    val instanceExtensions: List<String>

    /** the device extensions that were enabled */
    val deviceExtensions: List<String>

    /**
     * Writes the core features that were enabled to [address], a `VkPhysicalDeviceFeatures2` whose `pNext` is set to
     * null
     */
    fun writeEnabledFeatures(address: Long)

    /** the queue families that work can be submitted to, the family of the driver's own queue first */
    val queueFamilies: List<VulkanQueueFamily>

    /**
     * Locks queue [index] of queue family [family], the driver does not submit to it until it is unlocked. Queues
     * must be locked while work is submitted to them, the driver submits to some of them as well.
     */
    fun lockQueue(family: Int, index: Int)

    /** unlocks a queue that was locked by [lockQueue] on this thread */
    fun unlockQueue(family: Int, index: Int)

    /**
     * Returns color buffers that sample the luma and the chroma plane of [image], an image of a 2-plane 4:2:0
     * `VkFormat` of [width] x [height] pixels created with `VK_IMAGE_CREATE_MUTABLE_FORMAT_BIT` and sampled usage.
     * The luma plane is imported with [ColorFormat.R], the chroma plane, of half the width and height, with
     * [ColorFormat.RG], both with [ColorType.UINT8] for 8 bit formats and [ColorType.UINT16] for formats of more bits.
     *
     * The importer does not take ownership of [image], it must not be destroyed before the color buffers are
     * released with [release] and the GPU has finished, see [runWhenGpuFinished].
     * @return the luma and the chroma plane, or null when the format is not supported or the image can not be imported
     */
    fun importPlanes(image: Long, format: Int, width: Int, height: Int): Pair<ColorBuffer, ColorBuffer>?

    /**
     * Makes the work that is drawn from now on wait until [semaphore], a timeline semaphore, reaches [value], and
     * puts [image], whose planes are [planes], from [layout] in the layout it is sampled in
     * @return the `VkImageLayout` the image is in afterwards
     */
    fun acquire(image: Long, planes: Pair<ColorBuffer, ColorBuffer>, layout: Int, semaphore: Long, value: Long): Int

    /**
     * Signals [semaphore], a timeline semaphore, with [value] once the work drawn so far has finished
     */
    fun release(semaphore: Long, value: Long)

    /**
     * Destroys [colorBuffer], a color buffer returned by [importPlanes], once the GPU has finished the work drawn so
     * far
     */
    fun release(colorBuffer: ColorBuffer)

    /**
     * Runs [action] once the GPU has finished the work drawn so far, use it to give images back only after the GPU is
     * done sampling them
     */
    fun runWhenGpuFinished(action: () -> Unit)

    /**
     * Runs the actions passed to [runWhenGpuFinished] whose work has finished
     */
    fun update()

    /**
     * Waits for the GPU, runs all pending actions and destroys the imported color buffers
     */
    override fun close()
}

/**
 * Implemented by drivers that share their Vulkan device
 * @since openrndr 0.5.1
 */
interface VulkanImageImporterFactory {
    /**
     * Creates a [VulkanImageImporter]
     * @return the importer, or null when the device can not be shared
     */
    fun createVulkanImageImporter(): VulkanImageImporter?
}
