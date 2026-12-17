package org.openrndr.ffmpeg

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.InternalCoroutinesApi
import org.bytedeco.ffmpeg.avcodec.AVCodecContext
import org.bytedeco.ffmpeg.avcodec.AVCodecParameters
import org.bytedeco.ffmpeg.avformat.AVFormatContext
import org.bytedeco.ffmpeg.avformat.AVStream
import org.bytedeco.ffmpeg.avutil.AVDictionary
import org.bytedeco.ffmpeg.avutil.LogCallback
import org.bytedeco.ffmpeg.global.avcodec.*
import org.bytedeco.ffmpeg.global.avdevice.avdevice_register_all
import org.bytedeco.ffmpeg.global.avformat.*
import org.bytedeco.ffmpeg.global.avutil.*
import org.bytedeco.javacpp.BytePointer
import org.bytedeco.javacpp.IntPointer
import org.bytedeco.javacpp.Pointer
import org.bytedeco.javacpp.PointerPointer
import org.openrndr.Program
import org.openrndr.color.ColorRGBa
import org.openrndr.draw.ColorBuffer
import org.openrndr.draw.ColorType
import org.openrndr.draw.D3D11TextureImporterFactory
import org.openrndr.draw.DmaBufImporter
import org.openrndr.draw.DmaBufImporterFactory
import org.openrndr.draw.Drawer
import org.openrndr.draw.IOSurfaceImporter
import org.openrndr.draw.IOSurfaceImporterFactory
import org.openrndr.draw.VulkanImageImporter
import org.openrndr.draw.VulkanImageImporterFactory
import org.openrndr.draw.colorBuffer
import org.openrndr.events.Event
import org.openrndr.internal.Driver
import org.openrndr.openal.*
import org.openrndr.platform.Platform
import org.openrndr.platform.PlatformType
import org.openrndr.shape.Rectangle
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.concurrent.thread
import kotlin.math.min

private val logger = KotlinLogging.logger {}

enum class State {
    INITIALIZE,
    PLAYING,
    STOPPED,
    PAUSED,
    DISPOSED
    ;

    inline fun transition(from: State, to: State, block: () -> Unit): State =
        if (this == from) {
            block()
            to
        } else this

    inline fun transition(from: Set<State>, to: State, block: () -> Unit): State =
        if (this in from) {
            block()
            to
        } else this
}

enum class PlayMode {
    VIDEO,
    AUDIO,
    BOTH;

    val useVideo: Boolean get() = this != AUDIO
    val useAudio: Boolean get() = this != VIDEO
}

@JvmRecord
internal data class Dimensions(val w: Int, val h: Int) {
    operator fun minus(other: Dimensions) = Dimensions(w - other.w, h - other.h)
    operator fun div(b: Int) = Dimensions(w / b, h / b)
}

internal class AVFile(
    configuration: VideoPlayerConfiguration,
    private val filename: String,
    playMode: PlayMode,
    formatName: String? = null,
    frameRate: Double? = null,
    imageWidth: Int? = null,
    imageHeight: Int? = null,
    windowId: String? = null,
    pixelFormat: String? = null,
    codec: String? = null
) {

    /** a failed open frees the context, a new one is allocated for each retry */
    var context: AVFormatContext = avformat_alloc_context()
        private set

    init {
        val options = AVDictionary(null)
        val isDevice = formatName != null
        require(pixelFormat == null || codec == null) { "a device mode has a pixel format or a codec, not both" }

        val format = if (formatName != null) {
            avdevice_register_all()
            av_find_input_format(formatName)
        } else {
            null
        }

        if (configuration.realtimeBufferSize != -1L) {
            av_dict_set(options, "rtbufsize", "${configuration.realtimeBufferSize}", 0)
        }

        if (frameRate != null) {
            val r = av_d2q(frameRate, 1001000)
            av_dict_set(options, "framerate", r.num().toString() + "/" + r.den(), 0)
        }

        if (imageWidth != null && imageHeight != null) {
            av_dict_set(options, "video_size", "${imageWidth}x$imageHeight", 0)
        }

        if (windowId != null) {
            av_dict_set(options, "window_id", windowId, 0)
        }

        // v4l2 takes pixel formats and codecs as input_format, dshow and avfoundation take pixel formats as
        // pixel_format. dshow takes the codec from the format context, avfoundation does not select codecs.
        if (pixelFormat != null) {
            av_dict_set(options, if (formatName == "video4linux2") "input_format" else "pixel_format", pixelFormat, 0)
        }
        val videoCodecId = when {
            codec == null -> null
            formatName == "video4linux2" -> {
                av_dict_set(options, "input_format", codec, 0)
                null
            }

            formatName == "dshow" -> avcodec_descriptor_get_by_name(codec)?.id()
                ?: throw IllegalArgumentException("unknown codec '$codec'")

            else -> {
                logger.warn { "$formatName does not select codecs, ignoring codec '$codec'" }
                null
            }
        }
        val openInput = {
            videoCodecId?.let { context.video_codec_id(it) }
            avformat_open_input(context, filename, format, options)
        }

        if (filename.startsWith("rtsp://")) {
            av_dict_set(options, "max_delay", "0", 0)
            if (playMode == PlayMode.VIDEO) {
                av_dict_set(options, "allowed_media_types", "video", 0)
            }
        }
        av_dict_set(
            options,
            "user_agent",
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/75.0.3770.100 Safari/537.36",
            0
        )

        if (isDevice && frameRate == null) {
            val result = openInput()

            if (result != 0) {
                logger.info { "opening device with default frame rate failed." }
                logger.debug { result.toAVError() }
                val frameRates = listOf(60.0, 30.0, 29.97, 25.0, 24.0, 15.0, 10.0)
                var found = false
                for (candidate in frameRates) {
                    val r = av_d2q(candidate, 1001000)
                    av_dict_set(options, "framerate", r.num().toString() + "/" + r.den(), 0)

                    context = avformat_alloc_context()
                    val retryResult = openInput()
                    if (retryResult != 0) {
                        logger.warn { retryResult.toAVError() }
                    }
                    if (retryResult == 0) {
                        found = true
                        logger.info { "fall-back to $candidate" }
                        break
                    }
                }
                require(found) {
                    "failed to open device ($formatName) at any frame rate."
                }
            }
        } else {
            openInput().checkAVError()
        }

        avformat_find_stream_info(context, null as PointerPointer<*>?).checkAVError()

        av_dict_free(options)
    }

    fun dumpFormat() {
        av_dump_format(context, 0, filename, 0)
    }

    fun dispose() {
        avformat_close_input(context)
    }
}

class FrameEvent(val frame: ColorBuffer, val timeStamp: Double)

class VideoEvent

class VideoStatistics {
    var videoFramesDecoded = 0L
    var videoFrameErrors = 0L
    var videoQueueSize = 0
    var packetQueueSize = 0
    var videoBytesReceived = 0L
    var videoDecodeDuration = 0L
}

class VideoPlayerConfiguration {
    companion object {
        /**
         * Returns a configuration for live sources, like cameras: frames are shown as they arrive, with small queues
         */
        fun live() = VideoPlayerConfiguration().apply {
            liveSource = true
            synchronizeToClock = false
            videoFrameQueueSize = 2
            displayQueueSize = 2
        }
    }

    var videoFrameQueueSize = 90
    var packetQueueSize = 2500
    var displayQueueSize = 5
    var useHardwareDecoding = true
    var usePacketReaderThread = false
    var realtimeBufferSize = -1L
    var allowFrameSkipping = true
    var allowSRGB = true

    /**
     * Keep hardware decoded frames on the GPU when the driver can import them, this is the case on macOS with
     * ANGLE, on Windows with OpenGL drivers that support WGL_NV_DX_interop2 and on Linux with VAAPI and EGL
     * contexts that support EGL_EXT_image_dma_buf_import. The frames are then copied to
     * [VideoPlayerFFMPEG.colorBuffer] on the GPU.
     *
     * With the Vulkan driver, video is decoded on the driver's own Vulkan device when it decodes the codec, H.264,
     * HEVC, AV1 or VP9, with Vulkan video; other codecs are decoded with VAAPI on Linux, whose frames the driver
     * imports as DMA-BUFs. On macOS, where MoltenVK doesn't decode video, the driver imports the frames of
     * VideoToolbox as Metal textures.
     */
    var useZeroCopyFrames = true

    /**
     * The dynamic range of [VideoPlayerFFMPEG.colorBuffer]. With [VideoDynamicRange.SDR] HDR video is tone mapped
     * to SDR, use [VideoDynamicRange.HDR] to show HDR video in HDR windows.
     */
    var dynamicRange = VideoDynamicRange.SDR

    /**
     * Is the source live, like a camera or a screen? Frames of live sources are shown as soon as possible: queued
     * frames are skipped in favor of the newest frame.
     */
    var liveSource = false
    var minimumSeekOffset = -0.1
    var maximumSeekOffset = 0.0
    var allowArbitrarySeek = false
    var synchronizeToClock = true
    var audioChannels = 2
}

/**
 * Writes the lines FFmpeg logs to the standard error stream, like FFmpeg's default log callback. The lines are
 * formatted by the native callback of the presets: a callback that receives the `va_list` of the message can not
 * pass it on where `va_list` is an array, like on x86-64 Linux, where formatting it crashes.
 */
internal object DefaultLogger : LogCallback() {
    override fun call(level: Int, msg: BytePointer) {
        System.err.print(msg.getString(Charsets.UTF_8))
    }

    fun install() = setLogCallback(this)
}

/**
 * Load a video
 * @param fileOrUrl a file name or an url to open
 * @param mode the play mode to use, determines if video and/or audio should be played
 */
fun Program.loadVideo(
    fileOrUrl: String,
    audioDevice: AudioDevice? = AudioSystem.defaultDevice,
    mode: PlayMode = if (audioDevice == null) PlayMode.VIDEO else PlayMode.BOTH,
    configuration: VideoPlayerConfiguration = VideoPlayerConfiguration()
): VideoPlayerFFMPEG {
    if (audioDevice?.pan != 0.0) configuration.audioChannels = 1
    return VideoPlayerFFMPEG.fromFile(
        audioDevice,
        fileOrUrl,
        clock = { program.clock() },
        mode = mode,
        configuration = configuration
    )
}


fun loadVideoDevice(
    audioDevice: AudioDevice? = null,
    deviceName: String = VideoPlayerFFMPEG.defaultDevice(),
    mode: PlayMode = PlayMode.VIDEO,
    width: Int? = null,
    height: Int? = null,
    frameRate: Double? = null,
    configuration: VideoPlayerConfiguration = VideoPlayerConfiguration.live(),
    pixelFormat: String? = null,
    codec: String? = null
): VideoPlayerFFMPEG {
    logger.info { """loading video device $deviceName (mode: $mode)""" }
    return VideoPlayerFFMPEG.fromDevice(
        audioDevice,
        deviceName,
        mode = mode,
        imageWidth = width,
        imageHeight = height,
        frameRate = frameRate,
        configuration = configuration,
        pixelFormat = pixelFormat,
        codec = codec
    )
}

/**
 * Load a video device in [deviceMode], a mode from [VideoPlayerFFMPEG.listDeviceModes]
 */
fun loadVideoDevice(
    audioDevice: AudioDevice? = null,
    deviceName: String = VideoPlayerFFMPEG.defaultDevice(),
    deviceMode: VideoDeviceMode,
    mode: PlayMode = PlayMode.VIDEO,
    configuration: VideoPlayerConfiguration = VideoPlayerConfiguration.live()
): VideoPlayerFFMPEG {
    logger.info { """loading video device $deviceName in $deviceMode (mode: $mode)""" }
    return VideoPlayerFFMPEG.fromDevice(audioDevice, deviceName, deviceMode, mode, configuration)
}

/**
 * Video player based on FFMPEG
 */
class VideoPlayerFFMPEG private constructor(
    private val audioDevice: AudioDevice?,
    private val file: AVFile,
    private val mode: PlayMode = if (audioDevice == null) PlayMode.VIDEO else PlayMode.BOTH,
    private val configuration: VideoPlayerConfiguration,
    private val clock: () -> Double = { System.currentTimeMillis() / 1000.0 }
) {

    private val displayQueue = Queue<VideoFrame>(configuration.displayQueueSize)

    /** imports frames that are kept on the GPU, null when frames are converted on the CPU */
    private var ioSurfaceImporter: IOSurfaceImporter? = null

    /** converts D3D11VA frames that are kept on the GPU, null when frames are converted on the CPU */
    private var d3d11FrameConverter: D3D11FrameConverter? = null

    /** imports VAAPI frames that are kept on the GPU, null when frames are converted on the CPU */
    private var dmaBufImporter: DmaBufImporter? = null
    private var vaapiImportFailed = false

    /**
     * samples the frames that are decoded on the Vulkan device of the driver, null when the driver has no Vulkan device
     * that decodes video
     */
    private var vulkanImageImporter: VulkanImageImporter? = null

    /** the FFmpeg device of the Vulkan device of the driver, see [vulkanImageImporter] */
    private var vulkanDecodeDevice: VulkanDecodeDevice? = null
    private var vulkanImportFailed = false
    private val frameConverter = FrameConverter()

    private var audioThread: Thread? = null
    private var decoderThread: Thread? = null
    private var displayThread: Thread? = null

    /**
     * The video duration in seconds
     */
    var duration: Double = file.context.duration() / 1E6
        private set

    companion object {
        // Setting optimized for screen recording, with lower latency
        private val screenRecordingConfiguration = VideoPlayerConfiguration()

        init {
            screenRecordingConfiguration.let {
                it.videoFrameQueueSize = 5
                it.packetQueueSize = 1250
                it.displayQueueSize = 2
                it.synchronizeToClock = false
                it.liveSource = true
            }
        }

        /**
         * Lists the names of the available video devices, the names can be passed to [fromDevice]
         */
        @Suppress("unused")
        fun listDeviceNames(): List<String> {
            logger.debug { "listing device names" }
            return listVideoDeviceNames()
        }

        /**
         * Lists the modes that the video device [deviceName] supports, a name from [listDeviceNames]. A mode can be
         * passed to [fromDevice] and [loadVideoDevice]. On Linux the modes have no frame rates.
         */
        @Suppress("unused")
        fun listDeviceModes(deviceName: String = defaultDevice()): List<VideoDeviceMode> {
            logger.debug { "listing modes of device $deviceName" }
            return listVideoDeviceModes(deviceName)
        }

        /**
         * Lists the names of the screens that can be captured, the names can be passed to [fromScreen]. On macOS these
         * are `Capture screen <N>`, on Linux X11 displays like `:0`, on Windows the desktop.
         */
        @Suppress("unused")
        fun listScreenDevices(): List<String> {
            logger.debug { "listing screen devices" }
            return listScreenNames()
        }

        /**
         * Opens a video from file or url
         * @return a ready-to-play video player on success
         */
        internal fun fromFile(
            audioDevice: AudioDevice?,
            fileName: String,
            mode: PlayMode = if (audioDevice == null) PlayMode.VIDEO else PlayMode.BOTH,
            configuration: VideoPlayerConfiguration = VideoPlayerConfiguration(),
            clock: () -> Double = { System.currentTimeMillis() / 1000.0 }
        ): VideoPlayerFFMPEG {
            val file = File(fileName)
            require(file.exists()) {
                "Can not play video: file '${file.absolutePath}' does not exist."
            }

            av_log_set_level(AV_LOG_QUIET)
            val avfile = AVFile(configuration, fileName, mode)

            return VideoPlayerFFMPEG(audioDevice, avfile, mode, configuration, clock)
        }

        /**
         * Opens a webcam or video device
         * @param deviceName a machine-specific device name
         * @param mode which streams should be opened and played
         * @param frameRate optional frame rate (in Hz)
         * @param imageWidth optional image width
         * @param imageHeight optional image height
         * @param configuration optional video player configuration
         * @param pixelFormat optional FFmpeg name of the pixel format of an uncompressed mode, like `nv12`
         * @param codec optional FFmpeg name of the codec of a compressed mode, like `mjpeg`. macOS does not select
         * codecs.
         * @return a ready-to-play video player on success
         */
        fun fromDevice(
            audioDevice: AudioDevice?,
            deviceName: String = defaultDevice(),
            mode: PlayMode = PlayMode.VIDEO,
            frameRate: Double? = null,
            imageWidth: Int? = null,
            imageHeight: Int? = null,
            configuration: VideoPlayerConfiguration = VideoPlayerConfiguration.live(),
            pixelFormat: String? = null,
            codec: String? = null
        )
                : VideoPlayerFFMPEG {
            av_log_set_level(AV_LOG_QUIET)
            val (format, properDeviceName) = when (Platform.type) {
                PlatformType.WINDOWS -> ("dshow" to "video=$deviceName")
                PlatformType.MAC -> ("avfoundation" to deviceName)
                PlatformType.GENERIC, PlatformType.LINUX -> ("video4linux2" to deviceName)
                else -> error("unsupported platform ${Platform.type}")
            }
            val file = AVFile(
                configuration, properDeviceName, mode, format, frameRate, imageWidth, imageHeight,
                pixelFormat = pixelFormat, codec = codec
            )
            logger.debug { file }
            return VideoPlayerFFMPEG(audioDevice, file, mode, configuration)
        }

        /**
         * Opens a webcam or video device in [deviceMode], a mode from [listDeviceModes]. The device delivers images
         * of the size and in the pixel format or codec of the mode, at the highest frame rate of the mode.
         * @param deviceName a machine-specific device name
         * @param mode which streams should be opened and played
         * @param configuration optional video player configuration
         * @return a ready-to-play video player on success
         */
        fun fromDevice(
            audioDevice: AudioDevice?,
            deviceName: String = defaultDevice(),
            deviceMode: VideoDeviceMode,
            mode: PlayMode = PlayMode.VIDEO,
            configuration: VideoPlayerConfiguration = VideoPlayerConfiguration.live()
        ): VideoPlayerFFMPEG = fromDevice(
            audioDevice, deviceName, mode, deviceMode.maxFrameRate, deviceMode.width, deviceMode.height,
            configuration, deviceMode.pixelFormat, deviceMode.codec
        )

        /**
         * Returns machine-specific default device
         */
        fun defaultDevice(): String {
            return when (Platform.type) {
                PlatformType.WINDOWS -> listDeviceNames().firstOrNull() ?: error("no video devices found")
                PlatformType.MAC -> "0"
                PlatformType.GENERIC, PlatformType.LINUX -> "/dev/video0"
                else -> error("unsupported platform ${Platform.type}")
            }
        }

        /**
         * Opens the screen for grabbing frames
         * See https://trac.ffmpeg.org/wiki/Capture/Desktop
         * @param screenName a machine-specific device name
         *   Windows: "desktop" or "title=window_title"
         *   Mac:     something like "1:0"
         *   Linux:   run `echo $DISPLAY` to find out
         * @param mode which streams should be opened and played
         *   Reserved for future use, in case we want to grab audio
         * @param frameRate optional frame rate (in Hz)
         * @param imageWidth optional image width
         * @param imageHeight optional image height
         * @param configuration optional video player configuration
         * @param windowId optional window id. Allows capturing a specific program window instead of the whole screen.
         * @return a ready-to-play video player on success
         */
        @Suppress("unused")
        fun fromScreen(
            audioDevice: AudioDevice?,
            screenName: String = defaultScreenDevice(),
            mode: PlayMode = PlayMode.VIDEO,
            frameRate: Double? = null,
            imageWidth: Int? = null,
            imageHeight: Int? = null,
            windowId: String? = null,
            configuration: VideoPlayerConfiguration = screenRecordingConfiguration
        )
                : VideoPlayerFFMPEG {
            val (format, properDeviceName) = when (Platform.type) {
                PlatformType.WINDOWS -> ("gdigrab" to screenName)
                PlatformType.MAC -> ("avfoundation" to screenName)
                PlatformType.GENERIC, PlatformType.LINUX -> ("x11grab" to screenName)
                else -> error("unsupported platform ${Platform.type}")
            }
            val file = AVFile(configuration, properDeviceName, mode, format, frameRate, imageWidth, imageHeight, windowId)
            return VideoPlayerFFMPEG(audioDevice, file, mode, configuration)
        }

        /**
         * Returns machine-specific default screen device
         */
        fun defaultScreenDevice(): String {
            return when (Platform.type) {
                PlatformType.WINDOWS -> "desktop"
                // the index of the first screen depends on the number of cameras, the name does not
                PlatformType.MAC -> listScreenDevices().firstOrNull() ?: "Capture screen 0"
                PlatformType.GENERIC, PlatformType.LINUX -> System.getenv("DISPLAY") ?: listScreenDevices().firstOrNull() ?: ":1"
                else -> error("unsupported platform ${Platform.type}")
            }
        }
    }

    val statistics = VideoStatistics()
    private var decoder: Decoder? = null
    private var info: CodecInfo? = null
    var state = State.INITIALIZE
    private var startTimeMillis = -1L
    var colorBuffer: ColorBuffer? = null

    val width: Int get() = colorBuffer?.width ?: 0
    val height: Int get() = colorBuffer?.height ?: 0

    /**
     * Listenable event, emitted when a new frame arrived
     */
    val newFrame = Event<FrameEvent>("videoplayer-new-frame")

    /**
     * Listenable event, emitted when video ended. The event is emitted from [draw], also call [draw] for audio only
     * playback.
     */
    val ended = Event<VideoEvent>("videoplayer-ended")

    var audioOut: AudioQueueSource? = null
    private var audioContext: AudioContext? = null

    private var endOfFileReached = false

    private var disposed = false

    private var timeOffset = 0.0
    private var audioOffset = 0.0

    /** the sample rate of the audio output */
    private val audioSampleRate = 48000

    /** is only audio played, there is no video stream or video is not used? */
    private var audioOnly = false

    /**
     * The time stamp of the first audio frame queued after starting or seeking in audio only playback, the played
     * audio is counted from there
     */
    @Volatile
    private var audioSeekPosition = 0.0

    /** take [audioSeekPosition] from the next queued audio frame */
    @Volatile
    private var audioSeekPositionFromNextFrame = true

    /**
     * Start playing the stream
     */
    @OptIn(InternalCoroutinesApi::class)
    @Suppress("unused")
    fun play() {
        timeOffset = clock()
        require(!disposed)

        if (state == State.INITIALIZE) {

            logger.debug { "start play" }
            file.dumpFormat()

            if (configuration.useHardwareDecoding && configuration.useZeroCopyFrames && mode.useVideo) {
                when (Platform.type) {
                    PlatformType.MAC -> ioSurfaceImporter =
                        (Driver.instance as? IOSurfaceImporterFactory)?.createIOSurfaceImporter()

                    PlatformType.WINDOWS -> d3d11FrameConverter = (Driver.instance as? D3D11TextureImporterFactory)
                        ?.takeIf { it.supportsD3D11TextureImport }?.let { D3D11FrameConverter(it) }

                    PlatformType.GENERIC, PlatformType.LINUX -> dmaBufImporter =
                        (Driver.instance as? DmaBufImporterFactory)?.createDmaBufImporter()

                    else -> {}
                }
                // a driver that draws with Vulkan can decode on its own device, for the codecs the device decodes;
                // other codecs are decoded with the devices above
                if (Platform.type != PlatformType.MAC) {
                    vulkanImageImporter = (Driver.instance as? VulkanImageImporterFactory)?.createVulkanImageImporter()
                    vulkanDecodeDevice = vulkanImageImporter?.let { VulkanDecodeDevice.create(it) }
                    if (vulkanDecodeDevice == null) {
                        vulkanImageImporter?.close()
                        vulkanImageImporter = null
                    }
                }
            }

            val (decoder, info) =
                Decoder.fromContext(
                    statistics, configuration, file.context, mode.useVideo, mode.useAudio,
                    outputHardwareFrames = ioSurfaceImporter != null || d3d11FrameConverter != null ||
                            dmaBufImporter != null || vulkanImageImporter != null,
                    vulkanDevice = vulkanDecodeDevice
                )

            this.decoder = decoder
            this.info = info

            this.info?.video?.let {
                val type = when {
                    configuration.dynamicRange == VideoDynamicRange.HDR -> ColorType.FLOAT16
                    configuration.allowSRGB -> ColorType.UINT8_SRGB
                    else -> ColorType.UINT8
                }
                colorBuffer = colorBuffer(it.size.w, it.size.h, type = type).apply {
                    flipV = true
                    fill(ColorRGBa.TRANSPARENT, 0)
                }
            }
            val videoOutput = VideoOutput(info.video?.size ?: Dimensions(0, 0), AV_PIX_FMT_RGB32)

            logger.debug { "starting sound with ${configuration.audioChannels}" }

            val useAudio = mode.useAudio && info.audio != null && audioDevice != null
            audioOnly = info.video == null && useAudio

            val audioOutput =
                if (useAudio)
                    AudioOutput(audioSampleRate, configuration.audioChannels, SampleFormat.S16)
                else
                    null


            if (useAudio) {
                audioThread = thread(isDaemon = true) {
                    audioContext = audioDevice.createContext()
                    Thread.currentThread().name = "Audio-${audioContext?.alContext}"
                    logger.debug { "starting thread" }
                    audioContext?.makeCurrent()
                    audioOut = audioContext?.createQueueSource {
                        if (decoder.audioQueue() != null) {
                            synchronized(decoder.audioQueue() ?: error("no queue")) {
                                logger.trace { "queuing audio for play. frames in queue: ${decoder.audioQueueSize()}" }
                                val available = decoder.audioQueueSize()
                                // at the end of the file the last frames are played too
                                if (available >= 3 || (endOfFileReached && available > 0)) {
                                    val frames = (0 until min(3, available)).map { decoder.nextAudioFrame()!! }
                                    if (audioSeekPositionFromNextFrame && frames.first().timeStamp.isFinite()) {
                                        audioSeekPosition = frames.first().timeStamp
                                        audioSeekPositionFromNextFrame = false
                                    }
                                    val totalSize = frames.sumOf { it.size }

                                    val bb = ByteBuffer.allocateDirect(totalSize)
                                    bb.order(ByteOrder.nativeOrder())
                                    val audioData = AudioData(
                                        format = if (configuration.audioChannels == 1) AudioFormat.MONO_16 else AudioFormat.STEREO_16,
                                        buffer = bb,
                                        rate = audioOutput?.sampleRate ?: error("no audio output")
                                    )

                                    for (frame in frames) {
                                        val data = frame.buffer.data()
                                        data.capacity(frame.size.toLong())
                                        bb.put(data.asByteBuffer())
                                        frame.unref()
                                    }
                                    bb.rewind()
                                    audioData
                                } else {
                                    //logger.info { "no audio packets from upstream: [audio queue size: ${decoder.audioQueueSize()}] [video queue size: ${decoder.videoQueueSize()}]" }
                                    null
                                }
                            }
                        } else {
                            null
                        }
                    }

                    audioOut?.play()

                    audioOut?.let { ao ->
                        decoder.audioOutQueueFull = { ao.outputQueueFull }
                    }

                    while (!disposed) {
                        Thread.sleep(1)
                    }
                    audioOut?.dispose()
                    audioOut = null
                    audioContext?.close()
                }
            }

            decoder.displayQueueFull = { displayQueue.size() >= displayQueue.maxSize - 1 }

            // dispose() joins the thread before it frees what the decoder uses
            decoderThread = thread(isDaemon = true) {
                Thread.currentThread().name += "(decoder)"
                decoder.start(videoOutput.toVideoDecoderOutput(), audioOutput?.toAudioDecoderOutput())
            }
            startTimeMillis = System.currentTimeMillis()

            decoder.reachedEndOfFile = {
                logger.debug { "decoder: end of file reached" }
                endOfFileReached = true
            }

            if (audioOnly) {
                // handles seeks for audio only playback, the display thread does this for video
                displayThread = thread(isDaemon = true) {
                    Thread.currentThread().name += "(audio control)"
                    while (!disposed) {
                        if (state == State.PLAYING && seekPositions.isNotEmpty()) {
                            val seekPosition = synchronized(seekPositions) {
                                val seekPosition = seekPositions.last()
                                seekPositions.clear()
                                seekPosition
                            }
                            logger.debug { "performing audio seek to $seekPosition" }
                            decoder.seek(seekPosition)
                            audioOut?.flush()
                            audioSeekPosition = seekPosition
                            audioSeekPositionFromNextFrame = true
                        }
                        Thread.sleep(3)
                    }
                }
            } else if (mode.useVideo) {
                displayThread = thread(isDaemon = true) {
                    Thread.currentThread().name += "(display)"
                    while (!disposed) {
                        if (state != State.PLAYING) {
                            Thread.sleep(3)
                            continue
                        }

                        if (seekPositions.isNotEmpty()) {
                            val seekPosition = synchronized(seekPositions) {
                                val seekPosition = seekPositions.last()
                                seekPositions.clear()
                                seekPosition
                            }

                            logger.debug { "performing seek to $seekPosition" }
                            seekInProgress = true
                            decoder.seek(seekPosition)
                            synchronized(displayQueue) {
                                logger.debug { "flushing display queue" }
                                while (!displayQueue.isEmpty()) {
                                    displayQueue.pop().unref()
                                }
                            }
                            audioOut?.flush()
                        }

                        if (displayQueue.size() < displayQueue.maxSize - 1) {
                            // taking and queuing the frame is atomic, newestFrame() takes frames from both queues
                            synchronized(displayQueue) {
                                val frame = decoder.nextVideoFrame()
                                if (frame != null) {
                                    logger.trace { "time stamp: ${frame.timeStamp}" }
                                    if (frame.buffer?.isNull == false || frame.hardwareFrame != null) {
                                        displayQueue.push(frame)
                                    } else {
                                        logger.error { "encountered frame with null buffer in play()" }
                                        frame.unref()
                                    }
                                }
                            }
                        } else {
                            if (configuration.allowFrameSkipping) {
                                synchronized(displayQueue) {
                                    val playPosition = clock() - timeOffset
                                    val frame = displayQueue.peek()
                                    if (frame != null && frame.timeStamp + 0.5 < playPosition) {
                                        logger.debug { "cleaning display queue ${frame.timeStamp} ${playPosition}" }
                                        displayQueue.pop()
                                        frame.unref()
                                    }
                                }
                            }
                        }
                        Thread.sleep(3)
                    }
                    logger.debug {
                        """display thread ended"""
                    }
                }

            }


        }
        logger.debug { "setting state to playing" }
        endOfFileReached = false
        resetVideoTime = true
        first = true
        state = State.PLAYING
    }

    @Suppress("unused")
    fun pause() {
        state = state.transition(State.PLAYING, State.PAUSED) {
            audioOut?.pause()
        }
    }

    var resetVideoTime = false

    @Suppress("unused")
    fun resume() {
        state = state.transition(State.PAUSED, State.PLAYING) {
            resetVideoTime = true
            audioOut?.resume()
        }
    }

    @OptIn(InternalCoroutinesApi::class)
    @Suppress("unused")
    fun restart() {
        seek(0.0)
        resetVideoTime = true
    }

    private var seekInProgress = false
    private var seekCompleted = false
    private val seekPositions = mutableListOf<Double>()

    private var videoPosition = 0.0

    /**
     * The play position in seconds. For audio only playback the position follows the played audio.
     */
    val position: Double
        get() = if (audioOnly) audioPosition() else videoPosition

    private fun audioPosition(): Double =
        audioSeekPosition + (audioOut?.sampleOffset ?: 0L) / audioSampleRate.toDouble()

    /**
     * Seek in the video
     * @param positionInSeconds the desired seeking time in seconds
     */
    @OptIn(InternalCoroutinesApi::class)
    @Suppress("unused")
    fun seek(positionInSeconds: Double) {
        decoder!!.seekCompleted = {
            seekInProgress = false
            seekCompleted = true
        }
        require(!disposed)
        logger.debug { "Video player seek requested to ${positionInSeconds}" }
        synchronized(seekPositions) {
            seekPositions.add(positionInSeconds)
        }
        endOfFileReached = false

        state = State.PLAYING

    }

    var first = true
    private var waitTimeInMs = 1

    /**
     * Takes the newest frame from the display and decoder queues and releases the older frames, must be called while
     * holding the display queue
     */
    private fun newestFrame(): VideoFrame? {
        var newest = displayQueue.popOrNull()
        while (true) {
            val newer = displayQueue.popOrNull() ?: decoder?.nextVideoFrame() ?: break
            newest?.unref()
            newest = newer
        }
        return newest
    }

    /**
     * Shows [frame] in [colorBuffer] and releases the frame
     */
    private fun showFrame(frame: VideoFrame) {
        val target = colorBuffer
        val hardwareFrame = frame.hardwareFrame
        val buffer = frame.buffer
        if (target == null) {
            frame.unref()
            return
        }
        if (hardwareFrame != null && hardwareFrame.format() == AV_PIX_FMT_D3D11) {
            val converter = d3d11FrameConverter ?: error("no converter for D3D11 frames")
            val converted = converter.convert(frame)
            // the conversion is queued on the device before the decoder can reuse the frame's surface
            frame.unref()
            if (converted == null) {
                logger.error { "failed to convert D3D11 frame, converting frames on the CPU" }
                decoder?.stopKeepingFramesOnGpu()
                return
            }
            val (source, importer) = converted
            if (!importer.lock(source)) {
                return
            }
            frameConverter.convertRGB(frame.color, source, target)
            importer.unlock(source)
            // locking waits for the conversion, start converting the next frame while this one is shown
            synchronized(displayQueue) { displayQueue.peek() }?.let { converter.prepare(it) }
        } else if (hardwareFrame != null && hardwareFrame.format() == AV_PIX_FMT_VULKAN) {
            val importer = vulkanImageImporter ?: error("no importer for Vulkan frames")
            val drawn = drawVulkanFrame(hardwareFrame, importer) { luma, chroma, format ->
                frameConverter.convertPlanes(frame.color, format, luma, chroma, target)
            }
            if (!drawn) {
                // frames that were queued before the decoder stopped keeping frames on the GPU are skipped
                if (!vulkanImportFailed) {
                    logger.error { "failed to import Vulkan frame, converting frames on the CPU" }
                    vulkanImportFailed = true
                    decoder?.stopKeepingFramesOnGpu()
                }
                frame.unref()
                return
            }
            // the decoder may reuse the frame's image once the conversion has finished
            importer.runWhenGpuFinished { frame.unref() }
        } else if (hardwareFrame != null && hardwareFrame.format() == AV_PIX_FMT_VAAPI) {
            val importer = dmaBufImporter ?: error("no importer for VAAPI frames")
            val imported = importVaapiFrame(hardwareFrame, importer)
            if (imported == null) {
                // frames that were queued before the decoder stopped keeping frames on the GPU are skipped
                if (!vaapiImportFailed) {
                    logger.error { "failed to import VAAPI frame, converting frames on the CPU" }
                    vaapiImportFailed = true
                    decoder?.stopKeepingFramesOnGpu()
                }
                frame.unref()
                return
            }
            frameConverter.convertPlanes(
                frame.color, vaapiPlanarFormat(hardwareFrame), imported.luma, imported.chroma, target
            )
            // the decoder may reuse the frame's surface once the copy has finished
            importer.runWhenGpuFinished {
                imported.release()
                frame.unref()
            }
        } else if (hardwareFrame != null) {
            val importer = ioSurfaceImporter ?: error("no importer for hardware frames")
            val ioSurface = CoreVideo.ioSurface(hardwareFrame)
            val format = CoreVideo.planarFormat(hardwareFrame)
            val luma = if (ioSurface != 0L) importer.import(ioSurface, 0) else null
            val chroma = if (ioSurface != 0L) importer.import(ioSurface, 1) else null
            if (format == null || luma == null || chroma == null) {
                logger.error { "failed to import hardware frame" }
                frame.unref()
                return
            }
            frameConverter.convertPlanes(frame.color, format, luma, chroma, target)
            // the decoder may reuse the frame's IOSurface once the copy has finished
            importer.runWhenGpuFinished { frame.unref() }
        } else if (buffer != null && !buffer.isNull) {
            val data = buffer.data().capacity(frame.frameSize.toLong()).asByteBuffer()
            if (frameConverter.isDirect(frame.color, target)) {
                target.writeBuffer(data)
            } else {
                frameConverter.convertRGB(frame.color, data, frame.rgb16, target)
            }
            frame.unref()
        } else {
            logger.error { "encountered frame with null buffer" }
            frame.unref()
            return
        }
        videoPosition = frame.timeStamp
        newFrame.trigger(FrameEvent(target, frame.timeStamp))
    }

    @OptIn(InternalCoroutinesApi::class)
    private fun update(blockUntilFinished: Boolean) {
        ioSurfaceImporter?.update()
        dmaBufImporter?.update()
        vulkanImageImporter?.update()
        if (audioOnly) {
            // playback ended when all decoded audio has been played
            if (state == State.PLAYING && endOfFileReached && seekPositions.isEmpty() &&
                decoder?.audioQueueSize() == 0 && audioOut?.isIdle != false
            ) {
                logger.debug { "stopping audio playback" }
                state = State.STOPPED
                ended.trigger(VideoEvent())
            }
            return
        }
        waitForFrame@ do {
            if (state == State.STOPPED || state == State.PAUSED) {
                break@waitForFrame
            }

            if (state == State.PLAYING) {
                //synchronized(displayQueue) {
                if (!configuration.synchronizeToClock) {
                    val frame = synchronized(displayQueue) {
                        if (configuration.liveSource) newestFrame() else displayQueue.popOrNull()
                    }
                    if (frame != null) {
                        waitTimeInMs = 1
                        showFrame(frame)
                        break@waitForFrame
                    } else if (blockUntilFinished) {
                        if (decoder?.videoQueueSize() == 0 && displayQueue.size() == 0 && endOfFileReached) {
                            state = State.STOPPED
                            ended.trigger(VideoEvent())
                            break@waitForFrame
                        } else {
                            logger.debug { "${waitTimeInMs}ms for frame. vqs: ${decoder?.videoQueueSize()}, dqs: ${displayQueue.size()}" }
                            Thread.sleep(waitTimeInMs.toLong())
                            waitTimeInMs = min(16, waitTimeInMs * 2)
                        }
                    }
                } else {
                    synchronized(displayQueue) {
                        var frame: VideoFrame?

                        if (audioOut != null && info != null) {
                            val playPosition = clock() - timeOffset
                            val audioPosition = audioOut?.sampleOffset!! / audioSampleRate.toDouble() - audioOffset
                            val rate = (info!!.video?.fps ?: 1.0)
                            val duration = 1.0 / rate

                            val tooMuch = duration * 4.0

                            if (audioPosition - playPosition > tooMuch) {
                                logger.debug {
                                    "audio position is $audioPosition, play position is $playPosition, too much: $tooMuch"
                                }
                                timeOffset -= tooMuch / 2.0
                            }

                            if (audioPosition - playPosition < -tooMuch) {
                                logger.debug {
                                    "audio position is $audioPosition, play position is $playPosition, too much: $tooMuch"
                                }
                                timeOffset = clock() - audioPosition
                            }
                        }
                        val playPosition = clock() - timeOffset

                        processFrame@ while (true) {
                            frame = displayQueue.peek()
                            if (frame == null) {
                                break@processFrame
                            }

                            if (seekCompleted) {
                                logger.debug { "Seek completed. ${frame!!.timeStamp}" }
                                timeOffset = clock() - frame.timeStamp
                                if (audioOut != null) {
                                    val audioPosition = audioOut?.sampleOffset!! / audioSampleRate.toDouble()
                                    audioOffset = audioPosition - frame.timeStamp
                                }
                                logger.debug { "setting timeOffset to ${frame!!.timeStamp} $timeOffset" }
                                seekCompleted = false
                                seekInProgress = false
                            }

                            if (resetVideoTime) {
                                logger.debug { "resetting video time" }
                                timeOffset = clock() - frame.timeStamp
                                resetVideoTime = false
                            }

                            if (first && configuration.liveSource) {
                                // start from the newest frame, the time it took to start would otherwise remain as latency
                                frame = newestFrame() ?: break@processFrame
                                displayQueue.push(frame)
                            }

                            if (first || frame.timeStamp <= playPosition) {
                                if (first) {
                                    logger.debug { "received first frame" }
                                    timeOffset = clock() - frame.timeStamp
                                    logger.debug { "setting timeOffset to ${frame!!.timeStamp} $timeOffset" }
                                    first = false
                                }
                                displayQueue.pop()

                                val next = displayQueue.peek()
                                if (next != null && next.timeStamp <= playPosition) {
                                    frame.unref()
                                    continue
                                }

                                showFrame(frame)
                                break@processFrame
                            } else {
                                break@processFrame
                            }
                        }

                        if (endOfFileReached && displayQueue.isEmpty() && (decoder?.videoQueueSize() ?: 0) == 0) {
                            if (state == State.PLAYING) {
                                logger.debug { "stopping playback" }
                                state = State.STOPPED
                                ended.trigger(VideoEvent())
                            }
                        }
                        break@waitForFrame
                    }
                }
                //}
            }
        } while (blockUntilFinished)
    }

    /**
     * Draw the current frame
     * @param blind only updates the frame data when true
     * @param update does not update the frame data when false
     */
    @Suppress("unused")
    fun draw(drawer: Drawer, blind: Boolean = false, update: Boolean = true, blockUntilFinished: Boolean = false) {
        draw(blind, update, blockUntilFinished) {
            drawer.image(it)
        }
    }

    /**
     * Draw the current frame at given position and size
     * @param blind only updates the frame data when true
     * @param update does not update the frame data when false
     */
    @Suppress("unused")
    fun draw(
        drawer: Drawer,
        x: Double = 0.0,
        y: Double = 0.0,
        width: Double = this.width.toDouble(),
        height: Double = this.height.toDouble(),
        blind: Boolean = false,
        update: Boolean = true,
        blockUntilFinished: Boolean = false
    ) {
        draw(blind, update, blockUntilFinished) {
            drawer.image(it, x, y, width, height)
        }
    }

    /**
     * Draw the current frame using source and target rectangles
     * @param source the source rectangle
     * @param target the target rectangle
     * @param blind only updates the frame data when true
     * @param update does not update the frame data when false
     */
    @Suppress("unused")
    fun draw(
        drawer: Drawer,
        source: Rectangle,
        target: Rectangle,
        blind: Boolean = false, update: Boolean = true, blockUntilFinished: Boolean = false
    ) {
        draw(blind, update, blockUntilFinished) {
            drawer.image(it, source, target)
        }
    }

    fun draw(
        blind: Boolean = false,
        update: Boolean = true,
        blockUntilFinished: Boolean = false,
        drawFunction: (ColorBuffer) -> Unit
    ) {
        require(!disposed)
        if (update) {
            update(blockUntilFinished)
        }
        colorBuffer?.let {
            if (!blind) {
                drawFunction(it)
            }
        }
    }

    /**
     * Destroy the video player, this releases all allocated resources
     */
    @Suppress("unused")
    fun dispose() {
        require(!disposed)
        disposed = true

        decoder?.stop()
        decoderThread?.join()
        audioThread?.join()
        displayThread?.join()
        audioOut?.dispose()
        audioContext?.close()

        decoder?.dispose()
        while (!displayQueue.isEmpty()) {
            val buffer = displayQueue.pop()
            buffer.unref()
        }
        ioSurfaceImporter?.close()
        d3d11FrameConverter?.close()
        dmaBufImporter?.close()
        // the frames are released once the GPU has finished with them, the device is closed after them
        vulkanImageImporter?.close()
        vulkanDecodeDevice?.close()
        frameConverter.close()

        colorBuffer?.destroy()
        file.dispose()
        state = State.DISPOSED
    }
}

internal fun AVFormatContext.streamAt(index: Int): AVStream? =
    if (index < 0) null
    else this.streams(index)

internal val AVFormatContext.codecs: List<AVCodecParameters?>
    get() = List(nb_streams()) { streams(it).codecpar() }

/**
 * Opens a decoder for the stream
 * @param configure configures the codec context before it is opened
 */
internal fun AVStream.openCodec(configure: (AVCodecContext) -> Unit = {}): AVCodecContext {
    val codecPar = this.codecpar()
    val codec = avcodec_find_decoder(codecPar.codec_id())
    if (codec.isNull)
        throw Error("Unsupported codec with id ${codecPar.codec_id()}...")

    val dictionary = AVDictionary()

    av_dict_set(dictionary, "threads", "auto", 0)

    val codecContext = avcodec_alloc_context3(codec)
    avcodec_parameters_to_context(codecContext, codecPar)
    configure(codecContext)
    if (avcodec_open2(codecContext, codec, dictionary) < 0)
        throw Error("Couldn't open codec with id ${codecPar.codec_id()}")

    av_dict_free(dictionary)
    return codecContext
}

