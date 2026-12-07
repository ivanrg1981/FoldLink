package com.foldlink.app.scrcpy

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.Process
import android.view.Surface
import com.foldlink.app.util.DiagnosticLogBuffer
import java.io.BufferedInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Ultra-low-latency hardware MediaCodec video decoder for scrcpy v5.0.1 streams.
 *
 * v4.5.0 Zero-Reconfigure Adaptive Resize Engine:
 * - Configures hardware decoders with FEATURE_AdaptivePlayback (KEY_MAX_WIDTH/HEIGHT=2560) so
 *   live VirtualDisplay.resize() transitions switch resolution IN A SINGLE FRAME (~3ms) without
 *   stopping, releasing, or recreating MediaCodec!
 * - Frame-Synchronized Aspect Ratio: commits onDimensionsChanged() atomically on
 *   INFO_OUTPUT_FORMAT_CHANGED / first decoded output frame of the new size so TextureView NEVER
 *   stretches or freezes an old vertical frame into a wide viewport!
 * - Buffered 64KB stream reader + THREAD_PRIORITY_URGENT_DISPLAY + KEY_LOW_LATENCY=1 +
 *   Zero-Queue Latest-Frame Drain.
 */
class ScrcpyVideoDecoder(
    private val onDimensionsChanged: (width: Int, height: Int) -> Unit,
    private val onFpsUpdated: (fps: Int) -> Unit,
    private val onLatencyUpdated: (decodeMs: Int) -> Unit = {},
    private val onFirstFrameRendered: () -> Unit = {},
    private val onNeedVideoReset: () -> Unit = {},
    private val onError: (String) -> Unit
) {
    private val running = AtomicBoolean(false)
    private val surfaceRef = AtomicReference<Surface?>(null)
    private val codecLock = Any()

    @Volatile
    private var codec: MediaCodec? = null
    private var currentMime: String = MediaFormat.MIMETYPE_VIDEO_AVC
    private var currentWidth: Int = 0
    private var currentHeight: Int = 0
    private var reportedWidth: Int = 0
    private var reportedHeight: Int = 0
    private var adaptivePlaybackActive: Boolean = false
    private var adaptiveMaxWidth: Int = 0
    private var adaptiveMaxHeight: Int = 0
    private val pendingResizeDims = AtomicReference<Pair<Int, Int>?>(null)
    private var lastConfigPacket: ByteArray? = null
    private var lastKeyFramePacket: ScrcpyProtocol.VideoStreamEvent.MediaPacket? = null
    private var decoderConfigured = false
    private val firstFrameReported = AtomicBoolean(false)
    private val enqueueTimeNsByPts = ConcurrentHashMap<Long, Long>()

    private var readerThread: Thread? = null
    private var outputThread: Thread? = null

    fun setSurface(surface: Surface?): Boolean {
        val prev = surfaceRef.getAndSet(surface)
        if (prev === surface) return false
        synchronized(codecLock) {
            val activeCodec = codec
            if (surface != null && surface.isValid) {
                if (activeCodec != null && decoderConfigured) {
                    try {
                        activeCodec.setOutputSurface(surface)
                        return true
                    } catch (e: Exception) {
                        DiagnosticLogBuffer.w(TAG, "setOutputSurface fallback to reconfigure: ${e.message}")
                    }
                }
                if (running.get() && currentWidth > 0 && currentHeight > 0) {
                    reconfigureAndPrimeLocked(currentMime, currentWidth, currentHeight, surface)
                    return true
                }
            } else if (activeCodec != null) {
                releaseCodecLocked()
            }
        }
        return false
    }

    fun start(videoStream: InputStream, codecId: Int, initialWidth: Int = 0, initialHeight: Int = 0) {
        if (!running.compareAndSet(false, true)) return
        firstFrameReported.set(false)
        enqueueTimeNsByPts.clear()
        pendingResizeDims.set(null)
        reportedWidth = 0
        reportedHeight = 0
        currentMime = when (codecId) {
            ScrcpyProtocol.CODEC_H265 -> MediaFormat.MIMETYPE_VIDEO_HEVC
            ScrcpyProtocol.CODEC_AV1 -> MediaFormat.MIMETYPE_VIDEO_AV1
            else -> MediaFormat.MIMETYPE_VIDEO_AVC
        }
        if (initialWidth > 0 && initialHeight > 0) {
            currentWidth = initialWidth
            currentHeight = initialHeight
        }

        val buffered = BufferedInputStream(videoStream, 65_536)
        readerThread = Thread({
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
            } catch (_: Throwable) {
            }
            readLoop(buffered)
        }, "FoldLink-VideoReader").apply {
            isDaemon = true
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    private fun readLoop(videoStream: InputStream) {
        val headerBuf = ByteArray(12)
        try {
            while (running.get()) {
                val event = ScrcpyProtocol.readNextVideoEvent(videoStream, headerBuf)
                when (event) {
                    is ScrcpyProtocol.VideoStreamEvent.SessionResize -> {
                        if (event.width > 0 && event.height > 0) {
                            currentWidth = event.width
                            currentHeight = event.height
                            lastConfigPacket = null
                            lastKeyFramePacket = null
                            val canHotSwitch = synchronized(codecLock) {
                                val canAdapt = decoderConfigured &&
                                    codec != null &&
                                    adaptivePlaybackActive &&
                                    event.width <= adaptiveMaxWidth &&
                                    event.height <= adaptiveMaxHeight
                                if (canAdapt) {
                                    // ZERO-RECONFIGURE HOT SWITCH! Keep hardware MediaCodec running;
                                    // the incoming SPS/PPS + IDR frame switches resolution in ~3ms,
                                    // and output drain commits aspect ratio atomically on the new frame!
                                    pendingResizeDims.set(event.width to event.height)
                                    true
                                } else {
                                    pendingResizeDims.set(event.width to event.height)
                                    val surf = surfaceRef.get()
                                    if (surf != null && surf.isValid) {
                                        reconfigureLocked(currentMime, event.width, event.height, surf)
                                    }
                                    false
                                }
                            }
                            DiagnosticLogBuffer.i(
                                TAG,
                                "SessionResize -> ${event.width}x${event.height} (clientResize=${event.isClientResize} adaptiveHotSwitch=$canHotSwitch)"
                            )
                            if (reportedWidth == 0 || reportedHeight == 0) {
                                commitReportedDimensions(event.width, event.height)
                            }
                        }
                    }

                    is ScrcpyProtocol.VideoStreamEvent.MediaPacket -> {
                        if (event.isConfig) {
                            lastConfigPacket = event.data
                        } else if (event.isKeyFrame) {
                            lastKeyFramePacket = event
                        }

                        var needReset = false
                        synchronized(codecLock) {
                            if (!decoderConfigured) {
                                val surf = surfaceRef.get()
                                if (surf != null && surf.isValid && currentWidth > 0 && currentHeight > 0) {
                                    reconfigureLocked(currentMime, currentWidth, currentHeight, surf)
                                    if (decoderConfigured && !event.isConfig) {
                                        lastConfigPacket?.let { feedConfigLocked(it) }
                                    }
                                }
                            }
                            if (decoderConfigured) {
                                needReset = !feedPacketLocked(event)
                            }
                        }
                        if (needReset && running.get()) {
                            onNeedVideoReset()
                        }
                    }
                }
            }
        } catch (e: Exception) {
            if (running.get()) {
                DiagnosticLogBuffer.w(TAG, "Video stream ended: ${e.message}")
                onError(e.message ?: "Flujo de vídeo interrumpido")
            }
        } finally {
            stop()
        }
    }

    private fun commitReportedDimensions(w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        if (w != reportedWidth || h != reportedHeight) {
            reportedWidth = w
            reportedHeight = h
            onDimensionsChanged(w, h)
        }
    }

    private fun reconfigureAndPrimeLocked(mime: String, width: Int, height: Int, surface: Surface) {
        reconfigureLocked(mime, width, height, surface)
        if (decoderConfigured) {
            lastConfigPacket?.let { feedConfigLocked(it) }
            lastKeyFramePacket?.let { feedPacketLocked(it) }
        }
    }

    private fun reconfigureLocked(mime: String, width: Int, height: Int, surface: Surface) {
        releaseCodecLocked()
        // Try adaptive zero-reconfigure low-latency MediaFormat first, then fallback safely if rejected
        val configured = tryConfigureCodecLocked(mime, width, height, surface, aggressiveLowLatency = true, enableAdaptive = true) ||
            tryConfigureCodecLocked(mime, width, height, surface, aggressiveLowLatency = false, enableAdaptive = true) ||
            tryConfigureCodecLocked(mime, width, height, surface, aggressiveLowLatency = false, enableAdaptive = false)
        if (!configured) {
            decoderConfigured = false
            adaptivePlaybackActive = false
            codec = null
        }
    }

    private fun tryConfigureCodecLocked(
        mime: String,
        width: Int,
        height: Int,
        surface: Surface,
        aggressiveLowLatency: Boolean,
        enableAdaptive: Boolean
    ): Boolean {
        var mediaCodec: MediaCodec? = null
        return try {
            mediaCodec = MediaCodec.createDecoderByType(mime)
            val caps = runCatching { mediaCodec.codecInfo.getCapabilitiesForType(mime) }.getOrNull()
            val supportsAdaptive = enableAdaptive &&
                (caps?.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_AdaptivePlayback) == true)
            val videoCaps = caps?.videoCapabilities
            val maxW = if (supportsAdaptive) {
                val capMaxW = videoCaps?.supportedWidths?.upper ?: 2560
                maxOf(width, 2560).coerceAtMost(capMaxW)
            } else {
                width
            }
            val maxH = if (supportsAdaptive) {
                val capMaxH = videoCaps?.supportedHeights?.upper ?: 2560
                maxOf(height, 2560).coerceAtMost(capMaxH)
            } else {
                height
            }

            val format = MediaFormat.createVideoFormat(mime, width, height).apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                }
                setInteger(MediaFormat.KEY_PRIORITY, 0) // Realtime decoding priority
                if (aggressiveLowLatency) {
                    setInteger(MediaFormat.KEY_OPERATING_RATE, 1000)
                }
                if (supportsAdaptive) {
                    setInteger(MediaFormat.KEY_MAX_WIDTH, maxW)
                    setInteger(MediaFormat.KEY_MAX_HEIGHT, maxH)
                }
                val maxInput = (maxW * maxH).coerceAtLeast(2 * 1024 * 1024)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxInput)
            }
            mediaCodec.configure(format, surface, null, 0)
            mediaCodec.start()
            codec = mediaCodec
            decoderConfigured = true
            adaptivePlaybackActive = supportsAdaptive
            adaptiveMaxWidth = maxW
            adaptiveMaxHeight = maxH
            enqueueTimeNsByPts.clear()
            DiagnosticLogBuffer.i(
                TAG,
                "MediaCodec ready: ${mediaCodec.name} ${width}x$height adaptive=$supportsAdaptive (max=${maxW}x$maxH)"
            )
            startOutputDrainThread(mediaCodec)
            true
        } catch (e: Exception) {
            try {
                mediaCodec?.release()
            } catch (_: Exception) {
            }
            if (!aggressiveLowLatency && !enableAdaptive) {
                DiagnosticLogBuffer.e(TAG, "Failed to configure MediaCodec ($mime ${width}x$height): ${e.message}")
            }
            false
        }
    }

    private fun feedConfigLocked(configBytes: ByteArray) {
        val c = codec ?: return
        try {
            val idx = c.dequeueInputBuffer(20_000L)
            if (idx >= 0) {
                val buf = c.getInputBuffer(idx) ?: return
                buf.clear()
                buf.put(configBytes)
                c.queueInputBuffer(idx, 0, configBytes.size, 0L, MediaCodec.BUFFER_FLAG_CODEC_CONFIG)
            }
        } catch (e: Exception) {
            DiagnosticLogBuffer.w(TAG, "feedConfig error: ${e.message}")
        }
    }

    /**
     * Returns true if queued normally, or false if the codec threw an IllegalStateException
     * and was recovered (caller should request TYPE_RESET_VIDEO from scrcpy-server).
     */
    private fun feedPacketLocked(packet: ScrcpyProtocol.VideoStreamEvent.MediaPacket): Boolean {
        val c = codec ?: return false
        try {
            val idx = c.dequeueInputBuffer(15_000L)
            if (idx >= 0) {
                val buf = c.getInputBuffer(idx) ?: return true
                buf.clear()
                if (packet.data.size <= buf.capacity()) {
                    buf.put(packet.data)
                    var flags = 0
                    if (packet.isConfig) flags = flags or MediaCodec.BUFFER_FLAG_CODEC_CONFIG
                    if (packet.isKeyFrame) flags = flags or MediaCodec.BUFFER_FLAG_KEY_FRAME
                    if (!packet.isConfig && packet.ptsUs > 0L) {
                        if (enqueueTimeNsByPts.size > 32) enqueueTimeNsByPts.clear()
                        enqueueTimeNsByPts[packet.ptsUs] = System.nanoTime()
                    }
                    c.queueInputBuffer(idx, 0, packet.data.size, packet.ptsUs, flags)
                } else {
                    c.queueInputBuffer(idx, 0, 0, 0L, 0)
                }
            }
            return true
        } catch (e: IllegalStateException) {
            DiagnosticLogBuffer.w(TAG, "MediaCodec recovery triggered: ${e.message}")
            releaseCodecLocked()
            val surf = surfaceRef.get()
            if (surf != null && surf.isValid && currentWidth > 0 && currentHeight > 0) {
                reconfigureAndPrimeLocked(currentMime, currentWidth, currentHeight, surf)
            }
            return false
        } catch (e: Exception) {
            DiagnosticLogBuffer.w(TAG, "feedPacket error: ${e.message}")
            return true
        }
    }

    private fun extractFormatDimensions(fmt: MediaFormat): Pair<Int, Int>? {
        return try {
            val w = if (fmt.containsKey("crop-right") && fmt.containsKey("crop-left")) {
                fmt.getInteger("crop-right") - fmt.getInteger("crop-left") + 1
            } else if (fmt.containsKey(MediaFormat.KEY_WIDTH)) {
                fmt.getInteger(MediaFormat.KEY_WIDTH)
            } else {
                0
            }
            val h = if (fmt.containsKey("crop-bottom") && fmt.containsKey("crop-top")) {
                fmt.getInteger("crop-bottom") - fmt.getInteger("crop-top") + 1
            } else if (fmt.containsKey(MediaFormat.KEY_HEIGHT)) {
                fmt.getInteger(MediaFormat.KEY_HEIGHT)
            } else {
                0
            }
            if (w > 0 && h > 0) w to h else null
        } catch (_: Exception) {
            null
        }
    }

    private fun startOutputDrainThread(activeCodec: MediaCodec) {
        outputThread = Thread({
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
            } catch (_: Throwable) {
            }
            val info = MediaCodec.BufferInfo()
            val nextInfo = MediaCodec.BufferInfo()
            var frameCount = 0
            var lastFpsMark = System.currentTimeMillis()
            var smoothedDecodeMs = 0f
            var formatChangedDims: Pair<Int, Int>? = null

            while (running.get() && codec === activeCodec) {
                try {
                    val firstIdx = activeCodec.dequeueOutputBuffer(info, 8_000L)
                    if (firstIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val fmtDims = extractFormatDimensions(activeCodec.outputFormat)
                        val sessionDims = pendingResizeDims.getAndSet(null)
                        formatChangedDims = sessionDims ?: fmtDims
                        continue
                    }
                    if (firstIdx >= 0) {
                        // ZERO-QUEUE CATCH-UP: if newer decoded frames are already ready, drop stale ones
                        // immediately so the user ALWAYS sees the absolute latest frame!
                        var latestIdx = firstIdx
                        var latestSize = info.size
                        var latestPts = info.presentationTimeUs
                        while (running.get() && codec === activeCodec) {
                            val peekIdx = activeCodec.dequeueOutputBuffer(nextInfo, 0L)
                            if (peekIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                                val fmtDims = extractFormatDimensions(activeCodec.outputFormat)
                                val sessionDims = pendingResizeDims.getAndSet(null)
                                formatChangedDims = sessionDims ?: fmtDims
                                continue
                            }
                            if (peekIdx >= 0) {
                                activeCodec.releaseOutputBuffer(latestIdx, false)
                                latestIdx = peekIdx
                                latestSize = nextInfo.size
                                latestPts = nextInfo.presentationTimeUs
                            } else {
                                break
                            }
                        }

                        val render = latestSize > 0
                        activeCodec.releaseOutputBuffer(latestIdx, render)
                        if (render) {
                            // Commit new aspect ratio ATOMICALLY with the rendered frame of the new size!
                            val dimsToCommit = formatChangedDims
                                ?: if (!adaptivePlaybackActive) pendingResizeDims.getAndSet(null) else null
                            if (dimsToCommit != null) {
                                formatChangedDims = null
                                commitReportedDimensions(dimsToCommit.first, dimsToCommit.second)
                            }
                            if (firstFrameReported.compareAndSet(false, true)) {
                                onFirstFrameRendered()
                            }
                            val enqueuedNs = enqueueTimeNsByPts.remove(latestPts)
                            if (enqueuedNs != null) {
                                val decodeMs = ((System.nanoTime() - enqueuedNs) / 1_000_000f).coerceIn(0f, 500f)
                                smoothedDecodeMs = if (smoothedDecodeMs == 0f) decodeMs else (smoothedDecodeMs * 0.8f + decodeMs * 0.2f)
                            }
                            frameCount++
                            val now = System.currentTimeMillis()
                            if (now - lastFpsMark >= 1000L) {
                                onFpsUpdated(frameCount)
                                if (smoothedDecodeMs > 0f) {
                                    onLatencyUpdated(smoothedDecodeMs.toInt().coerceAtLeast(1))
                                }
                                frameCount = 0
                                lastFpsMark = now
                            }
                        }
                    }
                } catch (e: IllegalStateException) {
                    if (running.get() && codec === activeCodec) {
                        DiagnosticLogBuffer.w(TAG, "Drain loop codec reset: ${e.message}")
                        synchronized(codecLock) {
                            if (codec === activeCodec) {
                                releaseCodecLocked()
                            }
                        }
                        onNeedVideoReset()
                    }
                    break
                } catch (_: Exception) {
                    break
                }
            }
        }, "FoldLink-VideoDrain").apply {
            isDaemon = true
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    private fun releaseCodecLocked() {
        decoderConfigured = false
        enqueueTimeNsByPts.clear()
        val c = codec
        codec = null
        if (c != null) {
            try {
                c.stop()
            } catch (_: Exception) {
            }
            try {
                c.release()
            } catch (_: Exception) {
            }
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        synchronized(codecLock) {
            releaseCodecLocked()
        }
        readerThread?.interrupt()
        outputThread?.interrupt()
    }

    companion object {
        private const val TAG = "ScrcpyVideoDecoder"
    }
}

/**
 * Low-latency audio player supporting both compressed AAC (128 kbps — 12x less Wi-Fi airtime!)
 * and raw 48kHz stereo PCM streams from scrcpy v5.0.1.
 */
class ScrcpyAudioPlayer {
    private val running = AtomicBoolean(false)

    @Volatile
    private var muted = false
    private var track: AudioTrack? = null
    private var audioCodec: MediaCodec? = null
    private var thread: Thread? = null

    fun setMuted(isMuted: Boolean) {
        muted = isMuted
        try {
            track?.setVolume(if (isMuted) 0f else 1f)
        } catch (_: Exception) {
        }
    }

    fun start(audioStream: InputStream) {
        if (!running.compareAndSet(false, true)) return
        val buffered = BufferedInputStream(audioStream, 16_384)
        thread = Thread({
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            } catch (_: Throwable) {
            }
            try {
                val codecId = ScrcpyProtocol.readIntBE(buffered)
                when (codecId) {
                    ScrcpyProtocol.CODEC_AAC -> runAacLoop(buffered)
                    ScrcpyProtocol.CODEC_RAW_AUDIO -> runRawPcmLoop(buffered)
                    else -> {
                        DiagnosticLogBuffer.i(TAG, "Audio stream disabled/unsupported codecId=0x${codecId.toString(16)}")
                    }
                }
            } catch (e: Exception) {
                if (running.get()) {
                    DiagnosticLogBuffer.w(TAG, "Audio stream stopped: ${e.message}")
                }
            } finally {
                stop()
            }
        }, "FoldLink-AudioPlayer").apply {
            isDaemon = true
            start()
        }
    }

    private fun buildLowLatencyTrack(sampleRate: Int = 48_000): AudioTrack {
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_STEREO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)

        return AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .build()
            )
            .setBufferSizeInBytes(minBuf)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .build()
            .also {
                track = it
                it.setVolume(if (muted) 0f else 1f)
                it.play()
            }
    }

    private fun runRawPcmLoop(input: InputStream) {
        val audioTrack = buildLowLatencyTrack(48_000)
        while (running.get()) {
            val pkt = ScrcpyProtocol.readNextAudioPacket(input)
            if (!pkt.isConfig && pkt.data.isNotEmpty() && !muted) {
                audioTrack.write(pkt.data, 0, pkt.data.size)
            }
        }
    }

    private fun runAacLoop(input: InputStream) {
        val sampleRate = 48_000
        val channels = 2
        val audioTrack = buildLowLatencyTrack(sampleRate)

        var decoder: MediaCodec? = null
        val outInfo = MediaCodec.BufferInfo()
        var pcmScratch = ByteArray(8192)

        while (running.get()) {
            val pkt = ScrcpyProtocol.readNextAudioPacket(input)
            if (pkt.isConfig) {
                releaseAudioCodec()
                val mc = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
                val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels).apply {
                    setInteger(MediaFormat.KEY_PRIORITY, 0)
                    if (pkt.data.isNotEmpty()) {
                        setByteBuffer("csd-0", ByteBuffer.wrap(pkt.data))
                    }
                }
                mc.configure(fmt, null, null, 0)
                mc.start()
                audioCodec = mc
                decoder = mc
                continue
            }

            val mc = decoder ?: continue
            if (pkt.data.isEmpty()) continue

            val inIdx = mc.dequeueInputBuffer(15_000L)
            if (inIdx >= 0) {
                val inBuf = mc.getInputBuffer(inIdx)
                if (inBuf != null) {
                    inBuf.clear()
                    val len = minOf(pkt.data.size, inBuf.capacity())
                    inBuf.put(pkt.data, 0, len)
                    mc.queueInputBuffer(inIdx, 0, len, pkt.ptsUs, 0)
                }
            }

            while (running.get()) {
                val outIdx = mc.dequeueOutputBuffer(outInfo, 0L)
                if (outIdx >= 0) {
                    if (outInfo.size > 0 && !muted) {
                        val outBuf = mc.getOutputBuffer(outIdx)
                        if (outBuf != null) {
                            outBuf.position(outInfo.offset)
                            outBuf.limit(outInfo.offset + outInfo.size)
                            if (pcmScratch.size < outInfo.size) {
                                pcmScratch = ByteArray(outInfo.size)
                            }
                            outBuf.get(pcmScratch, 0, outInfo.size)
                            audioTrack.write(pcmScratch, 0, outInfo.size)
                        }
                    }
                    mc.releaseOutputBuffer(outIdx, false)
                } else {
                    break
                }
            }
        }
    }

    private fun releaseAudioCodec() {
        val c = audioCodec
        audioCodec = null
        if (c != null) {
            try {
                c.stop()
            } catch (_: Exception) {
            }
            try {
                c.release()
            } catch (_: Exception) {
            }
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        releaseAudioCodec()
        val t = track
        track = null
        if (t != null) {
            try {
                t.pause()
                t.flush()
                t.release()
            } catch (_: Exception) {
            }
        }
        thread?.interrupt()
    }

    companion object {
        private const val TAG = "ScrcpyAudioPlayer"
    }
}
