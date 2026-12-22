package dev.rupom.lanremote.host

import dev.rupom.lanremote.host.EncoderLoad.Action.*
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer

class EncoderTest {
    private fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
    // Recorded from x264: High with B-frames, and Constrained Baseline with HRD parameters.
    private val high = hex("6764002aacd940d80f1b0110000003001000000780f1831960")
    private val baseline = hex("6742c02ad900d80f1b011000000300100000078626000f424001e84e4d38078c1924")
    private val pps = hex("68ebe3cb22c0")

    @Test fun spsForbidsReordering() {
        for (sps in listOf(high, baseline)) {
            val out = H264.immediate(sps)
            println("SPS ${sps.hex()} ${out.hex()}")
            assertFalse(out.contentEquals(sps))
            assertArrayEquals("Profile and level stay", sps.copyOf(4), out.copyOf(4))
            assertArrayEquals("Rewriting twice changes nothing", out, H264.immediate(out))
            for (i in 0..out.size - 3) assertFalse("No start code inside", out[i] == 0.toByte() && out[i + 1] == 0.toByte() && out[i + 2] in 0..2)
        }
    }
    @Test fun unreadableSpsIsLeftAlone() {
        for (bad in listOf(hex("67"), hex("6764002a"), hex("68ebe3cb22c0"), ByteArray(0)))
            assertArrayEquals(bad, H264.immediate(bad))
    }
    @Test fun parameterSetsAreSplitFromThePicture() {
        val start = byteArrayOf(0, 0, 0, 1)
        val slice = hex("65888400ff")
        val data = byteArrayOf(9, 9) + start + high + start + pps + byteArrayOf(0, 0, 1) + slice
        val found = H264.sets(ByteBuffer.allocateDirect(data.size).put(data), 2, data.size)
        assertArrayEquals(high, found.sps)
        assertArrayEquals(pps, found.pps)
        assertEquals(data.size - slice.size - 3, found.next)
        val plain = H264.sets(ByteBuffer.wrap(start + slice), 0, slice.size + 4)
        assertEquals(0, plain.next)
        assertNull(plain.sps)
    }
    @Test fun pictureFitsTheEncoder() {
        fun fit(w: Int, h: Int, limit: Int = 1920, step: Int = 8) = ScreenEncoder.fit(ScreenEncoder.Size(w, h), limit, step).let { it.width to it.height }
        assertEquals(864 to 1920, fit(1080, 2400))
        assertEquals(1920 to 864, fit(2400, 1080))
        assertEquals(720 to 1600, fit(720, 1600))
        assertEquals(576 to 1280, fit(1080, 2400, 1280))
        assertEquals(880 to 1920, fit(1080, 2340, 1920, 16))
    }

    private fun EncoderLoad.run(from: Long, seconds: Int, delay: Long) =
        (0 until seconds * 60).map { encoded(delay, from + it * 16_667L) }.filter { it != NONE }
    @Test fun healthyEncoderIsLeftAlone() {
        val load = EncoderLoad().apply { started(1_000_000) }
        assertEquals(emptyList<Any>(), load.run(1_000_000, 25, 12_000))
        val hiccup = 40_000_000L
        assertEquals(NONE, load.encoded(500_000, hiccup - 14_000_000))
        assertEquals(NONE, load.encoded(12_000, hiccup - 13_900_000))
    }
    @Test fun backlogIsSkippedThenQualityDrops() {
        val load = EncoderLoad().apply { started(1_000_000) }
        assertEquals(listOf(SKIP, SKIP, LOWER), load.run(1_500_000, 5, 200_000).take(3))
    }
    @Test fun refusedQualityIsRetriedLater() {
        val load = EncoderLoad().apply { started(1_000_000); refused() }
        assertEquals(emptyList<Any>(), load.run(1_000_000, 59, 12_000))
        assertEquals(listOf(RAISE), load.run(60_900_000, 2, 12_000))
    }
    @Test fun qualityReturnsAndEachFailureWaitsLonger() {
        val load = EncoderLoad().apply { started(1_000_000) }
        assertEquals(LOWER, load.run(1_500_000, 1, 200_000)[2])
        load.started(10_000_000)
        assertEquals("Too early after one failure", emptyList<Any>(), load.run(10_000_000, 55, 12_000))
        assertEquals(listOf(RAISE), load.run(65_000_000, 10, 12_000))
    }
}
