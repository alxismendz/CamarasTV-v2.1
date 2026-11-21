package org.camarastv.core

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.NoRouteToHostException
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.SecureRandom

enum class FailKind { UNREACHABLE, AUTH, NOT_FOUND, TIMEOUT, PROTOCOL, UNSUPPORTED }

class RtspException(msg: String, val kind: FailKind, val status: Int = 0) : IOException(msg)

class RtspResponse(val status: Int, val reason: String, val headers: Map<String, List<String>>, val body: ByteArray) {
    fun header(name: String): String? = headers[name.lowercase()]?.firstOrNull()
    fun all(name: String): List<String> = headers[name.lowercase()] ?: emptyList()
    val text: String get() = String(body, Charsets.UTF_8)
}

/**
 * Cliente RTSP 1.0 mínimo y robusto.
 * - Autenticación Digest (MD5, con o sin qop) y Basic (solo si [allowBasic]).
 * - Transporte TCP intercalado ('$') o UDP.
 * - La URL enviada por la red nunca lleva usuario:contraseña.
 */
class RtspClient(
    val host: String,
    val port: Int,
    private val user: String,
    private val password: String,
    private val allowBasic: Boolean = true,
    private val connectTimeoutMs: Int = 5000,
    private val readTimeoutMs: Int = 10000
) : Closeable {

    private var socket: Socket? = null
    private lateinit var input: InputStream
    private lateinit var output: OutputStream
    private val writeLock = Any()
    private var cseq = 0
    var session: String? = null
        private set
    var sessionTimeoutSec = 60
        private set

    /** Cabecera Require enviada en todas las peticiones (p. ej. backchannel ONVIF). */
    var require: String? = null

    /** Recibe cada trama intercalada: canal, datos, longitud. */
    var onInterleaved: ((Int, ByteArray, Int) -> Unit)? = null

    // Estado de autenticación
    private var authScheme: String? = null
    private var realm = ""
    private var nonce = ""
    private var opaque: String? = null
    private var qop: String? = null
    private var nc = 0
    private val rnd = SecureRandom()

    fun baseUrl(path: String): String {
        val p = if (path.isEmpty() || path.startsWith("/")) path else "/$path"
        return "rtsp://${hostForUrl()}:$port$p"
    }

    private fun hostForUrl() = if (host.contains(':') && !host.startsWith("[")) "[$host]" else host

    fun connect() {
        val s = Socket()
        try {
            s.tcpNoDelay = true
            s.connect(InetSocketAddress(host, port), connectTimeoutMs)
            s.soTimeout = readTimeoutMs
            s.receiveBufferSize = 512 * 1024
        } catch (e: SocketTimeoutException) {
            closeQuiet(s); throw RtspException("No responde $host:$port", FailKind.UNREACHABLE)
        } catch (e: ConnectException) {
            closeQuiet(s); throw RtspException("Conexión rechazada en $host:$port", FailKind.UNREACHABLE)
        } catch (e: NoRouteToHostException) {
            closeQuiet(s); throw RtspException("Sin ruta a $host", FailKind.UNREACHABLE)
        } catch (e: UnknownHostException) {
            closeQuiet(s); throw RtspException("Host desconocido $host", FailKind.UNREACHABLE)
        } catch (e: IOException) {
            closeQuiet(s); throw RtspException("No se pudo conectar a $host:$port (${e.message})", FailKind.UNREACHABLE)
        }
        socket = s
        input = BufferedInputStream(s.getInputStream(), 256 * 1024)
        output = s.getOutputStream()
    }

    fun setReadTimeout(ms: Int) { socket?.soTimeout = ms }

    // ---------- Peticiones ----------

    fun options(url: String): RtspResponse = request("OPTIONS", url)

    /** DESCRIBE: devuelve el SDP y la URL base para resolver las pistas. */
    fun describe(url: String): Pair<Sdp, String> {
        val r = request("DESCRIBE", url, listOf("Accept" to "application/sdp"))
        val base = r.header("Content-Base") ?: r.header("Content-Location") ?: url
        return Sdp.parse(r.text) to base
    }

    class TcpSetup(val rtpChannel: Int, val rtcpChannel: Int)
    class UdpSetup(val serverRtpPort: Int, val serverRtcpPort: Int, val serverHost: String?)

    fun setupTcp(trackUrl: String, rtpChannel: Int): TcpSetup {
        val r = request("SETUP", trackUrl, listOf("Transport" to "RTP/AVP/TCP;unicast;interleaved=$rtpChannel-${rtpChannel + 1}"))
        takeSession(r)
        val t = r.header("Transport") ?: ""
        val m = Regex("interleaved=(\\d+)(?:-(\\d+))?").find(t)
        val a = m?.groupValues?.get(1)?.toIntOrNull() ?: rtpChannel
        val b = m?.groupValues?.get(2)?.toIntOrNull() ?: (a + 1)
        if (t.isNotEmpty() && !t.contains("TCP", true)) throw RtspException("La cámara no acepta RTSP por TCP", FailKind.UNSUPPORTED)
        return TcpSetup(a, b)
    }

    fun setupUdp(trackUrl: String, clientRtp: Int, clientRtcp: Int): UdpSetup {
        val r = request("SETUP", trackUrl, listOf("Transport" to "RTP/AVP;unicast;client_port=$clientRtp-$clientRtcp"))
        takeSession(r)
        val t = r.header("Transport") ?: ""
        val m = Regex("server_port=(\\d+)(?:-(\\d+))?").find(t)
        val a = m?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val b = m?.groupValues?.get(2)?.toIntOrNull() ?: (a + 1)
        val src = Regex("source=([^;]+)").find(t)?.groupValues?.get(1)
        return UdpSetup(a, b, src)
    }

    fun play(url: String): RtspResponse = request("PLAY", url, listOf("Range" to "npt=0.000-"))

    fun teardown(url: String) {
        try { send("TEARDOWN", url, emptyList()) } catch (_: Exception) {}
    }

    /** Mantener viva la sesión mientras se recibe (la respuesta la descarta [readNext]). */
    fun keepAlive(url: String) = send("OPTIONS", url, emptyList())

    /** Envía una petición sin esperar la respuesta (la descarta [readNext]). */
    fun sendAsync(method: String, url: String) = send(method, url, emptyList())

    private fun takeSession(r: RtspResponse) {
        val s = r.header("Session") ?: return
        session = s.substringBefore(';').trim()
        Regex("timeout=(\\d+)").find(s)?.groupValues?.get(1)?.toIntOrNull()?.let { sessionTimeoutSec = it }
    }

    fun request(method: String, url: String, headers: List<Pair<String, String>> = emptyList()): RtspResponse {
        var triedAuth = false
        while (true) {
            send(method, url, headers)
            val r = readResponse()
            if (r.status == 401) {
                val challenges = r.all("WWW-Authenticate")
                if (user.isEmpty()) throw RtspException("La cámara pide usuario y contraseña", FailKind.AUTH, 401)
                val stale = challenges.any { it.contains("stale=true", true) }
                if (triedAuth && !stale) throw RtspException("Usuario o contraseña incorrectos", FailKind.AUTH, 401)
                if (!pickAuth(challenges)) throw RtspException("Método de autenticación no admitido", FailKind.AUTH, 401)
                triedAuth = true
                continue
            }
            if (r.status == 404) throw RtspException("Ruta no encontrada (404)", FailKind.NOT_FOUND, 404)
            if (r.status == 551 || r.status == 405 || r.status == 501 || r.status == 461) {
                throw RtspException("No soportado por la cámara (${r.status} ${r.reason})", FailKind.UNSUPPORTED, r.status)
            }
            if (r.status !in 200..299) throw RtspException("$method respondió ${r.status} ${r.reason}", FailKind.PROTOCOL, r.status)
            return r
        }
    }

    private fun pickAuth(ch: List<String>): Boolean {
        val digest = ch.firstOrNull { it.trim().startsWith("Digest", true) }
        if (digest != null) {
            val p = parseAuthParams(digest.trim().substring(6))
            val alg = p["algorithm"]
            if (alg != null && !alg.equals("MD5", true)) return false
            authScheme = "Digest"
            realm = p["realm"] ?: ""
            nonce = p["nonce"] ?: ""
            opaque = p["opaque"]
            qop = p["qop"]?.split(',')?.map { it.trim() }?.firstOrNull { it.equals("auth", true) }
            nc = 0
            return true
        }
        val basic = ch.firstOrNull { it.trim().startsWith("Basic", true) }
        if (basic != null && allowBasic) {
            authScheme = "Basic"
            return true
        }
        return false
    }

    private fun authorization(method: String, uri: String): String? {
        return when (authScheme) {
            "Basic" -> "Basic " + B64.encode("$user:$password".toByteArray(Charsets.UTF_8))
            "Digest" -> {
                val ha1 = md5Hex("$user:$realm:$password")
                val ha2 = md5Hex("$method:$uri")
                val sb = StringBuilder("Digest username=\"$user\", realm=\"$realm\", nonce=\"$nonce\", uri=\"$uri\"")
                if (qop != null) {
                    nc++
                    val ncs = String.format("%08x", nc)
                    val cnonce = Hex.of(ByteArray(8).also { rnd.nextBytes(it) })
                    val resp = md5Hex("$ha1:$nonce:$ncs:$cnonce:$qop:$ha2")
                    sb.append(", response=\"$resp\", qop=$qop, nc=$ncs, cnonce=\"$cnonce\"")
                } else {
                    sb.append(", response=\"${md5Hex("$ha1:$nonce:$ha2")}\"")
                }
                opaque?.let { sb.append(", opaque=\"$it\"") }
                sb.toString()
            }
            else -> null
        }
    }

    private fun send(method: String, url: String, headers: List<Pair<String, String>>) {
        val sb = StringBuilder()
        sb.append(method).append(' ').append(url).append(" RTSP/1.0\r\n")
        sb.append("CSeq: ").append(++cseq).append("\r\n")
        sb.append("User-Agent: CamarasTV\r\n")
        authorization(method, url)?.let { sb.append("Authorization: ").append(it).append("\r\n") }
        session?.let { sb.append("Session: ").append(it).append("\r\n") }
        require?.let { sb.append("Require: ").append(it).append("\r\n") }
        headers.forEach { (k, v) -> sb.append(k).append(": ").append(v).append("\r\n") }
        sb.append("\r\n")
        val bytes = sb.toString().toByteArray(Charsets.UTF_8)
        synchronized(writeLock) {
            output.write(bytes)
            output.flush()
        }
    }

    fun sendInterleaved(channel: Int, data: ByteArray, off: Int, len: Int) {
        synchronized(writeLock) {
            val h = byteArrayOf('$'.code.toByte(), channel.toByte(), (len ushr 8).toByte(), len.toByte())
            output.write(h)
            output.write(data, off, len)
            output.flush()
        }
    }

    // ---------- Lectura ----------

    private var frameBuf = ByteArray(65536)

    /**
     * Lee el siguiente elemento del socket. Las tramas '$' van a [onInterleaved];
     * las respuestas RTSP (p. ej. del keep-alive) se devuelven.
     */
    fun readNext(): RtspResponse? {
        try {
            while (true) {
                val b = input.read()
                if (b < 0) throw RtspException("La cámara cerró la conexión", FailKind.PROTOCOL)
                if (b == '$'.code) {
                    val ch = readByte()
                    val len = (readByte() shl 8) or readByte()
                    if (len > frameBuf.size) frameBuf = ByteArray(len)
                    readFully(frameBuf, len)
                    onInterleaved?.invoke(ch, frameBuf, len)
                    return null
                }
                if (b == 'R'.code || (b in 'A'.code..'Z'.code)) {
                    val msg = readMessage(b)
                    return msg
                }
                // Byte suelto: se descarta para resincronizar
            }
        } catch (e: SocketTimeoutException) {
            throw RtspException("Sin datos de la cámara (tiempo agotado)", FailKind.TIMEOUT)
        }
    }

    private fun readResponse(): RtspResponse {
        while (true) {
            val r = readNext() ?: continue
            if (r.status > 0) return r
        }
    }

    private fun readByte(): Int {
        val b = input.read()
        if (b < 0) throw RtspException("Conexión cerrada", FailKind.PROTOCOL)
        return b
    }

    private fun readFully(buf: ByteArray, len: Int) {
        var n = 0
        while (n < len) {
            val r = input.read(buf, n, len - n)
            if (r < 0) throw RtspException("Conexión cerrada", FailKind.PROTOCOL)
            n += r
        }
    }

    private fun readLine(first: Int = -1): String {
        val o = ByteArrayOutputStream(128)
        if (first >= 0) o.write(first)
        while (true) {
            val b = readByte()
            if (b == '\n'.code) break
            if (b != '\r'.code) o.write(b)
            if (o.size() > 8192) throw RtspException("Línea demasiado larga", FailKind.PROTOCOL)
        }
        return String(o.toByteArray(), Charsets.UTF_8)
    }

    /** Lee un mensaje RTSP. Si es una petición del servidor (no respuesta) se devuelve con status 0. */
    private fun readMessage(first: Int): RtspResponse {
        val start = readLine(first)
        val headers = LinkedHashMap<String, MutableList<String>>()
        while (true) {
            val l = readLine()
            if (l.isEmpty()) break
            val k = l.substringBefore(':').trim().lowercase()
            headers.getOrPut(k) { mutableListOf() }.add(l.substringAfter(':', "").trim())
        }
        val len = headers["content-length"]?.firstOrNull()?.toIntOrNull() ?: 0
        val body = ByteArray(len)
        if (len > 0) readFully(body, len)
        if (start.startsWith("RTSP/")) {
            val parts = start.split(' ', limit = 3)
            return RtspResponse(parts.getOrNull(1)?.toIntOrNull() ?: 0, parts.getOrNull(2) ?: "", headers, body)
        }
        // Petición iniciada por el servidor (GET_PARAMETER, etc.): responder 200 por cortesía
        val cs = headers["cseq"]?.firstOrNull()
        if (cs != null) {
            try {
                synchronized(writeLock) {
                    output.write("RTSP/1.0 200 OK\r\nCSeq: $cs\r\n\r\n".toByteArray()); output.flush()
                }
            } catch (_: Exception) {}
        }
        return RtspResponse(0, "", headers, body)
    }

    override fun close() {
        socket?.let { closeQuiet(it) }
        socket = null
    }

    private fun closeQuiet(s: Socket) = try { s.close() } catch (_: Exception) {}

    companion object {
        fun parseAuthParams(s: String): Map<String, String> {
            val out = HashMap<String, String>()
            val re = Regex("([a-zA-Z0-9_-]+)\\s*=\\s*(\"([^\"]*)\"|([^,\\s]+))")
            re.findAll(s).forEach { m ->
                out[m.groupValues[1].lowercase()] = if (m.groupValues[3].isNotEmpty() || m.groupValues[2].startsWith("\"")) m.groupValues[3] else m.groupValues[4]
            }
            return out
        }

        /** "url=rtsp://…/trackID=0;seq=1;rtptime=123, url=…" -> lista (url, rtptime). */
        fun parseRtpInfo(v: String?): List<Pair<String, Long>> {
            if (v.isNullOrBlank()) return emptyList()
            val out = mutableListOf<Pair<String, Long>>()
            // Las URLs pueden contener comas raramente; se separa por ",url=" para ser tolerante
            val parts = v.split(Regex(",\\s*(?=url=)"))
            for (p in parts) {
                var url = ""
                var rt: Long? = null
                p.split(';').forEach { kv ->
                    val k = kv.substringBefore('=').trim().lowercase()
                    val value = kv.substringAfter('=', "").trim()
                    if (k == "url") url = value
                    if (k == "rtptime") rt = value.toLongOrNull()
                }
                rt?.let { out.add(url to it) }
            }
            return out
        }
    }
}
