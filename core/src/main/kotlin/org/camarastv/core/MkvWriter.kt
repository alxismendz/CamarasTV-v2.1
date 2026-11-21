package org.camarastv.core

import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile

/** Descripción de una pista para el contenedor. */
class MkvTrack(
    val number: Int,
    val video: Boolean,
    val codecId: String,
    val codecPrivate: ByteArray?,
    val width: Int = 0,
    val height: Int = 0,
    val sampleRate: Int = 0,
    val channels: Int = 0,
    val bitDepth: Int = 0,
    val name: String? = null
)

/**
 * Escritor Matroska en "modo en vivo":
 * - Segment y Clusters se escriben con tamaño desconocido, así un archivo cortado
 *   (apagón, cierre forzado) sigue siendo reproducible.
 * - Al cerrar correctamente se rellenan tamaños, duración, índice (Cues) y SeekHead.
 * Tiempos en milisegundos (TimecodeScale = 1 ms).
 */
class MkvWriter(val file: File, private val tracks: List<MkvTrack>) : Closeable {
    private val out = BufferedOutputStream(FileOutputStream(file), 256 * 1024)
    private var pos = 0L
    private var segmentDataStart = 0L
    private var segmentSizePos = 0L
    private var voidPos = 0L
    private var durationPos = 0L
    private var infoPos = 0L
    private var tracksPos = 0L
    private var clusterStart = -1L
    private var clusterSizePos = -1L
    private var clusterTime = 0L
    private val clusters = mutableListOf<Pair<Long, Long>>() // (posición tamaño, inicio datos)
    private val cues = mutableListOf<Pair<Long, Long>>() // (tiempo, posición cluster relativa)
    private val lastTime = LongArray(tracks.maxOf { it.number } + 1) { Long.MIN_VALUE }
    private var maxTime = 0L
    private val hasVideo = tracks.any { it.video }
    var closed = false
        private set
    var bytesWritten = 0L
        private set

    init {
        write(ebmlHeader())
        // Segment de tamaño desconocido
        writeId(0x18538067)
        segmentSizePos = pos
        write(byteArrayOf(0x01, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte()))
        segmentDataStart = pos
        // Espacio reservado para SeekHead
        voidPos = pos
        write(voidElement(160))
        infoPos = pos
        val info = info()
        write(info.first)
        durationPos = infoPos + info.second
        tracksPos = pos
        write(tracksElement())
        out.flush()
    }

    /** Escribe un cuadro. t = tiempo en ms desde el inicio del archivo. */
    @Synchronized
    fun write(track: Int, tIn: Long, data: ByteArray, key: Boolean) {
        if (closed) return
        var t = if (tIn < 0) 0 else tIn
        val isVideo = tracks.firstOrNull { it.number == track }?.video == true
        // El vídeo puede llevar fotogramas B (tiempos de presentación desordenados): se respetan.
        // El audio debe ser estrictamente creciente.
        if (!isVideo && t <= lastTime[track]) t = lastTime[track] + 1
        lastTime[track] = t
        val needCluster = clusterStart < 0 ||
            (isVideo && key && t - clusterTime >= 500) ||
            (!hasVideo && t - clusterTime >= 5000) ||
            t - clusterTime > 30000 || t - clusterTime < -32000
        if (needCluster) startCluster(t, isVideo && key)
        val rel = (t - clusterTime).toInt()
        val hdr = ByteArrayOutputStream(16)
        hdr.write(0x80 or track) // número de pista (vint de 1 byte)
        hdr.write(rel ushr 8); hdr.write(rel)
        hdr.write(if (key) 0x80 else 0x00)
        val blockLen = hdr.size() + data.size
        writeId(0xA3)
        write(vint(blockLen.toLong()))
        write(hdr.toByteArray())
        write(data)
        if (t > maxTime) maxTime = t
    }

    private fun startCluster(t: Long, isKey: Boolean) {
        out.flush() // lo escrito hasta ahora queda en disco
        if (clusterSizePos >= 0) clusters.add(clusterSizePos to clusterStart)
        val cPos = pos
        writeId(0x1F43B675)
        clusterSizePos = pos
        write(byteArrayOf(0x01, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte()))
        clusterStart = pos
        clusterTime = t
        write(uintEl(0xE7, t))
        if (isKey || !hasVideo) cues.add(t to (cPos - segmentDataStart))
    }

    val durationMs: Long get() = maxTime

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        try {
            if (clusterSizePos >= 0) clusters.add(clusterSizePos to clusterStart)
            val cuesPos = pos
            if (cues.isNotEmpty()) write(cuesElement())
            val end = pos
            out.flush()
            out.close()
            RandomAccessFile(file, "rw").use { raf ->
                // tamaño de cada Cluster
                for ((i, c) in clusters.withIndex()) {
                    val next = if (i + 1 < clusters.size) clusters[i + 1].first - 4 else cuesPos
                    raf.seek(c.first)
                    raf.write(size8(next - c.second))
                }
                // tamaño del Segment
                raf.seek(segmentSizePos)
                raf.write(size8(end - segmentDataStart))
                // duración
                raf.seek(durationPos)
                raf.write(double8(maxTime.toDouble()))
                // SeekHead dentro del espacio reservado
                val sh = seekHead(infoPos - segmentDataStart, tracksPos - segmentDataStart, if (cues.isNotEmpty()) cuesPos - segmentDataStart else -1)
                val fill = 160 - sh.size
                if (fill >= 2) {
                    raf.seek(voidPos)
                    raf.write(sh)
                    raf.write(voidElement(fill))
                }
            }
        } catch (e: Exception) {
            try { out.close() } catch (_: Exception) {}
            CoreLog.i("MKV", "Cierre incompleto de ${file.name}: ${e.message} (el archivo sigue siendo reproducible)")
        }
    }

    // ---------- Elementos ----------

    private fun ebmlHeader(): ByteArray = master(
        0x1A45DFA3,
        uintEl(0x4286, 1), uintEl(0x42F7, 1), uintEl(0x42F2, 4), uintEl(0x42F3, 8),
        strEl(0x4282, "matroska"), uintEl(0x4287, 4), uintEl(0x4285, 2)
    )

    /** Devuelve el elemento Info y el desplazamiento del valor de Duration dentro de él. */
    private fun info(): Pair<ByteArray, Long> {
        val body = ByteArrayOutputStream()
        body.write(uintEl(0x2AD7B1, 1_000_000))
        body.write(strEl(0x4D80, "CamarasTV"))
        body.write(strEl(0x5741, "CamarasTV"))
        val durOffsetInBody = body.size() + 3 // ID (2) + tamaño (1)
        body.write(id(0x4489)); body.write(vint(8)); body.write(double8(0.0))
        val head = id(0x1549A966) + vint(body.size().toLong())
        return (head + body.toByteArray()) to (head.size + durOffsetInBody).toLong()
    }

    private fun tracksElement(): ByteArray {
        val entries = tracks.map { t ->
            val parts = mutableListOf(
                uintEl(0xD7, t.number.toLong()),
                uintEl(0x73C5, (t.number + 1000).toLong()),
                uintEl(0x83, if (t.video) 1 else 2),
                uintEl(0x9C, 0),
                strEl(0x86, t.codecId)
            )
            t.name?.let { parts.add(strEl(0x536E, it)) }
            t.codecPrivate?.let { parts.add(binEl(0x63A2, it)) }
            if (t.video) {
                if (t.width > 0 && t.height > 0) parts.add(master(0xE0, uintEl(0xB0, t.width.toLong()), uintEl(0xBA, t.height.toLong())))
            } else {
                val a = mutableListOf(floatEl(0xB5, t.sampleRate.toDouble()), uintEl(0x9F, t.channels.toLong()))
                if (t.bitDepth > 0) a.add(uintEl(0x6264, t.bitDepth.toLong()))
                parts.add(master(0xE1, *a.toTypedArray()))
            }
            master(0xAE, *parts.toTypedArray())
        }
        return master(0x1654AE6B, *entries.toTypedArray())
    }

    private fun cuesElement(): ByteArray {
        val track = tracks.firstOrNull { it.video }?.number ?: tracks.first().number
        val points = cues.map { (t, p) ->
            master(0xBB, uintEl(0xB3, t), master(0xB7, uintEl(0xF7, track.toLong()), uintEl(0xF1, p)))
        }
        return master(0x1C53BB6B, *points.toTypedArray())
    }

    private fun seekHead(info: Long, tracks: Long, cues: Long): ByteArray {
        val seeks = mutableListOf(
            master(0x4DBB, binEl(0x53AB, id(0x1549A966)), uintEl(0x53AC, info)),
            master(0x4DBB, binEl(0x53AB, id(0x1654AE6B)), uintEl(0x53AC, tracks))
        )
        if (cues >= 0) seeks.add(master(0x4DBB, binEl(0x53AB, id(0x1C53BB6B)), uintEl(0x53AC, cues)))
        return master(0x114D9B74, *seeks.toTypedArray())
    }

    private fun write(b: ByteArray) {
        out.write(b); pos += b.size; bytesWritten = pos
    }

    private fun writeId(v: Int) = write(id(v))

    companion object {
        fun id(v: Int): ByteArray = when {
            v >= 0x1000000 -> byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())
            v >= 0x10000 -> byteArrayOf((v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())
            v >= 0x100 -> byteArrayOf((v ushr 8).toByte(), v.toByte())
            else -> byteArrayOf(v.toByte())
        }

        fun vint(n: Long): ByteArray {
            var len = 1
            while (len < 8 && n >= (1L shl (7 * len)) - 1) len++
            val b = ByteArray(len)
            var v = n
            for (i in len - 1 downTo 0) { b[i] = (v and 0xff).toByte(); v = v ushr 8 }
            b[0] = (b[0].toInt() or (0x80 ushr (len - 1))).toByte()
            return b
        }

        fun size8(n: Long): ByteArray {
            val b = ByteArray(8)
            var v = n
            for (i in 7 downTo 0) { b[i] = (v and 0xff).toByte(); v = v ushr 8 }
            b[0] = 0x01
            return b
        }

        fun double8(d: Double): ByteArray {
            val bits = java.lang.Double.doubleToLongBits(d)
            return ByteArray(8) { i -> (bits ushr (56 - 8 * i)).toByte() }
        }

        fun uintEl(idv: Int, v: Long): ByteArray {
            var len = 1
            while (len < 8 && (v ushr (8 * len)) != 0L) len++
            val d = ByteArray(len) { i -> (v ushr (8 * (len - 1 - i))).toByte() }
            return id(idv) + vint(len.toLong()) + d
        }

        fun strEl(idv: Int, s: String): ByteArray {
            val d = s.toByteArray(Charsets.UTF_8)
            return id(idv) + vint(d.size.toLong()) + d
        }

        fun binEl(idv: Int, d: ByteArray): ByteArray = id(idv) + vint(d.size.toLong()) + d

        fun floatEl(idv: Int, v: Double): ByteArray = id(idv) + vint(8) + double8(v)

        fun master(idv: Int, vararg children: ByteArray): ByteArray {
            val o = ByteArrayOutputStream()
            children.forEach { o.write(it) }
            return id(idv) + vint(o.size().toLong()) + o.toByteArray()
        }

        /** Elemento Void que ocupa exactamente [total] bytes. */
        fun voidElement(total: Int): ByteArray {
            // ID (1) + tamaño en 8 bytes + datos
            val dataLen = total - 9
            return if (dataLen >= 0) byteArrayOf(0xEC.toByte()) + size8(dataLen.toLong()) + ByteArray(dataLen)
            else byteArrayOf(0xEC.toByte(), (0x80 or (total - 2)).toByte()) + ByteArray(total - 2)
        }
    }
}
