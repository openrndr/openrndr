package org.openrndr.internal.vulkan

import org.openrndr.draw.BufferMultisample
import io.github.oshai.kotlinlogging.KotlinLogging
import org.lwjgl.PointerBuffer
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryStack.stackPush
import org.lwjgl.system.MemoryUtil
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.lwjgl.vulkan.*
import org.lwjgl.vulkan.EXTDebugUtils.*
import org.lwjgl.vulkan.KHRPortabilityEnumeration.VK_INSTANCE_CREATE_ENUMERATE_PORTABILITY_BIT_KHR
import org.lwjgl.vulkan.KHRPortabilityEnumeration.VK_KHR_PORTABILITY_ENUMERATION_EXTENSION_NAME
import org.lwjgl.vulkan.VK10.*
import org.lwjgl.util.vma.Vma.*
import org.lwjgl.util.vma.VmaAllocatorCreateInfo
import org.lwjgl.util.vma.VmaVulkanFunctions
import org.lwjgl.vulkan.VK11.*
import org.lwjgl.vulkan.VK12.*
import org.lwjgl.vulkan.VK13.*

private val logger = KotlinLogging.logger { }

/** the device extension that MoltenVK and other implementations that are not fully conformant list, it must be enabled */
private const val VK_KHR_PORTABILITY_SUBSET_EXTENSION_NAME = "VK_KHR_portability_subset"

private const val VALIDATION_LAYER = "VK_LAYER_KHRONOS_validation"

private const val PIPELINE_CACHE_FOLDER = "pipelines"

/**
 * The device extensions that import DMA-BUFs: their memory as file descriptors, their layout by DRM format modifier,
 * and the ownership of the decoder or other user of them outside of Vulkan
 */
private val DMA_BUF_EXTENSIONS = listOf(
    KHRExternalMemoryFd.VK_KHR_EXTERNAL_MEMORY_FD_EXTENSION_NAME,
    EXTExternalMemoryDmaBuf.VK_EXT_EXTERNAL_MEMORY_DMA_BUF_EXTENSION_NAME,
    EXTImageDrmFormatModifier.VK_EXT_IMAGE_DRM_FORMAT_MODIFIER_EXTENSION_NAME,
    EXTQueueFamilyForeign.VK_EXT_QUEUE_FAMILY_FOREIGN_EXTENSION_NAME
)

/** the device extensions that decode video, which a device needs all of to decode */
private val VIDEO_DECODE_EXTENSIONS = listOf("VK_KHR_video_queue", "VK_KHR_video_decode_queue")

/** the device extensions of the codecs that are decoded, those the device has are enabled */
private val VIDEO_CODEC_EXTENSIONS = listOf(
    "VK_KHR_video_decode_h264", "VK_KHR_video_decode_h265", "VK_KHR_video_decode_av1", "VK_KHR_video_decode_vp9"
)

/**
 * A Vulkan instance, the physical device it picked and a logical device with one queue for graphics, compute and
 * transfers, a VMA allocator for its memory and a command pool for its queue. It has no surface, swapchains are made
 * per window by the application.
 *
 * It needs Vulkan 1.3, for dynamic rendering and synchronization2, which MoltenVK has.
 *
 * Validation is turned on with `-Dorg.openrndr.vulkan.validation=true` and needs the Khronos validation layer to be
 * installed, its messages are logged.
 *
 * On MoltenVK, Metal argument buffers are turned off: with them every barrier between compute dispatches took 15 µs
 * on the GPU of an M3 Max instead of next to nothing, ANGLE turns them off as well. Without them MoltenVK doesn't
 * order image atomics before the work after them, see [orderedImageAtomics]. They are kept with
 * `-Dorg.openrndr.vulkan.argument_buffers=true`.
 *
 * All pipelines are made with [pipelineCache], its data is kept in [CacheVulkan] for the device and its driver and
 * read again in later runs.
 */
class VulkanDevice(
    applicationName: String = "openrndr",
    validation: Boolean = System.getProperty("org.openrndr.vulkan.validation") == "true",
    instanceExtensions: List<String> = emptyList(),
    /** device extensions to enable besides the ones the driver uses, VK_KHR_swapchain to present to windows */
    deviceExtensions: List<String> = emptyList(),
    /** use VK_EXT_depth_clip_control when the device has it, false to test what happens without it */
    useDepthClipControl: Boolean = true,
    /** keep the Metal argument buffers of MoltenVK, see [VulkanDevice] */
    metalArgumentBuffers: Boolean = System.getProperty("org.openrndr.vulkan.argument_buffers") == "true",
    /** read and keep the data of [pipelineCache] in [CacheVulkan] */
    private val cachePipelines: Boolean = true
) : AutoCloseable {
    val instance: VkInstance
    val physicalDevice: VkPhysicalDevice
    val device: VkDevice

    /** the family of [queue], which supports graphics, compute and transfers */
    val queueFamilyIndex: Int
    val queue: VkQueue

    /** the Vulkan version of [physicalDevice], see [VK_API_VERSION_MAJOR] and [VK_API_VERSION_MINOR] */
    val apiVersion: Int
    val deviceName: String

    /** is the device a software implementation that runs on the CPU, as lavapipe and SwiftShader are? */
    val softwareDevice: Boolean
    val limits: Limits

    /** the device extensions that were enabled */
    val enabledExtensions: Set<String>

    /**
     * Are image atomics, `imageAtomicAdd` and the like, ordered before the work after them by barriers? Not by MoltenVK
     * without Metal argument buffers: a copy of an image after a dispatch that added to it saw part of the additions,
     * after barriers and also in a later submission, only waiting for the GPU in between helped. The driver waits for
     * the GPU after dispatches and draws of shaders that use image atomics then, see
     * [ProgramVulkan.waitsForImageAtomics]
     */
    val orderedImageAtomics: Boolean

    /** the highest anisotropy of samplers, 1 when the device has no anisotropic filtering */
    val maxSamplerAnisotropy: Float

    /** can images be arrays of cubes? */
    val hasCubeArrays: Boolean

    /** can images be compressed with the BC formats of DXT and BPTC? */
    val hasCompressionBC: Boolean

    /** can one call draw many commands of a command buffer? */
    val hasMultiDrawIndirect: Boolean

    /** the valid bits of the timestamps of the queue, 0 when it has no timestamps */
    val timestampBits: Int

    /** can the CPU reset queries, timestamps can be taken without resetting queries in command buffers */
    val hasHostQueryReset: Boolean

    /** are debug labels of command buffers available, for GPU traces */
    val hasDebugUtils: Boolean

    /** can swapchains present in other color spaces than sRGB, such as the extended linear sRGB of HDR windows */
    val hasSwapchainColorSpaces: Boolean

    /**
     * Are timestamps only taken where the work of a submission starts and ends? So on Apple GPUs through MoltenVK:
     * two timestamps around work in the same submission don't measure it
     */
    val submissionTimestamps: Boolean

    /** can vertex shaders choose the layer of layered attachments they draw to with gl_Layer? */
    val hasVertexLayer: Boolean

    /** can a slice of a 3D image be seen as a 2D image, to draw to it? */
    val has2DViewsOf3DImages: Boolean

    /** can a slice of a 3D image be bound as a 2D storage image? With VK_EXT_image_2d_view_of_3d */
    val has2DImagesOf3DImages: Boolean

    /** can Metal textures be imported as images, with VK_EXT_metal_objects? */
    val hasMetalObjects: Boolean

    /**
     * can pipelines map clip space depth from -1 to 1, as OpenGL does, with VK_EXT_depth_clip_control? Without it
     * vertex shaders convert the depth themselves
     */
    val hasDepthClipControl: Boolean

    /**
     * Can Linux DMA-BUFs be imported as images, with VK_EXT_external_memory_dma_buf and
     * VK_EXT_image_drm_format_modifier? See [DmaBufImporterVulkan]
     */
    val hasDmaBufImport: Boolean

    /**
     * The queue family that decodes video, with one queue that the device made for a decoder outside of the driver, or
     * -1 when the device decodes no video or `-Dorg.openrndr.vulkan.video=false` turned it off. See
     * [VulkanImageImporterVulkan]
     */
    val videoDecodeQueueFamilyIndex: Int

    /** the `VkVideoCodecOperationFlagBitsKHR` of [videoDecodeQueueFamilyIndex] */
    val videoDecodeOperations: Int

    /** the instance extensions that were enabled */
    val enabledInstanceExtensions: Set<String>

    /** a copy of the core features that were enabled, for the decoders that share the device */
    private val enabledCoreFeatures: VkPhysicalDeviceFeatures = VkPhysicalDeviceFeatures.calloc()

    /** writes the core features that were enabled to [features] */
    fun copyEnabledFeatures(features: VkPhysicalDeviceFeatures) {
        features.set(enabledCoreFeatures)
    }

    /**
     * Held while work is submitted to [queue] or presented with it. Decoders outside of the driver may submit to it
     * from other threads, see [VulkanImageImporterVulkan.lockQueue]
     */
    val queueLock = java.util.concurrent.locks.ReentrantLock()

    /** the VMA allocator that buffers and images are allocated with */
    val allocator: Long

    /** the pool of the command buffers of [submit], for [queue]; recorders have their own */
    val commandPool: Long

    private val recorders = java.util.concurrent.ConcurrentHashMap<Long, CommandRecorderVulkan>()
    private val nextRecorder = java.util.concurrent.atomic.AtomicLong()

    /** gives [recorder] its number among the recorders of the device, see [CommandRecorderVulkan.finished] */
    internal fun registerRecorder(recorder: CommandRecorderVulkan): Long =
        nextRecorder.getAndIncrement().also { recorders[it] = recorder }

    internal fun unregisterRecorder(recorder: CommandRecorderVulkan) {
        recorders.remove(recorder.id)
    }

    /** the recorder with the number [id], null when it was closed */
    internal fun recorder(id: Long): CommandRecorderVulkan? = recorders[id]

    /** the pipeline cache all graphics and compute pipelines are made with */
    val pipelineCache: Long

    /** how many bytes of data of earlier runs [pipelineCache] was made with, 0 when none */
    val pipelineCacheReadSize: Int

    /** the name of the data of [pipelineCache] in [CacheVulkan], it changes with the device and its driver */
    private val pipelineCacheName: String

    /** the header the data of [pipelineCache] starts with on this device: vendor, device and the cache's UUID */
    private val pipelineCacheHeader: ByteArray

    /** when a pipeline was last made with [pipelineCache] after its data was kept, 0 when none was */
    private var pipelinesMadeAt = 0L

    private var debugMessenger = VK_NULL_HANDLE

    /** the limits of the physical device openrndr's [org.openrndr.internal.DriverProperties] are made from */
    data class Limits(
        val maxImageDimension2D: Int,
        val maxColorAttachments: Int,
        val framebufferColorSampleCounts: Int,
        val framebufferDepthSampleCounts: Int,
        val sampledImageColorSampleCounts: Int,
        val timestampPeriod: Float,
        val minUniformBufferOffsetAlignment: Long,
        val minStorageBufferOffsetAlignment: Long
    )

    init {
        stackPush().use { stack ->
            val availableLayers = availableLayers(stack)
            val useValidation = validation && VALIDATION_LAYER in availableLayers
            if (validation && !useValidation) {
                logger.warn { "Vulkan validation was asked for but $VALIDATION_LAYER is not installed" }
            }

            val availableInstanceExtensions = availableInstanceExtensions(stack)
            val extensions = instanceExtensions.toMutableSet()
            var flags = 0
            // without the Vulkan loader, as with LWJGL's MoltenVK on macOS, portability enumeration is not listed
            if (VK_KHR_PORTABILITY_ENUMERATION_EXTENSION_NAME in availableInstanceExtensions) {
                extensions += VK_KHR_PORTABILITY_ENUMERATION_EXTENSION_NAME
                flags = flags or VK_INSTANCE_CREATE_ENUMERATE_PORTABILITY_BIT_KHR
            }
            // windows can present HDR colors in extended linear sRGB
            hasSwapchainColorSpaces = "VK_KHR_surface" in extensions && "VK_EXT_swapchain_colorspace" in availableInstanceExtensions
            if (hasSwapchainColorSpaces) extensions += "VK_EXT_swapchain_colorspace"
            val debugUtils = VK_EXT_DEBUG_UTILS_EXTENSION_NAME in availableInstanceExtensions
            hasDebugUtils = debugUtils
            if (debugUtils) {
                extensions += VK_EXT_DEBUG_UTILS_EXTENSION_NAME
            }

            // MoltenVK takes its configuration through layer settings, instead of the environment
            val moltenVK = "VK_MVK_moltenvk" in availableInstanceExtensions
            submissionTimestamps = moltenVK
            val useArgumentBuffers = metalArgumentBuffers
            orderedImageAtomics = !moltenVK || useArgumentBuffers
            val layerSettings = if (moltenVK && EXTLayerSettings.VK_EXT_LAYER_SETTINGS_EXTENSION_NAME in availableInstanceExtensions) {
                extensions += EXTLayerSettings.VK_EXT_LAYER_SETTINGS_EXTENSION_NAME
                // the names of settings with and without the prefix of their environment variables, MoltenVK versions
                // differ in which they take
                // other settings, for experiments, as -Dorg.openrndr.vulkan.moltenvk=NAME=1,OTHER_NAME=0 with the names
                // of MoltenVK's configuration without the MVK_CONFIG_ prefix
                val extra = (System.getProperty("org.openrndr.vulkan.moltenvk") ?: "").split(",").filter { "=" in it }
                    .map { it.substringBefore("=").trim() to it.substringAfter("=").trim().toInt() }
                val values = listOf("USE_METAL_ARGUMENT_BUFFERS" to if (useArgumentBuffers) 1 else 0) + extra
                val named = values.flatMap { (name, value) -> listOf("MVK_CONFIG_$name" to value, name to value) }
                val settings = VkLayerSettingEXT.calloc(named.size, stack)
                named.forEachIndexed { i, (name, value) ->
                    settings[i]
                        .pLayerName(stack.UTF8("MoltenVK"))
                        .pSettingName(stack.UTF8(name))
                        .type(EXTLayerSettings.VK_LAYER_SETTING_TYPE_INT32_EXT)
                        .valueCount(1)
                        .pValues(stack.malloc(4).putInt(0, value))
                }
                VkLayerSettingsCreateInfoEXT.calloc(stack)
                    .sType(EXTLayerSettings.VK_STRUCTURE_TYPE_LAYER_SETTINGS_CREATE_INFO_EXT)
                    .pSettings(settings)
            } else null

            val appInfo = VkApplicationInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_APPLICATION_INFO)
                .pApplicationName(stack.UTF8(applicationName))
                .pEngineName(stack.UTF8("openrndr"))
                .apiVersion(VK_API_VERSION_1_3)

            // the Metal device is asked for to make the Metal textures that are imported, see IOSurfaceImporterVulkan;
            // through the Vulkan loader MoltenVK is not known by its instance extension
            val exportMetalDevice = if (System.getProperty("os.name").lowercase().contains("mac")) {
                VkExportMetalObjectCreateInfoEXT.calloc(stack)
                    .sType(EXTMetalObjects.VK_STRUCTURE_TYPE_EXPORT_METAL_OBJECT_CREATE_INFO_EXT)
                    .pNext(layerSettings?.address() ?: 0L)
                    .exportObjectType(EXTMetalObjects.VK_EXPORT_METAL_OBJECT_TYPE_METAL_DEVICE_BIT_EXT)
            } else null

            val createInfo = VkInstanceCreateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO)
                .pNext(exportMetalDevice?.address() ?: layerSettings?.address() ?: 0L)
                .flags(flags)
                .pApplicationInfo(appInfo)
                .ppEnabledExtensionNames(stack.utf8List(extensions))
                .ppEnabledLayerNames(if (useValidation) stack.utf8List(listOf(VALIDATION_LAYER)) else null)

            val pInstance = stack.mallocPointer(1)
            check(vkCreateInstance(createInfo, null, pInstance), "vkCreateInstance")
            instance = VkInstance(pInstance.get(0), createInfo)
            enabledInstanceExtensions = extensions.toSet()

            if (debugUtils && useValidation) {
                debugMessenger = createDebugMessenger(stack)
            }

            val picked = pickPhysicalDevice(stack)
            physicalDevice = picked.first
            queueFamilyIndex = picked.second
            timestampBits = stack.mallocInt(1).let { count ->
                vkGetPhysicalDeviceQueueFamilyProperties(physicalDevice, count, null)
                val families = VkQueueFamilyProperties.malloc(count.get(0), stack)
                vkGetPhysicalDeviceQueueFamilyProperties(physicalDevice, count, families)
                families[queueFamilyIndex].timestampValidBits()
            }

            val properties = VkPhysicalDeviceProperties.calloc(stack)
            vkGetPhysicalDeviceProperties(physicalDevice, properties)
            apiVersion = properties.apiVersion()
            deviceName = properties.deviceNameString()
            softwareDevice = properties.deviceType() == VK_PHYSICAL_DEVICE_TYPE_CPU
            val l = properties.limits()
            limits = Limits(
                maxImageDimension2D = l.maxImageDimension2D(),
                maxColorAttachments = l.maxColorAttachments(),
                framebufferColorSampleCounts = l.framebufferColorSampleCounts(),
                framebufferDepthSampleCounts = l.framebufferDepthSampleCounts(),
                sampledImageColorSampleCounts = l.sampledImageColorSampleCounts(),
                timestampPeriod = l.timestampPeriod(),
                minUniformBufferOffsetAlignment = l.minUniformBufferOffsetAlignment(),
                minStorageBufferOffsetAlignment = l.minStorageBufferOffsetAlignment()
            )

            val availableDeviceExtensions = availableDeviceExtensions(stack, physicalDevice)
            val supportedDepthClipControl = VkPhysicalDeviceDepthClipControlFeaturesEXT.calloc(stack)
                .sType(EXTDepthClipControl.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DEPTH_CLIP_CONTROL_FEATURES_EXT)
            if (EXTDepthClipControl.VK_EXT_DEPTH_CLIP_CONTROL_EXTENSION_NAME in availableDeviceExtensions) {
                vkGetPhysicalDeviceFeatures2(
                    physicalDevice,
                    VkPhysicalDeviceFeatures2.calloc(stack).sType(VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2)
                        .pNext(supportedDepthClipControl.address())
                )
            }
            hasDepthClipControl = useDepthClipControl && supportedDepthClipControl.depthClipControl()

            val supported2DViewOf3D = VkPhysicalDeviceImage2DViewOf3DFeaturesEXT.calloc(stack)
                .sType(EXTImage2dViewOf3d.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_IMAGE_2D_VIEW_OF_3D_FEATURES_EXT)
            if (EXTImage2dViewOf3d.VK_EXT_IMAGE_2D_VIEW_OF_3D_EXTENSION_NAME in availableDeviceExtensions) {
                vkGetPhysicalDeviceFeatures2(
                    physicalDevice,
                    VkPhysicalDeviceFeatures2.calloc(stack).sType(VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2)
                        .pNext(supported2DViewOf3D.address())
                )
            }
            has2DImagesOf3DImages = supported2DViewOf3D.image2DViewOf3D()
            hasMetalObjects = EXTMetalObjects.VK_EXT_METAL_OBJECTS_EXTENSION_NAME in availableDeviceExtensions

            hasDmaBufImport = DMA_BUF_EXTENSIONS.all { it in availableDeviceExtensions }

            val videoCodecExtensions = VIDEO_CODEC_EXTENSIONS.filter { it in availableDeviceExtensions }
            val videoDecodeFamily = if (System.getProperty("org.openrndr.vulkan.video") != "false" &&
                VIDEO_DECODE_EXTENSIONS.all { it in availableDeviceExtensions } && videoCodecExtensions.isNotEmpty()
            ) videoDecodeQueueFamily(stack) else null
            videoDecodeQueueFamilyIndex = videoDecodeFamily?.first ?: -1
            videoDecodeOperations = videoDecodeFamily?.second ?: 0

            enabledExtensions = buildSet {
                if (hasDmaBufImport) {
                    addAll(DMA_BUF_EXTENSIONS)
                }
                if (videoDecodeFamily != null) {
                    addAll(VIDEO_DECODE_EXTENSIONS)
                    addAll(videoCodecExtensions)
                }
                if (has2DImagesOf3DImages) {
                    add(EXTImage2dViewOf3d.VK_EXT_IMAGE_2D_VIEW_OF_3D_EXTENSION_NAME)
                }
                if (VK_KHR_PORTABILITY_SUBSET_EXTENSION_NAME in availableDeviceExtensions) {
                    add(VK_KHR_PORTABILITY_SUBSET_EXTENSION_NAME)
                }
                if (hasDepthClipControl) {
                    add(EXTDepthClipControl.VK_EXT_DEPTH_CLIP_CONTROL_EXTENSION_NAME)
                }
                if (hasMetalObjects) {
                    add(EXTMetalObjects.VK_EXT_METAL_OBJECTS_EXTENSION_NAME)
                }
                for (extension in deviceExtensions) {
                    require(extension in availableDeviceExtensions) { "the Vulkan device has no $extension" }
                    add(extension)
                }
            }

            // the queue of the driver, and one for a decoder when the device decodes video in another family
            val queueFamilies = listOf(queueFamilyIndex) +
                    if (videoDecodeQueueFamilyIndex != -1 && videoDecodeQueueFamilyIndex != queueFamilyIndex) listOf(videoDecodeQueueFamilyIndex) else emptyList()
            val queueInfo = VkDeviceQueueCreateInfo.calloc(queueFamilies.size, stack)
            queueFamilies.forEachIndexed { i, family ->
                queueInfo[i]
                    .sType(VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO)
                    .queueFamilyIndex(family)
                    .pQueuePriorities(stack.floats(1.0f))
            }

            val supported = VkPhysicalDeviceFeatures.calloc(stack)
            vkGetPhysicalDeviceFeatures(physicalDevice, supported)
            maxSamplerAnisotropy = if (supported.samplerAnisotropy()) l.maxSamplerAnisotropy() else 1.0f
            hasCubeArrays = supported.imageCubeArray()
            hasCompressionBC = supported.textureCompressionBC()
            hasMultiDrawIndirect = supported.multiDrawIndirect()
            val features = VkPhysicalDeviceFeatures.calloc(stack)
                .samplerAnisotropy(supported.samplerAnisotropy())
                .imageCubeArray(supported.imageCubeArray())
                .textureCompressionBC(supported.textureCompressionBC())
                .multiDrawIndirect(supported.multiDrawIndirect())
                // the base instance of commands of command buffers
                .drawIndirectFirstInstance(supported.drawIndirectFirstInstance())
                // vertex and fragment shaders that write storage buffers and images, as the shade styles of draws may
                .vertexPipelineStoresAndAtomics(supported.vertexPipelineStoresAndAtomics())
                .fragmentStoresAndAtomics(supported.fragmentStoresAndAtomics())

            // gl_VertexID and gl_InstanceID of the relaxed Vulkan rules subtract the base vertex and instance
            val portability = VK_KHR_PORTABILITY_SUBSET_EXTENSION_NAME in enabledExtensions
            val supportedPortability = VkPhysicalDevicePortabilitySubsetFeaturesKHR.calloc(stack)
                .sType(KHRPortabilitySubset.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PORTABILITY_SUBSET_FEATURES_KHR)
            val supported12 = VkPhysicalDeviceVulkan12Features.calloc(stack)
                .sType(VK12.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_2_FEATURES)
                .pNext(if (portability) supportedPortability.address() else 0L)
            val supported11 = VkPhysicalDeviceVulkan11Features.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_1_FEATURES)
                .pNext(supported12.address())
            vkGetPhysicalDeviceFeatures2(
                physicalDevice,
                VkPhysicalDeviceFeatures2.calloc(stack).sType(VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2).pNext(supported11.address())
            )
            hasVertexLayer = supported12.shaderOutputLayer()
            hasHostQueryReset = supported12.hostQueryReset()
            // without the portability subset every Vulkan device has them
            has2DViewsOf3DImages = !portability || supportedPortability.imageView2DOn3DImage()
            // the portability subset lists what MoltenVK lacks, the features it has are enabled as they are reported
            val enabledPortability = VkPhysicalDevicePortabilitySubsetFeaturesKHR.calloc(stack)
                .set(supportedPortability).pNext(0L)
            val enabled2DViewOf3D = VkPhysicalDeviceImage2DViewOf3DFeaturesEXT.calloc(stack)
                .sType(EXTImage2dViewOf3d.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_IMAGE_2D_VIEW_OF_3D_FEATURES_EXT)
                .pNext(if (portability) enabledPortability.address() else 0L)
                .image2DViewOf3D(true)
            val depthClipControlNext = if (has2DImagesOf3DImages) enabled2DViewOf3D.address() else enabled2DViewOf3D.pNext()
            val depthClipControl = VkPhysicalDeviceDepthClipControlFeaturesEXT.calloc(stack)
                .sType(EXTDepthClipControl.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DEPTH_CLIP_CONTROL_FEATURES_EXT)
                .pNext(depthClipControlNext)
                .depthClipControl(true)
            val features12 = VkPhysicalDeviceVulkan12Features.calloc(stack)
                .sType(VK12.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_2_FEATURES)
                .pNext(if (hasDepthClipControl) depthClipControl.address() else depthClipControlNext)
                .shaderOutputLayer(hasVertexLayer)
                .hostQueryReset(hasHostQueryReset)
                // decoders that share the device synchronize their images with timeline semaphores, see
                // VulkanImageImporterVulkan; every Vulkan 1.2 device has them
                .timelineSemaphore(supported12.timelineSemaphore())
            val features11 = VkPhysicalDeviceVulkan11Features.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_1_FEATURES)
                .pNext(features12.address())
                .shaderDrawParameters(supported11.shaderDrawParameters())

            val features13 = VkPhysicalDeviceVulkan13Features.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_3_FEATURES)
                .pNext(features11.address())
                .dynamicRendering(true)
                .synchronization2(true)

            val deviceInfo = VkDeviceCreateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO)
                .pNext(features13.address())
                .pEnabledFeatures(features)
                .pQueueCreateInfos(queueInfo)
                .ppEnabledExtensionNames(stack.utf8List(enabledExtensions))

            val pDevice = stack.mallocPointer(1)
            check(vkCreateDevice(physicalDevice, deviceInfo, null, pDevice), "vkCreateDevice")
            device = VkDevice(pDevice.get(0), physicalDevice, deviceInfo, VK_API_VERSION_1_3)
            enabledCoreFeatures.set(features)

            val pQueue = stack.mallocPointer(1)
            vkGetDeviceQueue(device, queueFamilyIndex, 0, pQueue)
            queue = VkQueue(pQueue.get(0), device)

            val functions = VmaVulkanFunctions.calloc(stack).set(instance, device)
            val allocatorInfo = VmaAllocatorCreateInfo.calloc(stack)
                .physicalDevice(physicalDevice)
                .device(device)
                .instance(instance)
                .pVulkanFunctions(functions)
                .vulkanApiVersion(VK_API_VERSION_1_3)
            val pAllocator = stack.mallocPointer(1)
            check(vmaCreateAllocator(allocatorInfo, pAllocator), "vmaCreateAllocator")
            allocator = pAllocator.get(0)

            val poolInfo = VkCommandPoolCreateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO)
                .flags(VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT or VK_COMMAND_POOL_CREATE_TRANSIENT_BIT)
                .queueFamilyIndex(queueFamilyIndex)
            val pPool = stack.mallocLong(1)
            check(vkCreateCommandPool(device, poolInfo, null, pPool), "vkCreateCommandPool")
            commandPool = pPool.get(0)

            val uuid = ByteArray(VK_UUID_SIZE).also { properties.pipelineCacheUUID().get(it) }
            pipelineCacheHeader = ByteBuffer.allocate(8 + VK_UUID_SIZE).order(ByteOrder.nativeOrder())
                .putInt(properties.vendorID()).putInt(properties.deviceID()).put(uuid).array()
            pipelineCacheName = "pipelines-" + CacheVulkan.hash(
                properties.vendorID().toString(), properties.deviceID().toString(),
                properties.driverVersion().toString(), uuid.joinToString("") { "%02x".format(it) }
            ).take(32) + ".bin"
            val initialData = if (cachePipelines) {
                CacheVulkan.read(PIPELINE_CACHE_FOLDER, pipelineCacheName)?.takeIf { matchesPipelineCacheHeader(it) }
            } else null
            val initial = initialData?.let { ByteBuffer.allocateDirect(it.size).put(it).flip() }
            val cacheInfo = VkPipelineCacheCreateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_PIPELINE_CACHE_CREATE_INFO)
            if (initial != null) cacheInfo.pInitialData(initial)
            val pCache = stack.mallocLong(1)
            check(vkCreatePipelineCache(device, cacheInfo, null, pCache), "vkCreatePipelineCache")
            pipelineCache = pCache.get(0)
            pipelineCacheReadSize = initialData?.size ?: 0
            logger.debug { "pipeline cache ${if (initialData != null) "read, ${initialData.size} bytes" else "is new"}" }

            logger.info {
                "Vulkan ${VK_API_VERSION_MAJOR(apiVersion)}.${VK_API_VERSION_MINOR(apiVersion)} on $deviceName" +
                        if (useValidation) " with validation" else ""
            }
        }
    }

    private val formatFeatures = HashMap<Int, Int>()

    /** the `VK_FORMAT_FEATURE_*` bits of images of [format] with optimal tiling */
    fun formatFeatures(format: Int): Int = formatFeatures.getOrPut(format) {
        stackPush().use { stack ->
            val properties = VkFormatProperties.malloc(stack)
            vkGetPhysicalDeviceFormatProperties(physicalDevice, format, properties)
            properties.optimalTilingFeatures()
        }
    }

    /**
     * The `VK_SAMPLE_COUNT_*_BIT` of images of [multisample]: the largest count the device renders color and depth
     * with that is not more than asked for, as OpenGL drivers choose
     */
    fun sampleCount(multisample: BufferMultisample): Int {
        val asked = when (multisample) {
            BufferMultisample.Disabled -> return VK_SAMPLE_COUNT_1_BIT
            is BufferMultisample.SampleCount -> multisample.sampleCount
        }
        val supported = limits.framebufferColorSampleCounts and limits.framebufferDepthSampleCounts
        var count = VK_SAMPLE_COUNT_64_BIT
        while (count > VK_SAMPLE_COUNT_1_BIT && (count > asked || supported and count == 0)) count = count shr 1
        return count
    }

    /** can images of [format] with optimal tiling be storage images, read and written by shaders? */
    fun supportsStorageImage(format: Int): Boolean = formatFeatures(format) and VK_FORMAT_FEATURE_STORAGE_IMAGE_BIT != 0

    /** can images of [format] be the source and the target of blits, and be blitted with linear filtering? */
    fun supportsBlit(format: Int, linear: Boolean): Boolean {
        val features = formatFeatures(format)
        val needed = VK_FORMAT_FEATURE_BLIT_SRC_BIT or VK_FORMAT_FEATURE_BLIT_DST_BIT or
                (if (linear) VK_FORMAT_FEATURE_SAMPLED_IMAGE_FILTER_LINEAR_BIT else 0)
        return features and needed == needed
    }

    /**
     * Records commands with [record] in a new command buffer, submits it to [queue] and waits until the GPU has
     * executed them.
     */
    fun submit(record: (VkCommandBuffer) -> Unit): Unit = synchronized(commandPoolLock) {
        stackPush().use { stack ->
            val allocateInfo = VkCommandBufferAllocateInfo.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO)
                .commandPool(commandPool)
                .level(VK_COMMAND_BUFFER_LEVEL_PRIMARY)
                .commandBufferCount(1)
            val pCommandBuffer = stack.mallocPointer(1)
            check(vkAllocateCommandBuffers(device, allocateInfo, pCommandBuffer), "vkAllocateCommandBuffers")
            val commandBuffer = VkCommandBuffer(pCommandBuffer.get(0), device)
            try {
                val beginInfo = VkCommandBufferBeginInfo.calloc(stack)
                    .sType(VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO)
                    .flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT)
                check(vkBeginCommandBuffer(commandBuffer, beginInfo), "vkBeginCommandBuffer")
                record(commandBuffer)
                check(vkEndCommandBuffer(commandBuffer), "vkEndCommandBuffer")

                val fenceInfo = VkFenceCreateInfo.calloc(stack).sType(VK_STRUCTURE_TYPE_FENCE_CREATE_INFO)
                val pFence = stack.mallocLong(1)
                check(vkCreateFence(device, fenceInfo, null, pFence), "vkCreateFence")
                try {
                    val submitInfo = VkSubmitInfo.calloc(stack)
                        .sType(VK_STRUCTURE_TYPE_SUBMIT_INFO)
                        .pCommandBuffers(pCommandBuffer)
                    withQueue { check(vkQueueSubmit(queue, submitInfo, pFence.get(0)), "vkQueueSubmit") }
                    check(vkWaitForFences(device, pFence, true, Long.MAX_VALUE), "vkWaitForFences")
                } finally {
                    vkDestroyFence(device, pFence.get(0), null)
                }
            } finally {
                vkFreeCommandBuffers(device, commandPool, commandBuffer)
            }
        }
    }

    /** held while [submit] uses [commandPool], pools are used by one thread at a time */
    private val commandPoolLock = Any()

    /** runs [f], which submits to or presents with [queue], while holding [queueLock] */
    inline fun <T> withQueue(f: () -> T): T {
        queueLock.lock()
        try {
            return f()
        } finally {
            queueLock.unlock()
        }
    }

    /**
     * The queue family that decodes video and the `VkVideoCodecOperationFlagBitsKHR` it decodes, null when there is
     * none. A family of its own is preferred over the family of [queue].
     */
    private fun videoDecodeQueueFamily(stack: MemoryStack): Pair<Int, Int>? {
        val count = stack.mallocInt(1)
        vkGetPhysicalDeviceQueueFamilyProperties2(physicalDevice, count, null)
        val videoProperties = VkQueueFamilyVideoPropertiesKHR.calloc(count.get(0), stack)
        val families = VkQueueFamilyProperties2.calloc(count.get(0), stack)
        for (i in 0 until count.get(0)) {
            videoProperties[i].sType(KHRVideoQueue.VK_STRUCTURE_TYPE_QUEUE_FAMILY_VIDEO_PROPERTIES_KHR)
            families[i].sType(VK_STRUCTURE_TYPE_QUEUE_FAMILY_PROPERTIES_2).pNext(videoProperties[i].address())
        }
        vkGetPhysicalDeviceQueueFamilyProperties2(physicalDevice, count, families)
        val decoding = (0 until count.get(0)).filter {
            families[it].queueFamilyProperties().queueFlags() and KHRVideoDecodeQueue.VK_QUEUE_VIDEO_DECODE_BIT_KHR != 0 &&
                    videoProperties[it].videoCodecOperations() != 0
        }
        val family = decoding.firstOrNull { it != queueFamilyIndex } ?: decoding.firstOrNull() ?: return null
        return family to videoProperties[family].videoCodecOperations()
    }

    /** picks a discrete GPU over others, with a queue family that does graphics, compute and transfers */
    private fun pickPhysicalDevice(stack: MemoryStack): Pair<VkPhysicalDevice, Int> {
        val count = stack.mallocInt(1)
        check(vkEnumeratePhysicalDevices(instance, count, null), "vkEnumeratePhysicalDevices")
        require(count.get(0) > 0) { "no Vulkan devices found" }
        val handles = stack.mallocPointer(count.get(0))
        check(vkEnumeratePhysicalDevices(instance, count, handles), "vkEnumeratePhysicalDevices")

        val wanted = VK_QUEUE_GRAPHICS_BIT or VK_QUEUE_COMPUTE_BIT or VK_QUEUE_TRANSFER_BIT
        val candidates = (0 until handles.capacity()).mapNotNull { i ->
            val physicalDevice = VkPhysicalDevice(handles.get(i), instance)
            val properties = VkPhysicalDeviceProperties.calloc(stack)
            vkGetPhysicalDeviceProperties(physicalDevice, properties)
            if (properties.apiVersion() < VK_API_VERSION_1_3) return@mapNotNull null
            val features13 = VkPhysicalDeviceVulkan13Features.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_3_FEATURES)
            val features = VkPhysicalDeviceFeatures2.calloc(stack)
                .sType(VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2)
                .pNext(features13.address())
            vkGetPhysicalDeviceFeatures2(physicalDevice, features)
            if (!features13.dynamicRendering() || !features13.synchronization2()) return@mapNotNull null

            val familyCount = stack.mallocInt(1)
            vkGetPhysicalDeviceQueueFamilyProperties(physicalDevice, familyCount, null)
            val families = VkQueueFamilyProperties.malloc(familyCount.get(0), stack)
            vkGetPhysicalDeviceQueueFamilyProperties(physicalDevice, familyCount, families)
            val family = (0 until families.capacity()).firstOrNull { families[it].queueFlags() and wanted == wanted }
                ?: return@mapNotNull null
            Triple(physicalDevice, family, properties.deviceType() == VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU)
        }
        val picked = candidates.firstOrNull { it.third } ?: candidates.firstOrNull()
        ?: error("no Vulkan 1.3 device with dynamic rendering and a graphics, compute and transfer queue found")
        return picked.first to picked.second
    }

    private fun createDebugMessenger(stack: MemoryStack): Long {
        val info = VkDebugUtilsMessengerCreateInfoEXT.calloc(stack)
            .sType(VK_STRUCTURE_TYPE_DEBUG_UTILS_MESSENGER_CREATE_INFO_EXT)
            .messageSeverity(
                VK_DEBUG_UTILS_MESSAGE_SEVERITY_WARNING_BIT_EXT or VK_DEBUG_UTILS_MESSAGE_SEVERITY_ERROR_BIT_EXT
            )
            .messageType(
                VK_DEBUG_UTILS_MESSAGE_TYPE_GENERAL_BIT_EXT or VK_DEBUG_UTILS_MESSAGE_TYPE_VALIDATION_BIT_EXT or
                        VK_DEBUG_UTILS_MESSAGE_TYPE_PERFORMANCE_BIT_EXT
            )
            .pfnUserCallback { severity, _, pCallbackData, _ ->
                val message = VkDebugUtilsMessengerCallbackDataEXT.create(pCallbackData).pMessageString()
                if (severity and VK_DEBUG_UTILS_MESSAGE_SEVERITY_ERROR_BIT_EXT != 0) {
                    logger.error { message }
                } else {
                    logger.warn { message }
                }
                VK_FALSE
            }
        val pMessenger = stack.mallocLong(1)
        check(vkCreateDebugUtilsMessengerEXT(instance, info, null, pMessenger), "vkCreateDebugUtilsMessengerEXT")
        return pMessenger.get(0)
    }

    /**
     * Does [data] start with the header of the data of a pipeline cache of this device? Some drivers don't check data
     * they are given that well, it is checked before it is.
     */
    private fun matchesPipelineCacheHeader(data: ByteArray): Boolean {
        if (data.size < 16 + VK_UUID_SIZE) return false
        val buffer = ByteBuffer.wrap(data).order(ByteOrder.nativeOrder())
        val headerSize = buffer.getInt(0)
        val headerVersion = buffer.getInt(4)
        return headerSize >= 16 + VK_UUID_SIZE && headerSize <= data.size &&
                headerVersion == VK_PIPELINE_CACHE_HEADER_VERSION_ONE &&
                pipelineCacheHeader.indices.all { data[8 + it] == pipelineCacheHeader[it] }
    }

    /** tells that a pipeline was made with [pipelineCache], so its data has changed */
    fun pipelineMade() {
        if (cachePipelines) pipelinesMadeAt = System.nanoTime()
    }

    /**
     * Keeps the data of [pipelineCache] when pipelines were made since it was last kept and none for [quietSeconds], so
     * it is written once after the first frames made their pipelines and not while they are being made.
     */
    fun keepPipelineCacheWhenQuiet(quietSeconds: Double = 5.0) {
        if (pipelinesMadeAt != 0L && System.nanoTime() - pipelinesMadeAt > (quietSeconds * 1e9).toLong()) {
            keepPipelineCache()
        }
    }

    /** writes the data of [pipelineCache] to [CacheVulkan] when pipelines were made since it was last written */
    fun keepPipelineCache() {
        if (pipelinesMadeAt == 0L) return
        pipelinesMadeAt = 0L
        stackPush().use { stack ->
            val pSize = stack.mallocPointer(1)
            check(vkGetPipelineCacheData(device, pipelineCache, pSize, null), "vkGetPipelineCacheData")
            val size = pSize.get(0).toInt()
            if (size == 0) return
            val data = MemoryUtil.memAlloc(size)
            try {
                check(vkGetPipelineCacheData(device, pipelineCache, pSize, data), "vkGetPipelineCacheData")
                val bytes = ByteArray(pSize.get(0).toInt())
                data.get(bytes)
                CacheVulkan.write(PIPELINE_CACHE_FOLDER, pipelineCacheName, bytes)
                logger.debug { "pipeline cache kept, ${bytes.size} bytes" }
            } finally {
                MemoryUtil.memFree(data)
            }
        }
    }

    /** the buffers, images and programs made on the device that are not closed yet */
    private val owned = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<AutoCloseable, Boolean>())

    /** keeps [resource], which was made on the device, to close it with the device when it isn't closed before */
    /** the `MTLDevice` of the device, when [hasMetalObjects] */
    internal fun metalDevice(): Long = stackPush().use { stack ->
        val deviceInfo = VkExportMetalDeviceInfoEXT.calloc(stack)
            .sType(EXTMetalObjects.VK_STRUCTURE_TYPE_EXPORT_METAL_DEVICE_INFO_EXT)
        val info = VkExportMetalObjectsInfoEXT.calloc(stack)
            .sType(EXTMetalObjects.VK_STRUCTURE_TYPE_EXPORT_METAL_OBJECTS_INFO_EXT)
            .pNext(deviceInfo.address())
        EXTMetalObjects.vkExportMetalObjectsEXT(device, info)
        deviceInfo.mtlDevice()
    }

    internal fun own(resource: AutoCloseable) {
        synchronized(owned) { owned.add(resource) }
    }

    /** forgets [resource] as it is closed, false when it was closed before: by itself or with the device */
    internal fun disown(resource: AutoCloseable): Boolean = synchronized(owned) { owned.remove(resource) }

    override fun close() {
        vkDeviceWaitIdle(device)
        // what was not destroyed, with the session it was made in or by hand, is destroyed with the device
        synchronized(owned) { owned.toList() }.forEach { it.close() }
        keepPipelineCache()
        vkDestroyPipelineCache(device, pipelineCache, null)
        vkDestroyCommandPool(device, commandPool, null)
        vmaDestroyAllocator(allocator)
        vkDestroyDevice(device, null)
        enabledCoreFeatures.free()
        if (debugMessenger != VK_NULL_HANDLE) {
            vkDestroyDebugUtilsMessengerEXT(instance, debugMessenger, null)
        }
        vkDestroyInstance(instance, null)
    }
}

/** throws when [result] is not [VK_SUCCESS] */
internal fun check(result: Int, call: String) {
    if (result != VK_SUCCESS) {
        error("$call failed: ${resultName(result)}")
    }
}

internal fun resultName(result: Int): String = when (result) {
    VK_NOT_READY -> "VK_NOT_READY"
    VK_TIMEOUT -> "VK_TIMEOUT"
    VK_INCOMPLETE -> "VK_INCOMPLETE"
    VK_ERROR_OUT_OF_HOST_MEMORY -> "VK_ERROR_OUT_OF_HOST_MEMORY"
    VK_ERROR_OUT_OF_DEVICE_MEMORY -> "VK_ERROR_OUT_OF_DEVICE_MEMORY"
    VK_ERROR_INITIALIZATION_FAILED -> "VK_ERROR_INITIALIZATION_FAILED"
    VK_ERROR_DEVICE_LOST -> "VK_ERROR_DEVICE_LOST"
    VK_ERROR_LAYER_NOT_PRESENT -> "VK_ERROR_LAYER_NOT_PRESENT"
    VK_ERROR_EXTENSION_NOT_PRESENT -> "VK_ERROR_EXTENSION_NOT_PRESENT"
    VK_ERROR_FEATURE_NOT_PRESENT -> "VK_ERROR_FEATURE_NOT_PRESENT"
    VK_ERROR_INCOMPATIBLE_DRIVER -> "VK_ERROR_INCOMPATIBLE_DRIVER"
    else -> "VkResult $result"
}

private fun availableLayers(stack: MemoryStack): Set<String> {
    val count = stack.mallocInt(1)
    vkEnumerateInstanceLayerProperties(count, null)
    if (count.get(0) == 0) return emptySet()
    val layers = VkLayerProperties.malloc(count.get(0), stack)
    vkEnumerateInstanceLayerProperties(count, layers)
    return layers.map { it.layerNameString() }.toSet()
}

// The extension properties are allocated on the heap: drivers report hundreds of extensions of 260 bytes each, more
// than fits on LWJGL's default 64 KiB MemoryStack.
private fun availableInstanceExtensions(stack: MemoryStack): Set<String> {
    val count = stack.mallocInt(1)
    vkEnumerateInstanceExtensionProperties(null as String?, count, null)
    return VkExtensionProperties.malloc(count.get(0)).use { extensions ->
        vkEnumerateInstanceExtensionProperties(null as String?, count, extensions)
        extensions.take(count.get(0)).map { it.extensionNameString() }.toSet()
    }
}

private fun availableDeviceExtensions(stack: MemoryStack, physicalDevice: VkPhysicalDevice): Set<String> {
    val count = stack.mallocInt(1)
    vkEnumerateDeviceExtensionProperties(physicalDevice, null as String?, count, null)
    return VkExtensionProperties.malloc(count.get(0)).use { extensions ->
        vkEnumerateDeviceExtensionProperties(physicalDevice, null as String?, count, extensions)
        extensions.take(count.get(0)).map { it.extensionNameString() }.toSet()
    }
}

private fun MemoryStack.utf8List(strings: Collection<String>): PointerBuffer? {
    if (strings.isEmpty()) return null
    val buffer = mallocPointer(strings.size)
    strings.forEach { buffer.put(UTF8(it)) }
    return buffer.flip()
}
