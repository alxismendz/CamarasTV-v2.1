package org.camarastv.core

import java.io.File
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Resultado de la búsqueda para un equipo de la red. */
class FoundDevice(val ip: String) {
    val openPorts = sortedSetOf<Int>()
    var onvif: OnvifDevice? = null
    var rtspPort: Int? = null
    var rtspServer: String? = null
    var rtspRealm: String? = null
    var rtspNeedsAuth = false
    var httpServer: String? = null
    var httpTitle: String? = null
    var mac: String? = null
    var manufacturer: String? = null
    var model: String? = null

    /** Marca probable deducida de lo que anuncia el equipo (nunca adivina contraseñas). */
    val brandGuess: String?
        get() {
            val hay = listOfNotNull(onvif?.name, onvif?.hardware, onvif?.scopes?.joinToString(" "), rtspServer, rtspRealm, httpServer, httpTitle, manufacturer, model)
                .joinToString(" ").lowercase()
            return when {
                hay.contains("yoosee") || hay.contains("gwell") || hay.contains("jawa") -> "Yoosee"
                hay.contains("v380") || hay.contains("macro-video") || hay.contains("macrovideo") -> "V380"
                hay.contains("hikvision") || hay.contains("hilook") || hay.contains("hik") && hay.contains("vision") -> "Hikvision"
                hay.contains("dahua") || hay.contains("imou") || hay.contains("amcrest") -> "Dahua"
                hay.contains("tp-link") || hay.contains("tapo") -> "TP-Link"
                hay.contains("ezviz") -> "EZVIZ"
                hay.contains("xiongmai") || hay.contains("xmeye") -> "XMEye"
                hay.contains("reolink") -> "Reolink"
                else -> manufacturer
            }
        }

    /** Es probablemente una cámara si habla RTSP u ONVIF. */
    val isLikelyCamera: Boolean get() = rtspPort != null || onvif != null

    val displayName: String
        get() = onvif?.name ?: model ?: brandGuess?.let { "Cámara $it" } ?: if (rtspPort != null) "Dispositivo RTSP" else "Dispositivo"
}

class ScanOptions(
    val hosts: List<String>,
    val ports: List<Int> = DEFAULT_PORTS,
    val connectTimeoutMs: Int = 400,
    val threads: Int = 48,
    val wsDiscovery: Boolean = true,
    val wsTimeoutMs: Int = 3000
) {
    companion object {
        /** Puertos habituales: RTSP (554, 8554, 10554), web/ONVIF (80, 8080, 8000, 8899), DVR chinos (34567), Yoosee (5000). */
        val DEFAULT_PORTS = listOf(554, 8554, 10554, 80, 8080, 8000, 8899, 5000, 34567)
        val RTSP_PORTS = setOf(554, 8554, 10554)
    }
}

/**
 * Descubrimiento de cámaras en la red local:
 * 1) WS-Discovery ONVIF, 2) escaneo TCP de puertos habituales, 3) sondeo RTSP (OPTIONS/DESCRIBE
 * sin credenciales) y HTTP, 4) MAC desde la tabla ARP cuando Android lo permite.
 * No envía contraseñas ni prueba combinaciones.
 */
class DiscoveryScanner(private val opt: ScanOptions) {
    @Volatile private var cancelled = false
    val devices = ConcurrentHashMap<String, FoundDevice>()

    fun cancel() { cancelled = true }

    fun run(progress: (done: Int, total: Int) -> Unit, onUpdate: (FoundDevice) -> Unit): List<FoundDevice> {
        cancelled = false
        val pool = Executors.newFixedThreadPool(opt.threads)
        // 1) ONVIF en paralelo
        val ws = if (opt.wsDiscovery) Thread {
            WsDiscovery.probe(opt.wsTimeoutMs) { d ->
                val fd = devices.getOrPut(d.ip) { FoundDevice(d.ip) }
                fd.onvif = d
                onUpdate(fd)
            }
        }.apply { isDaemon = true; start() } else null

        // 2) Escaneo de puertos
        val total = opt.hosts.size
        val done = AtomicInteger()
        for (h in opt.hosts) pool.execute {
            if (!cancelled) {
                val open = opt.ports.filter { isOpen(h, it, opt.connectTimeoutMs) }
                if (open.isNotEmpty()) {
                    val fd = devices.getOrPut(h) { FoundDevice(h) }
                    synchronized(fd) { fd.openPorts.addAll(open) }
                    probeServices(fd)
                    onUpdate(fd)
                }
            }
            progress(done.incrementAndGet(), total)
        }
        pool.shutdown()
        pool.awaitTermination(10, TimeUnit.MINUTES)
        ws?.join()

        // ONVIF encontrado pero sin escaneo de puertos (fuera del rango): sondear RTSP igual
        for (fd in devices.values) if (fd.rtspPort == null && fd.onvif != null && !cancelled) {
            for (p in listOf(554, 8554)) if (isOpen(fd.ip, p, opt.connectTimeoutMs)) { fd.openPorts.add(p); probeServices(fd); onUpdate(fd); break }
        }
        // 4) MAC por ARP (el escaneo acaba de llenar la tabla)
        val arp = Arp.read()
        for (fd in devices.values) {
            fd.mac = fd.mac ?: arp[fd.ip] ?: fd.onvif?.mac
            onUpdate(fd)
        }
        return devices.values.sortedWith(compareByDescending<FoundDevice> { it.isLikelyCamera }.thenBy { ipKey(it.ip) })
    }

    private fun probeServices(fd: FoundDevice) {
        val rtsp = fd.openPorts.firstOrNull { it in ScanOptions.RTSP_PORTS }
        if (rtsp != null && fd.rtspPort == null) {
            val r = RtspProbe.identify(fd.ip, rtsp)
            if (r != null) {
                fd.rtspPort = rtsp
                fd.rtspServer = r.server
                fd.rtspRealm = r.realm
                fd.rtspNeedsAuth = r.needsAuth
            }
        }
        val http = fd.openPorts.firstOrNull { it == 80 || it == 8080 || it == 8000 }
        if (http != null && fd.httpServer == null && fd.httpTitle == null) HttpProbe.identify(fd.ip, http)?.let { (srv, title) ->
            fd.httpServer = srv; fd.httpTitle = title
        }
    }

    companion object {
        fun isOpen(host: String, port: Int, timeout: Int): Boolean = try {
            Socket().use { it.connect(InetSocketAddress(host, port), timeout); true }
        } catch (_: Exception) { false }

        fun ipKey(ip: String): Long = ip.split('.').fold(0L) { a, p -> a * 256 + (p.toIntOrNull() ?: 0) }
    }
}

/** Sondeo RTSP sin credenciales: confirma que el puerto habla RTSP y lee lo que el equipo anuncia. */
object RtspProbe {
    class Result(val server: String?, val realm: String?, val needsAuth: Boolean, val public: String?)

    fun identify(host: String, port: Int): Result? {
        return try {
            RtspClient(host, port, "", "", allowBasic = false, connectTimeoutMs = 1500, readTimeoutMs = 2500).use { c ->
                c.connect()
                var server: String? = null
                var public: String? = null
                try {
                    val o = c.options(c.baseUrl("/"))
                    server = o.header("Server"); public = o.header("Public")
                } catch (e: RtspException) {
                    if (e.kind == FailKind.TIMEOUT) return null
                }
                var realm: String? = null
                var needs = false
                try {
                    c.describe(c.baseUrl("/"))
                } catch (e: RtspException) {
                    needs = e.kind == FailKind.AUTH
                }
                if (needs) realm = lastRealm(host, port)
                Result(server, realm, needs, public)
            }
        } catch (_: Exception) { null }
    }

    /** Lee el "realm" del desafío 401 (suele revelar el fabricante). */
    private fun lastRealm(host: String, port: Int): String? = try {
        Socket().use { s ->
            s.connect(InetSocketAddress(host, port), 1500); s.soTimeout = 2500
            s.getOutputStream().write("DESCRIBE rtsp://$host:$port/ RTSP/1.0\r\nCSeq: 1\r\nUser-Agent: CamarasTV\r\n\r\n".toByteArray())
            val txt = String(s.getInputStream().readNBytesCompat(2048))
            Regex("realm=\"([^\"]*)\"", RegexOption.IGNORE_CASE).find(txt)?.groupValues?.get(1)
        }
    } catch (_: Exception) { null }

    /**
     * Prueba una ruta con las credenciales que el usuario escribió (para "Probar"/"Agregar").
     * Devuelve el SDP si la ruta funciona.
     */
    fun describe(host: String, port: Int, path: String, user: String, pass: String, allowBasic: Boolean = true): Sdp =
        RtspClient(host, port, user, pass, allowBasic, 3000, 4000).use { c ->
            c.connect()
            c.describe(c.baseUrl(path)).first
        }
}

private fun java.io.InputStream.readNBytesCompat(max: Int): ByteArray {
    val buf = ByteArray(max)
    var n = 0
    try {
        while (n < max) {
            val r = read(buf, n, max - n)
            if (r < 0) break
            n += r
            if (String(buf, 0, n).contains("\r\n\r\n")) break
        }
    } catch (_: Exception) {}
    return buf.copyOf(n)
}

object HttpProbe {
    fun identify(host: String, port: Int): Pair<String?, String?>? = try {
        val c = URL("http://$host:$port/").openConnection() as HttpURLConnection
        c.connectTimeout = 1500; c.readTimeout = 2000; c.instanceFollowRedirects = false
        try {
            val code = c.responseCode
            val srv = c.getHeaderField("Server")
            val realm = c.getHeaderField("WWW-Authenticate")?.let { Regex("realm=\"([^\"]*)\"").find(it)?.groupValues?.get(1) }
            val body = try { (if (code < 400) c.inputStream else c.errorStream)?.bufferedReader()?.use { r -> r.readText().take(4096) } } catch (_: Exception) { null }
            val title = body?.let { Regex("<title>(.*?)</title>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)).find(it)?.groupValues?.get(1)?.trim() }
            (srv ?: realm) to (title ?: realm)
        } finally { c.disconnect() }
    } catch (_: Exception) { null }
}

/** Tabla ARP del sistema. En Android 10+ el sistema la bloquea: devuelve vacío. */
object Arp {
    fun read(): Map<String, String> {
        val out = HashMap<String, String>()
        try {
            File("/proc/net/arp").readLines().drop(1).forEach { l ->
                val p = l.split(Regex("\\s+"))
                if (p.size >= 4 && p[3] != "00:00:00:00:00:00" && p[3].count { it == ':' } == 5) out[p[0]] = p[3].uppercase()
            }
        } catch (_: Exception) {}
        return out
    }
}

/** Identidad guardada de una cámara para volver a encontrarla si cambia de IP. */
class LocateTarget(
    val lastHost: String,
    val port: Int,
    val path: String,
    val user: String,
    val password: String,
    val onvifEndpoint: String?,
    val mac: String?,
    val videoSignature: String?
)

class LocateResult(val host: String?, val method: String, val candidates: List<String>)

/**
 * Relocaliza una cámara que dejó de responder (p. ej. el router le dio otra IP por DHCP).
 * Orden: identificador ONVIF → MAC (ARP) → equipos con RTSP que acepten SUS credenciales en SU ruta.
 * En el último paso solo se usa Digest (la contraseña no viaja en claro) y se descartan
 * las IP de otras cámaras ya configuradas. Si hay más de un candidato y no se pueden distinguir,
 * no cambia nada.
 */
object CameraLocator {
    fun locate(t: LocateTarget, hosts: List<String>, otherCameraHosts: Set<String>, timeoutMs: Int = 400): LocateResult {
        if (t.onvifEndpoint != null) {
            val d = WsDiscovery.probe(2500).firstOrNull { it.endpoint == t.onvifEndpoint }
            if (d != null && DiscoveryScanner.isOpen(d.ip, t.port, 1500)) return LocateResult(d.ip, "ONVIF", listOf(d.ip))
        }
        if (t.mac != null) {
            val ip = Arp.read().entries.firstOrNull { it.value.equals(t.mac, true) }?.key
            if (ip != null && DiscoveryScanner.isOpen(ip, t.port, 1500)) return LocateResult(ip, "MAC", listOf(ip))
        }
        val pool = Executors.newFixedThreadPool(48)
        val open = java.util.Collections.synchronizedList(mutableListOf<String>())
        for (h in hosts) if (h !in otherCameraHosts) pool.execute { if (DiscoveryScanner.isOpen(h, t.port, timeoutMs)) open.add(h) }
        pool.shutdown(); pool.awaitTermination(5, TimeUnit.MINUTES)
        if (t.mac != null) { // el escaneo llenó la tabla ARP
            val ip = Arp.read().entries.firstOrNull { it.value.equals(t.mac, true) }?.key
            if (ip != null && ip in open) return LocateResult(ip, "MAC", listOf(ip))
        }
        val ok = mutableListOf<Pair<String, String?>>()
        for (h in open.sortedBy { DiscoveryScanner.ipKey(it) }) {
            try {
                val sdp = RtspProbe.describe(h, t.port, t.path, t.user, t.password, allowBasic = false)
                ok.add(h to signature(sdp))
            } catch (_: Exception) {}
        }
        if (ok.size == 1) return LocateResult(ok[0].first, "RTSP", listOf(ok[0].first))
        if (t.videoSignature != null) {
            val same = ok.filter { it.second == t.videoSignature }
            if (same.size == 1) return LocateResult(same[0].first, "RTSP+firma", ok.map { it.first })
        }
        return LocateResult(null, if (ok.isEmpty()) "no encontrada" else "ambigua", ok.map { it.first })
    }

    /** Firma del flujo: códec + parámetros SPS (cambian con la resolución/modelo). */
    fun signature(sdp: Sdp): String? {
        val v = sdp.videos.firstOrNull() ?: return null
        val sp = v.params["sprop-parameter-sets"]?.substringBefore(',') ?: v.params["sprop-sps"]
        return v.codec + ":" + (sp ?: v.params["profile-level-id"] ?: "")
    }
}
