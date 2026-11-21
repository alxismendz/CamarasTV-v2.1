package org.camarastv

import org.camarastv.core.CameraLocator
import org.camarastv.core.FailKind
import org.camarastv.core.H264Config
import org.camarastv.core.H265Config
import org.camarastv.core.B64
import org.camarastv.core.OnvifClient
import org.camarastv.core.OnvifException
import org.camarastv.core.RtspEndpoint
import org.camarastv.core.RtspException
import org.camarastv.core.RtspProbe
import org.camarastv.core.Sdp

/** Resultado de probar / buscar las rutas de una cámara con SUS credenciales. */
class ProbeReport(
    val ok: Boolean,
    val mainPath: String? = null,
    val subPath: String? = null,
    val message: String,
    val signature: String? = null,
    val manufacturer: String? = null,
    val model: String? = null,
    val authFailed: Boolean = false
)

/** Se ejecuta en un hilo de fondo (hace E/S de red). */
object CameraProbe {

    fun summary(sdp: Sdp): String {
        val v = sdp.videos.firstOrNull()
        val vText = if (v == null) "sin vídeo" else {
            var res = ""
            if (v.codec == "H264") v.params["sprop-parameter-sets"]?.substringBefore(',')?.let { H264Config.parseSps(B64.decode(it)) }?.let { res = " ${it.width}x${it.height}" }
            if (v.codec == "H265") v.params["sprop-sps"]?.let { H265Config.parseSps(B64.decode(it)) }?.let { res = " ${it.info.width}x${it.info.height}" }
            when (v.codec) { "H264" -> "H.264"; "H265" -> "H.265"; else -> "${v.codec} (no grabable)" } + res
        }
        val a = sdp.cameraAudios.firstOrNull()
        val aText = when (a?.codec) {
            null -> "sin audio"
            "PCMA" -> "audio G.711 A-law"
            "PCMU" -> "audio G.711 µ-law"
            "MPEG4-GENERIC" -> "audio AAC"
            "L16" -> "audio PCM"
            else -> "audio ${a.codec} (no compatible)"
        }
        return "$vText · $aText"
    }

    /** Prueba las rutas configuradas. */
    fun test(c: Camera): ProbeReport {
        val parts = mutableListOf<String>()
        var ok = false
        var sig: String? = null
        for ((label, ep) in listOf("Principal" to c.mainEndpoint, "Secundario" to c.subEndpoint).distinctBy { it.second }) {
            try {
                val sdp = RtspProbe.describe(ep.host, ep.port, ep.path, c.user, c.password)
                parts.add("$label: ✔ ${summary(sdp)}")
                if (label == "Principal") sig = CameraLocator.signature(sdp)
                ok = true
            } catch (e: RtspException) {
                parts.add("$label: ✘ ${e.message}")
                if (e.kind == FailKind.AUTH) return ProbeReport(false, message = parts.joinToString("\n"), authFailed = true)
            }
        }
        return ProbeReport(ok, message = parts.joinToString("\n"), signature = sig)
    }

    /**
     * Busca las rutas: primero por ONVIF (GetStreamUri, exacto), luego las rutas conocidas de la marca.
     * Se detiene al primer rechazo de contraseña: nunca prueba contraseñas.
     */
    fun findPaths(c: Camera, progress: (String) -> Unit): ProbeReport {
        var manufacturer: String? = null
        var model: String? = null
        if (c.onvifUrl.isNotBlank()) {
            progress("Consultando ONVIF…")
            try {
                val oc = OnvifClient(c.onvifUrl, c.user, c.password)
                oc.syncClock()
                try { oc.deviceInformation().let { manufacturer = it.manufacturer; model = it.model } } catch (_: OnvifException) {}
                val uris = oc.profilesWithUris().mapNotNull { p -> p.uri?.let { RtspEndpoint.parse(it)?.first } }
                if (uris.isNotEmpty()) {
                    val main = uris[0]
                    val sub = uris.getOrNull(1)
                    val sdp = RtspProbe.describe(c.host, main.port, main.path, c.user, c.password)
                    return ProbeReport(true, main.path, sub?.path, "✔ Rutas obtenidas por ONVIF\n${summary(sdp)}", CameraLocator.signature(sdp), manufacturer, model)
                }
            } catch (e: OnvifException) {
                if (e.auth) progress("ONVIF rechazó la contraseña; probando rutas RTSP…")
            } catch (e: RtspException) {
                if (e.kind == FailKind.AUTH) return ProbeReport(false, message = "✘ Usuario o contraseña incorrectos", authFailed = true)
            } catch (_: Exception) {
            }
        }
        val found = mutableListOf<Pair<String, Sdp>>()
        val paths = (listOf(c.mainPath, c.subPath).filter { it.isNotBlank() && !it.startsWith("rtsp", true) } + c.brand.candidates).distinct()
        for ((i, p) in paths.withIndex()) {
            progress("Probando $p (${i + 1}/${paths.size})")
            try {
                val sdp = RtspProbe.describe(c.host, c.port, p, c.user, c.password)
                if (sdp.videos.isNotEmpty() || sdp.audios.isNotEmpty()) found.add(p to sdp)
                if (found.size >= 2) break
            } catch (e: RtspException) {
                if (e.kind == FailKind.AUTH) return ProbeReport(false, message = "✘ Usuario o contraseña incorrectos (se detuvo la búsqueda para no bloquear la cámara)", authFailed = true)
                if (e.kind == FailKind.UNREACHABLE) return ProbeReport(false, message = "✘ ${e.message}")
            } catch (_: Exception) {
            }
        }
        if (found.isEmpty()) return ProbeReport(false, message = "✘ Ninguna ruta conocida respondió. Revisa que RTSP/ONVIF esté activado (ver guía) o escribe la ruta a mano.")
        return ProbeReport(true, found[0].first, found.getOrNull(1)?.first,
            "✔ Encontrado: ${found.joinToString { it.first }}\n${summary(found[0].second)}", CameraLocator.signature(found[0].second), manufacturer, model)
    }
}
