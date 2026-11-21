// Pruebas de descubrimiento, ONVIF, relocalización, audio de retorno y G.711.
package bench

import com.sun.net.httpserver.HttpServer
import org.camarastv.core.CameraLocator
import org.camarastv.core.DiscoveryScanner
import org.camarastv.core.G711
import org.camarastv.core.LocateTarget
import org.camarastv.core.OnvifBackchannelProvider
import org.camarastv.core.OnvifClient
import org.camarastv.core.OnvifException
import org.camarastv.core.RtspEndpoint
import org.camarastv.core.RtspProbe
import org.camarastv.core.ScanOptions
import org.camarastv.core.WsDiscovery
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.util.Base64

/** Respondedor WS-Discovery simulado (unicast) con un ProbeMatch típico de cámara ONVIF. */
fun fakeWsResponder(port: Int, onvifUrl: String): DatagramSocket {
    val s = DatagramSocket(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port))
    Thread({
        val buf = ByteArray(8192)
        try {
            while (true) {
                val pk = DatagramPacket(buf, buf.size)
                s.receive(pk)
                val req = String(pk.data, 0, pk.length)
                if (!req.contains("Probe")) continue
                val resp = """<?xml version="1.0" encoding="UTF-8"?><SOAP-ENV:Envelope xmlns:SOAP-ENV="http://www.w3.org/2003/05/soap-envelope" xmlns:wsa="http://schemas.xmlsoap.org/ws/2004/08/addressing" xmlns:d="http://schemas.xmlsoap.org/ws/2005/04/discovery" xmlns:dn="http://www.onvif.org/ver10/network/wsdl"><SOAP-ENV:Header><wsa:Action>http://schemas.xmlsoap.org/ws/2005/04/discovery/ProbeMatches</wsa:Action></SOAP-ENV:Header><SOAP-ENV:Body><d:ProbeMatches><d:ProbeMatch><wsa:EndpointReference><wsa:Address>urn:uuid:cafe0000-1111-2222-3333-444455556666</wsa:Address></wsa:EndpointReference><d:Types>dn:NetworkVideoTransmitter</d:Types><d:Scopes>onvif://www.onvif.org/type/video_encoder onvif://www.onvif.org/name/IPCAM%20Yoosee onvif://www.onvif.org/hardware/GW-IPC onvif://www.onvif.org/location/</d:Scopes><d:XAddrs>$onvifUrl</d:XAddrs><d:MetadataVersion>1</d:MetadataVersion></d:ProbeMatch></d:ProbeMatches></SOAP-ENV:Body></SOAP-ENV:Envelope>"""
                val b = resp.toByteArray()
                s.send(DatagramPacket(b, b.size, pk.socketAddress))
            }
        } catch (_: Exception) {}
    }, "fake-ws").apply { isDaemon = true; start() }
    return s
}

/** Servidor ONVIF simulado que VERIFICA el PasswordDigest de WS-Security según la especificación. */
fun fakeOnvif(port: Int, user: String, pass: String): HttpServer {
    val srv = HttpServer.create(InetSocketAddress("127.0.0.1", port), 0)
    fun env(body: String) = """<?xml version="1.0" encoding="UTF-8"?><s:Envelope xmlns:s="http://www.w3.org/2003/05/soap-envelope" xmlns:tds="http://www.onvif.org/ver10/device/wsdl" xmlns:trt="http://www.onvif.org/ver10/media/wsdl" xmlns:tt="http://www.onvif.org/ver10/schema"><s:Body>$body</s:Body></s:Envelope>"""
    fun authOk(req: String): Boolean {
        val u = Regex("<Username>(.*?)</Username>").find(req)?.groupValues?.get(1)
        val d = Regex("<Password[^>]*>(.*?)</Password>").find(req)?.groupValues?.get(1)
        val n = Regex("<Nonce[^>]*>(.*?)</Nonce>").find(req)?.groupValues?.get(1)
        val c = Regex("<Created[^>]*>(.*?)</Created>").find(req)?.groupValues?.get(1)
        if (u != user || d == null || n == null || c == null) return false
        val sha = MessageDigest.getInstance("SHA-1")
        sha.update(Base64.getDecoder().decode(n)); sha.update(c.toByteArray()); sha.update(pass.toByteArray())
        return Base64.getEncoder().encodeToString(sha.digest()) == d
    }
    srv.createContext("/onvif") { ex ->
        val req = ex.requestBody.readBytes().toString(Charsets.UTF_8)
        val (code, body) = when {
            req.contains("GetSystemDateAndTime") -> 200 to env("<tds:GetSystemDateAndTimeResponse><tds:SystemDateAndTime><tt:UTCDateTime><tt:Time><tt:Hour>12</tt:Hour><tt:Minute>0</tt:Minute><tt:Second>0</tt:Second></tt:Time><tt:Date><tt:Year>2026</tt:Year><tt:Month>1</tt:Month><tt:Day>1</tt:Day></tt:Date></tt:UTCDateTime></tds:SystemDateAndTime></tds:GetSystemDateAndTimeResponse>")
            !authOk(req) -> 400 to env("<s:Fault><s:Code><s:Value>s:Sender</s:Value><s:Subcode><s:Value>ter:NotAuthorized</s:Value></s:Subcode></s:Code></s:Fault>")
            req.contains("GetDeviceInformation") -> 200 to env("<tds:GetDeviceInformationResponse><tds:Manufacturer>Bench Cam</tds:Manufacturer><tds:Model>BC-100</tds:Model><tds:FirmwareVersion>1.2.3</tds:FirmwareVersion><tds:SerialNumber>XYZ</tds:SerialNumber><tds:HardwareId>HW1</tds:HardwareId></tds:GetDeviceInformationResponse>")
            req.contains("GetCapabilities") -> 200 to env("<tds:GetCapabilitiesResponse><tds:Capabilities><tt:Media><tt:XAddr>http://127.0.0.1:$port/onvif/media_service</tt:XAddr></tt:Media></tds:Capabilities></tds:GetCapabilitiesResponse>")
            req.contains("GetProfiles") -> 200 to env("<trt:GetProfilesResponse><trt:Profiles token=\"sub\" fixed=\"true\"><tt:Name>Sub</tt:Name><tt:VideoEncoderConfiguration token=\"v2\"><tt:Encoding>H264</tt:Encoding><tt:Resolution><tt:Width>640</tt:Width><tt:Height>360</tt:Height></tt:Resolution></tt:VideoEncoderConfiguration></trt:Profiles><trt:Profiles token=\"main\" fixed=\"true\"><tt:Name>Main</tt:Name><tt:VideoEncoderConfiguration token=\"v1\"><tt:Encoding>H264</tt:Encoding><tt:Resolution><tt:Width>1920</tt:Width><tt:Height>1080</tt:Height></tt:Resolution></tt:VideoEncoderConfiguration></trt:Profiles></trt:GetProfilesResponse>")
            req.contains("GetStreamUri") -> {
                val tok = Regex("<ProfileToken>(.*?)</ProfileToken>").find(req)?.groupValues?.get(1)
                val path = if (tok == "main") "/onvif1" else "/onvif2"
                200 to env("<trt:GetStreamUriResponse><trt:MediaUri><tt:Uri>rtsp://127.0.0.1:8554$path?a=1&amp;b=2</tt:Uri></trt:MediaUri></trt:GetStreamUriResponse>")
            }
            else -> 400 to env("<s:Fault/>")
        }
        val b = body.toByteArray()
        ex.responseHeaders.add("Content-Type", "application/soap+xml")
        ex.sendResponseHeaders(code, b.size.toLong()); ex.responseBody.use { it.write(b) }
    }
    srv.start()
    return srv
}

fun discoveryAndTalkTests(sources: List<BenchSource>) {
    // --- Sondeo RTSP sin credenciales ---
    val id = RtspProbe.identify("127.0.0.1", 8554)
    check("[descubrir] sondeo RTSP identifica el servicio sin enviar contraseña", id != null && id.needsAuth && id.server == "BenchCam/1.0" && id.realm == "Bench",
        "server=${id?.server} realm=${id?.realm} pideClave=${id?.needsAuth}")

    // --- Escaneo de puertos + sondeo (rango de prueba en loopback) ---
    val scanner = DiscoveryScanner(ScanOptions(listOf("127.0.0.1", "127.0.0.3"), ports = listOf(8554, 9), wsDiscovery = false))
    val found = scanner.run({ _, _ -> }) {}
    val fd = found.firstOrNull { it.ip == "127.0.0.1" }
    check("[descubrir] escaneo TCP encuentra el equipo RTSP y lo marca como cámara", fd != null && fd.isLikelyCamera && fd.rtspPort == 8554, "${found.map { it.ip + ":" + it.openPorts }}")
    check("[descubrir] equipos sin puertos abiertos no aparecen", found.none { it.ip == "127.0.0.3" })

    // --- WS-Discovery (respondedor simulado por unicast) ---
    val ws = fakeWsResponder(37020, "http://127.0.0.1:18080/onvif/device_service")
    val devs = WsDiscovery.probe(1500, InetSocketAddress("127.0.0.1", 37020))
    ws.close()
    val d = devs.firstOrNull()
    check("[onvif] WS-Discovery: analiza ProbeMatch (uuid, XAddrs, nombre, hardware)", d != null && d.endpoint == "urn:uuid:cafe0000-1111-2222-3333-444455556666" && d.xaddrs.size == 1 && d.name == "IPCAM Yoosee" && d.hardware == "GW-IPC",
        "${d?.endpoint} ${d?.name} ${d?.hardware} ${d?.xaddrs}")

    // --- SOAP ONVIF con WS-Security verificado por el servidor ---
    val onvif = fakeOnvif(18080, USER, PASS)
    try {
        val c = OnvifClient("http://127.0.0.1:18080/onvif/device_service", USER, PASS)
        c.syncClock()
        val info = c.deviceInformation()
        check("[onvif] GetDeviceInformation con PasswordDigest", info.manufacturer == "Bench Cam" && info.model == "BC-100", "${info.manufacturer} ${info.model} fw ${info.firmware}")
        val profiles = c.profilesWithUris()
        check("[onvif] GetProfiles + GetStreamUri → URLs RTSP (principal primero)", profiles.size == 2 && profiles[0].uri == "rtsp://127.0.0.1:8554/onvif1?a=1&b=2" && profiles[1].uri?.contains("/onvif2") == true,
            profiles.joinToString { "${it.token} ${it.width}x${it.height} ${it.uri}" })
        val bad = try { OnvifClient("http://127.0.0.1:18080/onvif/device_service", USER, "mala").deviceInformation(); null } catch (e: OnvifException) { e }
        check("[onvif] contraseña incorrecta → error de autenticación", bad?.auth == true, bad?.message ?: "sin error")
    } finally { onvif.stop(0) }

    // --- Relocalización por cambio de IP ---
    val t = LocateTarget("192.168.250.250", 8554, "/onvif1", USER, PASS, null, null, null)
    val r1 = CameraLocator.locate(t, listOf("127.0.0.1", "127.0.0.3"), emptySet())
    check("[relocalizar] encuentra la cámara en su nueva IP usando sus credenciales (Digest)", r1.host == "127.0.0.1", "${r1.method} ${r1.candidates}")
    val r2 = CameraLocator.locate(t, listOf("127.0.0.1"), setOf("127.0.0.1"))
    check("[relocalizar] no toma la IP de otra cámara ya configurada", r2.host == null, r2.method)
    val twin = TestRtspServer(8554, sources, USER, PASS, null, bindIp = "127.0.0.2", relayMedia = false)
    twin.start()
    try {
        val r3 = CameraLocator.locate(t, listOf("127.0.0.1", "127.0.0.2"), emptySet())
        check("[relocalizar] dos cámaras idénticas → no cambia nada (ambigua)", r3.host == null && r3.candidates.size == 2, "${r3.method} ${r3.candidates}")
    } finally { twin.stop() }

    // --- Audio de retorno (ONVIF backchannel) ---
    val ok = OnvifBackchannelProvider(RtspEndpoint("127.0.0.1", 8554, "/onvif1"), USER, PASS).probe()
    check("[hablar] cámara que anuncia backchannel → compatible", ok.supported && ok.codec == "PCMU", ok.reason)
    val no = OnvifBackchannelProvider(RtspEndpoint("127.0.0.1", 8554, "/aac"), USER, PASS).probe()
    check("[hablar] cámara sin backchannel → 'no compatible'", !no.supported, no.reason)
    val out = File(work, "backchannel.ulaw"); out.delete()
    val s = OnvifBackchannelProvider(RtspEndpoint("127.0.0.1", 8554, "/onvif1"), USER, PASS).open()
    val pcm = ShortArray(8000 * 2) { i -> (Math.sin(2 * Math.PI * 1000 * i / 8000.0) * 12000).toInt().toShort() }
    var i = 0
    while (i < pcm.size) { s.send(pcm.copyOfRange(i, minOf(i + 160, pcm.size)), minOf(160, pcm.size - i)); i += 160; Thread.sleep(20) }
    Thread.sleep(500); s.close(); Thread.sleep(300)
    val wav = File(work, "backchannel.wav")
    run("ffmpeg", "-v", "error", "-y", "-f", "mulaw", "-ar", "8000", "-ac", "1", "-i", out.absolutePath, wav.absolutePath)
    val (secs, freq) = audioStats(wav)
    check("[hablar] la cámara recibe 2 s de voz (tono 1 kHz decodificado por ffmpeg)", Math.abs(secs - 2.0) < 0.05 && Math.abs(freq - 1000) < 10, "%.2fs %.1f Hz".format(secs, freq))

    // --- Codificadores G.711 = ffmpeg, byte a byte ---
    val ramp = ShortArray(65536) { (it - 32768).toShort() }
    val rawIn = File(work, "ramp.s16"); rawIn.writeBytes(ByteArray(ramp.size * 2) { k -> if (k % 2 == 0) ramp[k / 2].toByte() else (ramp[k / 2].toInt() shr 8).toByte() })
    for ((codec, alaw) in listOf("pcm_mulaw" to false, "pcm_alaw" to true)) {
        val ref = File(work, "ref_$codec.raw")
        run("ffmpeg", "-v", "error", "-y", "-f", "s16le", "-ar", "8000", "-ac", "1", "-i", rawIn.absolutePath, "-c:a", codec, "-f", if (alaw) "alaw" else "mulaw", ref.absolutePath)
        val expect = ref.readBytes()
        val mine = ByteArray(ramp.size) { k -> if (alaw) G711.linearToAlaw(ramp[k].toInt()) else G711.linearToUlaw(ramp[k].toInt()) }
        val diff = (0 until minOf(expect.size, mine.size)).count { expect[it] != mine[it] }
        check("[g711] codificador ${if (alaw) "A-law" else "µ-law"} idéntico a ffmpeg en las 65536 muestras", expect.size == mine.size && diff == 0, "$diff diferencias")
        val dec = if (alaw) G711.ALAW_TO_PCM else G711.ULAW_TO_PCM
        val back = File(work, "dec_$codec.s16")
        run("ffmpeg", "-v", "error", "-y", "-f", if (alaw) "alaw" else "mulaw", "-ar", "8000", "-ac", "1", "-i", ref.absolutePath, "-f", "s16le", back.absolutePath)
        val ffDec = back.readBytes()
        val ddiff = (0 until 256).count { v ->
            val k = expect.indexOfFirst { (it.toInt() and 0xff) == v }
            k >= 0 && ((ffDec[k * 2].toInt() and 0xff) or (ffDec[k * 2 + 1].toInt() shl 8)).toShort() != dec[v]
        }
        check("[g711] decodificador ${if (alaw) "A-law" else "µ-law"} idéntico a ffmpeg", ddiff == 0, "$ddiff diferencias")
    }
}
