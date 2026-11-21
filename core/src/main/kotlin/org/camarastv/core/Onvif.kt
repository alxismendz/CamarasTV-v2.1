package org.camarastv.core

import java.net.DatagramPacket
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/** Dispositivo anunciado por WS-Discovery. */
class OnvifDevice(
    val ip: String,
    val endpoint: String,      // urn:uuid:… (identificador estable del equipo)
    val xaddrs: List<String>,  // URLs del servicio de dispositivo
    val scopes: List<String>,
    val types: String
) {
    private fun scope(kind: String): String? = scopes.firstOrNull { it.contains("/$kind/", true) }
        ?.substringAfter("/$kind/")?.let { java.net.URLDecoder.decode(it, "UTF-8") }

    val name: String? get() = scope("name")
    val hardware: String? get() = scope("hardware")
    val mac: String? get() = scope("MAC") ?: scope("mac")
}

/** Utilidades XML tolerantes a prefijos de espacio de nombres. */
internal object Xml {
    fun all(xml: String, local: String): List<String> =
        Regex("<(?:[A-Za-z0-9_]+:)?$local(?:\\s[^>]*)?>(.*?)</(?:[A-Za-z0-9_]+:)?$local>", RegexOption.DOT_MATCHES_ALL)
            .findAll(xml).map { unescape(it.groupValues[1].trim()) }.toList()

    fun first(xml: String, local: String): String? = all(xml, local).firstOrNull()

    fun unescape(s: String) = s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
        .replace("&apos;", "'").replace("&amp;", "&")

    fun escape(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
}

/** ONVIF WS-Discovery (UDP multicast 239.255.255.250:3702). */
object WsDiscovery {
    const val GROUP = "239.255.255.250"
    const val PORT = 3702

    fun probeMessage(types: String?): String {
        val id = UUID.randomUUID()
        val typesXml = if (types != null) "<d:Types>$types</d:Types>" else ""
        return """<?xml version="1.0" encoding="UTF-8"?>
<e:Envelope xmlns:e="http://www.w3.org/2003/05/soap-envelope" xmlns:w="http://schemas.xmlsoap.org/ws/2004/08/addressing" xmlns:d="http://schemas.xmlsoap.org/ws/2005/04/discovery" xmlns:dn="http://www.onvif.org/ver10/network/wsdl" xmlns:tds="http://www.onvif.org/ver10/device/wsdl">
<e:Header><w:MessageID>uuid:$id</w:MessageID><w:To e:mustUnderstand="true">urn:schemas-xmlsoap-org:ws:2005:04:discovery</w:To><w:Action e:mustUnderstand="true">http://schemas.xmlsoap.org/ws/2005/04/discovery/Probe</w:Action></e:Header>
<e:Body><d:Probe>$typesXml</d:Probe></e:Body></e:Envelope>"""
    }

    fun parseMatches(xml: String, fromIp: String): List<OnvifDevice> {
        val out = mutableListOf<OnvifDevice>()
        val matches = Regex("<(?:[A-Za-z0-9_]+:)?ProbeMatch(?:\\s[^>]*)?>(.*?)</(?:[A-Za-z0-9_]+:)?ProbeMatch>", RegexOption.DOT_MATCHES_ALL)
            .findAll(xml).map { it.groupValues[1] }.toList()
        for (m in matches) {
            val ep = Xml.first(m, "Address") ?: continue
            val xaddrs = (Xml.first(m, "XAddrs") ?: "").split(Regex("\\s+")).filter { it.startsWith("http", true) }
            val scopes = (Xml.first(m, "Scopes") ?: "").split(Regex("\\s+")).filter { it.isNotBlank() }
            val ip = xaddrs.firstNotNullOfOrNull { hostOf(it) } ?: fromIp
            out.add(OnvifDevice(ip, ep, xaddrs, scopes, Xml.first(m, "Types") ?: ""))
        }
        return out
    }

    private fun hostOf(url: String): String? = try { URL(url).host.takeIf { it.isNotEmpty() } } catch (_: Exception) { null }

    /**
     * Envía sondas por cada interfaz IPv4 activa y recoge respuestas durante [timeoutMs].
     * [target] permite sondear una dirección concreta (unicast) en lugar del grupo multicast.
     */
    fun probe(timeoutMs: Int = 3000, target: InetSocketAddress? = null, onFound: (OnvifDevice) -> Unit = {}): List<OnvifDevice> {
        val found = LinkedHashMap<String, OnvifDevice>()
        val sock = MulticastSocket(null)
        try {
            sock.reuseAddress = true
            sock.bind(InetSocketAddress(0))
            sock.timeToLive = 2
            sock.soTimeout = 300
            val dest = target ?: InetSocketAddress(InetAddress.getByName(GROUP), PORT)
            val msgs = listOf(probeMessage("dn:NetworkVideoTransmitter"), probeMessage("tds:Device"))
            val ifaces = if (target != null) listOf<NetworkInterface?>(null) else (NetInfo.ipv4Interfaces().map { it.iface } + listOf(null))
            for (ni in ifaces) {
                try {
                    if (ni != null) sock.networkInterface = ni
                    for (m in msgs) {
                        val b = m.toByteArray(Charsets.UTF_8)
                        sock.send(DatagramPacket(b, b.size, dest))
                    }
                } catch (_: Exception) {}
            }
            val buf = ByteArray(65536)
            val end = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < end) {
                val pk = DatagramPacket(buf, buf.size)
                try { sock.receive(pk) } catch (_: SocketTimeoutException) { continue }
                val xml = String(pk.data, 0, pk.length, Charsets.UTF_8)
                for (d in parseMatches(xml, pk.address.hostAddress ?: "")) {
                    if (found.put(d.endpoint, d) == null) onFound(d)
                }
            }
        } catch (e: Exception) {
            CoreLog.i("ONVIF", "WS-Discovery falló: ${e.message}")
        } finally {
            sock.close()
        }
        return found.values.toList()
    }
}

class OnvifInfo(val manufacturer: String?, val model: String?, val firmware: String?, val serial: String?, val hardwareId: String?)

class OnvifProfile(val token: String, val name: String?, val width: Int, val height: Int, val encoding: String?, var uri: String? = null)

class OnvifException(msg: String, val auth: Boolean = false) : Exception(msg)

/**
 * Cliente SOAP ONVIF mínimo: información del equipo y URLs RTSP de cada perfil.
 * Autenticación WS-UsernameToken (PasswordDigest) y, si el equipo la pide, HTTP Digest.
 * Nunca prueba contraseñas: solo usa las que escribe el usuario.
 */
class OnvifClient(private val deviceUrl: String, private val user: String = "", private val password: String = "", private val timeoutMs: Int = 4000) {
    private var clockOffsetMs = 0L
    private val rnd = SecureRandom()

    /** Hora del equipo (sin autenticación): corrige relojes desajustados para el digest. */
    fun syncClock() {
        try {
            val r = call(deviceUrl, "http://www.onvif.org/ver10/device/wsdl/GetSystemDateAndTime",
                "<GetSystemDateAndTime xmlns=\"http://www.onvif.org/ver10/device/wsdl\"/>", auth = false)
            val utc = Regex("UTCDateTime>(.*?)</(?:[A-Za-z0-9_]+:)?UTCDateTime", RegexOption.DOT_MATCHES_ALL).find(r)?.groupValues?.get(1) ?: return
            fun n(tag: String) = Xml.first(utc, tag)?.toIntOrNull() ?: 0
            val cal = java.util.Calendar.getInstance(TimeZone.getTimeZone("UTC"))
            cal.clear()
            cal.set(n("Year"), n("Month") - 1, n("Day"), n("Hour"), n("Minute"), n("Second"))
            if (n("Year") > 2000) clockOffsetMs = cal.timeInMillis - System.currentTimeMillis()
        } catch (_: Exception) {}
    }

    fun deviceInformation(): OnvifInfo {
        val r = call(deviceUrl, "http://www.onvif.org/ver10/device/wsdl/GetDeviceInformation",
            "<GetDeviceInformation xmlns=\"http://www.onvif.org/ver10/device/wsdl\"/>")
        return OnvifInfo(Xml.first(r, "Manufacturer"), Xml.first(r, "Model"), Xml.first(r, "FirmwareVersion"), Xml.first(r, "SerialNumber"), Xml.first(r, "HardwareId"))
    }

    fun mediaServiceUrl(): String {
        return try {
            val r = call(deviceUrl, "http://www.onvif.org/ver10/device/wsdl/GetCapabilities",
                "<GetCapabilities xmlns=\"http://www.onvif.org/ver10/device/wsdl\"><Category>Media</Category></GetCapabilities>")
            val media = Regex("<(?:[A-Za-z0-9_]+:)?Media>(.*?)</(?:[A-Za-z0-9_]+:)?Media>", RegexOption.DOT_MATCHES_ALL).find(r)?.groupValues?.get(1)
            media?.let { Xml.first(it, "XAddr") } ?: deviceUrl.replace(Regex("/onvif/.*$"), "/onvif/Media")
        } catch (e: OnvifException) {
            if (e.auth) throw e
            deviceUrl.replace(Regex("/onvif/.*$"), "/onvif/Media")
        }
    }

    /** Perfiles de vídeo con su URL RTSP (normalmente principal y secundario). */
    fun profilesWithUris(): List<OnvifProfile> {
        val media = mediaServiceUrl()
        val r = call(media, "http://www.onvif.org/ver10/media/wsdl/GetProfiles", "<GetProfiles xmlns=\"http://www.onvif.org/ver10/media/wsdl\"/>")
        val profiles = Regex("<(?:[A-Za-z0-9_]+:)?Profiles\\s([^>]*)>(.*?)</(?:[A-Za-z0-9_]+:)?Profiles>", RegexOption.DOT_MATCHES_ALL).findAll(r).mapNotNull { m ->
            val token = Regex("token=\"([^\"]+)\"").find(m.groupValues[1])?.groupValues?.get(1) ?: return@mapNotNull null
            val body = m.groupValues[2]
            val enc = Regex("<(?:[A-Za-z0-9_]+:)?VideoEncoderConfiguration[\\s>].*?</(?:[A-Za-z0-9_]+:)?VideoEncoderConfiguration>", RegexOption.DOT_MATCHES_ALL).find(body)?.value ?: ""
            OnvifProfile(token, Xml.first(body, "Name"), Xml.first(enc, "Width")?.toIntOrNull() ?: 0, Xml.first(enc, "Height")?.toIntOrNull() ?: 0, Xml.first(enc, "Encoding"))
        }.toList()
        for (p in profiles) {
            try {
                val u = call(media, "http://www.onvif.org/ver10/media/wsdl/GetStreamUri",
                    "<GetStreamUri xmlns=\"http://www.onvif.org/ver10/media/wsdl\"><StreamSetup><Stream xmlns=\"http://www.onvif.org/ver10/schema\">RTP-Unicast</Stream><Transport xmlns=\"http://www.onvif.org/ver10/schema\"><Protocol>RTSP</Protocol></Transport></StreamSetup><ProfileToken>${Xml.escape(p.token)}</ProfileToken></GetStreamUri>")
                p.uri = Xml.first(u, "Uri")
            } catch (e: OnvifException) {
                if (e.auth) throw e
            }
        }
        return profiles.sortedByDescending { it.width * it.height }
    }

    private fun security(): String {
        if (user.isEmpty()) return ""
        val nonce = ByteArray(16).also { rnd.nextBytes(it) }
        val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        val created = fmt.format(Date(System.currentTimeMillis() + clockOffsetMs))
        val sha = MessageDigest.getInstance("SHA-1")
        sha.update(nonce); sha.update(created.toByteArray()); sha.update(password.toByteArray(Charsets.UTF_8))
        val digest = B64.encode(sha.digest())
        return "<Security s:mustUnderstand=\"1\" xmlns=\"http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-wssecurity-secext-1.0.xsd\"><UsernameToken>" +
            "<Username>${Xml.escape(user)}</Username>" +
            "<Password Type=\"http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-username-token-profile-1.0#PasswordDigest\">$digest</Password>" +
            "<Nonce EncodingType=\"http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-soap-message-security-1.0#Base64Binary\">${B64.encode(nonce)}</Nonce>" +
            "<Created xmlns=\"http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-wssecurity-utility-1.0.xsd\">$created</Created>" +
            "</UsernameToken></Security>"
    }

    private fun call(url: String, action: String, body: String, auth: Boolean = true): String {
        val env = "<?xml version=\"1.0\" encoding=\"UTF-8\"?><s:Envelope xmlns:s=\"http://www.w3.org/2003/05/soap-envelope\">" +
            "<s:Header>${if (auth) security() else ""}</s:Header><s:Body>$body</s:Body></s:Envelope>"
        var httpAuth: String? = null
        repeat(2) {
            val c = URL(url).openConnection() as HttpURLConnection
            try {
                c.connectTimeout = timeoutMs; c.readTimeout = timeoutMs
                c.requestMethod = "POST"; c.doOutput = true
                c.setRequestProperty("Content-Type", "application/soap+xml; charset=utf-8; action=\"$action\"")
                httpAuth?.let { c.setRequestProperty("Authorization", it) }
                c.outputStream.use { it.write(env.toByteArray(Charsets.UTF_8)) }
                val code = c.responseCode
                val text = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.readText() ?: ""
                if (code in 200..299) return text
                val www = c.getHeaderField("WWW-Authenticate")
                if (code == 401 && www != null && www.startsWith("Digest", true) && httpAuth == null && auth && user.isNotEmpty()) {
                    httpAuth = httpDigest(www, URL(url).file.ifEmpty { "/" })
                    return@repeat
                }
                val notAuth = code == 401 || text.contains("NotAuthorized", true) || text.contains("Sender not Authorized", true)
                throw OnvifException(if (notAuth) "ONVIF: usuario o contraseña incorrectos" else "ONVIF respondió HTTP $code", notAuth)
            } finally {
                c.disconnect()
            }
        }
        throw OnvifException("ONVIF: autenticación rechazada", true)
    }

    private fun httpDigest(www: String, uri: String): String {
        val p = RtspClient.parseAuthParams(www.substring(6))
        val realm = p["realm"] ?: ""; val nonce = p["nonce"] ?: ""
        val qop = p["qop"]?.split(',')?.map { it.trim() }?.firstOrNull { it == "auth" }
        val ha1 = md5Hex("$user:$realm:$password"); val ha2 = md5Hex("POST:$uri")
        val cnonce = Hex.of(ByteArray(8).also { rnd.nextBytes(it) })
        val resp = if (qop != null) md5Hex("$ha1:$nonce:00000001:$cnonce:$qop:$ha2") else md5Hex("$ha1:$nonce:$ha2")
        return "Digest username=\"$user\", realm=\"$realm\", nonce=\"$nonce\", uri=\"$uri\", response=\"$resp\"" +
            (if (qop != null) ", qop=$qop, nc=00000001, cnonce=\"$cnonce\"" else "") + (p["opaque"]?.let { ", opaque=\"$it\"" } ?: "")
    }
}

/** Interfaces y subredes IPv4 locales. */
object NetInfo {
    class Iface(val iface: NetworkInterface, val name: String, val address: Inet4Address, val prefix: Int) {
        val cidr: String get() = "${address.hostAddress}/$prefix"
    }

    fun ipv4Interfaces(): List<Iface> {
        val out = mutableListOf<Iface>()
        try {
            val en = NetworkInterface.getNetworkInterfaces() ?: return out
            for (ni in en) {
                if (!ni.isUp || ni.isLoopback) continue
                for (ia in ni.interfaceAddresses) {
                    val a = ia.address
                    if (a is Inet4Address && a.isSiteLocalAddress) out.add(Iface(ni, ni.name, a, ia.networkPrefixLength.toInt()))
                }
            }
        } catch (_: Exception) {}
        // Preferir WiFi/Ethernet a interfaces de VPN o túneles
        return out.sortedBy { i -> if (i.name.startsWith("wlan") || i.name.startsWith("eth")) 0 else 1 }
    }

    private fun toInt(a: InetAddress): Long = a.address.fold(0L) { acc, b -> (acc shl 8) or (b.toLong() and 0xff) }
    private fun fromInt(v: Long): String = "${(v ushr 24) and 255}.${(v ushr 16) and 255}.${(v ushr 8) and 255}.${v and 255}"

    /**
     * Hosts de la subred de [iface]. Para no salir de la red local, si la máscara es más amplia
     * que /[minPrefix] se limita a la /[minPrefix] que contiene la IP propia.
     */
    fun hosts(iface: Iface, minPrefix: Int = 24): List<String> {
        val prefix = iface.prefix.coerceAtLeast(minPrefix).coerceAtMost(30)
        val ip = toInt(iface.address)
        val mask = (0xffffffffL shl (32 - prefix)) and 0xffffffffL
        val net = ip and mask
        val bcast = net or (mask.inv() and 0xffffffffL)
        return (net + 1 until bcast).filter { it != ip }.map { fromInt(it) }
    }

    /** "192.168.1.10-50", "192.168.1.0/24" o lista separada por comas. Solo direcciones privadas. */
    fun parseRange(spec: String, maxHosts: Int = 4096): List<String> {
        val out = LinkedHashSet<String>()
        for (part in spec.split(',', ';', ' ').map { it.trim() }.filter { it.isNotEmpty() }) {
            when {
                part.contains('/') -> {
                    val ip = InetAddress.getByName(part.substringBefore('/'))
                    val pre = part.substringAfter('/').toInt().coerceIn(16, 32)
                    val mask = (0xffffffffL shl (32 - pre)) and 0xffffffffL
                    val net = toInt(ip) and mask
                    val bc = net or (mask.inv() and 0xffffffffL)
                    val range = if (pre >= 31) (net..bc) else (net + 1 until bc)
                    for (v in range) { out.add(fromInt(v)); if (out.size >= maxHosts) break }
                }
                part.contains('-') -> {
                    val a = part.substringBefore('-')
                    val bPart = part.substringAfter('-')
                    val start = toInt(InetAddress.getByName(a))
                    val end = if (bPart.contains('.')) toInt(InetAddress.getByName(bPart)) else (start and 0xffffff00L) or (bPart.toLong() and 255)
                    var v = start
                    while (v <= end && out.size < maxHosts) { out.add(fromInt(v)); v++ }
                }
                else -> out.add(part)
            }
        }
        return out.filter { isPrivate(it) }
    }

    fun isPrivate(ip: String): Boolean = try {
        val a = InetAddress.getByName(ip)
        a.isSiteLocalAddress || a.isLoopbackAddress || a.isLinkLocalAddress
    } catch (_: Exception) { false }
}
