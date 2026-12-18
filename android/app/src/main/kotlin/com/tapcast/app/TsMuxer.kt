package com.tapcast.app

import java.io.ByteArrayOutputStream

/**
 * Wraps H.264 video (Annex B) and AAC audio into MPEG transport stream packets.
 * Not thread safe: callers take a lock around every call.
 */
class TsMuxer(private val hasAudio: Boolean, private val sampleRate: Int = 44100, private val channels: Int = 2) {

    /** Receives a chunk of 188-byte packets and whether it starts with a video key frame. */
    var sink: (ByteArray, Boolean) -> Unit = { _, _ -> }

    private var csd = ByteArray(0)
    private val cc = IntArray(0x2000)
    private var baseUs = -1L

    fun setCsd(data: ByteArray) {
        csd = data
    }

    private fun pts90(us: Long): Long {
        if (baseUs < 0) baseUs = us
        return (us - baseUs) * 9 / 100 + 180000
    }

    fun video(frame: ByteArray, us: Long, key: Boolean) {
        val pts = pts90(us)
        val es = ByteArrayOutputStream(frame.size + csd.size + 16)
        es.write(byteArrayOf(0, 0, 0, 1, 0x09, 0xF0.toByte()))
        if (key) es.write(csd)
        es.write(frame)
        val pes = ByteArrayOutputStream(es.size() + 19)
        pes.write(byteArrayOf(0, 0, 1, 0xE0.toByte(), 0, 0, 0x80.toByte(), 0x80.toByte(), 5))
        pes.write(ptsBytes(2, pts))
        pes.write(es.toByteArray())
        val out = ByteArrayOutputStream()
        if (key) {
            out.write(psi(0, pat()))
            out.write(psi(PMT_PID, pmt()))
        }
        packetize(VIDEO_PID, pes.toByteArray(), pts - 3600, key, out)
        sink(out.toByteArray(), key)
    }

    fun audio(aac: ByteArray, us: Long) {
        if (!hasAudio) return
        val pts = pts90(us)
        val len = aac.size + 7
        val adts = ByteArray(7)
        val freq = when (sampleRate) { 48000 -> 3; 32000 -> 5; else -> 4 }
        adts[0] = 0xFF.toByte()
        adts[1] = 0xF1.toByte()
        adts[2] = ((1 shl 6) or (freq shl 2) or (channels shr 2)).toByte()
        adts[3] = (((channels and 3) shl 6) or (len shr 11)).toByte()
        adts[4] = ((len shr 3) and 0xFF).toByte()
        adts[5] = (((len and 7) shl 5) or 0x1F).toByte()
        adts[6] = 0xFC.toByte()
        val pesLen = 3 + 5 + len
        val pes = ByteArrayOutputStream(pesLen + 6)
        pes.write(byteArrayOf(0, 0, 1, 0xC0.toByte(), (pesLen shr 8).toByte(), (pesLen and 0xFF).toByte(), 0x80.toByte(), 0x80.toByte(), 5))
        pes.write(ptsBytes(2, pts))
        pes.write(adts)
        pes.write(aac)
        val out = ByteArrayOutputStream()
        packetize(AUDIO_PID, pes.toByteArray(), -1, false, out)
        sink(out.toByteArray(), false)
    }

    private fun ptsBytes(marker: Int, pts: Long): ByteArray = byteArrayOf(
        ((marker shl 4) or ((pts shr 29).toInt() and 0x0E) or 1).toByte(),
        (pts shr 22).toByte(),
        (((pts shr 14).toInt() and 0xFE) or 1).toByte(),
        (pts shr 7).toByte(),
        (((pts shl 1).toInt() and 0xFE) or 1).toByte(),
    )

    private fun packetize(pid: Int, payload: ByteArray, pcr: Long, random: Boolean, out: ByteArrayOutputStream) {
        var off = 0
        var first = true
        while (off < payload.size) {
            val pkt = ByteArray(188) { 0xFF.toByte() }
            pkt[0] = 0x47
            pkt[1] = ((if (first) 0x40 else 0) or (pid shr 8)).toByte()
            pkt[2] = pid.toByte()
            val remaining = payload.size - off
            val withPcr = first && pcr >= 0
            if (!withPcr && remaining >= 184) {
                pkt[3] = (0x10 or (cc[pid] and 0xF)).toByte()
                System.arraycopy(payload, off, pkt, 4, 184)
                off += 184
            } else {
                val baseAf = 1 + (if (withPcr) 6 else 0)
                val room = 184 - 1 - baseAf
                val take = minOf(remaining, room)
                val afLen = baseAf + (room - take)
                pkt[3] = (0x30 or (cc[pid] and 0xF)).toByte()
                pkt[4] = afLen.toByte()
                var flags = 0
                if (withPcr) flags = flags or 0x10
                if (first && random) flags = flags or 0x40
                pkt[5] = flags.toByte()
                var p = 6
                if (withPcr) {
                    val b = pcr and 0x1FFFFFFFFL
                    pkt[p++] = (b shr 25).toByte()
                    pkt[p++] = (b shr 17).toByte()
                    pkt[p++] = (b shr 9).toByte()
                    pkt[p++] = (b shr 1).toByte()
                    pkt[p++] = ((((b and 1L).toInt()) shl 7) or 0x7E).toByte()
                    pkt[p++] = 0
                }
                p = 5 + afLen
                System.arraycopy(payload, off, pkt, p, take)
                off += take
            }
            cc[pid] = (cc[pid] + 1) and 0xF
            first = false
            out.write(pkt)
        }
    }

    private fun pat(): ByteArray {
        val s = ByteArrayOutputStream()
        s.write(byteArrayOf(0x00, 0xB0.toByte(), 13, 0, 1, 0xC1.toByte(), 0, 0, 0, 1,
            (0xE0 or (PMT_PID shr 8)).toByte(), PMT_PID.toByte()))
        return withCrc(s.toByteArray())
    }

    private fun pmt(): ByteArray {
        val streams = ByteArrayOutputStream()
        streams.write(byteArrayOf(0x1B, (0xE0 or (VIDEO_PID shr 8)).toByte(), VIDEO_PID.toByte(), 0xF0.toByte(), 0))
        if (hasAudio) streams.write(byteArrayOf(0x0F, (0xE0 or (AUDIO_PID shr 8)).toByte(), AUDIO_PID.toByte(), 0xF0.toByte(), 0))
        val body = streams.toByteArray()
        val sectionLen = 9 + body.size + 4
        val s = ByteArrayOutputStream()
        s.write(byteArrayOf(0x02, (0xB0 or (sectionLen shr 8)).toByte(), sectionLen.toByte(), 0, 1, 0xC1.toByte(), 0, 0,
            (0xE0 or (VIDEO_PID shr 8)).toByte(), VIDEO_PID.toByte(), 0xF0.toByte(), 0))
        s.write(body)
        return withCrc(s.toByteArray())
    }

    private fun withCrc(section: ByteArray): ByteArray {
        var crc = -1
        for (b in section) {
            crc = crc xor ((b.toInt() and 0xFF) shl 24)
            repeat(8) { crc = if (crc < 0) (crc shl 1) xor 0x04C11DB7 else crc shl 1 }
        }
        return section + byteArrayOf((crc shr 24).toByte(), (crc shr 16).toByte(), (crc shr 8).toByte(), crc.toByte())
    }

    private fun psi(pid: Int, section: ByteArray): ByteArray {
        val pkt = ByteArray(188) { 0xFF.toByte() }
        pkt[0] = 0x47
        pkt[1] = (0x40 or (pid shr 8)).toByte()
        pkt[2] = pid.toByte()
        pkt[3] = (0x10 or (cc[pid] and 0xF)).toByte()
        cc[pid] = (cc[pid] + 1) and 0xF
        pkt[4] = 0
        System.arraycopy(section, 0, pkt, 5, section.size)
        return pkt
    }

    companion object {
        const val PMT_PID = 0x1000
        const val VIDEO_PID = 0x100
        const val AUDIO_PID = 0x101
    }
}
