package io.github.panictitan.miracast.media

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Process
import android.view.Surface
import io.github.panictitan.miracast.miracast.RtpMpegTsDemuxer
import java.nio.ByteBuffer
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Primary zero-copy hardware H.264 MediaCodec Surface renderer + AudioTrack player.
 *
 * Explicitly prefers hardware low-latency Codec2 decoders (e.g. Qualcomm
 * `c2.qti.avc.decoder.low_latency`) with `KEY_LOW_LATENCY`, `KEY_PRIORITY = 0`,
 * zero-copy `SurfaceView` composition, immediate newest-frame output drain,
 * and automatic recovery via IDR requests.
 */
class NativeSurfaceDecoder(
    private val onLog: (String, String) -> Unit,
    private val onVideoSizeChanged: (Int, Int) -> Unit = { _, _ -> },
    private val onFpsUpdated: (Int) -> Unit = {},
    private val onCodecSelected: (String) -> Unit = {},
    private val onNeedIdr: () -> Unit = {}
) {
    private val running = AtomicBoolean(false)
    @Volatile
    private var codec: MediaCodec? = null
    @Volatile
    private var surface: Surface? = null
    @Volatile
    private var waitingForKeyframe = true

    @Volatile
    private var videoMimeType: String = MediaFormat.MIMETYPE_VIDEO_AVC
    @Volatile
    private var preferredDecoder: String = "auto" // "auto" | "hw_qcom" | "sw_c2" | "sw_omx" | exact codec name
    @Volatile
    private var framePacingMode: String = "smooth_video" // Restored to original non-dropping rendering
    @Volatile
    private var audioLatencyMode: String = "ultra_low" // "ultra_low" | "safe"

    private val frameQueue = ArrayBlockingQueue<Frame>(FRAME_QUEUE_CAPACITY)
    private var workerThread: Thread? = null
    private val pendingFlush = AtomicBoolean(false)

    @Volatile
    private var waitingForKeyframeSinceMs = 0L
    @Volatile
    private var lastCodecWaitLogMs = 0L

    @Volatile
    private var cachedVps: ByteArray? = null
    @Volatile
    private var cachedSps: ByteArray? = null
    @Volatile
    private var cachedPps: ByteArray? = null
    @Volatile
    private var lastReportedWidth = 0
    @Volatile
    private var lastReportedHeight = 0
    @Volatile
    private var lastIdrRequestMs = 0L

    @Volatile
    private var audioEnabled: Boolean = false

    private val audioLock = Any()
    private val audioQueue = ArrayBlockingQueue<AudioTask>(AUDIO_QUEUE_CAPACITY)
    private var audioThread: Thread? = null
    private var audioTrack: AudioTrack? = null
    private var trackSampleRate = 0
    private var trackChannels = 0
    private var trackLatencyMode = ""
    private var audioTrackStarted = false
    private var prefillBytesQueued = 0

    private var aacCodec: MediaCodec? = null
    private var aacConfigKey: String = ""
    private val aacBufInfo = MediaCodec.BufferInfo()
    private var aacOutSampleRate = 48000
    private var aacOutChannels = 2

    private data class Frame(
        val data: ByteArray,
        val ptsUs: Long,
        val isKey: Boolean,
        val isConfigOnly: Boolean
    )

    private sealed class AudioTask {
        class Pcm(val data: ByteArray, val sampleRate: Int, val channels: Int) : AudioTask()
        class Aac(val adtsData: ByteArray, val sampleRate: Int, val channels: Int, val ptsUs: Long) : AudioTask()
    }

    fun isRunning(): Boolean = running.get()

    fun setPreferredDecoder(pref: String) {
        val clean = pref.trim().ifEmpty { "auto" }
        if (!preferredDecoder.equals(clean, ignoreCase = true)) {
            preferredDecoder = clean
            onLog("INFO", "Preferred video decoder set to: $clean")
            val curSurface = surface
            if (running.get() && curSurface != null && curSurface.isValid) {
                val w = if (lastReportedWidth > 16) lastReportedWidth else 1920
                val h = if (lastReportedHeight > 16) lastReportedHeight else 1200
                start(curSurface, w, h)
                requestIdrThrottled()
            }
        }
    }

    fun setFramePacingMode(mode: String) {
        val norm = when (mode.lowercase(Locale.US)) {
            "balanced", "turbo_game", "smooth_video" -> mode.lowercase(Locale.US)
            else -> "smooth_video"
        }
        framePacingMode = norm
    }

    fun setAudioLatencyMode(mode: String) {
        val norm = if (mode.equals("safe", ignoreCase = true)) "safe" else "ultra_low"
        if (audioLatencyMode != norm) {
            audioLatencyMode = norm
            audioQueue.clear()
            synchronized(audioLock) {
                audioTrackStarted = false
                prefillBytesQueued = 0
                runCatching { audioTrack?.pause() }
                runCatching { audioTrack?.flush() }
                runCatching { audioTrack?.stop() }
                runCatching { audioTrack?.release() }
                audioTrack = null
                trackSampleRate = 0
                trackChannels = 0
                trackLatencyMode = ""
            }
            onLog("INFO", "Audio latency mode set to: $norm")
        }
    }

    fun setVideoMimeType(mime: String) {
        val target = if (mime.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true) ||
            mime.equals("hevc", ignoreCase = true)
        ) {
            MediaFormat.MIMETYPE_VIDEO_HEVC
        } else {
            MediaFormat.MIMETYPE_VIDEO_AVC
        }
        if (videoMimeType != target) {
            videoMimeType = target
            onLog("INFO", "Switching hardware video decoder MIME to $target")
            val curSurface = surface
            if (running.get() && curSurface != null && curSurface.isValid) {
                val w = if (lastReportedWidth > 16) lastReportedWidth else 1920
                val h = if (lastReportedHeight > 16) lastReportedHeight else 1200
                start(curSurface, w, h)
                requestIdrThrottled()
            }
        }
    }

    fun setAudioEnabled(enabled: Boolean) {
        audioEnabled = enabled
        if (!enabled) {
            audioQueue.clear()
            synchronized(audioLock) {
                audioTrackStarted = false
                prefillBytesQueued = 0
                runCatching { audioTrack?.setVolume(0f) }
                runCatching { audioTrack?.pause() }
                runCatching { audioTrack?.flush() }
            }
        } else {
            synchronized(audioLock) {
                val track = audioTrack
                if (track == null || track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                    audioTrackStarted = false
                    prefillBytesQueued = 0
                    runCatching {
                        track?.let {
                            it.setVolume(1f)
                            it.flush()
                        }
                    }
                } else {
                    audioTrackStarted = true
                    runCatching { track.setVolume(1f) }
                }
            }
        }
    }

    /**
     * Resets session decoder state between Miracast connections so stale SPS/PPS,
     * dimensions, or queued frames never bleed into a new session.
     */
    fun resetSession() {
        frameQueue.clear()
        audioQueue.clear()
        waitingForKeyframe = true
        waitingForKeyframeSinceMs = System.currentTimeMillis()
        lastIdrRequestMs = 0L
        lastReportedWidth = 0
        lastReportedHeight = 0
        cachedVps = null
        cachedSps = null
        cachedPps = null
        pendingFlush.set(true)
        synchronized(audioLock) {
            audioTrackStarted = false
            prefillBytesQueued = 0
            runCatching { audioTrack?.pause() }
            runCatching { audioTrack?.flush() }
        }
        onFpsUpdated(0)
    }

    fun start(outputSurface: Surface, width: Int = 1920, height: Int = 1200) {
        if (!outputSurface.isValid) {
            onLog("WARN", "NativeSurfaceDecoder.start skipped: Surface is not valid")
            return
        }
        if (running.get() && workerThread?.isAlive == true && surface === outputSurface) {
            onLog("DEBUG", "NativeSurfaceDecoder.start skipped: hardware decoder already active on same Surface")
            return
        }
        stop()
        surface = outputSurface
        running.set(true)
        pendingFlush.set(false)
        waitingForKeyframe = true
        waitingForKeyframeSinceMs = System.currentTimeMillis()
        lastIdrRequestMs = 0L
        lastReportedWidth = 0
        lastReportedHeight = 0
        cachedVps = null
        cachedSps = null
        cachedPps = null
        frameQueue.clear()
        audioQueue.clear()

        val initW = width.coerceIn(320, 4096)
        val initH = height.coerceIn(240, 2400)
        val targetMime = videoMimeType

        startAudioWorker()

        workerThread = thread(name = "NativeMediaCodec", isDaemon = true) {
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY) }
            var attempt = 0
            var useSafeFormat = false
            while (running.get() && outputSurface.isValid && attempt <= 2) {
                var crashedUnexpectedly = false
                try {
                    val (dec, chosenName) = createAndConfigureDecoder(
                        outputSurface = outputSurface,
                        width = initW,
                        height = initH,
                        mimeType = targetMime,
                        forceSafeFormat = useSafeFormat
                    )
                    dec.start()
                    codec = dec
                    onCodecSelected(chosenName)
                    onLog("INFO", "Native hardware decoder started: $chosenName ($targetMime ${initW}x$initH, safeFormat=$useSafeFormat)")

                    val info = MediaCodec.BufferInfo()
                    var fpsCount = 0
                    var fpsWindowStartNs = System.nanoTime()

                    while (running.get()) {
                        if (pendingFlush.compareAndSet(true, false)) {
                            runCatching { dec.flush() }
                        }

                        // Drain any already-decoded frames before waiting so static screens never stall
                        val drainedBefore = drainOutputs(dec, info)
                        if (drainedBefore > 0) {
                            fpsCount += drainedBefore
                        }

                        val pollTimeoutMs = if (framePacingMode == "turbo_game") 1L else 2L
                        val item = frameQueue.poll(pollTimeoutMs, TimeUnit.MILLISECONDS)
                        if (!running.get()) break
                        if (pendingFlush.compareAndSet(true, false)) {
                            runCatching { dec.flush() }
                            continue
                        }

                        if (item != null) {
                            var inIdx = dec.dequeueInputBuffer(3_000)
                            var waitCycles = 0
                            while (inIdx < 0 && running.get() && waitCycles < 120 && !pendingFlush.get()) {
                                val d = drainOutputs(dec, info)
                                if (d > 0) fpsCount += d
                                inIdx = dec.dequeueInputBuffer(3_000)
                                waitCycles++
                            }
                            if (pendingFlush.compareAndSet(true, false)) {
                                runCatching { dec.flush() }
                                continue
                            }
                            if (inIdx >= 0) {
                                val inBuf: ByteBuffer? = dec.getInputBuffer(inIdx)
                                val payload = item.data
                                val copyLen = if (inBuf != null) minOf(payload.size, inBuf.capacity()) else 0
                                if (inBuf != null && copyLen > 0) {
                                    inBuf.clear()
                                    inBuf.put(payload, 0, copyLen)
                                }
                                val flags = when {
                                    item.isConfigOnly -> MediaCodec.BUFFER_FLAG_CODEC_CONFIG
                                    item.isKey -> MediaCodec.BUFFER_FLAG_KEY_FRAME
                                    else -> 0
                                }
                                dec.queueInputBuffer(inIdx, 0, copyLen, item.ptsUs, flags)
                            } else if (running.get()) {
                                val now = System.currentTimeMillis()
                                if (now - lastCodecWaitLogMs > 2500L) {
                                    lastCodecWaitLogMs = now
                                    onLog("WARN", "MediaCodec input buffer busy; requesting IDR refresh")
                                }
                                requestIdrThrottled()
                            }
                        }

                        val drainedAfter = drainOutputs(dec, info)
                        if (drainedAfter > 0) {
                            fpsCount += drainedAfter
                        }

                        val nowNs = System.nanoTime()
                        if (nowNs - fpsWindowStartNs >= 1_000_000_000L) {
                            onFpsUpdated(fpsCount)
                            fpsCount = 0
                            fpsWindowStartNs = nowNs
                        }
                    }
                } catch (_: InterruptedException) {
                    break
                } catch (t: Throwable) {
                    if (running.get()) {
                        crashedUnexpectedly = true
                        onLog("ERROR", "Native MediaCodec error: ${t.message}")
                        requestIdrThrottled()
                    }
                } finally {
                    val toRelease = codec
                    codec = null
                    runCatching { toRelease?.stop() }
                    runCatching { toRelease?.release() }
                    onFpsUpdated(0)
                }

                if (!crashedUnexpectedly || !running.get() || !outputSurface.isValid) {
                    break
                }
                attempt++
                if (attempt <= 2) {
                    useSafeFormat = true
                    waitingForKeyframe = true
                    waitingForKeyframeSinceMs = System.currentTimeMillis()
                    requestIdrThrottled()
                    onLog("WARN", "Recovering MediaCodec after runtime error (attempt $attempt, safeFormat=true)...")
                    try {
                        Thread.sleep(80L)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }
        }
    }

    /**
     * Drains ready decoded output buffers:
     * - When `framePacingMode == "turbo_game"`: if multiple decoded frames have already accumulated
     *   in the MediaCodec output queue, skip older queued output frames (`releaseOutputBuffer(idx, false)`)
     *   and display only the latest frame to cut end-to-end display lag.
     * - Otherwise (`"smooth_video"` / `"balanced"`): renders every decoded frame in sequence.
     */
    private fun drainOutputs(dec: MediaCodec, info: MediaCodec.BufferInfo): Int {
        var renderedCount = 0
        if (framePacingMode == "turbo_game") {
            var pendingRenderIdx = -1
            while (running.get()) {
                val outIdx = dec.dequeueOutputBuffer(info, 0)
                if (outIdx >= 0) {
                    if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0 || info.size == 0) {
                        dec.releaseOutputBuffer(outIdx, false)
                        continue
                    }
                    if (pendingRenderIdx >= 0) {
                        dec.releaseOutputBuffer(pendingRenderIdx, false)
                    }
                    pendingRenderIdx = outIdx
                } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    reportOutputFormatDimensions(dec.outputFormat)
                } else {
                    break
                }
            }
            if (pendingRenderIdx >= 0) {
                dec.releaseOutputBuffer(pendingRenderIdx, true)
                renderedCount++
            }
            return renderedCount
        }
        while (running.get()) {
            val outIdx = dec.dequeueOutputBuffer(info, 0)
            if (outIdx >= 0) {
                if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0 || info.size == 0) {
                    dec.releaseOutputBuffer(outIdx, false)
                    continue
                }
                dec.releaseOutputBuffer(outIdx, true)
                renderedCount++
            } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                reportOutputFormatDimensions(dec.outputFormat)
            } else {
                break
            }
        }
        return renderedCount
    }

    private fun reportOutputFormatDimensions(fmt: MediaFormat) {
        val rawW = if (fmt.containsKey(MediaFormat.KEY_WIDTH)) fmt.getInteger(MediaFormat.KEY_WIDTH) else 0
        val rawH = if (fmt.containsKey(MediaFormat.KEY_HEIGHT)) fmt.getInteger(MediaFormat.KEY_HEIGHT) else 0
        val hasCrop = fmt.containsKey("crop-left") && fmt.containsKey("crop-right") &&
            fmt.containsKey("crop-top") && fmt.containsKey("crop-bottom")
        val w = if (hasCrop) {
            fmt.getInteger("crop-right") - fmt.getInteger("crop-left") + 1
        } else {
            rawW
        }
        val h = if (hasCrop) {
            fmt.getInteger("crop-bottom") - fmt.getInteger("crop-top") + 1
        } else {
            rawH
        }
        if (w > 16 && h > 16 && (w != lastReportedWidth || h != lastReportedHeight)) {
            lastReportedWidth = w
            lastReportedHeight = h
            onVideoSizeChanged(w, h)
        }
    }

    private fun createAndConfigureDecoder(
        outputSurface: Surface,
        width: Int,
        height: Int,
        mimeType: String,
        forceSafeFormat: Boolean = false
    ): Pair<MediaCodec, String> {
        val candidates = selectBestVideoDecoderCandidates(mimeType)
        val fullFmt = buildVideoFormat(mimeType, width, height, includeOperatingRateAndVendor = true)
        val safeFmt = buildVideoFormat(mimeType, width, height, includeOperatingRateAndVendor = false)

        for (candidateName in candidates) {
            if (!forceSafeFormat) {
                val attemptFull = runCatching {
                    val c = MediaCodec.createByCodecName(candidateName)
                    try {
                        c.configure(fullFmt, outputSurface, null, 0)
                        c to candidateName
                    } catch (t: Throwable) {
                        runCatching { c.release() }
                        throw t
                    }
                }
                if (attemptFull.isSuccess) return attemptFull.getOrThrow()
            }

            val attemptSafe = runCatching {
                val c = MediaCodec.createByCodecName(candidateName)
                try {
                    c.configure(safeFmt, outputSurface, null, 0)
                    c to candidateName
                } catch (t: Throwable) {
                    runCatching { c.release() }
                    throw t
                }
            }
            if (attemptSafe.isSuccess) return attemptSafe.getOrThrow()
        }

        val fallback = MediaCodec.createDecoderByType(mimeType)
        val fallbackName = runCatching { fallback.name }.getOrDefault(mimeType)
        val configuredWithSafe = runCatching {
            fallback.configure(safeFmt, outputSurface, null, 0)
        }
        if (configuredWithSafe.isFailure) {
            val minimalFmt = MediaFormat.createVideoFormat(mimeType, width, height)
            fallback.configure(minimalFmt, outputSurface, null, 0)
        }
        return fallback to fallbackName
    }

    private fun buildVideoFormat(
        mimeType: String,
        width: Int,
        height: Int,
        includeOperatingRateAndVendor: Boolean
    ): MediaFormat {
        return MediaFormat.createVideoFormat(mimeType, width, height).apply {
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 4 * 1024 * 1024)
            setInteger(MediaFormat.KEY_MAX_WIDTH, maxOf(width, 3840))
            setInteger(MediaFormat.KEY_MAX_HEIGHT, maxOf(height, 2400))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            }
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            if (includeOperatingRateAndVendor) {
                setInteger("vendor.qti-ext-dec-low-latency.enable", 1)
                setInteger("vendor.rtc-ext-dec-low-latency.enable", 1)
                setInteger("vendor.sec-dec-output-control.enable", 1)
            }
        }
    }

    private fun selectBestVideoDecoderCandidates(mimeType: String): List<String> {
        val infos = runCatching {
            MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos
        }.getOrNull() ?: runCatching {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
        }.getOrNull() ?: return emptyList()

        val pref = preferredDecoder.trim().lowercase(Locale.US)
        val scored = ArrayList<Pair<Int, String>>()

        for (info in infos) {
            if (info.isEncoder) continue
            val supportsType = info.supportedTypes.any {
                it.equals(mimeType, ignoreCase = true)
            }
            if (!supportsType) continue

            val name = info.name ?: continue
            val lower = name.lowercase(Locale.US)
            if (lower.endsWith(".secure")) continue
            val isHw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                info.isHardwareAccelerated && !info.isSoftwareOnly
            } else {
                !lower.startsWith("omx.google.") && !lower.startsWith("c2.android.")
            }

            var score = if (isHw) 1000 else -1000
            if (lower.contains(".low_latency") || lower.contains("lowlatency")) score += 500
            if (lower.startsWith("c2.")) score += 350
            if (lower.contains("qti.") || lower.contains("qcom.") || lower.contains("exynos.") || lower.contains("sec.")) score += 150
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val caps = runCatching { info.getCapabilitiesForType(mimeType) }.getOrNull()
                if (caps?.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency) == true) {
                    score += 400
                }
            }

            when {
                pref == "sw_c2" && lower.startsWith("c2.android.") -> score += 5000
                pref == "sw_omx" && lower.startsWith("omx.google.") -> score += 5000
                pref == "hw_qcom" && isHw -> score += 3000
                pref != "auto" && pref != "hw_qcom" && pref != "sw_c2" && pref != "sw_omx" && lower == pref -> score += 6000
            }

            scored.add(score to name)
        }
        if (scored.isEmpty()) return emptyList()
        scored.sortByDescending { it.first }
        val tag = if (mimeType == MediaFormat.MIMETYPE_VIDEO_HEVC) "HEVC" else "AVC"
        onLog("INFO", "$tag decoders ranked (pref=$pref): ${scored.take(5).joinToString { "${it.second}(${it.first})" }}")
        return scored.map { it.second }
    }

    fun submitVideo(data: ByteArray, ptsUs: Long, isKeyHint: Boolean) {
        if (!running.get() || data.isEmpty()) return

        val isHevc = (videoMimeType == MediaFormat.MIMETYPE_VIDEO_HEVC)
        val au = inspectAnnexBNals(data, isHevc)
        au.vpsAnnexB?.let { cachedVps = it }
        au.spsAnnexB?.let { cachedSps = it }
        au.ppsAnnexB?.let { cachedPps = it }

        // Always allow standalone SPS/PPS codec-config units through so MediaCodec initializes immediately
        if (au.isConfigOnly) {
            frameQueue.offer(Frame(data, ptsUs, isKey = false, isConfigOnly = true))
            return
        }

        if (!au.hasVcl) return

        var forceInlineCsd = false
        if (waitingForKeyframe) {
            val waitedMs = System.currentTimeMillis() - waitingForKeyframeSinceMs
            val haveCsd = cachedSps != null && cachedPps != null && (!isHevc || cachedVps != null)
            val allowOpenGopFallback = haveCsd && waitedMs >= 1500L
            if (!au.hasIdr && !allowOpenGopFallback) {
                requestIdrThrottled()
                return
            }
            if (!au.hasIdr) {
                forceInlineCsd = true
                requestIdrThrottled()
            }
            waitingForKeyframe = false
            waitingForKeyframeSinceMs = 0L
        }

        val needCsd = (au.hasIdr || forceInlineCsd) && (!au.hasSps || !au.hasPps || (isHevc && !au.hasVps))
        val payload = if (needCsd) {
            val vps = if (isHevc && !au.hasVps) cachedVps else null
            val sps = if (!au.hasSps) cachedSps else null
            val pps = if (!au.hasPps) cachedPps else null
            val extra = (vps?.size ?: 0) + (sps?.size ?: 0) + (pps?.size ?: 0)
            if (extra > 0) {
                ByteArray(extra + data.size).also { out ->
                    var pos = 0
                    if (vps != null) {
                        System.arraycopy(vps, 0, out, pos, vps.size)
                        pos += vps.size
                    }
                    if (sps != null) {
                        System.arraycopy(sps, 0, out, pos, sps.size)
                        pos += sps.size
                    }
                    if (pps != null) {
                        System.arraycopy(pps, 0, out, pos, pps.size)
                        pos += pps.size
                    }
                    System.arraycopy(data, 0, out, pos, data.size)
                }
            } else {
                data
            }
        } else {
            data
        }

        val frame = Frame(payload, ptsUs, au.hasIdr, isConfigOnly = false)
        if (!frameQueue.offer(frame)) {
            if (au.hasIdr) {
                frameQueue.clear()
                frameQueue.offer(frame)
            } else {
                // Never drop a single P-frame and keep decoding dependent P-frames (which causes reference-chain smearing).
                // Instead, clear the queue and gate until the next IDR keyframe arrives.
                frameQueue.clear()
                waitingForKeyframe = true
                waitingForKeyframeSinceMs = System.currentTimeMillis()
                requestIdrThrottled()
            }
        }
    }

    private fun requestIdrThrottled() {
        val now = System.currentTimeMillis()
        if (now - lastIdrRequestMs >= 400L) {
            lastIdrRequestMs = now
            onNeedIdr()
        }
    }

    fun submitPcmAudio(pcmLe: ByteArray, sampleRate: Int, channels: Int) {
        if (!running.get() || !audioEnabled || pcmLe.isEmpty()) return
        offerAudioTask(AudioTask.Pcm(pcmLe, sampleRate, channels))
    }

    fun submitAacAudio(adtsBytes: ByteArray, sampleRate: Int, channels: Int, ptsUs: Long) {
        if (!running.get() || !audioEnabled || adtsBytes.isEmpty()) return
        offerAudioTask(AudioTask.Aac(adtsBytes, sampleRate, channels, ptsUs))
    }

    private fun offerAudioTask(task: AudioTask) {
        val maxBacklog = if (audioLatencyMode == "ultra_low") MAX_AUDIO_BACKLOG_ULTRA_LOW else MAX_AUDIO_BACKLOG_SAFE
        while (audioQueue.size >= maxBacklog) {
            audioQueue.poll()
        }
        if (!audioQueue.offer(task)) {
            audioQueue.poll()
            audioQueue.offer(task)
        }
    }

    private fun startAudioWorker() {
        audioThread = thread(name = "NativeAudioOut", isDaemon = true) {
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
            try {
                while (running.get()) {
                    val task = audioQueue.poll(8, TimeUnit.MILLISECONDS) ?: continue
                    if (!running.get() || !audioEnabled) continue
                    when (task) {
                        is AudioTask.Pcm -> writePcmToTrack(task.data, task.sampleRate, task.channels)
                        is AudioTask.Aac -> decodeAndPlayAac(task.adtsData, task.sampleRate, task.channels, task.ptsUs)
                    }
                }
            } catch (_: InterruptedException) {
                // Normal shutdown
            } catch (t: Throwable) {
                if (running.get()) {
                    onLog("WARN", "Native audio worker error: ${t.message}")
                }
            } finally {
                releaseAudioResources()
            }
        }
    }

    private fun writePcmToTrack(pcmLe: ByteArray, sampleRate: Int, channels: Int) {
        if (!running.get() || !audioEnabled || pcmLe.isEmpty()) return
        val track = ensureAudioTrack(sampleRate, channels) ?: return
        var writtenTotal = 0
        runCatching {
            var off = 0
            while (off < pcmLe.size && running.get() && audioEnabled) {
                val written = track.write(pcmLe, off, pcmLe.size - off, AudioTrack.WRITE_BLOCKING)
                if (written <= 0) break
                off += written
                writtenTotal += written
            }
        }
        if (writtenTotal > 0 && running.get() && audioEnabled) {
            synchronized(audioLock) {
                if (!audioTrackStarted && audioEnabled && track === audioTrack) {
                    prefillBytesQueued += writtenTotal
                    val rate = trackSampleRate.coerceIn(8000, 96000)
                    val ch = trackChannels.coerceIn(1, 2)
                    val prefillMs = if (audioLatencyMode == "ultra_low") AUDIO_PREFILL_ULTRA_LOW_MS else AUDIO_PREFILL_SAFE_MS
                    val minPrefillBytes = if (audioLatencyMode == "ultra_low") 1920 else 3840
                    val prefillTarget = ((rate * ch * 2 * prefillMs) / 1000).coerceAtLeast(minPrefillBytes)
                    if (prefillBytesQueued >= prefillTarget) {
                        runCatching {
                            track.setVolume(1f)
                            track.play()
                            audioTrackStarted = true
                        }
                    }
                }
            }
        }
    }

    private fun decodeAndPlayAac(adtsBytes: ByteArray, hintRate: Int, hintCh: Int, ptsUs: Long) {
        if (!running.get() || !audioEnabled || adtsBytes.isEmpty()) return

        var pos = 0
        var decodedAnyAdts = false
        while (pos + 7 <= adtsBytes.size && running.get() && audioEnabled) {
            val b0 = adtsBytes[pos].toInt() and 0xFF
            val b1 = adtsBytes[pos + 1].toInt() and 0xFF
            if (b0 != 0xFF || (b1 and 0xF0) != 0xF0) {
                pos++
                continue
            }
            val protectionAbsent = b1 and 0x01
            val hdrLen = if (protectionAbsent == 0) 9 else 7
            val frameLen = ((adtsBytes[pos + 3].toInt() and 0x03) shl 11) or
                ((adtsBytes[pos + 4].toInt() and 0xFF) shl 3) or
                ((adtsBytes[pos + 5].toInt() ushr 5) and 0x07)
            if (frameLen <= hdrLen || pos + frameLen > adtsBytes.size) {
                break
            }
            val profileBits = (adtsBytes[pos + 2].toInt() ushr 6) and 0x03
            val aot = (profileBits + 1).coerceIn(1, 31)
            val freqIdx = (adtsBytes[pos + 2].toInt() ushr 2) and 0x0F
            val chCfg = ((adtsBytes[pos + 2].toInt() and 0x01) shl 2) or ((adtsBytes[pos + 3].toInt() ushr 6) and 0x03)
            val sr = ADTS_SAMPLE_RATES.getOrElse(freqIdx) { hintRate.coerceIn(8000, 96000) }
            val ch = if (chCfg == 1) 1 else if (chCfg >= 2) 2 else hintCh.coerceIn(1, 2)
            val asc = ((aot and 0x1F) shl 11) or
                ((freqIdx and 0x0F) shl 7) or
                ((chCfg.coerceAtLeast(1) and 0x0F) shl 3)

            decodeRawAacFrame(
                src = adtsBytes,
                off = pos + hdrLen,
                len = frameLen - hdrLen,
                sampleRate = sr,
                channels = ch,
                asc = asc,
                ptsUs = ptsUs
            )
            decodedAnyAdts = true
            pos += frameLen
        }

        if (!decodedAnyAdts && adtsBytes.isNotEmpty() && running.get() && audioEnabled) {
            val sr = hintRate.coerceIn(8000, 96000)
            val ch = hintCh.coerceIn(1, 2)
            val freqIdx = ADTS_SAMPLE_RATES.indexOf(sr).let { if (it >= 0) it else 3 }
            val asc = (2 shl 11) or ((freqIdx and 0x0F) shl 7) or (ch shl 3)
            decodeRawAacFrame(adtsBytes, 0, adtsBytes.size, sr, ch, asc, ptsUs)
        }
    }

    private fun decodeRawAacFrame(
        src: ByteArray,
        off: Int,
        len: Int,
        sampleRate: Int,
        channels: Int,
        asc: Int,
        ptsUs: Long
    ) {
        if (len <= 0 || !running.get() || !audioEnabled) return
        val dec = ensureAacCodec(sampleRate, channels, asc) ?: return
        try {
            val inIdx = dec.dequeueInputBuffer(4_000)
            if (inIdx >= 0) {
                val inBuf = dec.getInputBuffer(inIdx)
                val copyLen = if (inBuf != null) minOf(len, inBuf.capacity()) else 0
                if (inBuf != null && copyLen > 0) {
                    inBuf.clear()
                    inBuf.put(src, off, copyLen)
                }
                dec.queueInputBuffer(inIdx, 0, copyLen, ptsUs, 0)
            }

            while (running.get() && audioEnabled) {
                val outIdx = dec.dequeueOutputBuffer(aacBufInfo, 0)
                if (outIdx >= 0) {
                    val outSize = aacBufInfo.size
                    if (outSize > 0) {
                        val outBuf = dec.getOutputBuffer(outIdx)
                        if (outBuf != null) {
                            val pcmChunk = ByteArray(outSize)
                            outBuf.position(aacBufInfo.offset)
                            outBuf.limit(aacBufInfo.offset + outSize)
                            outBuf.get(pcmChunk)
                            dec.releaseOutputBuffer(outIdx, false)
                            writePcmToTrack(pcmChunk, aacOutSampleRate, aacOutChannels)
                            continue
                        }
                    }
                    dec.releaseOutputBuffer(outIdx, false)
                } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val fmt = dec.outputFormat
                    if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                        aacOutSampleRate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceIn(8000, 96000)
                    }
                    if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                        aacOutChannels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 2)
                    }
                } else {
                    break
                }
            }
        } catch (t: Throwable) {
            onLog("WARN", "AAC decoder error (${t.message}) -> resetting")
            resetAacCodec()
        }
    }

    private fun ensureAacCodec(sampleRate: Int, channels: Int, asc: Int): MediaCodec? {
        val key = "$sampleRate:$channels:$asc"
        if (aacCodec != null && aacConfigKey == key) return aacCodec
        resetAacCodec()
        return runCatching {
            val dec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels).apply {
                val csd0 = byteArrayOf(((asc ushr 8) and 0xFF).toByte(), (asc and 0xFF).toByte())
                setByteBuffer("csd-0", ByteBuffer.wrap(csd0))
                setInteger(MediaFormat.KEY_PRIORITY, 0)
            }
            dec.configure(fmt, null, null, 0)
            dec.start()
            aacCodec = dec
            aacConfigKey = key
            aacOutSampleRate = sampleRate
            aacOutChannels = channels
            dec
        }.onFailure { err ->
            onLog("WARN", "AAC MediaCodec init failed (${sampleRate}Hz ${channels}ch): ${err.message}")
        }.getOrNull()
    }

    private fun resetAacCodec() {
        val prev = aacCodec
        aacCodec = null
        aacConfigKey = ""
        runCatching { prev?.stop() }
        runCatching { prev?.release() }
    }

    private fun ensureAudioTrack(sampleRate: Int, channels: Int): AudioTrack? {
        val rate = sampleRate.coerceIn(8000, 96000)
        val ch = channels.coerceIn(1, 2)
        val mode = audioLatencyMode
        synchronized(audioLock) {
            val existing = audioTrack
            if (existing != null && trackSampleRate == rate && trackChannels == ch && trackLatencyMode == mode) {
                return existing
            }
            audioTrackStarted = false
            prefillBytesQueued = 0
            runCatching { existing?.pause() }
            runCatching { existing?.flush() }
            runCatching { existing?.stop() }
            runCatching { existing?.release() }
            audioTrack = null

            val chMask = if (ch == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
            val rawMin = AudioTrack.getMinBufferSize(rate, chMask, AudioFormat.ENCODING_PCM_16BIT)
            val minBuf = if (rawMin > 0) rawMin else 3840
            val ultraLow = (mode == "ultra_low")
            // Ultra-Low mode: tight ~24-40ms buffer + PERFORMANCE_MODE_LOW_LATENCY so audio tracks video tightly;
            // Safe mode: ~125ms buffer to absorb heavy Wi-Fi jitter.
            val targetBuf = if (ultraLow) {
                (minBuf * 2).coerceIn(3840, 9600)
            } else {
                (minBuf * 4).coerceAtLeast(24576)
            }

            return runCatching {
                val attrBuilder = AudioAttributes.Builder()
                    .setUsage(if (ultraLow) AudioAttributes.USAGE_GAME else AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                if (ultraLow && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    attrBuilder.setFlags(AudioAttributes.FLAG_LOW_LATENCY)
                }
                val builder = AudioTrack.Builder()
                    .setAudioAttributes(attrBuilder.build())
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(rate)
                            .setChannelMask(chMask)
                            .build()
                    )
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setBufferSizeInBytes(targetBuf)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    builder.setPerformanceMode(
                        if (ultraLow) AudioTrack.PERFORMANCE_MODE_LOW_LATENCY
                        else AudioTrack.PERFORMANCE_MODE_NONE
                    )
                }
                builder.build().apply {
                    setVolume(if (audioEnabled) 1f else 0f)
                }
            }.getOrNull()?.also {
                audioTrack = it
                trackSampleRate = rate
                trackChannels = ch
                trackLatencyMode = mode
            }
        }
    }

    private fun releaseAudioResources() {
        resetAacCodec()
        synchronized(audioLock) {
            audioTrackStarted = false
            prefillBytesQueued = 0
            runCatching { audioTrack?.pause() }
            runCatching { audioTrack?.flush() }
            runCatching { audioTrack?.stop() }
            runCatching { audioTrack?.release() }
            audioTrack = null
            trackSampleRate = 0
            trackChannels = 0
            trackLatencyMode = ""
        }
    }

    fun stop() {
        running.set(false)
        val prevVideo = workerThread
        workerThread = null
        prevVideo?.interrupt()
        val prevAudio = audioThread
        audioThread = null
        prevAudio?.interrupt()

        if (prevVideo != null && Thread.currentThread() !== prevVideo) {
            runCatching { prevVideo.join(400L) }
        }
        if (prevAudio != null && Thread.currentThread() !== prevAudio) {
            runCatching { prevAudio.join(400L) }
        }
        frameQueue.clear()
        audioQueue.clear()
        releaseAudioResources()
    }

    companion object {
        private const val FRAME_QUEUE_CAPACITY = 96
        private const val AUDIO_QUEUE_CAPACITY = 48
        private const val MAX_AUDIO_BACKLOG_ULTRA_LOW = 4
        private const val MAX_AUDIO_BACKLOG_SAFE = 20
        private const val AUDIO_PREFILL_ULTRA_LOW_MS = 12
        private const val AUDIO_PREFILL_SAFE_MS = 35
        private val ADTS_SAMPLE_RATES = intArrayOf(
            96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350
        )

        internal data class VideoAuInspection(
            val hasVps: Boolean = false,
            val hasSps: Boolean,
            val hasPps: Boolean,
            val hasIdr: Boolean,
            val hasVcl: Boolean,
            val isConfigOnly: Boolean,
            val vpsAnnexB: ByteArray? = null,
            val spsAnnexB: ByteArray?,
            val ppsAnnexB: ByteArray?
        )

        /**
         * Classifies H.264 or HEVC Annex-B NAL units in an Access Unit.
         * Never classifies an AU containing any VCL slice as CODEC_CONFIG,
         * even when Windows prepends inline (VPS+)SPS+PPS to non-IDR P-frames.
         */
        internal fun inspectAnnexBNals(data: ByteArray, isHevc: Boolean = false): VideoAuInspection {
            var hasVps = false
            var hasSps = false
            var hasPps = false
            var hasIdr = false
            var hasVcl = false
            var vpsAnnexB: ByteArray? = null
            var spsAnnexB: ByteArray? = null
            var ppsAnnexB: ByteArray? = null

            RtpMpegTsDemuxer.forEachAnnexBNal(data) { nalStart, nalLen ->
                if (nalLen <= 0) return@forEachAnnexBNal
                if (isHevc) {
                    when (val nalType = (data[nalStart].toInt() ushr 1) and 0x3F) {
                        in 16..21 -> {
                            hasVcl = true
                            hasIdr = true
                        }
                        in 0..15, in 22..31 -> {
                            hasVcl = true
                        }
                        32 -> {
                            hasVps = true
                            vpsAnnexB = ByteArray(4 + nalLen).apply {
                                this[0] = 0; this[1] = 0; this[2] = 0; this[3] = 1
                                System.arraycopy(data, nalStart, this, 4, nalLen)
                            }
                        }
                        33 -> {
                            hasSps = true
                            spsAnnexB = ByteArray(4 + nalLen).apply {
                                this[0] = 0; this[1] = 0; this[2] = 0; this[3] = 1
                                System.arraycopy(data, nalStart, this, 4, nalLen)
                            }
                        }
                        34 -> {
                            hasPps = true
                            ppsAnnexB = ByteArray(4 + nalLen).apply {
                                this[0] = 0; this[1] = 0; this[2] = 0; this[3] = 1
                                System.arraycopy(data, nalStart, this, 4, nalLen)
                            }
                        }
                    }
                } else {
                    when (val nalType = data[nalStart].toInt() and 0x1F) {
                        5 -> {
                            hasVcl = true
                            hasIdr = true
                        }
                        in 1..4 -> {
                            hasVcl = true
                        }
                        7 -> {
                            hasSps = true
                            spsAnnexB = ByteArray(4 + nalLen).apply {
                                this[0] = 0; this[1] = 0; this[2] = 0; this[3] = 1
                                System.arraycopy(data, nalStart, this, 4, nalLen)
                            }
                        }
                        8 -> {
                            hasPps = true
                            ppsAnnexB = ByteArray(4 + nalLen).apply {
                                this[0] = 0; this[1] = 0; this[2] = 0; this[3] = 1
                                System.arraycopy(data, nalStart, this, 4, nalLen)
                            }
                        }
                    }
                }
            }
            val isConfigOnly = !hasVcl && (hasVps || hasSps || hasPps)
            return VideoAuInspection(
                hasVps = hasVps,
                hasSps = hasSps,
                hasPps = hasPps,
                hasIdr = hasIdr,
                hasVcl = hasVcl,
                isConfigOnly = isConfigOnly,
                vpsAnnexB = vpsAnnexB,
                spsAnnexB = spsAnnexB,
                ppsAnnexB = ppsAnnexB
            )
        }
    }
}
