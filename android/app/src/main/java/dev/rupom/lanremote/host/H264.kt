package dev.rupom.lanremote.host

import java.nio.ByteBuffer

/** The parts of H.264 (ITU-T H.264 7.3.2.1 and Annex E) needed to stop browsers from holding frames. */
internal object H264 {
    class Sets(val sps: ByteArray?, val pps: ByteArray?, val next: Int)

    /** Reads parameter sets at the start of an Annex B buffer. [Sets.next] is where the picture begins. */
    fun sets(data: ByteBuffer, offset: Int, end: Int): Sets {
        var sps: ByteArray? = null
        var pps: ByteArray? = null
        var at = offset
        while (true) {
            val start = afterStartCode(data, at, end) ?: break
            val type = data.get(start).toInt() and 31
            if (type !in 6..9) break // SEI, SPS, PPS and delimiters precede the picture
            var stop = start
            while (stop < end && !startsAt(data, stop, end)) stop++
            var last = stop
            while (last > start && data.get(last - 1).toInt() == 0) last--
            val nal = ByteArray(last - start) { data.get(start + it) }
            if (type == 7) sps = nal else if (type == 8) pps = nal
            at = stop
        }
        return Sets(sps, pps, at)
    }

    private fun startsAt(d: ByteBuffer, i: Int, end: Int) =
        i + 2 < end && d.get(i).toInt() == 0 && d.get(i + 1).toInt() == 0 &&
            (d.get(i + 2).toInt() == 1 || (i + 3 < end && d.get(i + 2).toInt() == 0 && d.get(i + 3).toInt() == 1))
    private fun afterStartCode(d: ByteBuffer, i: Int, end: Int): Int? {
        if (!startsAt(d, i, end)) return null
        return (i + if (d.get(i + 2).toInt() == 1) 3 else 4).takeIf { it < end }
    }

    /**
     * Declares that frames are never reordered. Without this a hardware decoder may wait for
     * several more frames before it shows one, which adds noticeable delay on a phone screen
     * that only updates when something changes. Returns the input if it cannot be parsed.
     */
    fun immediate(sps: ByteArray): ByteArray = try { rewrite(sps) } catch (_: RuntimeException) { sps }

    private fun rewrite(sps: ByteArray): ByteArray {
        require(sps[0].toInt() and 31 == 7)
        val r = Bits(unescape(sps))
        r.skip(8)
        val profile = r.read(8)
        r.skip(16)
        r.ue()
        if (profile in setOf(100, 110, 122, 244, 44, 83, 86, 118, 128)) {
            val chroma = r.ue()
            if (chroma == 3) r.skip(1)
            r.ue(); r.ue(); r.skip(1)
            if (r.flag()) repeat(if (chroma == 3) 12 else 8) { list ->
                if (r.flag()) {
                    var last = 8
                    var next = 8
                    repeat(if (list < 6) 16 else 64) {
                        if (next != 0) next = (last + r.se() + 256) and 255
                        if (next != 0) last = next
                    }
                }
            }
        }
        r.ue()
        when (r.ue()) {
            0 -> r.ue()
            1 -> { r.skip(1); r.se(); r.se(); repeat(r.ue()) { r.se() } }
        }
        val references = r.ue()
        r.skip(1); r.ue(); r.ue()
        if (!r.flag()) r.skip(1)
        r.skip(1)
        if (r.flag()) repeat(4) { r.ue() }
        val vui = r.at
        val out = Out()
        if (r.flag()) {
            if (r.flag() && r.read(8) == 255) r.skip(32)
            if (r.flag()) r.skip(1)
            if (r.flag()) { r.skip(4); if (r.flag()) r.skip(24) }
            if (r.flag()) { r.ue(); r.ue() }
            if (r.flag()) r.skip(65)
            val nal = r.flag()
            if (nal) hrd(r)
            val vcl = r.flag()
            if (vcl) hrd(r)
            if (nal || vcl) r.skip(1)
            r.skip(1)
            out.copy(r.data, r.at)
        } else {
            out.copy(r.data, vui)
            out.put(1, 1)
            out.put(0, 8) // no aspect, overscan, signal, chroma, timing, HRD or picture structure
        }
        // bitstream_restriction: no reordering and no more buffering than the references need.
        out.put(1, 1); out.put(1, 1)
        out.ue(0); out.ue(0); out.ue(15); out.ue(15); out.ue(0); out.ue(references)
        return escape(out.finish())
    }

    private fun hrd(r: Bits) {
        val count = r.ue()
        r.skip(8)
        repeat(count + 1) { r.ue(); r.ue(); r.skip(1) }
        r.skip(20)
    }

    private fun unescape(nal: ByteArray): ByteArray {
        val out = ArrayList<Byte>(nal.size)
        var zeros = 0
        for (b in nal) {
            if (zeros >= 2 && b.toInt() == 3) { zeros = 0; continue }
            zeros = if (b.toInt() == 0) zeros + 1 else 0
            out.add(b)
        }
        return out.toByteArray()
    }
    private fun escape(raw: ByteArray): ByteArray {
        val out = ArrayList<Byte>(raw.size + 4)
        var zeros = 0
        for (b in raw) {
            if (zeros >= 2 && b.toInt() in 0..3) { out.add(3); zeros = 0 }
            zeros = if (b.toInt() == 0) zeros + 1 else 0
            out.add(b)
        }
        return out.toByteArray()
    }

    private class Bits(val data: ByteArray) {
        var at = 0
        fun flag() = read(1) == 1
        fun skip(n: Int) { at += n; require(at <= data.size * 8) }
        fun read(n: Int): Int {
            require(at + n <= data.size * 8)
            var v = 0
            repeat(n) { v = (v shl 1) or ((data[at / 8].toInt() shr (7 - at % 8)) and 1); at++ }
            return v
        }
        fun ue(): Int {
            var zeros = 0
            while (!flag()) require(++zeros < 31)
            return (1 shl zeros) - 1 + read(zeros)
        }
        fun se(): Int { val v = ue(); return if (v % 2 == 1) (v + 1) / 2 else -v / 2 }
    }
    private class Out {
        private val bits = ArrayList<Boolean>(512)
        fun put(value: Int, n: Int) { for (i in n - 1 downTo 0) bits.add((value shr i) and 1 == 1) }
        fun copy(from: ByteArray, count: Int) {
            for (i in 0 until count) bits.add((from[i / 8].toInt() shr (7 - i % 8)) and 1 == 1)
        }
        fun ue(v: Int) { val n = 31 - Integer.numberOfLeadingZeros(v + 1); put(0, n); put(v + 1, n + 1) }
        fun finish(): ByteArray {
            bits.add(true)
            while (bits.size % 8 != 0) bits.add(false)
            return ByteArray(bits.size / 8) { i ->
                (0..7).fold(0) { v, b -> (v shl 1) or (if (bits[i * 8 + b]) 1 else 0) }.toByte()
            }
        }
    }
}
