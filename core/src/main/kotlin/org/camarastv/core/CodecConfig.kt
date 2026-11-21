package org.camarastv.core

import java.io.ByteArrayOutputStream

class VideoInfo(val width: Int, val height: Int)

/** Parámetros de H.264 y construcción del registro avcC que exige el contenedor. */
object H264Config {
    fun parseSps(sps: ByteArray): VideoInfo? = try {
        val r = BitReader(sps, 1)
        val profile = r.u(8)
        r.skip(16) // constraint flags + level
        r.ue() // sps id
        var chroma = 1
        if (profile in intArrayOf(100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135)) {
            chroma = r.ue()
            if (chroma == 3) r.skip(1)
            r.ue(); r.ue(); r.skip(1)
            if (r.u(1) == 1) {
                val n = if (chroma != 3) 8 else 12
                for (i in 0 until n) {
                    if (r.u(1) == 1) {
                        val size = if (i < 6) 16 else 64
                        var last = 8
                        var next = 8
                        for (j in 0 until size) {
                            if (next != 0) next = (last + r.se() + 256) % 256
                            if (next != 0) last = next
                        }
                    }
                }
            }
        }
        r.ue() // log2_max_frame_num
        val poc = r.ue()
        if (poc == 0) r.ue() else if (poc == 1) {
            r.skip(1); r.se(); r.se()
            val n = r.ue()
            repeat(n) { r.se() }
        }
        r.ue(); r.skip(1)
        val wMbs = r.ue() + 1
        val hMap = r.ue() + 1
        val frameMbsOnly = r.u(1)
        if (frameMbsOnly == 0) r.skip(1)
        r.skip(1)
        var cl = 0; var cr = 0; var ct = 0; var cb = 0
        if (r.u(1) == 1) { cl = r.ue(); cr = r.ue(); ct = r.ue(); cb = r.ue() }
        val subW = if (chroma == 1 || chroma == 2) 2 else 1
        val subH = if (chroma == 1) 2 else 1
        val cropX = if (chroma == 0) 1 else subW
        val cropY = (if (chroma == 0) 1 else subH) * (2 - frameMbsOnly)
        VideoInfo(wMbs * 16 - cropX * (cl + cr), (2 - frameMbsOnly) * hMap * 16 - cropY * (ct + cb))
    } catch (_: Exception) { null }

    fun avcC(sps: ByteArray, pps: ByteArray): ByteArray {
        val o = ByteArrayOutputStream()
        o.write(1); o.write(sps[1].toInt()); o.write(sps[2].toInt()); o.write(sps[3].toInt())
        o.write(0xFF) // longitud de NAL = 4 bytes
        o.write(0xE1); o.write(sps.size ushr 8); o.write(sps.size); o.write(sps)
        o.write(1); o.write(pps.size ushr 8); o.write(pps.size); o.write(pps)
        return o.toByteArray()
    }
}

/** Parámetros de H.265 y registro hvcC. */
object H265Config {
    class Sps(val info: VideoInfo, val ptl: ByteArray, val chroma: Int, val bitDepthLuma: Int, val bitDepthChroma: Int, val maxSubLayers: Int, val nested: Int)

    fun parseSps(sps: ByteArray): Sps? = try {
        val r = BitReader(sps, 2)
        val raw = r.bytes()
        r.skip(4)
        val maxSub = r.u(3) + 1
        val nested = r.u(1)
        val ptl = raw.copyOfRange(1, 13) // profile_tier_level general: 12 bytes alineados
        r.skip(96)
        val subProfile = BooleanArray(maxSub)
        val subLevel = BooleanArray(maxSub)
        for (i in 0 until maxSub - 1) { subProfile[i] = r.u(1) == 1; subLevel[i] = r.u(1) == 1 }
        if (maxSub > 1) for (i in maxSub - 1 until 8) r.skip(2)
        for (i in 0 until maxSub - 1) {
            if (subProfile[i]) r.skip(88)
            if (subLevel[i]) r.skip(8)
        }
        r.ue() // sps id
        val chroma = r.ue()
        if (chroma == 3) r.skip(1)
        var w = r.ue()
        var h = r.ue()
        if (r.u(1) == 1) {
            val subW = if (chroma == 1 || chroma == 2) 2 else 1
            val subH = if (chroma == 1) 2 else 1
            val l = r.ue(); val rr = r.ue(); val t = r.ue(); val b = r.ue()
            w -= subW * (l + rr); h -= subH * (t + b)
        }
        val bdl = r.ue() + 8
        val bdc = r.ue() + 8
        Sps(VideoInfo(w, h), ptl, chroma, bdl, bdc, maxSub, nested)
    } catch (_: Exception) { null }

    fun hvcC(vps: ByteArray, sps: ByteArray, pps: ByteArray): ByteArray? {
        val s = parseSps(sps) ?: return null
        val o = ByteArrayOutputStream()
        o.write(1)
        o.write(s.ptl, 0, 12) // profile_space/tier/idc, compat(4), constraint(6), level
        o.write(0xF0); o.write(0x00) // min_spatial_segmentation
        o.write(0xFC) // parallelismType
        o.write(0xFC or (s.chroma and 3))
        o.write(0xF8 or ((s.bitDepthLuma - 8) and 7))
        o.write(0xF8 or ((s.bitDepthChroma - 8) and 7))
        o.write(0); o.write(0) // avgFrameRate
        o.write((s.maxSubLayers shl 3) or (s.nested shl 2) or 3)
        o.write(3)
        for ((type, nal) in listOf(32 to vps, 33 to sps, 34 to pps)) {
            o.write(0x80 or type); o.write(0); o.write(1)
            o.write(nal.size ushr 8); o.write(nal.size); o.write(nal)
        }
        return o.toByteArray()
    }
}

/** Utilidades para AAC. */
object AacConfig {
    private val RATES = intArrayOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350)

    /** AudioSpecificConfig -> (frecuencia, canales). */
    fun parse(asc: ByteArray): Pair<Int, Int>? {
        if (asc.size < 2) return null
        val idx = ((asc[0].toInt() and 0x07) shl 1) or ((asc[1].toInt() and 0x80) ushr 7)
        val ch = (asc[1].toInt() ushr 3) and 0x0f
        val rate = if (idx < RATES.size) RATES[idx] else return null
        return rate to ch
    }
}
