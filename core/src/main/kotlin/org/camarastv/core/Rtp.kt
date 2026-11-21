package org.camarastv.core

import java.io.ByteArrayOutputStream

/** Paquete RTP (RFC 3550) sobre un buffer existente, sin copiar. */
class RtpPacket(
    val buf: ByteArray,
    val payloadOff: Int,
    val payloadLen: Int,
    val pt: Int,
    val marker: Boolean,
    val seq: Int,
    val timestamp: Long,
    val ssrc: Long
) {
    companion object {
        fun parse(b: ByteArray, len: Int): RtpPacket? {
            if (len < 12) return null
            val v0 = b[0].toInt() and 0xff
            if (v0 ushr 6 != 2) return null
            val padding = (v0 and 0x20) != 0
            val ext = (v0 and 0x10) != 0
            val cc = v0 and 0x0f
            val v1 = b[1].toInt() and 0xff
            val seq = ((b[2].toInt() and 0xff) shl 8) or (b[3].toInt() and 0xff)
            val ts = ((b[4].toLong() and 0xff) shl 24) or ((b[5].toLong() and 0xff) shl 16) or
                ((b[6].toLong() and 0xff) shl 8) or (b[7].toLong() and 0xff)
            val ssrc = ((b[8].toLong() and 0xff) shl 24) or ((b[9].toLong() and 0xff) shl 16) or
                ((b[10].toLong() and 0xff) shl 8) or (b[11].toLong() and 0xff)
            var off = 12 + cc * 4
            if (ext) {
                if (off + 4 > len) return null
                val extLen = ((b[off + 2].toInt() and 0xff) shl 8) or (b[off + 3].toInt() and 0xff)
                off += 4 + extLen * 4
            }
            var end = len
            if (padding && len > 0) end -= (b[len - 1].toInt() and 0xff)
            if (off > end) return null
            return RtpPacket(b, off, end - off, v1 and 0x7f, (v1 and 0x80) != 0, seq, ts, ssrc)
        }
    }
}

/** Unidad de medios ya reensamblada. data = cuadro completo (vídeo en formato longitud+NAL). */
class MediaFrame(val data: ByteArray, val rtpTs: Long, val key: Boolean)

interface Depacketizer {
    /** Devuelve cero o más cuadros completos. */
    fun push(p: RtpPacket): List<MediaFrame>
}

private fun ByteArrayOutputStream.writeLen32(n: Int) {
    write(n ushr 24); write(n ushr 16); write(n ushr 8); write(n)
}

/** H.264 (RFC 6184): unidades simples, STAP-A y FU-A. Salida en formato AVCC (longitud de 4 bytes). */
class H264Depacketizer(private val onParam: (Int, ByteArray) -> Unit) : Depacketizer {
    private var au = ByteArrayOutputStream()
    private var auTs = -1L
    private var auKey = false
    private var auHasData = false
    private var fu: ByteArrayOutputStream? = null
    private var lastSeq = -1
    private var fuBroken = false

    override fun push(p: RtpPacket): List<MediaFrame> {
        val out = ArrayList<MediaFrame>(1)
        val lost = lastSeq >= 0 && ((lastSeq + 1) and 0xffff) != p.seq
        lastSeq = p.seq
        if (lost) { fu = null; fuBroken = true }
        if (auTs >= 0 && p.timestamp != auTs) flush(out)
        auTs = p.timestamp
        val b = p.buf
        var o = p.payloadOff
        val end = p.payloadOff + p.payloadLen
        if (p.payloadLen < 1) return out
        val type = b[o].toInt() and 0x1f
        when (type) {
            in 1..23 -> addNal(b, o, end - o)
            24 -> { // STAP-A
                o++
                while (o + 2 <= end) {
                    val n = ((b[o].toInt() and 0xff) shl 8) or (b[o + 1].toInt() and 0xff)
                    o += 2
                    if (n <= 0 || o + n > end) break
                    addNal(b, o, n)
                    o += n
                }
            }
            28 -> { // FU-A
                if (p.payloadLen < 2) return out
                val ind = b[o].toInt() and 0xff
                val hdr = b[o + 1].toInt() and 0xff
                val start = hdr and 0x80 != 0
                val stop = hdr and 0x40 != 0
                if (start) {
                    fu = ByteArrayOutputStream().also { it.write((ind and 0xe0) or (hdr and 0x1f)) }
                    fuBroken = false
                }
                val f = fu
                if (f != null && !fuBroken) {
                    f.write(b, o + 2, end - o - 2)
                    if (stop) {
                        val nal = f.toByteArray(); fu = null
                        addNal(nal, 0, nal.size)
                    }
                }
            }
        }
        if (p.marker) flush(out)
        return out
    }

    private fun addNal(b: ByteArray, off: Int, len: Int) {
        if (len <= 0) return
        val t = b[off].toInt() and 0x1f
        if (t == 9) return // delimitador de unidad de acceso: innecesario en MKV
        if (t == 7 || t == 8) onParam(t, b.copyOfRange(off, off + len))
        if (t == 5) auKey = true
        au.writeLen32(len)
        au.write(b, off, len)
        auHasData = true
    }

    private fun flush(out: MutableList<MediaFrame>) {
        if (auHasData) out.add(MediaFrame(au.toByteArray(), auTs, auKey))
        au = ByteArrayOutputStream()
        auKey = false
        auHasData = false
    }
}

/** H.265 (RFC 7798): unidades simples, AP (48) y FU (49). */
class H265Depacketizer(private val onParam: (Int, ByteArray) -> Unit) : Depacketizer {
    private var au = ByteArrayOutputStream()
    private var auTs = -1L
    private var auKey = false
    private var auHasData = false
    private var fu: ByteArrayOutputStream? = null
    private var lastSeq = -1
    private var fuBroken = false

    override fun push(p: RtpPacket): List<MediaFrame> {
        val out = ArrayList<MediaFrame>(1)
        val lost = lastSeq >= 0 && ((lastSeq + 1) and 0xffff) != p.seq
        lastSeq = p.seq
        if (lost) { fu = null; fuBroken = true }
        if (auTs >= 0 && p.timestamp != auTs) flush(out)
        auTs = p.timestamp
        val b = p.buf
        var o = p.payloadOff
        val end = p.payloadOff + p.payloadLen
        if (p.payloadLen < 2) return out
        val type = (b[o].toInt() ushr 1) and 0x3f
        when (type) {
            48 -> { // AP
                o += 2
                while (o + 2 <= end) {
                    val n = ((b[o].toInt() and 0xff) shl 8) or (b[o + 1].toInt() and 0xff)
                    o += 2
                    if (n <= 0 || o + n > end) break
                    addNal(b, o, n)
                    o += n
                }
            }
            49 -> { // FU
                if (p.payloadLen < 3) return out
                val fh = b[o + 2].toInt() and 0xff
                val start = fh and 0x80 != 0
                val stop = fh and 0x40 != 0
                val nt = fh and 0x3f
                if (start) {
                    fu = ByteArrayOutputStream().also {
                        it.write(((b[o].toInt() and 0x81) or (nt shl 1)) and 0xff)
                        it.write(b[o + 1].toInt() and 0xff)
                    }
                    fuBroken = false
                }
                val f = fu
                if (f != null && !fuBroken) {
                    f.write(b, o + 3, end - o - 3)
                    if (stop) {
                        val nal = f.toByteArray(); fu = null
                        addNal(nal, 0, nal.size)
                    }
                }
            }
            50 -> {} // PACI: no usado por cámaras
            else -> addNal(b, o, end - o)
        }
        if (p.marker) flush(out)
        return out
    }

    private fun addNal(b: ByteArray, off: Int, len: Int) {
        if (len < 2) return
        val t = (b[off].toInt() ushr 1) and 0x3f
        if (t == 35) return // AUD
        if (t in 32..34) onParam(t, b.copyOfRange(off, off + len))
        if (t in 16..21) auKey = true
        au.writeLen32(len)
        au.write(b, off, len)
        auHasData = true
    }

    private fun flush(out: MutableList<MediaFrame>) {
        if (auHasData) out.add(MediaFrame(au.toByteArray(), auTs, auKey))
        au = ByteArrayOutputStream()
        auKey = false
        auHasData = false
    }
}

/** AAC mpeg4-generic (RFC 3640, modo AAC-hbr/lbr). Varios AU por paquete. */
class AacDepacketizer(fmtp: Map<String, String>) : Depacketizer {
    private val sizeLen = fmtp["sizelength"]?.toIntOrNull() ?: 13
    private val indexLen = fmtp["indexlength"]?.toIntOrNull() ?: 3
    private val indexDeltaLen = fmtp["indexdeltalength"]?.toIntOrNull() ?: 3

    override fun push(p: RtpPacket): List<MediaFrame> {
        val out = ArrayList<MediaFrame>(2)
        val b = p.buf
        val o = p.payloadOff
        if (p.payloadLen < 2) return out
        val headersBits = ((b[o].toInt() and 0xff) shl 8) or (b[o + 1].toInt() and 0xff)
        val headersBytes = (headersBits + 7) / 8
        val br = RawBits(b, o + 2)
        val sizes = mutableListOf<Int>()
        var used = 0
        var first = true
        while (used + sizeLen <= headersBits) {
            sizes.add(br.u(sizeLen))
            val il = if (first) indexLen else indexDeltaLen
            br.u(il)
            used += sizeLen + il
            first = false
        }
        var d = o + 2 + headersBytes
        val end = p.payloadOff + p.payloadLen
        for ((i, s) in sizes.withIndex()) {
            if (s <= 0 || d + s > end) break
            out.add(MediaFrame(b.copyOfRange(d, d + s), p.timestamp + i * 1024L, true))
            d += s
        }
        return out
    }

    /** Lector de bits sin quitar bytes de emulación. */
    private class RawBits(val d: ByteArray, var pos: Int) {
        private var bit = pos * 8
        fun u(n: Int): Int {
            var v = 0
            repeat(n) {
                val by = bit ushr 3
                val x = if (by < d.size) (d[by].toInt() ushr (7 - (bit and 7))) and 1 else 0
                v = (v shl 1) or x
                bit++
            }
            return v
        }
    }
}

/** G.711 A-law / µ-law → PCM 16 bits little-endian (sin pérdida respecto al original). */
class G711Depacketizer(private val alaw: Boolean) : Depacketizer {
    override fun push(p: RtpPacket): List<MediaFrame> {
        if (p.payloadLen <= 0) return emptyList()
        val pcm = ByteArray(p.payloadLen * 2)
        val tbl = if (alaw) G711.ALAW_TO_PCM else G711.ULAW_TO_PCM
        for (i in 0 until p.payloadLen) {
            val s = tbl[p.buf[p.payloadOff + i].toInt() and 0xff].toInt()
            pcm[i * 2] = s.toByte()
            pcm[i * 2 + 1] = (s shr 8).toByte()
        }
        return listOf(MediaFrame(pcm, p.timestamp, true))
    }
}

/** L16 (PCM big-endian en RTP) → little-endian. */
class L16Depacketizer : Depacketizer {
    override fun push(p: RtpPacket): List<MediaFrame> {
        val n = p.payloadLen and 1.inv()
        if (n <= 0) return emptyList()
        val pcm = ByteArray(n)
        var i = 0
        while (i < n) {
            pcm[i] = p.buf[p.payloadOff + i + 1]
            pcm[i + 1] = p.buf[p.payloadOff + i]
            i += 2
        }
        return listOf(MediaFrame(pcm, p.timestamp, true))
    }
}

object G711 {
    val ALAW_TO_PCM = ShortArray(256) { decodeAlaw(it) }
    val ULAW_TO_PCM = ShortArray(256) { decodeUlaw(it) }

    private fun decodeAlaw(v: Int): Short {
        var a = v xor 0x55
        val sign = a and 0x80
        val exp = (a and 0x70) ushr 4
        var mant = a and 0x0f
        var s = if (exp == 0) (mant shl 4) + 8 else ((mant shl 4) + 0x108) shl (exp - 1)
        return (if (sign != 0) s else -s).toShort()
    }

    private fun decodeUlaw(v: Int): Short {
        val u = v.inv() and 0xff
        val sign = u and 0x80
        val exp = (u ushr 4) and 0x07
        val mant = u and 0x0f
        val s = (((mant shl 3) + 0x84) shl exp) - 0x84
        return (if (sign != 0) -s else s).toShort()
    }

    /** Tablas lineal(14 bits) → G.711 con redondeo al nivel más cercano (mismo método que ffmpeg). */
    private fun buildTable(decode: ShortArray, mask: Int): ByteArray {
        val t = ByteArray(16384)
        var j = 1
        t[8192] = mask.toByte()
        for (i in 0 until 127) {
            val v1 = decode[i xor mask].toInt()
            val v2 = decode[(i + 1) xor mask].toInt()
            val v = (v1 + v2 + 4) shr 3
            while (j < v) {
                t[8192 - j] = (i xor (mask xor 0x80)).toByte()
                t[8192 + j] = (i xor mask).toByte()
                j++
            }
        }
        while (j < 8192) {
            t[8192 - j] = (127 xor (mask xor 0x80)).toByte()
            t[8192 + j] = (127 xor mask).toByte()
            j++
        }
        t[0] = t[1]
        return t
    }

    private val TO_ALAW by lazy { buildTable(ALAW_TO_PCM, 0xD5) }
    private val TO_ULAW by lazy { buildTable(ULAW_TO_PCM, 0xFF) }

    /** PCM 16 bits → µ-law (para hablar por la cámara). */
    fun linearToUlaw(pcm16: Int): Byte = TO_ULAW[(pcm16.coerceIn(-32768, 32767) + 32768) shr 2]

    /** PCM 16 bits → A-law. */
    fun linearToAlaw(pcm16: Int): Byte = TO_ALAW[(pcm16.coerceIn(-32768, 32767) + 32768) shr 2]
}
