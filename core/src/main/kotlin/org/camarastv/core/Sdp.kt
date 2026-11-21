package org.camarastv.core

data class RtpMap(val encoding: String, val clockRate: Int, val channels: Int)

class SdpMedia(val type: String, val payloadTypes: List<Int>) {
    var control: String? = null
    var direction: String = "sendrecv"
    val rtpmap = HashMap<Int, RtpMap>()
    val fmtp = HashMap<Int, Map<String, String>>()

    val pt: Int get() = payloadTypes.firstOrNull() ?: -1

    /** Códec del primer payload, en mayúsculas (H264, H265, PCMA, PCMU, MPEG4-GENERIC…). */
    val map: RtpMap? get() = rtpmap[pt] ?: STATIC[pt]

    val codec: String get() = map?.encoding?.uppercase() ?: "PT$pt"
    val clockRate: Int get() = map?.clockRate ?: 90000
    val channels: Int get() = map?.channels ?: 1
    val params: Map<String, String> get() = fmtp[pt] ?: emptyMap()

    /**
     * Dirección vista desde la cámara (RFC 3264 / ONVIF Streaming): "sendonly" = la cámara ENVÍA
     * (audio y vídeo normales); "recvonly" = la cámara RECIBE (canal de retorno para hablar).
     */
    val isBackchannel: Boolean get() = direction == "recvonly"

    /** Primer tipo de payload cuyo códec está en [codecs] (las cámaras ONVIF pueden listar varios). */
    fun ptFor(codecs: Set<String>): Int? = payloadTypes.firstOrNull { p -> (rtpmap[p] ?: STATIC[p])?.encoding?.uppercase() in codecs }
    fun mapFor(p: Int): RtpMap? = rtpmap[p] ?: STATIC[p]

    fun describe(): String = "$type $direction " + payloadTypes.joinToString(",") { p -> mapFor(p)?.let { "${it.encoding}/${it.clockRate}" } ?: "PT$p" }

    companion object {
        val STATIC = mapOf(
            0 to RtpMap("PCMU", 8000, 1),
            8 to RtpMap("PCMA", 8000, 1),
            10 to RtpMap("L16", 44100, 2),
            11 to RtpMap("L16", 44100, 1),
            14 to RtpMap("MPA", 90000, 1),
            26 to RtpMap("JPEG", 90000, 1)
        )
    }
}

class Sdp(val sessionControl: String?, val media: List<SdpMedia>, val raw: String) {

    val videos: List<SdpMedia> get() = media.filter { it.type == "video" }
    val audios: List<SdpMedia> get() = media.filter { it.type == "audio" }

    /** Audio que la cámara envía (excluye el canal de retorno y las pistas inactivas). */
    val cameraAudios: List<SdpMedia> get() = audios.filter { !it.isBackchannel && it.direction != "inactive" }

    companion object {
        fun parse(text: String): Sdp {
            val media = mutableListOf<SdpMedia>()
            var sessionControl: String? = null
            var sessionDirection: String? = null
            var cur: SdpMedia? = null
            for (rawLine in text.split('\n')) {
                val line = rawLine.trim()
                if (line.length < 2 || line[1] != '=') continue
                val v = line.substring(2)
                when (line[0]) {
                    'm' -> {
                        val p = v.split(' ').filter { it.isNotEmpty() }
                        val pts = p.drop(3).mapNotNull { it.toIntOrNull() }
                        cur = SdpMedia(p.getOrElse(0) { "" }, pts).also {
                            if (sessionDirection != null) it.direction = sessionDirection!!
                            media.add(it)
                        }
                    }
                    'a' -> {
                        val name = v.substringBefore(':')
                        val value = if (v.contains(':')) v.substringAfter(':') else ""
                        val m = cur
                        when (name.lowercase()) {
                            "control" -> if (m == null) sessionControl = value else m.control = value
                            "sendonly", "recvonly", "sendrecv", "inactive" ->
                                if (m == null) sessionDirection = name.lowercase() else m.direction = name.lowercase()
                            "rtpmap" -> if (m != null) {
                                val pt = value.substringBefore(' ').toIntOrNull()
                                val enc = value.substringAfter(' ').trim().split('/')
                                if (pt != null && enc.isNotEmpty()) {
                                    m.rtpmap[pt] = RtpMap(
                                        enc[0],
                                        enc.getOrNull(1)?.toIntOrNull() ?: 90000,
                                        enc.getOrNull(2)?.toIntOrNull() ?: 1
                                    )
                                }
                            }
                            "fmtp" -> if (m != null) {
                                val pt = value.substringBefore(' ').toIntOrNull()
                                if (pt != null) {
                                    val map = LinkedHashMap<String, String>()
                                    value.substringAfter(' ', "").split(';').forEach { kv ->
                                        val k = kv.substringBefore('=').trim().lowercase()
                                        if (k.isNotEmpty()) map[k] = kv.substringAfter('=', "").trim()
                                    }
                                    m.fmtp[pt] = map
                                }
                            }
                        }
                    }
                }
            }
            return Sdp(sessionControl, media, text)
        }

        /** Resuelve la URL de control de una pista respecto a la URL base. */
        fun resolve(base: String, control: String?): String {
            if (control.isNullOrEmpty() || control == "*") return base
            if (control.startsWith("rtsp://", true) || control.startsWith("rtsps://", true)) return control
            return if (base.endsWith("/")) base + control.trimStart('/') else base + "/" + control.trimStart('/')
        }
    }
}
