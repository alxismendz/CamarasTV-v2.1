// Servidor RTSP de PRUEBA (solo para el banco de pruebas, no forma parte de la app).
// Reenvía paquetes RTP generados por ffmpeg (UDP local) a clientes RTSP por TCP o UDP,
// con autenticación Digest, RTP-Info opcional y un canal de retorno ONVIF simulado.
package bench

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList

class BenchSource(
    val path: String,
    val sdpFile: File,
    val udpPorts: List<Int>,
    val rtpInfo: Boolean = true,
    val backchannel: Boolean = false,
    val stripSprop: Boolean = false,
    /** Dirección "sendonly" declarada a nivel de sesión en vez de por pista. */
    val sessionSendonly: Boolean = false
)

class TestRtspServer(
    private val port: Int,
    private val sources: List<BenchSource>,
    private val user: String,
    private val pass: String,
    private val backchannelOut: File? = null,
    private val bindIp: String = "127.0.0.1",
    private val relayMedia: Boolean = true
) {
    private var server: ServerSocket? = null
    private val sessions = CopyOnWriteArrayList<Sess>()
    private val udpThreads = mutableListOf<DatagramSocket>()
    @Volatile var running = false
    @Volatile var backchannelPackets = 0
    // Último seq/timestamp RTP visto por pista (para RTP-Info)
    private val lastTs = HashMap<String, Long>()

    fun start() {
        running = true
        val ss = ServerSocket()
        ss.reuseAddress = true
        ss.bind(InetSocketAddress(InetAddress.getByName(bindIp), port))
        server = ss
        Thread({
            try { while (running) { val s = ss.accept(); val se = Sess(s); sessions.add(se); Thread(se::run, "srv-sess").apply { isDaemon = true; start() } } } catch (_: Exception) {}
        }, "srv-accept").apply { isDaemon = true; start() }
        if (relayMedia) for (src in sources) src.udpPorts.forEachIndexed { i, p ->
            val ds = DatagramSocket(InetSocketAddress(InetAddress.getByName("127.0.0.1"), p))
            synchronized(udpThreads) { udpThreads.add(ds) }
            Thread({
                val buf = ByteArray(65536)
                val pk = DatagramPacket(buf, buf.size)
                try {
                    while (running) {
                        ds.receive(pk)
                        val len = pk.length
                        if (len >= 12) synchronized(lastTs) {
                            lastTs["${src.path}#$i"] = ((buf[4].toLong() and 0xff) shl 24) or ((buf[5].toLong() and 0xff) shl 16) or ((buf[6].toLong() and 0xff) shl 8) or (buf[7].toLong() and 0xff)
                        }
                        for (s in sessions) s.forward(src.path, i, buf, len)
                    }
                } catch (_: Exception) {}
            }, "srv-udp-$p").apply { isDaemon = true; start() }
        }
    }

    /** Simula que la cámara se apaga: cierra todo. */
    fun stop() {
        running = false
        try { server?.close() } catch (_: Exception) {}
        sessions.forEach { it.close() }
        sessions.clear()
        synchronized(udpThreads) { udpThreads.forEach { it.close() }; udpThreads.clear() }
    }

    private fun md5(s: String) = MessageDigest.getInstance("MD5").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

    private inner class Sess(val sock: Socket) {
        val inp: InputStream = BufferedInputStream(sock.getInputStream())
        val out: OutputStream = sock.getOutputStream()
        val nonce = java.util.UUID.randomUUID().toString().replace("-", "")
        var src: BenchSource? = null
        val tcpChannel = HashMap<Int, Int>() // track -> canal
        val udpDest = HashMap<Int, InetSocketAddress>()
        var udpOut: DatagramSocket? = null
        var backChannel = -1
        @Volatile var playing = false
        var backFile: FileOutputStream? = null

        fun close() { try { sock.close() } catch (_: Exception) {}; try { backFile?.close() } catch (_: Exception) {} }

        fun forward(path: String, track: Int, buf: ByteArray, len: Int) {
            if (!playing || src?.path != path) return
            try {
                val ch = tcpChannel[track]
                if (ch != null) synchronized(out) {
                    out.write(byteArrayOf('$'.code.toByte(), ch.toByte(), (len ushr 8).toByte(), len.toByte()))
                    out.write(buf, 0, len); out.flush()
                }
                udpDest[track]?.let { udpOut?.send(DatagramPacket(buf, len, it)) }
            } catch (_: Exception) { close() }
        }

        fun readLine(first: Int): String {
            val o = ByteArrayOutputStream(); if (first >= 0) o.write(first)
            while (true) { val b = inp.read(); if (b < 0) throw java.io.EOFException(); if (b == '\n'.code) break; if (b != '\r'.code) o.write(b) }
            return String(o.toByteArray())
        }

        fun run() {
            try {
                while (true) {
                    val b = inp.read()
                    if (b < 0) break
                    if (b == '$'.code) {
                        val ch = inp.read(); val len = (inp.read() shl 8) or inp.read()
                        val d = ByteArray(len); var n = 0
                        while (n < len) { val r = inp.read(d, n, len - n); if (r < 0) return; n += r }
                        if (ch == backChannel && len > 12) {
                            backchannelPackets++
                            backFile?.write(d, 12, len - 12)
                        }
                        continue
                    }
                    val start = readLine(b)
                    val h = HashMap<String, String>()
                    while (true) { val l = readLine(-1); if (l.isEmpty()) break; h[l.substringBefore(':').trim().lowercase()] = l.substringAfter(':').trim() }
                    handle(start, h)
                }
            } catch (_: Exception) {} finally { close(); sessions.remove(this) }
        }

        fun reply(cseq: String?, status: String, headers: List<String> = emptyList(), body: String = "") {
            val sb = StringBuilder("RTSP/1.0 $status\r\nCSeq: $cseq\r\nServer: BenchCam/1.0\r\n")
            headers.forEach { sb.append(it).append("\r\n") }
            if (body.isNotEmpty()) sb.append("Content-Length: ${body.toByteArray().size}\r\n")
            sb.append("\r\n").append(body)
            synchronized(out) { out.write(sb.toString().toByteArray()); out.flush() }
        }

        fun authorized(method: String, h: Map<String, String>): Boolean {
            val a = h["authorization"] ?: return false
            if (!a.startsWith("Digest")) return false
            val p = Regex("(\\w+)=\"?([^\",]*)\"?").findAll(a.substring(6)).associate { it.groupValues[1] to it.groupValues[2] }
            if (p["username"] != user || p["nonce"] != nonce) return false
            val ha1 = md5("$user:Bench:$pass")
            val ha2 = md5("$method:${p["uri"]}")
            val expected = if (p["qop"] != null) md5("$ha1:$nonce:${p["nc"]}:${p["cnonce"]}:${p["qop"]}:$ha2") else md5("$ha1:$nonce:$ha2")
            return expected == p["response"]
        }

        fun handle(start: String, h: Map<String, String>) {
            val parts = start.split(' ')
            val method = parts[0]; val url = parts.getOrElse(1) { "" }
            val cseq = h["cseq"]
            if (method == "OPTIONS" && h["session"] == null) {
                reply(cseq, "200 OK", listOf("Public: OPTIONS, DESCRIBE, SETUP, PLAY, TEARDOWN, GET_PARAMETER")); return
            }
            if (!authorized(method, h)) {
                reply(cseq, "401 Unauthorized", listOf("WWW-Authenticate: Digest realm=\"Bench\", nonce=\"$nonce\", qop=\"auth\"")); return
            }
            val path = url.substringAfter("://").substringAfter('/', "").let { "/$it" }
            when (method) {
                "OPTIONS", "GET_PARAMETER" -> reply(cseq, "200 OK", listOf("Session: 12345678"))
                "DESCRIBE" -> {
                    val s = sources.firstOrNull { path == it.path || path.startsWith(it.path + "/") }
                    if (s == null) { reply(cseq, "404 Not Found"); return }
                    val wantBack = h["require"]?.contains("backchannel") == true
                    if (wantBack && !s.backchannel) { reply(cseq, "551 Option not supported", listOf("Unsupported: www.onvif.org/ver20/backchannel")); return }
                    src = s
                    reply(cseq, "200 OK", listOf("Content-Type: application/sdp", "Content-Base: rtsp://127.0.0.1:$port${s.path}/"), buildSdp(s, wantBack))
                }
                "SETUP" -> {
                    val s = src ?: run { reply(cseq, "455 Method Not Valid in This State"); return }
                    val ctl = url.substringAfterLast('/')
                    val t = h["transport"] ?: ""
                    if (ctl == "trackID=back") {
                        backChannel = Regex("interleaved=(\\d+)").find(t)?.groupValues?.get(1)?.toInt() ?: 10
                        backchannelOut?.let { backFile = FileOutputStream(it) }
                        reply(cseq, "200 OK", listOf("Session: 12345678;timeout=60", "Transport: RTP/AVP/TCP;unicast;interleaved=$backChannel-${backChannel + 1}"))
                        return
                    }
                    val idx = ctl.removePrefix("trackID=").toIntOrNull() ?: 0
                    if (t.contains("TCP")) {
                        val ch = Regex("interleaved=(\\d+)").find(t)?.groupValues?.get(1)?.toInt() ?: (idx * 2)
                        tcpChannel[idx] = ch
                        reply(cseq, "200 OK", listOf("Session: 12345678;timeout=60", "Transport: RTP/AVP/TCP;unicast;interleaved=$ch-${ch + 1}"))
                    } else {
                        val cp = Regex("client_port=(\\d+)").find(t)?.groupValues?.get(1)?.toInt() ?: 0
                        if (udpOut == null) udpOut = DatagramSocket()
                        udpDest[idx] = InetSocketAddress(sock.inetAddress, cp)
                        reply(cseq, "200 OK", listOf("Session: 12345678;timeout=60", "Transport: RTP/AVP;unicast;client_port=$cp-${cp + 1};server_port=${s.udpPorts[idx]}-${s.udpPorts[idx] + 1}"))
                    }
                }
                "PLAY" -> {
                    val s = src!!
                    val hdr = mutableListOf("Session: 12345678", "Range: npt=0.000-")
                    if (s.rtpInfo) {
                        val info = s.udpPorts.indices.mapNotNull { i -> synchronized(lastTs) { lastTs["${s.path}#$i"] }?.let { "url=rtsp://127.0.0.1:$port${s.path}/trackID=$i;seq=0;rtptime=$it" } }
                        if (info.isNotEmpty()) hdr.add("RTP-Info: " + info.joinToString(","))
                    }
                    reply(cseq, "200 OK", hdr)
                    playing = true
                }
                "TEARDOWN" -> { reply(cseq, "200 OK"); close() }
                else -> reply(cseq, "501 Not Implemented")
            }
        }

        fun buildSdp(s: BenchSource, back: Boolean): String {
            val lines = s.sdpFile.readText().lines()
            val sb = StringBuilder()
            var track = 0
            for (l in lines) {
                if (l.isBlank()) continue
                if (l.startsWith("m=")) {
                    val p = l.split(' ').toMutableList(); p[1] = "0"
                    sb.append(p.joinToString(" ")).append("\r\n")
                    sb.append("a=control:trackID=${track++}\r\n")
                    if (!s.sessionSendonly) sb.append("a=sendonly\r\n") // como las cámaras reales
                    continue
                }
                if (l.startsWith("c=")) { sb.append("c=IN IP4 0.0.0.0\r\n"); continue }
                if (l.startsWith("t=") && s.sessionSendonly) { sb.append(l).append("\r\na=sendonly\r\n"); continue }
                if (s.stripSprop && l.startsWith("a=fmtp")) { sb.append(l.replace(Regex(";\\s*sprop-parameter-sets=[^;]*"), "")).append("\r\n"); continue }
                sb.append(l).append("\r\n")
            }
            // Canal de retorno como en ONVIF: varios códecs listados y "recvonly" (la cámara recibe)
            if (back) sb.append("m=audio 0 RTP/AVP 104 0\r\na=control:trackID=back\r\na=rtpmap:104 MPEG4-GENERIC/16000\r\na=rtpmap:0 PCMU/8000\r\na=recvonly\r\n")
            return sb.toString()
        }
    }
}
