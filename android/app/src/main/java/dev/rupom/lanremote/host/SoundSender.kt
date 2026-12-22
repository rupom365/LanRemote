package dev.rupom.lanremote.host

import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.ParcelFileDescriptor
import android.util.Log
import java.io.DataInputStream
import java.io.IOException

/**
 * The phone's sound, which the direct-control helper captures, as Opus in the same encrypted session as the picture.
 * The helper writes 48 kHz 16-bit stereo through a pipe. Closing ends both sides, and the phone plays as before.
 */
internal class SoundSender(private val pcm: ParcelFileDescriptor, private val link: PhoneLink,
                           /** Where the session's sound clock stands, so a new sender never goes back in time. */ private val start: Long,
                           private val ended: (SoundSender) -> Unit) : AutoCloseable {
    @Volatile private var open = true
    private val thread = Thread(::run, "LanRemote sound").apply { isDaemon = true; priority = Thread.MAX_PRIORITY; start() }

    private fun run() {
        val codec = runCatching { MediaCodec.createByCodecName(checkNotNull(encoderName)) }.getOrNull() ?: return finish()
        try {
            codec.configure(format(), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            val input = DataInputStream(ParcelFileDescriptor.AutoCloseInputStream(pcm))
            val frame = ByteArray(FRAME_BYTES)
            val info = MediaCodec.BufferInfo()
            var samples = 0L
            while (open) {
                input.readFully(frame) // 20 ms
                val index = codec.dequeueInputBuffer(20_000)
                if (index >= 0) {
                    codec.getInputBuffer(index)!!.apply { clear(); put(frame) }
                    codec.queueInputBuffer(index, 0, frame.size, samples * 1_000_000 / RATE, 0)
                    samples += FRAME_SAMPLES
                }
                while (true) {
                    val out = codec.dequeueOutputBuffer(info, 0)
                    if (out < 0) break
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && info.size > 0)
                        link.audio(codec.getOutputBuffer(out)!!, info.offset, info.size, (start + info.presentationTimeUs * RATE / 1_000_000).toInt())
                    codec.releaseOutputBuffer(out, false)
                }
            }
        } catch (_: IOException) { // the helper or this side closed the pipe
        } catch (e: RuntimeException) {
            Log.w("PhoneHost", "Sound stopped", e)
        } finally {
            runCatching { codec.stop() }
            codec.release()
            finish()
        }
    }
    /** Ended by itself, not by [close]: the session has to know. */
    private fun finish() { if (open) { close(); ended(this) } }

    override fun close() {
        open = false
        runCatching { pcm.close() }
    }

    companion object {
        const val RATE = 48_000
        private const val FRAME_SAMPLES = 960
        private const val FRAME_BYTES = FRAME_SAMPLES * 2 * 2

        private fun format() = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, RATE, 2).apply {
            setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, FRAME_BYTES)
        }
        /** Android's own Opus encoder, there from Android 10. */
        val encoderName: String? by lazy { runCatching { MediaCodecList(MediaCodecList.REGULAR_CODECS).findEncoderForFormat(format()) }.getOrNull() }
    }
}
