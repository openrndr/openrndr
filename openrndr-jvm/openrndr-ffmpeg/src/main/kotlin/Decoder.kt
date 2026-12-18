package org.openrndr.ffmpeg

import io.github.oshai.kotlinlogging.KotlinLogging
import org.bytedeco.ffmpeg.avcodec.AVCodec
import org.bytedeco.ffmpeg.avcodec.AVCodecContext
import org.bytedeco.ffmpeg.avcodec.AVPacket
import org.bytedeco.ffmpeg.avformat.AVFormatContext
import org.bytedeco.ffmpeg.avformat.AVStream
import org.bytedeco.ffmpeg.avutil.AVBufferRef
import org.bytedeco.ffmpeg.avutil.AVHWDeviceContext
import org.bytedeco.ffmpeg.global.avcodec.*
import org.bytedeco.ffmpeg.global.avformat.*
import org.bytedeco.ffmpeg.global.avutil.*
import org.bytedeco.javacpp.BytePointer
import org.bytedeco.javacpp.PointerPointer
import org.openrndr.platform.Platform
import org.openrndr.platform.PlatformType
import kotlin.concurrent.thread
import kotlin.math.min

private val logger = KotlinLogging.logger {}

internal data class CodecInfo(val video: VideoInfo?, val audio: AudioInfo?) {
    val hasVideo = video != null
    val hasAudio = audio != null
}

internal fun Int.checkAVError() {
    if (this != 0) {
        throw Error("AVError $this: ${toAVError()}")
    }
}

internal fun Int.toAVError(): String {
    return if (this != 0) {
        val buffer = BytePointer(1024L)
        av_strerror(this, buffer, 1024L)
        val errorLength = BytePointer.strlen(buffer).toInt()
        buffer.string.substring(0, errorLength)
    } else {
        ""
    }
}

internal val flushPacket = AVPacket().apply {
    data(BytePointer("FLUSH"))
}

internal class Decoder(
    private val statistics: VideoStatistics,
    private val configuration: VideoPlayerConfiguration,
    private val formatContext: AVFormatContext,
    private val videoStreamIndex: Int,
    private val audioStreamIndex: Int,
    private val videoCodecContext: AVCodecContext?,
    private val audioCodecContext: AVCodecContext?,
    private val videoStream: AVStream?,
    private val audioStream: AVStream?,
    private val hwType: Int,
    private val hwDeviceContext: AVBufferRef?,
    private val outputHardwareFrames: Boolean
) {
    companion object {
        fun fromContext(
            statistics: VideoStatistics,
            configuration: VideoPlayerConfiguration,
            context: AVFormatContext,
            useVideo: Boolean,
            useAudio: Boolean,
            outputHardwareFrames: Boolean = false,
            /** the Vulkan device of the driver, preferred over other devices for the codecs it decodes */
            vulkanDevice: VulkanDecodeDevice? = null
        ): Pair<Decoder, CodecInfo> {
            val videoStreamIndex =
                av_find_best_stream(context, AVMEDIA_TYPE_VIDEO, -1, -1, null as AVCodec?, 0)

            val audioStreamIndex =
                av_find_best_stream(context, AVMEDIA_TYPE_AUDIO, -1, -1, null as AVCodec?, 0)

            // attached pictures, like the cover art of audio files, are not video
            val videoStream = if (useVideo) {
                context.streamAt(videoStreamIndex)?.takeIf { it.disposition() and AV_DISPOSITION_ATTACHED_PIC == 0 }
            } else null
            val audioStream = if (useAudio) context.streamAt(audioStreamIndex) else null

            var hwType = AV_HWDEVICE_TYPE_NONE
            var hwDeviceContext: AVBufferRef? = null
            val videoCodec = videoStream?.let { avcodec_find_decoder(it.codecpar().codec_id()) }
            if (configuration.useHardwareDecoding && vulkanDevice != null && videoCodec != null && !videoCodec.isNull &&
                vulkanDevice.decodes(videoCodec)
            ) {
                // decodes on the device the driver draws with, the frames don't have to be copied to be drawn
                logger.debug { "decoding ${videoCodec.name().string} with the Vulkan device of the driver" }
                hwType = AV_HWDEVICE_TYPE_VULKAN
                hwDeviceContext = av_buffer_ref(vulkanDevice.deviceRef)
            } else if (configuration.useHardwareDecoding && videoStream != null) {
                val preferredHW = when (Platform.type) {
                    PlatformType.WINDOWS -> arrayListOf(
                        AV_HWDEVICE_TYPE_D3D11VA,
                        AV_HWDEVICE_TYPE_DXVA2,
                        AV_HWDEVICE_TYPE_QSV
                    )

                    PlatformType.MAC -> arrayListOf(AV_HWDEVICE_TYPE_VIDEOTOOLBOX)
                    PlatformType.GENERIC, PlatformType.LINUX -> arrayListOf(AV_HWDEVICE_TYPE_VAAPI, AV_HWDEVICE_TYPE_OPENCL)
                    PlatformType.BROWSER -> error("browser not supported")
                }

                val foundHW = mutableListOf<Int>()
                var next = AV_HWDEVICE_TYPE_NONE
                do {
                    next = av_hwdevice_iterate_types(next)
                    if (next != 0) {
                        foundHW.add(next)
                    }
                } while (next != AV_HWDEVICE_TYPE_NONE)

                // the first preferred device that can be created, VAAPI devices can not be created on systems
                // without a VAAPI driver
                for (type in preferredHW.filter { it in foundHW }) {
                    val hwContextPtr = PointerPointer<AVHWDeviceContext>(1)
                    val name = av_hwdevice_get_type_name(type).string
                    logger.debug { "creating hw device context (type: $name)" }
                    val result = av_hwdevice_ctx_create(hwContextPtr, type, null, null, 0)
                    if (result != 0) {
                        logger.info { "failed to create hw device context (type: $name): ${result.toAVError()}" }
                        continue
                    }
                    hwType = type
                    hwDeviceContext = AVBufferRef(hwContextPtr[0])
                    break
                }
            }

            // only VideoToolbox, D3D11VA, VAAPI and Vulkan frames can stay on the GPU
            val keepFramesOnGpu = outputHardwareFrames && (hwType == AV_HWDEVICE_TYPE_VIDEOTOOLBOX ||
                    hwType == AV_HWDEVICE_TYPE_D3D11VA || hwType == AV_HWDEVICE_TYPE_VAAPI ||
                    hwType == AV_HWDEVICE_TYPE_VULKAN)

            // the hardware device has to be set before the codec is opened
            val videoContext = videoStream?.openCodec { context ->
                hwDeviceContext?.let { context.hw_device_ctx(av_buffer_ref(it)) }
                if (keepFramesOnGpu && hwType.hasFixedSizePool()) {
                    // queued frames hold surfaces of the decoder's pool, which does not grow
                    context.extra_hw_frames(pooledFramesExtraPoolSize(configuration))
                }
            }
            val audioContext = audioStream?.openCodec()

            // Extract video info.
            val video = videoContext?.run {
                // r_frame_rate can be a multiple of the frame rate of variable frame rate video, guess the rate instead
                VideoInfo(Dimensions(width(), height()), av_q2d(av_guess_frame_rate(context, videoStream, null)))
            }
            // Extract audio info.
            val audio = audioContext?.run {
                AudioInfo(sample_rate(), ch_layout().nb_channels())
            }
            return Pair(
                Decoder(
                    statistics,
                    configuration,
                    context,
                    videoStreamIndex,
                    audioStreamIndex,
                    videoContext,
                    audioContext,
                    videoStream,
                    audioStream,
                    hwType,
                    hwDeviceContext,
                    keepFramesOnGpu,
                ), CodecInfo(video, audio)
            )
        }
    }

    private var videoDecoder: VideoDecoder? = null
    private var audioDecoder: AudioDecoder? = null
    private var disposed = false
    private var packetReader: PacketReader? = null

    var displayQueueFull: () -> Boolean = { false }
    var audioOutQueueFull: () -> Boolean = { false }
    var seekCompleted: () -> Unit = { }
    var reachedEndOfFile: () -> Unit = { }
    private var atEndOfFile = false

    /** are the frames the decoders delay received at the end of the file? */
    private var videoDraining = false
    private var audioDraining = false
    private var audioDrainingStarted = false

    /**
     * Audio packets that are read while the audio queue is full. A video decoder only outputs a frame after it
     * received the packets of a number of later frames, in variable frame rate video those can be seconds later.
     * Reading on past a full audio queue makes sure those packets are reached.
     */
    private val pendingAudioPackets = ArrayDeque<AVPacket>()
    private val maxPendingAudioPackets = 4096

    private fun canReadAhead() = pendingAudioPackets.size < maxPendingAudioPackets

    /**
     * Decodes the pending audio packets for which the audio queue has room
     */
    private fun decodePendingAudioPackets() {
        while (pendingAudioPackets.isNotEmpty() && audioDecoder?.isQueueAlmostFull() == false) {
            val packet = pendingAudioPackets.removeFirst()
            audioDecoder?.decodeAudioPacket(audioStream!!, packet, seekPosition)
            av_packet_free(packet)
        }
    }

    private fun clearPendingAudioPackets() {
        while (pendingAudioPackets.isNotEmpty()) {
            av_packet_free(pendingAudioPackets.removeFirst())
        }
    }
    var lastPacketReceived = 0L

    fun start(videoOutput: VideoDecoderOutput?, audioOutput: AudioDecoderOutput?) {
        videoDecoder = videoCodecContext?.let { ctx ->
            videoOutput?.let { VideoDecoder(statistics, configuration, ctx, it, hwType, outputHardwareFrames) }
        }

        audioDecoder = audioCodecContext?.let { ctx ->
            audioOutput?.let {
                AudioDecoder(ctx, it)
            }
        }

        if (configuration.usePacketReaderThread) {
            packetReader = PacketReader(configuration, formatContext, statistics)
            thread(isDaemon = true) {
                packetReader?.start()
            }
        }
        while (!disposed) {
            if (!decodeIfNeeded()) {
                // the queues are full, wait for frames to be taken from them
                Thread.sleep(1)
            }
        }
        logger.debug {
            "decoder loop ended"
        }
    }

    fun restart() {
        seek(0.0)
    }

    private var needFlush = false
    private var seekRequested = false
    private var seekPosition: Double = -1.0
    var waitingForSeekToComplete = false
        private set


    var seekTimedOut = false

    fun seek(positionInSeconds: Double) {
        logger.debug { "requesting decoder to seek to ${positionInSeconds}" }
        videoDecoder?.flushQueue()
        audioDecoder?.flushQueue()

        seekPosition = positionInSeconds
        seekRequested = true
    }

    fun done() =
        (packetReader?.endOfFile == true) && (packetReader?.isQueueEmpty() == true) && (videoDecoder?.isQueueEmpty()
            ?: true)

    fun stop() {
        disposed = true
    }

    fun dispose() {
        logger.debug { "disposing decoder" }
        //disposed = true
        if (videoCodecContext != null) {
            avcodec_free_context(videoCodecContext)
        }
        if (audioCodecContext != null) {
            avcodec_free_context(audioCodecContext)
        }
        videoDecoder?.dispose()
        audioDecoder?.dispose()
        packetReader?.dispose()
        clearPendingAudioPackets()
        if (hwDeviceContext != null) {
            av_buffer_unref(hwDeviceContext)
            av_buffer_unref(hwDeviceContext)
        }
    }

    /**
     * Should packets be read while the audio queue is full? This is the case when the video queue runs empty.
     */
    private fun readAheadForVideo() = (videoDecoder?.queueCount() ?: 1000) < 2 && canReadAhead()

    private var underOverflowWait = 1L
    private fun needMoreFrames(): Boolean {
        if (displayQueueFull()) {
            return false
        }

        if (atEndOfFile) {
            return false
        }

        if ((videoDecoder?.queueCount() ?: 1000) < 2 && audioDecoder?.isQueueAlmostFull() == true && !canReadAhead()) {
            if (underOverflowWait < 64) {
                logger.debug {
                    "video queue underflow, audio queue overflow"
                }
            }
            Thread.sleep(underOverflowWait)
            underOverflowWait = min(64, underOverflowWait * 2)
            return false
        } else if ((audioDecoder?.queueCount() ?: 1000) < 2 && videoDecoder?.isQueueAlmostFull() == true) {
            if (underOverflowWait < 64) {
                logger.debug {
                    "audio queue underflow, video queue overflow"
                }
            }
            Thread.sleep(underOverflowWait)
            underOverflowWait = min(64, underOverflowWait * 2)
            return false
        } else {
            if (underOverflowWait > 1) {
                logger.debug { "Resetting wait $underOverflowWait -> 1" }
            }
            underOverflowWait = 1
        }

        if (videoDecoder?.isQueueAlmostFull() == true) {
            return false
        }
        if (audioDecoder?.isQueueAlmostFull() == true && !readAheadForVideo()) {
            return false
        }

        val needMoreVideoFrames = videoDecoder?.needMoreFrames() ?: false
        val needMoreAudioFrames = audioDecoder?.needMoreFrames() ?: false
        return needMoreAudioFrames || needMoreVideoFrames
    }

    private fun decodeIfNeeded(): Boolean {
        if (seekRequested) {
            logger.debug { "seek requested" }
            atEndOfFile = false
            videoDraining = false
            audioDraining = false
            videoDecoder?.flushQueue()
            audioDecoder?.flushQueue()
            packetReader?.flushQueue()
            clearPendingAudioPackets()

            logger.debug { "seeking to $seekPosition" }
            val seekTS = (seekPosition * AV_TIME_BASE).toLong()
            val seekMinTS = ((seekPosition + configuration.minimumSeekOffset) * AV_TIME_BASE).toLong()
            val seekMaxTS = ((seekPosition + configuration.maximumSeekOffset) * AV_TIME_BASE).toLong()
            val seekStarted = System.currentTimeMillis()

            val seekResult = avformat_seek_file(
                formatContext,
                -1,
                seekMinTS,
                seekTS,
                seekMaxTS,
                if (configuration.allowArbitrarySeek) AVSEEK_FLAG_ANY else 0
            )
            logger.debug { "seek completed in ${System.currentTimeMillis() - seekStarted}ms" }
            if (seekResult != 0) {
                logger.error { "seek failed" }
            }
            needFlush = true
            seekRequested = false
            waitingForSeekToComplete = true
        }

        if (needFlush) {
            needFlush = false
            videoDecoder?.flushBuffers()
            audioDecoder?.flushBuffers()
        }

        decodePendingAudioPackets()

        if (videoDraining || audioDraining) {
            // the decoders delay frames, for example one per decoding thread, they are received before the end of the
            // file is reported
            var received = false
            if (videoDraining && videoDecoder?.isQueueAlmostFull() == false) {
                videoDraining = videoDecoder?.drainFrame(videoStream!!, seekPosition) == true
                received = true
            }
            // the pending audio packets are decoded before the audio decoder is drained
            if (audioDraining && audioDecoder?.isQueueAlmostFull() == false && pendingAudioPackets.isEmpty()) {
                if (!audioDrainingStarted) {
                    audioDecoder?.startDraining()
                    audioDrainingStarted = true
                }
                audioDraining = audioDecoder?.drainFrame(audioStream!!, seekPosition) == true
                received = true
            }
            if (!videoDraining && !audioDraining) {
                logger.debug { "decoders drained" }
                reachedEndOfFile()
            } else if (!received) {
                Thread.sleep(1)
            }
            return true
        }

        var packetsReceived = 0
        while (!seekRequested && needMoreFrames() && !disposed) {
            if (videoDecoder?.isQueueAlmostFull() == true) {
                logger.warn { "video queue is almost full. [video queue: ${videoDecoder?.queueCount()}, audio queue: ${audioDecoder?.queueCount()}]" }
                Thread.sleep(1)
                return true
            }

            if (audioDecoder?.isQueueAlmostFull() == true && !readAheadForVideo()) {
                logger.warn { "audio queue is almost full. [video queue: ${videoDecoder?.queueCount()}, audio queue: ${audioDecoder?.queueCount()}]" }
                Thread.sleep(5)
                return true
            }

            val packet = if (packetReader != null) packetReader?.nextPacket() else av_packet_alloc()
            require(videoDecoder?.isQueueAlmostFull() != true)
            val packetResult = av_read_frame(formatContext, packet)

            if (packetResult == AVERROR_EOF) {
                if (!atEndOfFile) {
                    logger.debug { "decoder reached end of file, draining decoders" }
                    atEndOfFile = true
                    videoDecoder?.startDraining()
                    videoDraining = videoDecoder != null
                    audioDraining = audioDecoder != null
                    audioDrainingStarted = false
                    if (!videoDraining && !audioDraining) {
                        reachedEndOfFile()
                    }
                } else {
                    //logger.info { "already at end of file" }
                }
                av_packet_free(packet)
                Thread.sleep(10)
                return true

            } else if (packetResult < 0) {
                Thread.sleep(10)
                av_packet_free(packet)
                return true
            }

            if (packet != null) {
                lastPacketReceived = System.currentTimeMillis()
                packetsReceived++
                if (waitingForSeekToComplete) {
                    logger.debug { "decoder seek completed" }
                    seekCompleted()
                    waitingForSeekToComplete = false
                }

                if (seekRequested && packetsReceived == 2) {
                    val packetTime = packet.dts().toDouble() * av_q2d(videoStream?.time_base())
                    logger.debug { "seek error: ${packetTime - seekPosition}" }
                }

                logger.trace { "received packet, index: ${packet.stream_index()}, video: ${packet.stream_index() == videoStreamIndex} audio: ${packet.stream_index() == audioStreamIndex}" }
                when (packet.stream_index()) {
                    videoStreamIndex -> {
                        require(videoDecoder?.isQueueAlmostFull() != true)
                        videoDecoder?.decodeVideoPacket(videoStream!!, packet, seekPosition)
                    }

                    audioStreamIndex -> {
                        if (audioDecoder?.isQueueAlmostFull() == true || pendingAudioPackets.isNotEmpty()) {
                            av_packet_clone(packet)?.let { pendingAudioPackets.addLast(it) }
                        } else {
                            audioDecoder?.decodeAudioPacket(audioStream!!, packet, seekPosition)
                        }
                    }
                }
                av_packet_unref(packet)
            } else {
                if (packetReader?.endOfFile == true) {
                    Thread.sleep(100)
                } else {
                    logger.debug { "more frames are needed but none are received" }
                    Thread.sleep(10)
                }
            }
        }
        return packetsReceived > 0
    }

    fun peekNextVideoFrame(): VideoFrame? {
        return videoDecoder?.peekNextFrame()
    }

    fun nextVideoFrame(): VideoFrame? {
        return videoDecoder?.nextFrame()
    }

    /**
     * Converts video frames that are decoded from now on on the CPU
     */
    fun stopKeepingFramesOnGpu() {
        videoDecoder?.stopKeepingFramesOnGpu()
    }


    fun nextAudioFrame(): AudioFrame? {
        return audioDecoder?.nextFrame()
    }

    fun audioQueue(): Queue<AudioFrame>? {
        return audioDecoder?.audioQueue
    }

    fun videoQueueSize(): Int {
        return videoDecoder?.queueCount() ?: 0
    }

    fun audioQueueSize(): Int {
        return audioDecoder?.queueCount() ?: 0
    }

    fun audioVideoSynced() = (audioDecoder?.isSynced() ?: true) || done()
}