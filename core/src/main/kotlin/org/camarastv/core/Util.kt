package org.camarastv.core

import java.security.MessageDigest

/** Registro centralizado. Todo mensaje pasa por [redact] para no filtrar contraseñas. */
object CoreLog {
    @Volatile
    var sink: (String) -> Unit = { System.err.println(it) }

    @Volatile
    var enabled = true

    fun i(tag: String, msg: String) {
        if (enabled) sink("$tag: ${redact(msg)}")
    }

    private val urlCred = Regex("(rtsps?://|https?://)[^@/\\s]*@")
    private val authHeader = Regex("(?i)(authorization:\\s*)[^\\r\\n]*")
    private val pwdTag = Regex("(?i)(<[^>]*Password[^>]*>)[^<]*(<)")

    fun redact(s: String): String =
        s.replace(urlCred, "$1***@")
            .replace(authHeader, "$1***")
            .replace(pwdTag, "$1***$2")
}

object Hex {
    fun of(b: ByteArray): String {
        val sb = StringBuilder(b.size * 2)
        for (x in b) {
            val v = x.toInt() and 0xff
            sb.append("0123456789abcdef"[v ushr 4]).append("0123456789abcdef"[v and 15])
        }
        return sb.toString()
    }

    fun parse(s: String): ByteArray {
        val t = s.trim()
        val out = ByteArray(t.length / 2)
        for (i in out.indices) out[i] = t.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        return out
    }
}

fun md5Hex(s: String): String = Hex.of(MessageDigest.getInstance("MD5").digest(s.toByteArray(Charsets.UTF_8)))

/** Base64 propio (java.util.Base64 no existe en Android < 8). */
object B64 {
    private const val A = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

    fun encode(d: ByteArray): String {
        val sb = StringBuilder((d.size + 2) / 3 * 4)
        var i = 0
        while (i < d.size) {
            val b0 = d[i].toInt() and 0xff
            val b1 = if (i + 1 < d.size) d[i + 1].toInt() and 0xff else 0
            val b2 = if (i + 2 < d.size) d[i + 2].toInt() and 0xff else 0
            sb.append(A[b0 ushr 2])
            sb.append(A[((b0 and 3) shl 4) or (b1 ushr 4)])
            sb.append(if (i + 1 < d.size) A[((b1 and 15) shl 2) or (b2 ushr 6)] else '=')
            sb.append(if (i + 2 < d.size) A[b2 and 63] else '=')
            i += 3
        }
        return sb.toString()
    }

    fun decode(s: String): ByteArray {
        val clean = s.filter { it != '=' && !it.isWhitespace() }
            .map { c -> if (c == '-') '+' else if (c == '_') '/' else c }
        val out = java.io.ByteArrayOutputStream(clean.size * 3 / 4)
        var buf = 0
        var bits = 0
        for (c in clean) {
            val v = A.indexOf(c)
            if (v < 0) continue
            buf = (buf shl 6) or v
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out.write((buf ushr bits) and 0xff)
            }
        }
        return out.toByteArray()
    }
}

/** Lector de bits para analizar SPS (exp-Golomb). Quita los bytes de prevención de emulación. */
class BitReader(raw: ByteArray, start: Int = 0) {
    private val d: ByteArray
    private var pos = 0 // en bits

    init {
        val o = java.io.ByteArrayOutputStream(raw.size)
        var zeros = 0
        for (i in start until raw.size) {
            val b = raw[i].toInt() and 0xff
            if (zeros >= 2 && b == 3) { zeros = 0; continue }
            if (b == 0) zeros++ else zeros = 0
            o.write(b)
        }
        d = o.toByteArray()
    }

    fun bytes(): ByteArray = d

    fun u(n: Int): Int {
        var v = 0
        repeat(n) {
            val byte = pos ushr 3
            if (byte >= d.size) throw IllegalStateException("fin de datos")
            val bit = (d[byte].toInt() ushr (7 - (pos and 7))) and 1
            v = (v shl 1) or bit
            pos++
        }
        return v
    }

    fun skip(n: Int) { pos += n }

    fun ue(): Int {
        var z = 0
        while (u(1) == 0) { z++; if (z > 31) throw IllegalStateException("exp-golomb inválido") }
        return if (z == 0) 0 else ((1 shl z) - 1 + u(z))
    }

    fun se(): Int {
        val k = ue()
        return if (k and 1 == 1) (k + 1) / 2 else -(k / 2)
    }
}

/** Desenrolla timestamps RTP de 32 bits a 64 bits. */
class TsUnwrapper {
    private var last = -1L
    private var acc = 0L

    fun unwrap(ts32: Long): Long {
        if (last < 0) { last = ts32; acc = ts32; return acc }
        var diff = ts32 - last
        if (diff > 0x7fffffffL) diff -= 0x100000000L
        if (diff < -0x80000000L) diff += 0x100000000L
        acc += diff
        last = ts32
        return acc
    }
}
