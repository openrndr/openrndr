import org.lwjgl.system.MemoryStack.stackPush
import org.lwjgl.system.MemoryUtil
import org.lwjgl.system.linux.UNISTD
import org.lwjgl.vulkan.*
import org.lwjgl.vulkan.EXTExternalMemoryDmaBuf.VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT
import org.lwjgl.vulkan.EXTImageDrmFormatModifier.*
import org.lwjgl.vulkan.EXTQueueFamilyForeign.VK_QUEUE_FAMILY_FOREIGN_EXT
import org.lwjgl.vulkan.KHRExternalMemoryFd.*
import org.lwjgl.vulkan.VK10.*
import org.lwjgl.vulkan.VK11.*
import org.lwjgl.vulkan.VK13.*
import org.openrndr.color.ColorRGBa
import org.openrndr.draw.*
import org.openrndr.internal.Driver
import org.openrndr.internal.vulkan.DriverVulkan
import org.openrndr.internal.vulkan.HostAccess
import org.openrndr.internal.vulkan.VulkanBuffer
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * [DmaBufImporter] of the Vulkan driver. The DMA-BUFs are exported by the same Vulkan device, an image with a DRM
 * format modifier the device chooses, as a decoder would export a plane of a frame. The tests are skipped on devices
 * that can't import or export DMA-BUFs.
 */
class TestDmaBufImporterVulkan {
    private lateinit var driver: DriverVulkan
    private lateinit var drawer: Drawer
    private val size = 32

    @BeforeTest
    fun setup() {
        driver = DriverVulkan()
        Driver.driver = driver
        drawer = Drawer(driver)
    }

    @AfterTest
    fun teardown() {
        driver.close()
        Driver.driver = null
    }

    private fun fourcc(code: String): Int =
        code[0].code or (code[1].code shl 8) or (code[2].code shl 16) or (code[3].code shl 24)

    /** a plane exported as a DMA-BUF: its file descriptor, layout and the image and memory it was exported from */
    private class Exported(val fd: Int, val offset: Int, val pitch: Int, val modifier: Long, val image: Long, val memory: Long)

    /** the modifiers of single plane images of [format] that can be exported as DMA-BUFs, sampled and written */
    private fun exportableModifiers(format: Int): List<Long> = stackPush().use { stack ->
        val device = driver.device
        val list = VkDrmFormatModifierPropertiesListEXT.calloc(stack)
            .sType(VK_STRUCTURE_TYPE_DRM_FORMAT_MODIFIER_PROPERTIES_LIST_EXT)
        val properties = VkFormatProperties2.calloc(stack).sType(VK_STRUCTURE_TYPE_FORMAT_PROPERTIES_2).pNext(list.address())
        vkGetPhysicalDeviceFormatProperties2(device.physicalDevice, format, properties)
        val count = list.drmFormatModifierCount()
        if (count == 0) return emptyList()
        // the structs are returned only, LWJGL has no setters for them
        val memory = stack.calloc(VkDrmFormatModifierPropertiesEXT.ALIGNOF, count * VkDrmFormatModifierPropertiesEXT.SIZEOF)
        val modifiers = VkDrmFormatModifierPropertiesEXT.create(MemoryUtil.memAddress(memory), count)
        MemoryUtil.memPutAddress(list.address() + VkDrmFormatModifierPropertiesListEXT.PDRMFORMATMODIFIERPROPERTIES, modifiers.address())
        vkGetPhysicalDeviceFormatProperties2(device.physicalDevice, format, properties)
        val needed = VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT or VK_FORMAT_FEATURE_TRANSFER_DST_BIT
        modifiers.filter { it.drmFormatModifierPlaneCount() == 1 && it.drmFormatModifierTilingFeatures() and needed == needed }
            .map { it.drmFormatModifier() }
            .filter { exportable(format, it) }
    }

    private fun exportable(format: Int, modifier: Long): Boolean = stackPush().use { stack ->
        val modifierInfo = VkPhysicalDeviceImageDrmFormatModifierInfoEXT.calloc(stack)
            .sType(VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_IMAGE_DRM_FORMAT_MODIFIER_INFO_EXT)
            .drmFormatModifier(modifier).sharingMode(VK_SHARING_MODE_EXCLUSIVE)
        val externalInfo = VkPhysicalDeviceExternalImageFormatInfo.calloc(stack)
            .sType(VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_EXTERNAL_IMAGE_FORMAT_INFO)
            .pNext(modifierInfo.address()).handleType(VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT)
        val info = VkPhysicalDeviceImageFormatInfo2.calloc(stack)
            .sType(VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_IMAGE_FORMAT_INFO_2).pNext(externalInfo.address())
            .format(format).type(VK_IMAGE_TYPE_2D).tiling(VK_IMAGE_TILING_DRM_FORMAT_MODIFIER_EXT)
            .usage(VK_IMAGE_USAGE_SAMPLED_BIT or VK_IMAGE_USAGE_TRANSFER_DST_BIT)
        val external = VkExternalImageFormatProperties.calloc(stack).sType(VK_STRUCTURE_TYPE_EXTERNAL_IMAGE_FORMAT_PROPERTIES)
        val properties = VkImageFormatProperties2.calloc(stack).sType(VK_STRUCTURE_TYPE_IMAGE_FORMAT_PROPERTIES_2).pNext(external.address())
        vkGetPhysicalDeviceImageFormatProperties2(driver.device.physicalDevice, info, properties) == VK_SUCCESS &&
                external.externalMemoryProperties().externalMemoryFeatures() and VK_EXTERNAL_MEMORY_FEATURE_EXPORTABLE_BIT != 0
    }

    /**
     * Exports an image of [format] with [bytesPerPixel] whose pixels are [pixel] of their column, written with a copy
     * and given to the foreign queue family as a decoder would leave it. Null when the device can't export one.
     */
    private fun export(format: Int, bytesPerPixel: Int, pixel: (Int) -> ByteArray): Exported? = stackPush().use { stack ->
        val device = driver.device
        val vk = device.device
        val modifiers = exportableModifiers(format)
        if (modifiers.isEmpty()) return null

        val modifierList = VkImageDrmFormatModifierListCreateInfoEXT.calloc(stack)
            .sType(VK_STRUCTURE_TYPE_IMAGE_DRM_FORMAT_MODIFIER_LIST_CREATE_INFO_EXT)
            .pDrmFormatModifiers(stack.longs(*modifiers.toLongArray()))
        val externalInfo = VkExternalMemoryImageCreateInfo.calloc(stack)
            .sType(VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_IMAGE_CREATE_INFO)
            .pNext(modifierList.address()).handleTypes(VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT)
        val imageInfo = VkImageCreateInfo.calloc(stack)
            .sType(VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO).pNext(externalInfo.address())
            .imageType(VK_IMAGE_TYPE_2D).format(format).extent { it.width(size).height(size).depth(1) }
            .mipLevels(1).arrayLayers(1).samples(VK_SAMPLE_COUNT_1_BIT)
            .tiling(VK_IMAGE_TILING_DRM_FORMAT_MODIFIER_EXT)
            .usage(VK_IMAGE_USAGE_SAMPLED_BIT or VK_IMAGE_USAGE_TRANSFER_DST_BIT)
            .sharingMode(VK_SHARING_MODE_EXCLUSIVE).initialLayout(VK_IMAGE_LAYOUT_UNDEFINED)
        val pImage = stack.mallocLong(1)
        if (vkCreateImage(vk, imageInfo, null, pImage) != VK_SUCCESS) return null
        val image = pImage.get(0)

        val requirements = VkMemoryRequirements.calloc(stack)
        vkGetImageMemoryRequirements(vk, image, requirements)
        val memoryProperties = VkPhysicalDeviceMemoryProperties.calloc(stack)
        vkGetPhysicalDeviceMemoryProperties(device.physicalDevice, memoryProperties)
        val typeIndex = (0 until memoryProperties.memoryTypeCount()).first {
            requirements.memoryTypeBits() and (1 shl it) != 0 &&
                    memoryProperties.memoryTypes(it).propertyFlags() and VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT != 0
        }
        val dedicated = VkMemoryDedicatedAllocateInfo.calloc(stack)
            .sType(VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO).image(image)
        val exportInfo = VkExportMemoryAllocateInfo.calloc(stack)
            .sType(VK_STRUCTURE_TYPE_EXPORT_MEMORY_ALLOCATE_INFO).pNext(dedicated.address())
            .handleTypes(VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT)
        val allocateInfo = VkMemoryAllocateInfo.calloc(stack)
            .sType(VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO).pNext(exportInfo.address())
            .allocationSize(requirements.size()).memoryTypeIndex(typeIndex)
        val pMemory = stack.mallocLong(1)
        check(vkAllocateMemory(vk, allocateInfo, null, pMemory) == VK_SUCCESS) { "vkAllocateMemory" }
        val memory = pMemory.get(0)
        check(vkBindImageMemory(vk, image, memory, 0) == VK_SUCCESS) { "vkBindImageMemory" }

        val modifierProperties = VkImageDrmFormatModifierPropertiesEXT.calloc(stack)
            .sType(VK_STRUCTURE_TYPE_IMAGE_DRM_FORMAT_MODIFIER_PROPERTIES_EXT)
        check(vkGetImageDrmFormatModifierPropertiesEXT(vk, image, modifierProperties) == VK_SUCCESS)
        val layout = VkSubresourceLayout.calloc(stack)
        vkGetImageSubresourceLayout(
            vk, image, VkImageSubresource.calloc(stack).aspectMask(VK_IMAGE_ASPECT_MEMORY_PLANE_0_BIT_EXT), layout
        )

        // the pixels are written with a copy, the image is given to the foreign queue family in the general layout
        val staging = VulkanBuffer(device, (size * size * bytesPerPixel).toLong(), VK_BUFFER_USAGE_TRANSFER_SRC_BIT, HostAccess.SEQUENTIAL_WRITE)
        val data = staging.mapped!!
        for (y in 0 until size) for (x in 0 until size) data.put((y * size + x) * bytesPerPixel, pixel(x))
        staging.flush()
        device.submit { cmd ->
            fun barrier(old: Int, new: Int, dstFamily: Int, srcStage: Long, srcAccess: Long, dstStage: Long, dstAccess: Long) =
                stackPush().use { s ->
                    val b = VkImageMemoryBarrier2.calloc(1, s).sType(VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER_2)
                        .srcStageMask(srcStage).srcAccessMask(srcAccess).dstStageMask(dstStage).dstAccessMask(dstAccess)
                        .oldLayout(old).newLayout(new)
                        .srcQueueFamilyIndex(if (dstFamily == VK_QUEUE_FAMILY_IGNORED) VK_QUEUE_FAMILY_IGNORED else device.queueFamilyIndex)
                        .dstQueueFamilyIndex(dstFamily)
                        .image(image).subresourceRange { it.aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1) }
                    vkCmdPipelineBarrier2(cmd, VkDependencyInfo.calloc(s).sType(VK_STRUCTURE_TYPE_DEPENDENCY_INFO).pImageMemoryBarriers(b))
                }
            barrier(
                VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_QUEUE_FAMILY_IGNORED,
                VK_PIPELINE_STAGE_2_NONE, VK_ACCESS_2_NONE, VK_PIPELINE_STAGE_2_ALL_TRANSFER_BIT, VK_ACCESS_2_TRANSFER_WRITE_BIT
            )
            stackPush().use { s ->
                val region = VkBufferImageCopy.calloc(1, s)
                region[0].imageSubresource { it.aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1) }
                    .imageExtent { it.width(size).height(size).depth(1) }
                vkCmdCopyBufferToImage(cmd, staging.buffer, image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, region)
            }
            barrier(
                VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK_IMAGE_LAYOUT_GENERAL, VK_QUEUE_FAMILY_FOREIGN_EXT,
                VK_PIPELINE_STAGE_2_ALL_TRANSFER_BIT, VK_ACCESS_2_TRANSFER_WRITE_BIT, VK_PIPELINE_STAGE_2_NONE, VK_ACCESS_2_NONE
            )
        }
        staging.close()

        val pFd = stack.mallocInt(1)
        val getFd = VkMemoryGetFdInfoKHR.calloc(stack).sType(VK_STRUCTURE_TYPE_MEMORY_GET_FD_INFO_KHR)
            .memory(memory).handleType(VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT)
        check(vkGetMemoryFdKHR(vk, getFd, pFd) == VK_SUCCESS) { "vkGetMemoryFdKHR" }
        Exported(pFd.get(0), layout.offset().toInt(), layout.rowPitch().toInt(), modifierProperties.drmFormatModifier(), image, memory)
    }

    private fun destroy(exported: Exported) {
        vkDestroyImage(driver.device.device, exported.image, null)
        vkFreeMemory(driver.device.device, exported.memory, null)
    }

    /** draws [colorBuffer] to a color buffer of its size, pixel for pixel, and reads its RGBA bytes */
    private fun drawn(colorBuffer: ColorBuffer): ByteBuffer {
        colorBuffer.filter(MinifyingFilter.NEAREST, MagnifyingFilter.NEAREST)
        val target = renderTarget(size, size, 1.0) { colorBuffer(type = ColorType.UINT8) }
        drawer.isolatedWithTarget(target) {
            ortho(target)
            clear(ColorRGBa.BLACK)
            image(colorBuffer, 0.0, 0.0, size.toDouble(), size.toDouble())
        }
        val data = ByteBuffer.allocateDirect(size * size * 4)
        target.colorBuffer(0).read(data, ColorFormat.RGBa, ColorType.UINT8)
        target.colorBuffer(0).destroy()
        target.destroy()
        return data
    }

    private fun ByteBuffer.at(x: Int, y: Int, c: Int) = get((y * size + x) * 4 + c).toInt() and 0xff

    /** an importer, null when the device can't import DMA-BUFs or this is not Linux */
    private fun importer(): DmaBufImporter? =
        if (System.getProperty("os.name").lowercase().contains("linux")) driver.createDmaBufImporter() else null

    @Test
    fun `a luma plane is sampled as it was exported`() {
        val importer = importer() ?: return println("skipped: the Vulkan device can't import DMA-BUFs")
        val exported = export(VK_FORMAT_R8_UNORM, 1) { x -> byteArrayOf((x * 8).toByte()) }
            ?: return println("skipped: the Vulkan device can't export R8 DMA-BUFs")
        try {
            val plane = importer.import(exported.fd, size, size, fourcc("R8  "), exported.offset, exported.pitch, exported.modifier)
            assertNotNull(plane, "the plane is imported")
            UNISTD.close(null, exported.fd)
            assertTrue(plane.format == ColorFormat.R && plane.type == ColorType.UINT8)
            val pixels = drawn(plane)
            for (y in 0 until size) for (x in 0 until size) {
                assertTrue(abs(pixels.at(x, y, 0) - x * 8) <= 1, "luma of ($x, $y) is ${pixels.at(x, y, 0)}, not ${x * 8}")
            }
            var finished = false
            importer.runWhenGpuFinished { importer.release(plane); finished = true }
            driver.finish()
            importer.update()
            assertTrue(finished, "actions run once the GPU has finished")
        } finally {
            importer.close()
            driver.finish()
            destroy(exported)
        }
    }

    @Test
    fun `a chroma plane is sampled with Cb in red and Cr in green`() {
        val importer = importer() ?: return println("skipped: the Vulkan device can't import DMA-BUFs")
        val exported = export(VK_FORMAT_R8G8_UNORM, 2) { x -> byteArrayOf((x * 8).toByte(), (255 - x * 8).toByte()) }
            ?: return println("skipped: the Vulkan device can't export RG88 DMA-BUFs")
        try {
            // labelled RG88 as nvidia-vaapi-driver labels the chroma planes of NV12 frames
            val plane = importer.import(exported.fd, size, size, fourcc("RG88"), exported.offset, exported.pitch, exported.modifier)
            assertNotNull(plane, "the plane is imported")
            UNISTD.close(null, exported.fd)
            assertTrue(plane.format == ColorFormat.RG && plane.type == ColorType.UINT8)
            val pixels = drawn(plane)
            for (y in 0 until size) for (x in 0 until size) {
                assertTrue(abs(pixels.at(x, y, 0) - x * 8) <= 1, "Cb of ($x, $y) is ${pixels.at(x, y, 0)}, not ${x * 8}")
                assertTrue(abs(pixels.at(x, y, 1) - (255 - x * 8)) <= 1, "Cr of ($x, $y) is ${pixels.at(x, y, 1)}, not ${255 - x * 8}")
            }
            importer.release(plane)
        } finally {
            importer.close()
            driver.finish()
            destroy(exported)
        }
    }

    @Test
    fun `planes without a modifier and of other formats are not imported`() {
        val importer = importer() ?: return println("skipped: the Vulkan device can't import DMA-BUFs")
        try {
            // the file descriptor is not looked at, the plane is refused before
            assertTrue(importer.import(-1, size, size, fourcc("R8  "), 0, size, DmaBufImporter.DRM_FORMAT_MOD_INVALID) == null)
            assertTrue(importer.import(-1, size, size, fourcc("XR24"), 0, size * 4, 0L) == null)
        } finally {
            importer.close()
        }
    }
}
