package org.camarastv.core

import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.Random
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Dirección RTSP sin credenciales. */
data class RtspEndpoint(val host: String, val port: Int, val path: String) {
    val url: String get() = "rtsp://${if (host.contains(':')) "[$host]" else host}:$port${if (path.startsWith("/") || path.isEmpty()) path else "/$path"}"

    companion object {
        /** Acepta "rtsp://[usuario:clave@]host[:puerto]/ruta". Devuelve también las credenciales si venían. */
        fun parse(url: String): Triple<RtspEndpoint, String?, String?>? {
            val m = Regex("(?i)^rtsps?://(?:([^:@/]*)(?::([^@/]*))?@)?(\\[[^]]+]|[^:/]+)(?::(\\d+))?(/.*)?$").find(url.trim()) ?: return null
            val host = m.groupValues[3].trim('[', ']')
            val port = m.groupValues[4].toIntOrNull() ?: 554
            val path = m.groupValues[5].ifEmpty { "/" }
            val u = m.groupValues[1].ifEmpty { null }?.let { java.net.URLDecoder.decode(it, "UTF-8") }
            val p = m.groupValues[2].ifEmpty { null }?.let { java.net.URLDecoder.decode(it, "UTF-8") }
            return Triple(RtspEndpoint(host, port, path), u, p)
        }
    }
}

enum class RecState { CONNECTING, RECORDING, RETRYING, AUTH_ERROR, STOPPED }

enum class AudioStatus { RECORDING, DISABLED, NO_AUDIO, UNSUPPORTED, UNKNOWN }

class StreamInfo(
    val videoCodec: String?,
    val width: Int,
    val height: Int,
    val audioCodec: String?,
    val audioStatus: AudioStatus,
    val server: String?,
    /** Diagnóstico: pistas que anunció la cámara y cuáles se graban (sin datos sensibles). */
    val tracks: String = ""
) {
    fun audioText(): String = when (audioStatus) {
        AudioStatus.RECORDING -> "con audio (${audioCodec})"
        AudioStatus.DISABLED -> "audio desactivado" + (audioCodec?.let { " (la cámara envía $it)" } ?: "")
        AudioStatus.NO_AUDIO -> "la cámara no envía audio"
        AudioStatus.UNSUPPORTED -> "audio $audioCodec no compatible: solo vídeo"
        AudioStatus.UNKNOWN -> "audio: desconocido"
    }

    fun videoText(): String = (videoCodec ?: "?") + if (width > 0) " ${width}x$height" else ""
}

interface RecorderListener {
    fun onState(state: RecState, detail: String) {}
    fun onStreamInfo(info: StreamInfo) {}
    fun onFileOpened(file: File) {}
    fun onFileClosed(file: File) {}
    /** Fallos seguidos de red (la cámara no responde): sirve para relocalizarla si cambió de IP. */
    fun onUnreachable(consecutive: Int) {}
}

class RecorderConfig(
    val name: String,
    /** Se consulta en cada conexión: permite cambiar la IP si la cámara se relocaliza. */
    val endpoint: () -> RtspEndpoint,
    val user: String,
    val password: String,
    val tcp: Boolean = true,
    val recordAudio: Boolean = true,
    val outputDir: File,
    val segmentMs: Long = 10 * 60_000L
)

/**
 * Graba una cámara a archivos MKV segmentados.
 * Cada instancia usa su propio hilo y sus propios sockets con tiempos de espera,
 * de modo que una cámara con problemas no bloquea a las demás.
 */
class CameraRecorder(private val cfg: RecorderConfig, private val listener: RecorderListener) {

    companion object {
        private const val ESTIMATOR_MS = 1000L
    }

    /** Edad de la sesión actual y modo de sincronía (los usa la apertura del primer archivo). */
    private var sessionAgeMs = 0L
    private var syncByRtpInfo = false

    @Volatile private var running = false
    private var thread: Thread? = null
    @Volatile private var client: RtspClient? = null
    private val udpSockets = mutableListOf<DatagramSocket>()
    private val lock = Object()

    @Volatile var lastInfo: StreamInfo? = null
        private set
    @Volatile var currentFile: File? = null
        private set
    @Volatile var lastError: String = ""
        private set

    fun start() {
        if (running) return
        running = true
        thread = Thread({ loop() }, "rec-${cfg.name}").apply { isDaemon = true; start() }
    }

    fun stop(waitMs: Long = 4000) {
        running = false
        synchronized(lock) { lock.notifyAll() }
        closeNetwork()
        thread?.join(waitMs)
        thread = null
    }

    private fun closeNetwork() {
        try { client?.close() } catch (_: Exception) {}
        synchronized(udpSockets) { udpSockets.forEach { try { it.close() } catch (_: Exception) {} } }
    }

    private fun loop() {
        var failures = 0
        var unreachable = 0
        while (running) {
            listener.onState(RecState.CONNECTING, "Conectando…")
            var waitMs: Long
            try {
                session()
                failures = 0
                waitMs = 1000
            } catch (e: RtspException) {
                if (!running) break
                failures++
                lastError = e.message ?: "error"
                when (e.kind) {
                    FailKind.AUTH -> {
                        listener.onState(RecState.AUTH_ERROR, lastError)
                        waitMs = 60_000 // evitar bloqueos de cuenta por intentos repetidos
                    }
                    FailKind.NOT_FOUND, FailKind.UNSUPPORTED -> {
                        listener.onState(RecState.RETRYING, lastError)
                        waitMs = 60_000
                    }
                    FailKind.UNREACHABLE -> {
                        unreachable++
                        listener.onState(RecState.RETRYING, lastError)
                        listener.onUnreachable(unreachable)
                        waitMs = backoff(failures)
                    }
                    else -> {
                        listener.onState(RecState.RETRYING, lastError)
                        waitMs = backoff(failures)
                    }
                }
                if (e.kind != FailKind.UNREACHABLE) unreachable = 0
            } catch (e: Exception) {
                if (!running) break
                failures++
                lastError = e.message ?: e.javaClass.simpleName
                listener.onState(RecState.RETRYING, lastError)
                waitMs = backoff(failures)
            } finally {
                closeFiles()
                closeNetwork()
                client = null
                synchronized(udpSockets) { udpSockets.clear() }
            }
            if (running) synchronized(lock) { try { lock.wait(waitMs) } catch (_: InterruptedException) {} }
        }
        listener.onState(RecState.STOPPED, "Detenido")
    }

    private fun backoff(n: Int): Long = when {
        n <= 1 -> 3_000L
        n == 2 -> 5_000L
        n == 3 -> 10_000L
        n == 4 -> 20_000L
        else -> 30_000L
    }

    // ---------- Pistas ----------

    private inner class Track(
        val media: SdpMedia,
        val number: Int,
        val video: Boolean,
        val dep: Depacketizer,
        val clock: Int
    ) {
        val unwrap = TsUnwrapper()
        var anchorExt: Long? = null // con RTP-Info
        var firstExt: Long? = null
        var arrivalOffsetMs = Long.MAX_VALUE
        var bornAt = 0L
        var rtpChannel = -1
        var rtcpChannel = -1
        var ssrc = 0L
        var lastSeq = -1

        fun mediaMs(rtpTs: Long, nowMs: Long, useRtpInfo: Boolean): Long {
            val ext = unwrap.unwrap(rtpTs)
            if (useRtpInfo && anchorExt != null) return (ext - anchorExt!!) * 1000 / clock
            val f = firstExt ?: ext.also { firstExt = it; bornAt = nowMs }
            val rel = (ext - f) * 1000 / clock
            // Estimador de retardo mínimo durante el primer segundo; después queda fijo
            if (nowMs - bornAt < ESTIMATOR_MS || arrivalOffsetMs == Long.MAX_VALUE) {
                val off = nowMs - rel
                if (off < arrivalOffsetMs) arrivalOffsetMs = off
            }
            return rel + arrivalOffsetMs
        }
    }

    private var tracks = listOf<Track>()
    private var sps: ByteArray? = null
    private var pps: ByteArray? = null
    private var vps: ByteArray? = null
    private var videoCodec: String? = null
    private var width = 0
    private var height = 0

    // ---------- Archivos ----------

    private class Open(val w: MkvWriter, val startMs: Long, val openedAt: Long, val hasAudio: Boolean)

    private var cur: Open? = null
    private var prev: Open? = null
    private var prevCloseAt = 0L
    private var audioTrack: Track? = null
    private var videoTrack: Track? = null
    private val nameFmt = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)

    private fun closeFiles() {
        prev?.let { closeWriter(it) }
        prev = null
        cur?.let { closeWriter(it) }
        cur = null
        currentFile = null
    }

    private fun closeWriter(o: Open) {
        try { o.w.close() } catch (_: Exception) {}
        if (o.w.durationMs < 1000 && o.w.bytesWritten < 64 * 1024) o.w.file.delete() else listener.onFileClosed(o.w.file)
    }

    private fun openFile(startMs: Long): Open? {
        val mkTracks = mutableListOf<MkvTrack>()
        videoTrack?.let { vt ->
            val cp: ByteArray?
            val id: String
            if (videoCodec == "H265") {
                val v = vps; val s = sps; val p = pps
                if (v == null || s == null || p == null) return null
                cp = H265Config.hvcC(v, s, p) ?: return null
                id = "V_MPEGH/ISO/HEVC"
                H265Config.parseSps(s)?.info?.let { width = it.width; height = it.height }
            } else {
                val s = sps; val p = pps
                if (s == null || p == null) return null
                cp = H264Config.avcC(s, p)
                id = "V_MPEG4/ISO/AVC"
                H264Config.parseSps(s)?.let { width = it.width; height = it.height }
            }
            mkTracks.add(MkvTrack(vt.number, true, id, cp, width, height, name = "Video"))
        }
        audioTrack?.let { at ->
            when (at.media.codec) {
                "MPEG4-GENERIC" -> {
                    val asc = at.media.params["config"]?.let { Hex.parse(it) }
                    val (rate, ch) = asc?.let { AacConfig.parse(it) } ?: (at.media.clockRate to at.media.channels)
                    mkTracks.add(MkvTrack(at.number, false, "A_AAC", asc, sampleRate = rate, channels = ch, name = "Audio"))
                }
                else -> mkTracks.add(
                    MkvTrack(at.number, false, "A_PCM/INT/LIT", null, sampleRate = at.clock, channels = at.media.channels.coerceAtLeast(1), bitDepth = 16, name = "Audio")
                )
            }
        }
        cfg.outputDir.mkdirs()
        var f = File(cfg.outputDir, nameFmt.format(Date()) + ".mkv")
        var i = 1
        while (f.exists()) { f = File(cfg.outputDir, nameFmt.format(Date()) + "_$i.mkv"); i++ }
        val w = MkvWriter(f, mkTracks)
        currentFile = f
        listener.onFileOpened(f)
        return Open(w, startMs, System.currentTimeMillis(), audioTrack != null)
    }

    private fun onVideo(ms: Long, fr: MediaFrame) {
        val now = System.currentTimeMillis()
        val c = cur
        if (c == null) {
            if (!fr.key) return
            // Con sincronía por llegada, esperar a que el estimador quede fijo
            if (!syncByRtpInfo && sessionAgeMs < ESTIMATOR_MS + 200) return
            cur = openFile(ms) ?: return
            listener.onState(RecState.RECORDING, "Grabando")
        } else if (fr.key && now - c.openedAt >= cfg.segmentMs) {
            // Cambio de archivo en el fotograma clave, sin cortar la conexión
            prev?.let { closeWriter(it) }
            prev = c
            prevCloseAt = now + 2000 // el audio que llegue tarde aún va al archivo anterior
            cur = openFile(ms) ?: return
        }
        val o = cur ?: return
        o.w.write(videoTrack!!.number, ms - o.startMs, fr.data, fr.key)
    }

    private fun onAudio(ms: Long, fr: MediaFrame) {
        val now = System.currentTimeMillis()
        if (videoTrack == null) { // cámara solo de audio
            val c = cur
            if (c == null) { cur = openFile(ms) ?: return; listener.onState(RecState.RECORDING, "Grabando (solo audio)") }
            else if (now - c.openedAt >= cfg.segmentMs) { closeWriter(c); cur = openFile(ms) ?: return }
        }
        val c = cur
        val p = prev
        val target = when {
            c != null && ms >= c.startMs -> c
            p != null && ms >= p.startMs -> p
            else -> null
        } ?: return
        target.w.write(audioTrack!!.number, ms - target.startMs, fr.data, true)
    }

    private fun housekeeping() {
        val p = prev
        if (p != null && System.currentTimeMillis() >= prevCloseAt) {
            closeWriter(p); prev = null
        }
    }

    // ---------- Sesión RTSP ----------

    private fun session() {
        val ep = cfg.endpoint()
        val c = RtspClient(ep.host, ep.port, cfg.user, cfg.password)
        client = c
        c.connect()
        val url = ep.url
        var keepAliveMethod = "OPTIONS"
        var server: String? = null
        try {
            val o = c.options(url)
            server = o.header("Server")
            if (o.header("Public")?.contains("GET_PARAMETER", true) == true) keepAliveMethod = "GET_PARAMETER"
        } catch (e: RtspException) {
            if (e.kind == FailKind.AUTH) throw e // algunas cámaras ya piden clave en OPTIONS
        }
        val (sdp, base) = c.describe(url)

        val v = sdp.videos.firstOrNull { it.codec == "H264" || it.codec == "H265" }
        val anyVideo = sdp.videos.firstOrNull()
        if (v == null && anyVideo != null) throw RtspException("Vídeo ${anyVideo.codec} no compatible (se necesita H.264 o H.265)", FailKind.UNSUPPORTED)
        val supportedAudio = setOf("PCMA", "PCMU", "MPEG4-GENERIC", "L16")
        // OJO: "sendonly" en el SDP de la cámara significa que la cámara ENVÍA: es el audio normal.
        val recvAudios = sdp.cameraAudios
        val a = recvAudios.firstOrNull { it.codec in supportedAudio }
        val audioStatus: AudioStatus
        val audioCodecText: String?
        when {
            recvAudios.isEmpty() -> { audioStatus = AudioStatus.NO_AUDIO; audioCodecText = null }
            a == null -> { audioStatus = AudioStatus.UNSUPPORTED; audioCodecText = recvAudios.first().codec }
            !cfg.recordAudio -> { audioStatus = AudioStatus.DISABLED; audioCodecText = describeAudio(a) }
            else -> { audioStatus = AudioStatus.RECORDING; audioCodecText = describeAudio(a) }
        }
        if (v == null && (a == null || !cfg.recordAudio)) throw RtspException("La transmisión no tiene vídeo ni audio grabable", FailKind.UNSUPPORTED)

        sps = null; pps = null; vps = null
        val list = mutableListOf<Track>()
        if (v != null) {
            videoCodec = v.codec
            val p = v.params
            if (v.codec == "H264") {
                p["sprop-parameter-sets"]?.split(',')?.forEach { b64 ->
                    val nal = B64.decode(b64)
                    if (nal.isNotEmpty()) when (nal[0].toInt() and 0x1f) { 7 -> sps = nal; 8 -> pps = nal }
                }
            } else {
                p["sprop-vps"]?.let { vps = B64.decode(it) }
                p["sprop-sps"]?.let { sps = B64.decode(it) }
                p["sprop-pps"]?.let { pps = B64.decode(it) }
            }
            val dep: Depacketizer = if (v.codec == "H264") H264Depacketizer { t, nal -> if (t == 7) sps = nal else pps = nal }
            else H265Depacketizer { t, nal -> when (t) { 32 -> vps = nal; 33 -> sps = nal; 34 -> pps = nal } }
            list.add(Track(v, 1, true, dep, v.clockRate))
            sps?.let { s -> (if (v.codec == "H264") H264Config.parseSps(s) else H265Config.parseSps(s)?.info)?.let { width = it.width; height = it.height } }
        } else videoCodec = null
        if (a != null && cfg.recordAudio) {
            val dep: Depacketizer = when (a.codec) {
                "PCMA" -> G711Depacketizer(true)
                "PCMU" -> G711Depacketizer(false)
                "L16" -> L16Depacketizer()
                else -> AacDepacketizer(a.params)
            }
            list.add(Track(a, if (v != null) 2 else 1, false, dep, a.clockRate))
        }
        tracks = list
        videoTrack = list.firstOrNull { it.video }
        audioTrack = list.firstOrNull { !it.video }

        // SETUP
        val queue = LinkedBlockingQueue<Pair<Int, ByteArray>>(4096)
        for ((i, t) in list.withIndex()) {
            val trackUrl = Sdp.resolve(base, t.media.control)
            if (cfg.tcp) {
                val s = c.setupTcp(trackUrl, i * 2)
                t.rtpChannel = s.rtpChannel; t.rtcpChannel = s.rtcpChannel
            } else {
                val (rtp, rtcp) = openUdpPair()
                val s = c.setupUdp(trackUrl, rtp.localPort, rtcp.localPort)
                t.rtpChannel = i * 2; t.rtcpChannel = i * 2 + 1
                val dst = InetSocketAddress(s.serverHost ?: ep.host, s.serverRtcpPort)
                startUdpReader(rtp, t.rtpChannel, queue)
                startUdpReader(rtcp, t.rtcpChannel, queue)
                // "Perforar" el camino con un paquete vacío hacia el servidor
                try { rtcp.send(DatagramPacket(ByteArray(8), 8, dst)) } catch (_: Exception) {}
            }
        }
        val playResp = c.play(url)
        val rtpInfo = RtspClient.parseRtpInfo(playResp.header("RTP-Info"))
        for (t in list) {
            val ctl = Sdp.resolve(base, t.media.control)
            val m = rtpInfo.firstOrNull { (u, _) -> u == ctl || ctl.endsWith(u) || u.endsWith(t.media.control ?: "\u0000") }
            if (m != null) t.anchorExt = t.unwrap.unwrap(m.second)
        }
        val useRtpInfo = list.all { it.anchorExt != null }
        syncByRtpInfo = useRtpInfo

        val diag = sdp.media.joinToString("; ") { m ->
            val used = list.any { it.media === m }
            m.describe() + when {
                used -> " → se graba"
                m.isBackchannel -> " → canal para hablar"
                m.type == "audio" && !cfg.recordAudio -> " → audio desactivado"
                else -> " → no se usa"
            }
        }
        lastInfo = StreamInfo(videoCodec, width, height, audioCodecText, audioStatus, server, diag)
        listener.onStreamInfo(lastInfo!!)
        CoreLog.i("REC", "${cfg.name}: ${lastInfo!!.videoText()} · ${lastInfo!!.audioText()} · sincronía ${if (useRtpInfo) "RTP-Info" else "por llegada"} · pistas: $diag")

        // Recepción
        val started = System.nanoTime()
        fun nowMs() = (System.nanoTime() - started) / 1_000_000
        var lastMedia = nowMs()
        var lastKeepAlive = nowMs()
        var lastRr = nowMs()
        val keepEvery = (c.sessionTimeoutSec * 1000L * 6 / 10).coerceIn(5_000, 30_000)
        val mySsrc = Random().nextInt().toLong() and 0xffffffffL

        val handle: (Int, ByteArray, Int) -> Unit = handle@{ ch, buf, len ->
            val t = list.firstOrNull { it.rtpChannel == ch } ?: return@handle
            val p = RtpPacket.parse(buf, len) ?: return@handle
            // No se filtra por tipo de payload: algunas cámaras envían un PT distinto al del SDP.
            // El canal (TCP) o el puerto (UDP) ya identifican la pista.
            if (p.pt >= 72 && p.pt <= 76) return@handle // RTCP colado en el canal RTP
            t.ssrc = p.ssrc
            lastMedia = nowMs()
            sessionAgeMs = lastMedia
            for (fr in t.dep.push(p)) {
                val ms = t.mediaMs(fr.rtpTs, nowMs(), useRtpInfo)
                if (t.video) onVideo(ms, fr) else onAudio(ms, fr)
            }
        }

        if (cfg.tcp) {
            c.onInterleaved = handle
            while (running) {
                c.readNext()
                val n = nowMs()
                if (n - lastKeepAlive > keepEvery) { send(c, keepAliveMethod, url); lastKeepAlive = n }
                if (n - lastRr > 5000) { sendRr(c, list, mySsrc); lastRr = n }
                if (n - lastMedia > 15_000) throw RtspException("Sin vídeo de la cámara (15 s)", FailKind.TIMEOUT)
                housekeeping()
            }
        } else {
            // En UDP el canal RTSP solo se drena en otro hilo
            val drain = Thread({ try { while (running) c.readNext() } catch (_: Exception) {} }, "rtsp-drain").apply { isDaemon = true; start() }
            while (running) {
                val item = queue.poll(1, TimeUnit.SECONDS)
                if (item != null) handle(item.first, item.second, item.second.size)
                val n = nowMs()
                if (n - lastKeepAlive > keepEvery) { send(c, keepAliveMethod, url); lastKeepAlive = n }
                if (n - lastMedia > 15_000) throw RtspException("Sin vídeo de la cámara por UDP (15 s). Prueba TCP.", FailKind.TIMEOUT)
                housekeeping()
            }
            drain.interrupt()
        }
        c.teardown(url)
    }

    private fun send(c: RtspClient, method: String, url: String) {
        if (method == "GET_PARAMETER") c.sendAsync("GET_PARAMETER", url) else c.keepAlive(url)
    }

    /** RTCP Receiver Report vacío: algunas cámaras cierran la sesión si no reciben RTCP. */
    private fun sendRr(c: RtspClient, list: List<Track>, ssrc: Long) {
        val rr = byteArrayOf(0x80.toByte(), 201.toByte(), 0, 1, (ssrc ushr 24).toByte(), (ssrc ushr 16).toByte(), (ssrc ushr 8).toByte(), ssrc.toByte())
        for (t in list) try { c.sendInterleaved(t.rtcpChannel, rr, 0, rr.size) } catch (_: Exception) {}
    }

    private fun describeAudio(a: SdpMedia): String = when (a.codec) {
        "PCMA" -> "G.711 A-law ${a.clockRate / 1000} kHz"
        "PCMU" -> "G.711 µ-law ${a.clockRate / 1000} kHz"
        "MPEG4-GENERIC" -> "AAC"
        "L16" -> "PCM ${a.clockRate / 1000} kHz"
        else -> a.codec
    }

    private fun openUdpPair(): Pair<DatagramSocket, DatagramSocket> {
        val r = Random()
        repeat(20) {
            val base = 20000 + r.nextInt(10000) * 2
            try {
                val a = DatagramSocket(base)
                try {
                    val b = DatagramSocket(base + 1)
                    a.receiveBufferSize = 1024 * 1024
                    synchronized(udpSockets) { udpSockets.add(a); udpSockets.add(b) }
                    return a to b
                } catch (e: Exception) { a.close() }
            } catch (_: Exception) {}
        }
        throw RtspException("No hay puertos UDP libres", FailKind.PROTOCOL)
    }

    private fun startUdpReader(s: DatagramSocket, channel: Int, q: LinkedBlockingQueue<Pair<Int, ByteArray>>) {
        Thread({
            val buf = ByteArray(65536)
            val pk = DatagramPacket(buf, buf.size)
            try {
                while (running && !s.isClosed) {
                    s.receive(pk)
                    q.offer(channel to buf.copyOf(pk.length))
                }
            } catch (_: Exception) {}
        }, "udp-$channel").apply { isDaemon = true; start() }
    }
}
