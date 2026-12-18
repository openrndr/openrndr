package org.openrndr.ffmpeg

import io.github.oshai.kotlinlogging.KotlinLogging
import org.bytedeco.ffmpeg.avcodec.AVCodec
import org.bytedeco.ffmpeg.avutil.AVBufferRef
import org.bytedeco.ffmpeg.avutil.AVFrame
import org.bytedeco.ffmpeg.avutil.AVHWDeviceContext
import org.bytedeco.ffmpeg.avutil.AVHWFramesContext
import org.bytedeco.ffmpeg.global.avcodec.AV_CODEC_HW_CONFIG_METHOD_HW_DEVICE_CTX
import org.bytedeco.ffmpeg.global.avcodec.avcodec_get_hw_config
import org.bytedeco.ffmpeg.global.avutil.*
import org.lwjgl.system.APIUtil
import org.lwjgl.system.Callback
import org.lwjgl.system.CallbackI
import org.lwjgl.system.JNI
import org.lwjgl.system.MemoryUtil.*
import org.lwjgl.system.NativeType
import org.lwjgl.system.Pointer.POINTER_SIZE
import org.lwjgl.system.libffi.LibFFI
import org.openrndr.draw.ColorBuffer
import org.openrndr.draw.VulkanImageImporter
import java.lang.invoke.MethodHandles
import java.nio.ByteBuffer

private val logger = KotlinLogging.logger { }

/*
 * The layouts of the structs of libavutil/hwcontext_vulkan.h of FFmpeg 8.1 (libavutil 60) on 64 bit platforms, which
 * have no Java bindings. The offsets were taken from the header with offsetof.
 */

// AVVulkanDeviceContext
private const val DEVICE_GET_PROC_ADDR = 8L
private const val DEVICE_INSTANCE = 16L
private const val DEVICE_PHYSICAL_DEVICE = 24L
private const val DEVICE_DEVICE = 32L
private const val DEVICE_FEATURES = 40L
private const val DEVICE_INSTANCE_EXTENSIONS = 280L
private const val DEVICE_INSTANCE_EXTENSION_COUNT = 288L
private const val DEVICE_DEVICE_EXTENSIONS = 296L
private const val DEVICE_DEVICE_EXTENSION_COUNT = 304L

/** the deprecated queue family fields, pairs of a family index and a queue count for graphics, compute, transfers, encode and decode */
private const val DEVICE_FIXED_QUEUES = 308L
private const val DEVICE_LOCK_QUEUE = 352L
private const val DEVICE_UNLOCK_QUEUE = 360L
private const val DEVICE_QUEUE_FAMILIES = 368L
private const val DEVICE_QUEUE_FAMILY_SIZE = 16L
private const val DEVICE_QUEUE_FAMILY_COUNT = 1392L
private const val MAX_QUEUE_FAMILIES = 64

// AVVulkanFramesContext
private const val FRAMES_FORMAT = 88L
private const val FRAMES_LOCK_FRAME = 128L
private const val FRAMES_UNLOCK_FRAME = 136L

// AVVkFrame
private const val FRAME_IMAGES = 0L
private const val FRAME_ACCESS = 204L
private const val FRAME_LAYOUTS = 236L
private const val FRAME_SEMAPHORES = 272L
private const val FRAME_SEMAPHORE_VALUES = 336L

// Vulkan
private const val VK_QUEUE_GRAPHICS_BIT = 0x1
private const val VK_QUEUE_COMPUTE_BIT = 0x2
private const val VK_QUEUE_TRANSFER_BIT = 0x4
private const val VK_QUEUE_VIDEO_DECODE_BIT_KHR = 0x20
private const val VK_ACCESS_SHADER_READ_BIT = 0x20

/**
 * `void (*)(AVHWDeviceContext *ctx, uint32_t queue_family, uint32_t index)`, the functions FFmpeg locks and unlocks
 * the queues it submits to with, called on the threads FFmpeg decodes on. An interface with a single function to
 * implement, as LWJGL binds native functions to, through libffi or the foreign function API of the JVM.
 */
@java.lang.FunctionalInterface
@NativeType("void (*)(AVHWDeviceContext *, uint32_t, uint32_t)")
internal interface QueueLockCallbackI : CallbackI {
    override fun getDescriptor(): Callback.Descriptor = DESCRIPTOR

    override fun callback(ret: Long, args: Long) = invoke(
        memGetAddress(memGetAddress(args)),
        memGetInt(memGetAddress(args + POINTER_SIZE)),
        memGetInt(memGetAddress(args + 2L * POINTER_SIZE))
    )

    @NativeType("void")
    fun invoke(
        @NativeType("AVHWDeviceContext *") context: Long,
        @NativeType("uint32_t") family: Int,
        @NativeType("uint32_t") index: Int
    )

    companion object {
        val DESCRIPTOR = Callback.Descriptor(
            QueueLockCallbackI::class.java, MethodHandles.lookup(),
            APIUtil.apiCreateCIF(
                APIUtil.apiStdcall(), LibFFI.ffi_type_void,
                LibFFI.ffi_type_pointer, LibFFI.ffi_type_uint32, LibFFI.ffi_type_uint32
            )
        )
    }
}

/** a native function that calls [f] with the queue family and the index of the queue */
private class QueueLockCallback(private val f: (Int, Int) -> Unit) : Callback(QueueLockCallbackI.DESCRIPTOR), QueueLockCallbackI {
    /** the address of the native function, of the closure [Callback] made for it */
    override fun address(): Long = super<Callback>.address()

    override fun invoke(context: Long, family: Int, index: Int) = f(family, index)
}

/**
 * A Vulkan device context of FFmpeg for the Vulkan device of the driver, so that Vulkan video decoders decode to
 * images the driver samples without copying them, see [VulkanImageImporter].
 *
 * FFmpeg submits to the driver's queue family as well as to the decode queue family. It locks the queues it submits
 * to through [VulkanImageImporter.lockQueue], the driver holds the same lock when it submits to its queue.
 *
 * The context must be closed after the decoders that use it and the frames they decoded are freed.
 */
internal class VulkanDecodeDevice private constructor(
    /** the `AVBufferRef` of the `AVHWDeviceContext` */
    val deviceRef: AVBufferRef,
    /** the `VkVideoCodecOperationFlagBitsKHR` the device decodes */
    private val decodeOperations: Int,
    private val lockQueue: QueueLockCallback,
    private val unlockQueue: QueueLockCallback,
    /** the native memory of the extension names, which FFmpeg reads but does not copy */
    private val extensionMemory: List<ByteBuffer>
) : AutoCloseable {

    /**
     * Can the device decode [codec]? FFmpeg has to have a Vulkan decoder for it, and the device has to decode it
     */
    fun decodes(codec: AVCodec): Boolean {
        val operation = when (codec.id()) {
            org.bytedeco.ffmpeg.global.avcodec.AV_CODEC_ID_H264 -> 0x1
            org.bytedeco.ffmpeg.global.avcodec.AV_CODEC_ID_HEVC -> 0x2
            org.bytedeco.ffmpeg.global.avcodec.AV_CODEC_ID_AV1 -> 0x4
            org.bytedeco.ffmpeg.global.avcodec.AV_CODEC_ID_VP9 -> 0x8
            else -> return false
        }
        if (decodeOperations and operation == 0) {
            return false
        }
        var i = 0
        while (true) {
            val config = avcodec_get_hw_config(codec, i++) ?: return false
            if (config.isNull) return false
            if (config.methods() and AV_CODEC_HW_CONFIG_METHOD_HW_DEVICE_CTX != 0 &&
                config.device_type() == AV_HWDEVICE_TYPE_VULKAN
            ) {
                return true
            }
        }
    }

    override fun close() {
        av_buffer_unref(deviceRef)
        lockQueue.free()
        unlockQueue.free()
        extensionMemory.forEach { memFree(it) }
    }

    companion object {
        /**
         * Creates a device context for the device of [importer]
         * @return the context, or null when the device has no queue family that decodes video or FFmpeg can not use it
         */
        fun create(importer: VulkanImageImporter): VulkanDecodeDevice? {
            val families = importer.queueFamilies
            val decode = families.firstOrNull { it.flags and VK_QUEUE_VIDEO_DECODE_BIT_KHR != 0 } ?: run {
                logger.info { "the Vulkan device decodes no video" }
                return null
            }
            val own = families.first()
            require(families.size <= MAX_QUEUE_FAMILIES)

            val ref = av_hwdevice_ctx_alloc(AV_HWDEVICE_TYPE_VULKAN) ?: return null
            val context = AVHWDeviceContext(ref.data()).hwctx().address()

            memPutAddress(context + DEVICE_GET_PROC_ADDR, importer.getInstanceProcAddr)
            memPutAddress(context + DEVICE_INSTANCE, importer.instance)
            memPutAddress(context + DEVICE_PHYSICAL_DEVICE, importer.physicalDevice)
            memPutAddress(context + DEVICE_DEVICE, importer.device)
            importer.writeEnabledFeatures(context + DEVICE_FEATURES)

            val extensionMemory = mutableListOf<ByteBuffer>()
            fun names(names: List<String>, at: Long, countAt: Long) {
                if (names.isEmpty()) return
                val array = memAlloc(names.size * POINTER_SIZE).also { extensionMemory += it }
                names.forEachIndexed { i, name ->
                    val utf8 = memUTF8(name).also { extensionMemory += it }
                    memPutAddress(memAddress(array) + i * POINTER_SIZE, memAddress(utf8))
                }
                memPutAddress(context + at, memAddress(array))
                memPutInt(context + countAt, names.size)
            }
            names(importer.instanceExtensions, DEVICE_INSTANCE_EXTENSIONS, DEVICE_INSTANCE_EXTENSION_COUNT)
            names(importer.deviceExtensions, DEVICE_DEVICE_EXTENSIONS, DEVICE_DEVICE_EXTENSION_COUNT)

            // the deprecated fields that FFmpeg still checks: graphics, compute and transfers on the driver's queue
            // family, no encoding, decoding on the decode family
            val fixed = intArrayOf(own.index, 1, own.index, 1, own.index, 1, -1, 0, decode.index, 1)
            fixed.forEachIndexed { i, value -> memPutInt(context + DEVICE_FIXED_QUEUES + i * 4L, value) }

            families.forEachIndexed { i, family ->
                val at = context + DEVICE_QUEUE_FAMILIES + i * DEVICE_QUEUE_FAMILY_SIZE
                memPutInt(at, family.index)
                memPutInt(at + 4, family.queueCount)
                memPutInt(at + 8, family.flags)
                memPutInt(at + 12, family.videoCodecOperations)
            }
            memPutInt(context + DEVICE_QUEUE_FAMILY_COUNT, families.size)

            val lock = QueueLockCallback { family, index -> importer.lockQueue(family, index) }
            val unlock = QueueLockCallback { family, index -> importer.unlockQueue(family, index) }
            memPutAddress(context + DEVICE_LOCK_QUEUE, lock.address())
            memPutAddress(context + DEVICE_UNLOCK_QUEUE, unlock.address())

            val result = av_hwdevice_ctx_init(ref)
            if (result < 0) {
                logger.error { "failed to make an FFmpeg device of the Vulkan device: ${result.toAVError()}" }
                av_buffer_unref(ref)
                lock.free()
                unlock.free()
                extensionMemory.forEach { memFree(it) }
                return null
            }
            logger.debug { "decoding with the Vulkan device of the driver, on queue family ${decode.index}" }
            return VulkanDecodeDevice(ref, decode.videoCodecOperations, lock, unlock, extensionMemory)
        }
    }
}

private fun framesContext(frame: AVFrame) = AVHWFramesContext(frame.hw_frames_ctx().data())

/**
 * The layout of the planes of a Vulkan frame of [swFormat], null for formats whose planes are not imported
 */
private fun vulkanPlanarFormat(swFormat: Int, fullRange: Boolean): PlanarFormat? = when (swFormat) {
    AV_PIX_FMT_NV12 -> PlanarFormat(bits = 8, fullRange = fullRange)
    AV_PIX_FMT_P010 -> PlanarFormat(bits = 10, fullRange = fullRange)
    AV_PIX_FMT_P012 -> PlanarFormat(bits = 12, fullRange = fullRange)
    AV_PIX_FMT_P016 -> PlanarFormat(bits = 16, fullRange = fullRange)
    else -> null
}

/**
 * Is [frame], a decoded Vulkan frame, shown by sampling its image? It has to be a 2-plane 4:2:0 frame in a single
 * multi-planar image.
 */
internal fun isVulkanFrameSupported(frame: AVFrame): Boolean {
    if (frame.format() != AV_PIX_FMT_VULKAN || frame.hw_frames_ctx() == null || frame.data(0) == null) {
        return false
    }
    val framesContext = framesContext(frame)
    val vkFrame = frame.data(0).address()
    return vulkanPlanarFormat(framesContext.sw_format(), false) != null &&
            memGetLong(vkFrame + FRAME_IMAGES) != 0L && memGetLong(vkFrame + FRAME_IMAGES + 8) == 0L
}

/**
 * Draws [frame], a Vulkan frame for which [isVulkanFrameSupported] is true, with [draw], which is given the luma and
 * the chroma plane of the frame and their layout. The frame is locked while it is used: the work that is drawn waits
 * until the decoder has finished the frame, and the frame is handed back to the decoder after it.
 *
 * The planes are destroyed once the GPU has finished, the frame itself must be kept until then, see
 * [VulkanImageImporter.runWhenGpuFinished].
 * @return false when the planes of the frame could not be imported
 */
internal fun drawVulkanFrame(
    frame: AVFrame,
    importer: VulkanImageImporter,
    draw: (luma: ColorBuffer, chroma: ColorBuffer, format: PlanarFormat) -> Unit
): Boolean {
    val framesContext = framesContext(frame)
    val vulkanFramesContext = framesContext.hwctx().address()
    val vkFrame = frame.data(0).address()
    val format = vulkanPlanarFormat(framesContext.sw_format(), frame.color_range() == AVCOL_RANGE_JPEG) ?: return false

    JNI.invokePPV(framesContext.address(), vkFrame, memGetAddress(vulkanFramesContext + FRAMES_LOCK_FRAME))
    try {
        val image = memGetLong(vkFrame + FRAME_IMAGES)
        // the images of a frames context have the size of the context, which can be larger than the frame
        val planes = importer.importPlanes(
            image, memGetInt(vulkanFramesContext + FRAMES_FORMAT), framesContext.width(), framesContext.height()
        ) ?: return false
        val semaphore = memGetLong(vkFrame + FRAME_SEMAPHORES)
        val value = memGetLong(vkFrame + FRAME_SEMAPHORE_VALUES)
        val layout = importer.acquire(image, planes, memGetInt(vkFrame + FRAME_LAYOUTS), semaphore, value)
        draw(planes.first, planes.second, format)
        // the decoder waits for the next value before it uses the frame again, and finds it in the layout it was left in
        importer.release(semaphore, value + 1)
        memPutLong(vkFrame + FRAME_SEMAPHORE_VALUES, value + 1)
        memPutInt(vkFrame + FRAME_LAYOUTS, layout)
        memPutInt(vkFrame + FRAME_ACCESS, VK_ACCESS_SHADER_READ_BIT)
        importer.release(planes.first)
        importer.release(planes.second)
        return true
    } finally {
        JNI.invokePPV(framesContext.address(), vkFrame, memGetAddress(vulkanFramesContext + FRAMES_UNLOCK_FRAME))
    }
}
