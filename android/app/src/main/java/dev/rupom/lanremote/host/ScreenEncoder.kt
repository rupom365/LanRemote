package dev.rupom.lanremote.host

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaCodecInfo.EncoderCapabilities
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer

/**
 * Draws the shared screen straight into a hardware H.264 encoder. Frames never pass through
 * app memory, a GL copy or a frame queue on their way to the network.
 */
internal class ScreenEncoder(
    private val screen: Screen, private val high: Boolean, private val sink: Sink
) {
    /** Something that can draw the phone's display into a surface. Called on the encoder thread. */
    interface Screen {
        fun show(surface: Surface, width: Int, height: Int, density: Int)
        fun hide()
    }
    interface Sink {
        /** Called on the encoder thread. [buffer] is only valid during the call. */
        fun frame(buffer: ByteBuffer, offset: Int, size: Int, micros: Long, key: Boolean, sps: ByteArray?, pps: ByteArray?)
        fun failed(error: Exception)
    }
    data class Size(val width: Int, val height: Int)

    private val thread = HandlerThread("phone-encoder", Process.THREAD_PRIORITY_URGENT_DISPLAY).apply { start() }
    private val handler = Handler(thread.looper)
    private var codec: MediaCodec? = null
    private var surface: Surface? = null
    private var shown: Triple<Int, Int, Int>? = null
    private var content = Size(0, 0)
    private var dpi = 0
    private var bitrate = START_BITRATE
    private var sps: ByteArray? = null
    private var pps: ByteArray? = null
    private var lastMicros = 0L
    private var awaitingKey = false
    private var failures = 0
    private var stopped = false
    private var delayTotal = 0L
    private var delayCount = 0
    private val load = EncoderLoad()
    private var step = 0
    private var best = -1

    /** Starts capture, or switches to a new screen size after rotation. */
    fun show(width: Int, height: Int, density: Int) = post {
        val size = Size(width, height)
        if (size == content && density == dpi) return@post
        // Unfolding changes what the encoder can handle. Turning the phone does not.
        if (minOf(width, height) != minOf(content.width, content.height) || maxOf(width, height) != maxOf(content.width, content.height)) {
            step = 0
            best = -1
        }
        content = size
        dpi = density
        rebuild()
    }
    fun bitrate(bps: Int) = post {
        if (kotlin.math.abs(bps - bitrate) < bitrate / 20) return@post
        bitrate = bps
        set(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, bps)
    }
    fun keyframe() = post {
        awaitingKey = true
        set(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
        handler.removeCallbacks(redraw)
        handler.postDelayed(redraw, 120)
    }
    /** Average capture-to-encoded time in milliseconds since the last call, or null without frames. */
    @Synchronized fun takeDelay(): Double? {
        val value = if (delayCount == 0) null else delayTotal / 1000.0 / delayCount
        delayTotal = 0
        delayCount = 0
        return value
    }

    /** Waits for the last callback, so the sink can be released afterwards. */
    fun stop() {
        handler.post {
            stopped = true
            release()
            thread.quitSafely()
        }
        runCatching { thread.join(3000) }
    }

    // A still screen gives the encoder nothing to turn into the requested key frame.
    private val redraw = Runnable { if (awaitingKey) post(::repaint) }
    private val refresh = Runnable { post(::repaint) }
    private fun repaint() {
        val target = surface ?: return
        val (width, height, density) = shown ?: return
        screen.hide()
        screen.show(target, width, height, density)
    }

    /**
     * Android queues every captured frame, so an encoder that cannot keep up would fall further
     * behind with each one. Old frames are thrown away instead, and if that keeps happening the
     * stream steps down until the encoder is fast enough.
     */
    private fun pace(delay: Long, now: Long) {
        when (load.encoded(delay, now)) {
            EncoderLoad.Action.NONE -> Unit
            EncoderLoad.Action.SKIP -> skip()
            EncoderLoad.Action.LOWER -> if (step < STEPS.lastIndex) change(step + 1) else skip()
            EncoderLoad.Action.RAISE -> if (step > best) change(step - 1)
        }
    }

    private fun skip() {
        // Suspending input discards what is waiting. The codec and its references stay valid.
        set(MediaCodec.PARAMETER_KEY_SUSPEND, 1)
        set(MediaCodec.PARAMETER_KEY_SUSPEND, 0)
        handler.removeCallbacks(refresh)
        handler.postDelayed(refresh, 60) // the newest picture may have been among them
    }
    private fun change(to: Int) {
        Log.i(TAG, "Encoder load: step $step to $to")
        step = to
        post(::rebuild)
    }

    private fun post(block: () -> Unit) {
        handler.post {
            if (!stopped) try { block() } catch (e: Exception) { fail(e) }
        }
    }
    private fun set(key: String, value: Int) {
        try { codec?.setParameters(Bundle().apply { putInt(key, value) }) }
        catch (e: IllegalStateException) { Log.w(TAG, "Encoder ignored $key", e) }
    }
    private fun fail(error: Exception) {
        if (stopped) return
        Log.w(TAG, "Encoder failed", error)
        if (++failures > 3) {
            stopped = true
            release()
            sink.failed(error)
        } else handler.postDelayed({ post(::rebuild) }, 100L * failures)
    }

    private fun rebuild() {
        release()
        val size = open()
        val density = (dpi.toLong() * maxOf(size.width, size.height) / maxOf(content.width, content.height))
            .toInt().coerceAtLeast(1)
        screen.show(checkNotNull(surface), size.width, size.height, density)
        shown = Triple(size.width, size.height, density)
    }
    private fun release() {
        // Detach the display first. It must not draw into a surface that is going away.
        if (shown != null) runCatching { screen.hide() }
        shown = null
        val old = codec
        codec = null
        runCatching { old?.stop() }
        runCatching { old?.release() }
        surface?.release()
        surface = null
        sps = null
        pps = null
        load.started(System.nanoTime() / 1000)
    }

    /** Opens the first encoder and settings the device accepts, best picture first. */
    private fun open(): Size {
        var error: Exception? = null
        val found = encoders()
        // Some devices understate their speed, so the advertised rate is a preference only.
        for (strict in booleanArrayOf(true, false)) for (info in found) {
            val caps = info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
            val video = caps.videoCapabilities ?: continue
            val align = maxOf(8, video.widthAlignment, video.heightAlignment)
            for (index in step..STEPS.lastIndex) {
                val (limit, fps) = STEPS[index]
                // Encoding on the CPU competes with the app on screen. A smaller picture is smoother.
                if (software(info) && limit > 1280) continue
                val size = fit(content, limit, align)
                if (!video.isSizeSupported(size.width, size.height)) continue
                if (strict && !video.areSizeAndRateSupported(size.width, size.height, fps.toDouble())) continue
                for (tuned in booleanArrayOf(true, false)) {
                    var candidate: MediaCodec? = null
                    var input: Surface? = null
                    try {
                        candidate = MediaCodec.createByCodecName(info.name)
                        candidate.setCallback(callback, handler)
                        candidate.configure(format(size, fps, info, caps, tuned), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                        input = candidate.createInputSurface()
                        codec = candidate
                        candidate.start()
                        surface = input
                        if (best < 0) best = index else if (index > step) load.refused()
                        step = index
                        Log.i(TAG, "Encoding ${size.width}x${size.height} at $fps with ${info.name}, tuned=$tuned high=$high")
                        return size
                    } catch (e: Exception) {
                        error = e
                        codec = null
                        input?.release()
                        candidate?.release()
                    }
                }
            }
        }
        throw IllegalStateException("No usable H.264 encoder", error)
    }

    private fun format(size: Size, fps: Int, info: MediaCodecInfo, caps: MediaCodecInfo.CodecCapabilities, tuned: Boolean) =
        MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, size.width, size.height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            // The viewer asks for a key frame when it needs one. Periodic ones only cause spikes.
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 3600)
            // Resend the last picture briefly. It flushes encoders that hold one frame back
            // and sharpens a screen that just stopped moving.
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 50_000)
            setFloat("max-fps-to-encoder", fps.toFloat()) // KEY_MAX_FPS_TO_ENCODER, which predates API 29
            if (!tuned) return@apply
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            setInteger(MediaFormat.KEY_LATENCY, 1)
            if (Build.VERSION.SDK_INT >= 29) setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
            setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
            setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
            val modes = caps.encoderCapabilities
            if (modes?.isBitrateModeSupported(EncoderCapabilities.BITRATE_MODE_CBR) == true)
                setInteger(MediaFormat.KEY_BITRATE_MODE, EncoderCapabilities.BITRATE_MODE_CBR)
            if (software(info)) {
                modes?.complexityRange?.let { setInteger(MediaFormat.KEY_COMPLEXITY, it.lower) }
            } else {
                setInteger(MediaFormat.KEY_OPERATING_RATE, 120)
                if (info.name.contains("qcom", true) || info.name.contains("qti", true))
                    setInteger("vendor.qti-ext-enc-low-latency.enable", 1)
            }
            val profile = if (high) CodecProfileLevel.AVCProfileHigh else CodecProfileLevel.AVCProfileBaseline
            if (caps.profileLevels.any { it.profile == profile && it.level >= CodecProfileLevel.AVCLevel42 }) {
                setInteger(MediaFormat.KEY_PROFILE, profile)
                setInteger(MediaFormat.KEY_LEVEL, CodecProfileLevel.AVCLevel42)
            }
        }

    private val callback = object : MediaCodec.Callback() {
        override fun onInputBufferAvailable(c: MediaCodec, index: Int) = Unit
        override fun onOutputFormatChanged(c: MediaCodec, format: MediaFormat) {
            if (c !== codec) return
            for (name in arrayOf("csd-0", "csd-1"))
                format.getByteBuffer(name)?.let { remember(it, it.position(), it.limit()) }
        }
        override fun onOutputBufferAvailable(c: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
            if (c !== codec) return
            try {
                val buffer = c.getOutputBuffer(index)
                if (buffer != null && info.size > 0) deliver(buffer, info)
                c.releaseOutputBuffer(index, false)
            } catch (e: IllegalStateException) { fail(e) }
        }
        override fun onError(c: MediaCodec, e: MediaCodec.CodecException) { if (c === codec) fail(e) }
    }

    private fun remember(data: ByteBuffer, from: Int, end: Int): Int {
        val sets = H264.sets(data, from, end)
        sets.sps?.let { sps = H264.immediate(it) }
        sets.pps?.let { pps = it }
        return sets.next
    }
    private fun deliver(buffer: ByteBuffer, info: MediaCodec.BufferInfo) {
        var from = info.offset
        val end = info.offset + info.size
        val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
        val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
        // Some encoders repeat the headers inside key frames. Replace them with the edited copy.
        if (config || key) from = remember(buffer, from, end)
        if ((config && !key) || from >= end) return
        val now = System.nanoTime() / 1000
        var micros = info.presentationTimeUs
        if (micros !in now - 1_000_000..now) micros = now
        synchronized(this) { delayTotal += now - micros; delayCount++ }
        val delay = now - micros
        if (micros <= lastMicros) micros = lastMicros + 100
        lastMicros = micros
        if (key) awaitingKey = false
        failures = 0
        sink.frame(buffer, from, end - from, micros, key, sps, pps)
        pace(delay, now)
    }

    companion object {
        private const val TAG = "PhoneEncoder"
        const val MIN_BITRATE = 800_000
        const val MAX_BITRATE = 12_000_000
        private const val START_BITRATE = 8_000_000
        /** Long side in pixels and frames per second. */
        private val STEPS = listOf(1920 to 60, 1600 to 60, 1280 to 60, 1280 to 30, 960 to 30, 960 to 20)

        private fun software(info: MediaCodecInfo) =
            if (Build.VERSION.SDK_INT >= 29) !info.isHardwareAccelerated
            else info.name.startsWith("OMX.google.") || info.name.startsWith("c2.android.")

        private fun encoders() = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { info ->
            info.isEncoder && info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, true) } &&
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface in
                    info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC).colorFormats
        }.sortedBy(::software)

        /** Scales down to [limit] on the long side and rounds to the encoder's alignment. */
        fun fit(screen: Size, limit: Int, step: Int): Size {
            val scale = minOf(1.0, limit.toDouble() / maxOf(screen.width, screen.height))
            fun side(v: Int) = (Math.round(v * scale / step).toInt() * step).coerceAtLeast(step)
            return Size(side(screen.width), side(screen.height))
        }
    }
}
