package org.openrndr.internal.vulkan

import io.github.oshai.kotlinlogging.KotlinLogging
import org.lwjgl.system.MemoryStack.stackPush
import org.lwjgl.system.linux.FCNTL
import org.lwjgl.system.linux.UNISTD
import org.lwjgl.vulkan.*
import org.lwjgl.vulkan.EXTExternalMemoryDmaBuf.VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT
import org.lwjgl.vulkan.EXTImageDrmFormatModifier.*
import org.lwjgl.vulkan.EXTQueueFamilyForeign.VK_QUEUE_FAMILY_FOREIGN_EXT
import org.lwjgl.vulkan.KHRExternalMemoryFd.vkGetMemoryFdPropertiesKHR
import org.lwjgl.vulkan.VK10.*
import org.lwjgl.vulkan.VK11.*
import org.lwjgl.vulkan.VK13.*
import org.openrndr.draw.BufferMultisample
import org.openrndr.draw.ColorBuffer
import org.openrndr.draw.ColorFormat
import org.openrndr.draw.ColorType
import org.openrndr.draw.DmaBufImporter

private val logger = KotlinLogging.logger { }

/** builds a DRM fourcc code, see drm_fourcc.h */
private fun fourcc(code: String): Int =
    code[0].code or (code[1].code shl 8) or (code[2].code shl 16) or (code[3].code shl 24)

private val DRM_FORMAT_R8 = fourcc("R8  ")
private val DRM_FORMAT_GR88 = fourcc("GR88")
private val DRM_FORMAT_RG88 = fourcc("RG88")
private val DRM_FORMAT_R16 = fourcc("R16 ")
private val DRM_FORMAT_GR1616 = fourcc("GR32")
private val DRM_FORMAT_RG1616 = fourcc("RG32")

/**
 * The color format and type a plane of [fourcc] is imported with. The planes are those of NV12 and P010 frames, whose
 * chroma planes hold Cb before Cr: nvidia-vaapi-driver labels them RG88 and RG1616 instead of GR88 and GR1616, which
 * would put Cr first. Both are imported as they are stored, Cb in red, as the OpenGL driver imports them.
 */
private fun planeFormat(fourcc: Int): Pair<ColorFormat, ColorType>? = when (fourcc) {
    DRM_FORMAT_R8 -> ColorFormat.R to ColorType.UINT8
    DRM_FORMAT_GR88, DRM_FORMAT_RG88 -> ColorFormat.RG to ColorType.UINT8
    DRM_FORMAT_R16 -> ColorFormat.R to ColorType.UINT16
    DRM_FORMAT_GR1616, DRM_FORMAT_RG1616 -> ColorFormat.RG to ColorType.UINT16
    else -> null
}

/**
 * Imports DMA-BUF planes as images of the memory of the DMA-BUF, with VK_EXT_external_memory_dma_buf and the layout of
 * the plane as told by its DRM format modifier, with VK_EXT_image_drm_format_modifier.
 *
 * The decoder that wrote the DMA-BUF owns it as the foreign queue family: an imported image is taken over from it, in
 * the general layout DMA-BUFs are shared in, before it is sampled. Its writes are finished before the plane is
 * imported, VAAPI frames are synced before they are, so there is nothing to wait for. Imported images are only sampled,
 * they are not given back before they are destroyed.
 */
class DmaBufImporterVulkan internal constructor(private val driver: DriverVulkan) : DmaBufImporter {
    private val device = driver.device

    /** the images of the imported color buffers, to destroy what is left when the importer is closed */
    private val imports = HashSet<ColorBuffer>()

    /** can sampled images of a Vulkan format and a modifier be imported? */
    private class Support(val importable: Boolean)

    private val support = HashMap<Pair<Int, Long>, Support>()

    private var unsupportedFormatLogged = false
    private var unknownModifierLogged = false
    private val unsupportedModifiersLogged = HashSet<Pair<Int, Long>>()

    override fun import(
        fd: Int, width: Int, height: Int, fourcc: Int, offset: Int, pitch: Int, modifier: Long
    ): ColorBuffer? {
        val (format, type) = planeFormat(fourcc) ?: run {
            if (!unsupportedFormatLogged) {
                logger.warn { "can not import DMA-BUF with DRM format 0x${fourcc.toString(16)}" }
                unsupportedFormatLogged = true
            }
            return null
        }
        // without a modifier the layout of the plane is not known, Vulkan has no implicit layouts
        if (modifier == DmaBufImporter.DRM_FORMAT_MOD_INVALID) {
            if (!unknownModifierLogged) {
                logger.warn { "can not import DMA-BUF without a DRM format modifier" }
                unknownModifierLogged = true
            }
            return null
        }
        val vkFormat = colorFormat(format, type)
        if (!support.getOrPut(vkFormat to modifier) { querySupport(vkFormat, modifier) }.importable) {
            if (unsupportedModifiersLogged.add(vkFormat to modifier)) {
                logger.warn { "the Vulkan device can not import DMA-BUFs of format $vkFormat with DRM format modifier 0x${modifier.toString(16)}" }
            }
            return null
        }

        val image = importImage(fd, width, height, vkFormat, offset, pitch, modifier) ?: return null
        val vulkanImage = try {
            VulkanImage(device, width, height, vkFormat, VK_IMAGE_USAGE_SAMPLED_BIT, imported = image)
        } catch (e: IllegalStateException) {
            logger.error(e) { "failed to make a view of an imported DMA-BUF" }
            vkDestroyImage(device.device, image.image, null)
            vkFreeMemory(device.device, image.memory, null)
            return null
        }
        acquire(vulkanImage)
        val colorBuffer = ColorBufferVulkan(
            driver, width, height, 1.0, format, type, 1, BufferMultisample.Disabled, null, importedImage = vulkanImage
        )
        imports += colorBuffer
        return colorBuffer
    }

    /**
     * Asks the device whether sampled images of [vkFormat] with [modifier] can be imported from DMA-BUFs, which is
     * not the case for every modifier a decoder may use
     */
    private fun querySupport(vkFormat: Int, modifier: Long): Support = stackPush().use { stack ->
        val modifierInfo = VkPhysicalDeviceImageDrmFormatModifierInfoEXT.calloc(stack)
            .sType(VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_IMAGE_DRM_FORMAT_MODIFIER_INFO_EXT)
            .drmFormatModifier(modifier)
            .sharingMode(VK_SHARING_MODE_EXCLUSIVE)
        val externalInfo = VkPhysicalDeviceExternalImageFormatInfo.calloc(stack)
            .sType(VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_EXTERNAL_IMAGE_FORMAT_INFO)
            .pNext(modifierInfo.address())
            .handleType(VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT)
        val formatInfo = VkPhysicalDeviceImageFormatInfo2.calloc(stack)
            .sType(VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_IMAGE_FORMAT_INFO_2)
            .pNext(externalInfo.address())
            .format(vkFormat)
            .type(VK_IMAGE_TYPE_2D)
            .tiling(VK_IMAGE_TILING_DRM_FORMAT_MODIFIER_EXT)
            .usage(VK_IMAGE_USAGE_SAMPLED_BIT)
        val externalProperties = VkExternalImageFormatProperties.calloc(stack)
            .sType(VK_STRUCTURE_TYPE_EXTERNAL_IMAGE_FORMAT_PROPERTIES)
        val properties = VkImageFormatProperties2.calloc(stack)
            .sType(VK_STRUCTURE_TYPE_IMAGE_FORMAT_PROPERTIES_2)
            .pNext(externalProperties.address())
        val result = vkGetPhysicalDeviceImageFormatProperties2(device.physicalDevice, formatInfo, properties)
        val features = externalProperties.externalMemoryProperties().externalMemoryFeatures()
        Support(result == VK_SUCCESS && features and VK_EXTERNAL_MEMORY_FEATURE_IMPORTABLE_BIT != 0)
    }

    /**
     * Makes an image of the plane at [offset] in the DMA-BUF [fd] and binds it to memory imported from the DMA-BUF.
     * Vulkan takes over the file descriptor it imports, it imports a duplicate so the caller can close [fd].
     * @return the image and its memory, null when it can not be imported
     */
    private fun importImage(
        fd: Int, width: Int, height: Int, vkFormat: Int, offset: Int, pitch: Int, modifier: Long
    ): ImportedImage? = stackPush().use { stack ->
        val planeLayout = VkSubresourceLayout.calloc(1, stack)
        planeLayout[0].offset(offset.toLong()).size(0).rowPitch(pitch.toLong()).arrayPitch(0).depthPitch(0)
        val modifierInfo = VkImageDrmFormatModifierExplicitCreateInfoEXT.calloc(stack)
            .sType(VK_STRUCTURE_TYPE_IMAGE_DRM_FORMAT_MODIFIER_EXPLICIT_CREATE_INFO_EXT)
            .drmFormatModifier(modifier)
            .pPlaneLayouts(planeLayout)
        val externalInfo = VkExternalMemoryImageCreateInfo.calloc(stack)
            .sType(VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_IMAGE_CREATE_INFO)
            .pNext(modifierInfo.address())
            .handleTypes(VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT)
        val imageInfo = VkImageCreateInfo.calloc(stack)
            .sType(VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO)
            .pNext(externalInfo.address())
            .imageType(VK_IMAGE_TYPE_2D)
            .format(vkFormat)
            .extent { it.width(width).height(height).depth(1) }
            .mipLevels(1)
            .arrayLayers(1)
            .samples(VK_SAMPLE_COUNT_1_BIT)
            .tiling(VK_IMAGE_TILING_DRM_FORMAT_MODIFIER_EXT)
            .usage(VK_IMAGE_USAGE_SAMPLED_BIT)
            .sharingMode(VK_SHARING_MODE_EXCLUSIVE)
            .initialLayout(VK_IMAGE_LAYOUT_UNDEFINED)
        val pImage = stack.mallocLong(1)
        val created = vkCreateImage(device.device, imageInfo, null, pImage)
        if (created != VK_SUCCESS) {
            logger.error { "failed to make an image for a DMA-BUF: ${resultName(created)}" }
            return null
        }
        val image = pImage.get(0)

        val ownFd = FCNTL.fcntli(null, fd, FCNTL.F_DUPFD_CLOEXEC, 0)
        if (ownFd < 0) {
            logger.error { "failed to duplicate the file descriptor of a DMA-BUF" }
            vkDestroyImage(device.device, image, null)
            return null
        }
        val fdProperties = VkMemoryFdPropertiesKHR.calloc(stack).sType(KHRExternalMemoryFd.VK_STRUCTURE_TYPE_MEMORY_FD_PROPERTIES_KHR)
        val requirements = VkMemoryRequirements.calloc(stack)
        vkGetImageMemoryRequirements(device.device, image, requirements)
        val propertiesResult = vkGetMemoryFdPropertiesKHR(device.device, VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT, ownFd, fdProperties)
        val memoryTypes = requirements.memoryTypeBits() and
                (if (propertiesResult == VK_SUCCESS) fdProperties.memoryTypeBits() else 0)
        if (memoryTypes == 0) {
            logger.error { "no memory type of the Vulkan device can hold the DMA-BUF: ${resultName(propertiesResult)}" }
            UNISTD.close(null, ownFd)
            vkDestroyImage(device.device, image, null)
            return null
        }

        // the memory is dedicated to the image: drivers need to know the image to read a DMA-BUF in its layout
        val dedicatedInfo = VkMemoryDedicatedAllocateInfo.calloc(stack)
            .sType(VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO)
            .image(image)
        val importInfo = VkImportMemoryFdInfoKHR.calloc(stack)
            .sType(KHRExternalMemoryFd.VK_STRUCTURE_TYPE_IMPORT_MEMORY_FD_INFO_KHR)
            .pNext(dedicatedInfo.address())
            .handleType(VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT)
            .fd(ownFd)
        val allocateInfo = VkMemoryAllocateInfo.calloc(stack)
            .sType(VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO)
            .pNext(importInfo.address())
            .allocationSize(requirements.size())
            .memoryTypeIndex(Integer.numberOfTrailingZeros(memoryTypes))
        val pMemory = stack.mallocLong(1)
        val allocated = vkAllocateMemory(device.device, allocateInfo, null, pMemory)
        if (allocated != VK_SUCCESS) {
            // the file descriptor is only taken over when the import succeeds
            logger.error { "failed to import the memory of a DMA-BUF: ${resultName(allocated)}" }
            UNISTD.close(null, ownFd)
            vkDestroyImage(device.device, image, null)
            return null
        }
        val memory = pMemory.get(0)
        val bound = vkBindImageMemory(device.device, image, memory, 0)
        if (bound != VK_SUCCESS) {
            logger.error { "failed to bind the memory of a DMA-BUF: ${resultName(bound)}" }
            vkDestroyImage(device.device, image, null)
            vkFreeMemory(device.device, memory, null)
            return null
        }
        ImportedImage(image, memory)
    }

    /**
     * Takes [image] over from the foreign queue family that wrote it, in the general layout, and puts it in the layout
     * it is sampled in. The contents are kept: the layout it was created in is not the layout of the DMA-BUF.
     */
    private fun acquire(image: VulkanImage) {
        driver.transfer { cmd ->
            stackPush().use { stack ->
                val barrier = VkImageMemoryBarrier2.calloc(1, stack)
                    .sType(VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER_2)
                    .srcStageMask(VK_PIPELINE_STAGE_2_NONE).srcAccessMask(VK_ACCESS_2_NONE)
                    .dstStageMask(VK_PIPELINE_STAGE_2_ALL_GRAPHICS_BIT or VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT)
                    .dstAccessMask(VK_ACCESS_2_SHADER_SAMPLED_READ_BIT)
                    .oldLayout(VK_IMAGE_LAYOUT_GENERAL).newLayout(image.sampledLayout)
                    .srcQueueFamilyIndex(VK_QUEUE_FAMILY_FOREIGN_EXT).dstQueueFamilyIndex(device.queueFamilyIndex)
                    .image(image.image)
                    .subresourceRange { it.aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1) }
                vkCmdPipelineBarrier2(cmd, VkDependencyInfo.calloc(stack).sType(VK_STRUCTURE_TYPE_DEPENDENCY_INFO).pImageMemoryBarriers(barrier))
            }
        }
        image.layout = image.sampledLayout
    }

    override fun release(colorBuffer: ColorBuffer) {
        if (!imports.remove(colorBuffer)) return
        // the image is destroyed once the GPU has finished the work that samples it
        colorBuffer.destroy()
    }

    override fun runWhenGpuFinished(action: () -> Unit) = driver.recorder.afterCompletion(action)

    override fun update() = driver.recorder.collectCompleted()

    override fun close() {
        driver.recorder.flush()
        imports.toList().forEach { release(it) }
        driver.recorder.flush()
    }

    companion object {
        /**
         * Creates an importer for [driver]
         * @return the importer, or null when the device can not import DMA-BUFs
         */
        fun createOrNull(driver: DriverVulkan): DmaBufImporterVulkan? {
            if (!driver.device.hasDmaBufImport) {
                logger.info { "the Vulkan device can not import DMA-BUFs" }
                return null
            }
            logger.debug { "importing DMA-BUFs without copying" }
            return DmaBufImporterVulkan(driver)
        }
    }
}
