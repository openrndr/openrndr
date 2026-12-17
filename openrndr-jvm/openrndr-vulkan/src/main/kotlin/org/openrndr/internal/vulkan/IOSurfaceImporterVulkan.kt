package org.openrndr.internal.vulkan

import io.github.oshai.kotlinlogging.KotlinLogging
import org.lwjgl.system.JNI
import org.lwjgl.system.macosx.MacOSXLibrary
import org.lwjgl.system.macosx.ObjCRuntime
import org.lwjgl.system.MemoryStack.stackPush
import org.lwjgl.vulkan.EXTMetalObjects
import org.lwjgl.vulkan.VK10.*
import org.lwjgl.vulkan.VK11
import org.lwjgl.vulkan.VkImageCreateInfo
import org.lwjgl.vulkan.VkImportMetalTextureInfoEXT
import org.openrndr.draw.BufferMultisample
import org.openrndr.draw.ColorBuffer
import org.openrndr.draw.ColorFormat
import org.openrndr.draw.ColorType
import org.openrndr.draw.IOSurfaceImporter
import org.openrndr.platform.Platform
import org.openrndr.platform.PlatformType

private val logger = KotlinLogging.logger { }

/** kCVPixelFormatType_32BGRA */
private const val PIXEL_FORMAT_BGRA = 0x42475241

/** kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange and FullRange, NV12 */
private const val PIXEL_FORMAT_420V = 0x34323076
private const val PIXEL_FORMAT_420F = 0x34323066

/** kCVPixelFormatType_420YpCbCr10BiPlanarVideoRange and FullRange, P010 */
private const val PIXEL_FORMAT_X420 = 0x78343230
private const val PIXEL_FORMAT_XF20 = 0x78663230

/** MTLTextureUsageShaderRead */
private const val METAL_USAGE_SHADER_READ = 1L

/**
 * The formats of an IOSurface plane, as Metal, with its `MTLPixelFormat`, and openrndr see them
 */
private class PlaneFormat(val metalFormat: Long, val format: ColorFormat, val type: ColorType)

private val BGRA8 = PlaneFormat(80, ColorFormat.BGRa, ColorType.UINT8)
private val R8 = PlaneFormat(10, ColorFormat.R, ColorType.UINT8)
private val RG8 = PlaneFormat(30, ColorFormat.RG, ColorType.UINT8)
private val R16 = PlaneFormat(20, ColorFormat.R, ColorType.UINT16)
private val RG16 = PlaneFormat(60, ColorFormat.RG, ColorType.UINT16)

private fun planeFormat(pixelFormat: Int, plane: Int): PlaneFormat? = when (pixelFormat) {
    PIXEL_FORMAT_BGRA -> if (plane == 0) BGRA8 else null
    PIXEL_FORMAT_420V, PIXEL_FORMAT_420F -> listOf(R8, RG8).getOrNull(plane)
    PIXEL_FORMAT_X420, PIXEL_FORMAT_XF20 -> listOf(R16, RG16).getOrNull(plane)
    else -> null
}

/**
 * The functions of the IOSurface framework
 */
private object IOSurfaceFunctions {
    private val library = MacOSXLibrary.getWithIdentifier("com.apple.IOSurface")
    private val getWidthOfPlane = library.getFunctionAddress("IOSurfaceGetWidthOfPlane")
    private val getHeightOfPlane = library.getFunctionAddress("IOSurfaceGetHeightOfPlane")
    private val getPixelFormat = library.getFunctionAddress("IOSurfaceGetPixelFormat")

    fun width(ioSurface: Long, plane: Int) = JNI.invokePPP(ioSurface, plane.toLong(), getWidthOfPlane).toInt()
    fun height(ioSurface: Long, plane: Int) = JNI.invokePPP(ioSurface, plane.toLong(), getHeightOfPlane).toInt()
    fun pixelFormat(ioSurface: Long) = JNI.invokePI(ioSurface, getPixelFormat)
}

/**
 * The messages of Metal that make a texture of an IOSurface plane. Integers are passed as pointers, both are passed
 * in the same registers.
 */
private object MetalTextures {
    private val send = ObjCRuntime.getLibrary().getFunctionAddress("objc_msgSend")
    private val descriptorClass = ObjCRuntime.objc_getClass("MTLTextureDescriptor")
    private val alloc = ObjCRuntime.sel_getUid("alloc")
    private val init = ObjCRuntime.sel_getUid("init")
    private val release = ObjCRuntime.sel_getUid("release")
    private val setPixelFormat = ObjCRuntime.sel_getUid("setPixelFormat:")
    private val setWidth = ObjCRuntime.sel_getUid("setWidth:")
    private val setHeight = ObjCRuntime.sel_getUid("setHeight:")
    private val setUsage = ObjCRuntime.sel_getUid("setUsage:")
    private val newTexture = ObjCRuntime.sel_getUid("newTextureWithDescriptor:iosurface:plane:")

    /**
     * Returns an `MTLTexture` of [device] that is [plane] of [ioSurface], to be released with [release], or 0
     */
    fun create(device: Long, ioSurface: Long, plane: Int, format: Long, width: Int, height: Int): Long {
        val descriptor = JNI.invokePPP(JNI.invokePPP(descriptorClass, alloc, send), init, send)
        if (descriptor == 0L) {
            return 0L
        }
        JNI.invokePPPP(descriptor, setPixelFormat, format, send)
        JNI.invokePPPP(descriptor, setWidth, width.toLong(), send)
        JNI.invokePPPP(descriptor, setHeight, height.toLong(), send)
        JNI.invokePPPP(descriptor, setUsage, METAL_USAGE_SHADER_READ, send)
        val texture = JNI.invokePPPPPP(device, newTexture, descriptor, ioSurface, plane.toLong(), send)
        release(descriptor)
        return texture
    }

    fun release(instance: Long) {
        JNI.invokePPP(instance, release, send)
    }
}

/**
 * Imports IOSurface planes as the Metal textures MoltenVK samples, with VK_EXT_metal_objects: a Metal texture is made
 * of the plane and an image is made of that texture
 */
internal class IOSurfaceImporterVulkan private constructor(
    private val driver: DriverVulkan,
    private val metalDevice: Long,
    private val maxImports: Int
) : IOSurfaceImporter {

    private data class PlaneKey(val ioSurface: Long, val plane: Int)

    /** imports by IOSurface plane, in least recently used order */
    private val imports = LinkedHashMap<PlaneKey, ColorBufferVulkan>(16, 0.75f, true)

    private var unsupportedFormatLogged = false

    override fun import(ioSurface: Long, plane: Int): ColorBuffer? {
        val key = PlaneKey(ioSurface, plane)
        imports[key]?.let { return it }

        val pixelFormat = IOSurfaceFunctions.pixelFormat(ioSurface)
        val planeFormat = planeFormat(pixelFormat, plane)
        if (planeFormat == null) {
            if (!unsupportedFormatLogged) {
                logger.warn { "can not import plane $plane of IOSurface with pixel format 0x${pixelFormat.toString(16)}" }
                unsupportedFormatLogged = true
            }
            return null
        }
        val width = IOSurfaceFunctions.width(ioSurface, plane)
        val height = IOSurfaceFunctions.height(ioSurface, plane)

        val texture = MetalTextures.create(metalDevice, ioSurface, plane, planeFormat.metalFormat, width, height)
        if (texture == 0L) {
            logger.error { "failed to make a Metal texture of plane $plane of an IOSurface" }
            return null
        }
        val format = colorFormat(planeFormat.format, planeFormat.type)
        val image = try {
            VulkanImage(
                driver.device, width, height, format, VK_IMAGE_USAGE_SAMPLED_BIT or VK_IMAGE_USAGE_TRANSFER_SRC_BIT,
                imported = ImportedImage(createImage(texture, width, height, format))
            )
        } catch (e: IllegalStateException) {
            logger.error { "failed to import the Metal texture of an IOSurface: ${e.message}" }
            return null
        } finally {
            // the image keeps the texture, the texture keeps the IOSurface
            MetalTextures.release(texture)
        }
        val colorBuffer = ColorBufferVulkan(
            driver, width, height, 1.0, planeFormat.format, planeFormat.type, 1, BufferMultisample.Disabled, null, image
        )
        imports[key] = colorBuffer

        if (imports.size > maxImports) {
            val (leastRecentlyUsed, import) = imports.entries.first()
            imports.remove(leastRecentlyUsed)
            import.destroy()
        }
        return colorBuffer
    }

    /**
     * Makes an image that is [texture], an `MTLTexture`. It has no memory of its own: the validation layer reports it
     * as used with no memory bound, memory that is bound to it would not be used.
     */
    private fun createImage(texture: Long, width: Int, height: Int, format: Int): Long = stackPush().use { stack ->
        val imageInfo = VkImageCreateInfo.calloc(stack)
            .sType(VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO)
            .pNext(
                VkImportMetalTextureInfoEXT.calloc(stack)
                    .sType(EXTMetalObjects.VK_STRUCTURE_TYPE_IMPORT_METAL_TEXTURE_INFO_EXT)
                    .plane(VK11.VK_IMAGE_ASPECT_PLANE_0_BIT)
                    .mtlTexture(texture)
            )
            .imageType(VK_IMAGE_TYPE_2D)
            .format(format)
            .extent { it.width(width).height(height).depth(1) }
            .mipLevels(1)
            .arrayLayers(1)
            .samples(VK_SAMPLE_COUNT_1_BIT)
            .tiling(VK_IMAGE_TILING_OPTIMAL)
            .usage(VK_IMAGE_USAGE_SAMPLED_BIT or VK_IMAGE_USAGE_TRANSFER_SRC_BIT)
            .sharingMode(VK_SHARING_MODE_EXCLUSIVE)
            .initialLayout(VK_IMAGE_LAYOUT_UNDEFINED)
        val pImage = stack.mallocLong(1)
        check(vkCreateImage(driver.device.device, imageInfo, null, pImage), "vkCreateImage")
        pImage.get(0)
    }

    override fun runWhenGpuFinished(action: () -> Unit) = driver.recorder.afterCompletion(action)

    override fun update() = driver.recorder.collectCompleted()

    override fun close() {
        driver.flush()
        for (import in imports.values) {
            import.destroy()
        }
        imports.clear()
    }

    companion object {
        /**
         * Creates an importer for [driver]
         * @return the importer, or null when the device is not one of MoltenVK that imports Metal textures
         */
        fun createOrNull(driver: DriverVulkan, maxImports: Int = 32): IOSurfaceImporterVulkan? {
            if (Platform.type != PlatformType.MAC || !driver.device.hasMetalObjects) {
                return null
            }
            val metalDevice = driver.device.metalDevice()
            if (metalDevice == 0L) {
                logger.debug { "the Vulkan device has no Metal device" }
                return null
            }
            logger.debug { "importing IOSurfaces without copying" }
            return IOSurfaceImporterVulkan(driver, metalDevice, maxImports)
        }
    }
}
