package dev.rupom.lanremote.host

import androidx.annotation.Keep
import java.nio.ByteBuffer
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/**
 * One encrypted WebRTC session, using the same TailRTC transport as the desktop hosts.
 *
 * Callbacks arrive on the native I/O thread, which [close] waits for. They must hand work to
 * another thread and never call back into this class.
 */
internal class PhoneLink(private val events: Events, minBitrate: Int, maxBitrate: Int, network: Long) : AutoCloseable {
    interface Events {
        fun connected()
        fun disconnected()
        fun keyframe()
        fun bitrate(bps: Int)
        fun message(data: ByteArray)
    }

    class Stats(v: DoubleArray) {
        val target = v[1].toInt()
        val bytes = v[2].toLong()
        val frames = v[3].toLong()
        /** Milliseconds since the viewer last said anything. It probes at least once a second. */
        val quiet = v[6].toLong()
    }

    private val lock = ReentrantReadWriteLock()
    private var handle = create(minBitrate, maxBitrate, network).also { check(it != 0L) { "No usable network" } }

    /** Returns the SDP answer, or null when the browser offered nothing usable. */
    fun answer(sdp: String, ip: String) = lock.read { if (handle == 0L) null else offer(handle, sdp, ip) }
    val highProfile get() = lock.read { handle != 0L && high(handle) }
    val stats get() = lock.read { if (handle == 0L) null else Stats(stats(handle)) }

    fun frame(buffer: ByteBuffer, offset: Int, size: Int, micros: Long, key: Boolean, sps: ByteArray?, pps: ByteArray?) {
        lock.read { if (handle != 0L) video(handle, buffer, offset, size, micros, key, sps, pps) }
    }
    fun audio(buffer: ByteBuffer, offset: Int, size: Int, ts: Int) {
        lock.read { if (handle != 0L) audio(handle, buffer, offset, size, ts) }
    }
    fun send(text: String) = lock.read { if (handle != 0L) sendText(handle, text.toByteArray()) }

    override fun close() = lock.write {
        val old = handle
        handle = 0
        if (old != 0L) destroy(old)
    }

    @Keep private fun onConnected() = events.connected()
    @Keep private fun onDisconnected() = events.disconnected()
    @Keep private fun onKeyframe() = events.keyframe()
    @Keep private fun onBitrate(bps: Int) = events.bitrate(bps)
    @Keep private fun onMessage(data: ByteArray) = events.message(data)

    private external fun create(min: Int, max: Int, network: Long): Long
    private external fun destroy(handle: Long)
    private external fun offer(handle: Long, sdp: String, ip: String): String?
    private external fun high(handle: Long): Boolean
    private external fun video(handle: Long, buffer: ByteBuffer, offset: Int, size: Int, micros: Long,
                               key: Boolean, sps: ByteArray?, pps: ByteArray?): Int
    private external fun audio(handle: Long, buffer: ByteBuffer, offset: Int, size: Int, ts: Int): Int
    private external fun sendText(handle: Long, text: ByteArray)
    private external fun stats(handle: Long): DoubleArray

    companion object {
        /** Throws [UnsatisfiedLinkError] on an unsupported device. */
        fun load() = System.loadLibrary("lanphone")
    }
}
