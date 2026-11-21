package org.camarastv.core

import java.util.Random

/** Resultado de comprobar si una cámara acepta audio de retorno (hablar por su parlante). */
class TalkbackSupport(val supported: Boolean, val codec: String?, val reason: String)

/**
 * Proveedor de "hablar por la cámara". La reproducción y la grabación no dependen de esto:
 * cada fabricante puede tener su propio proveedor sin tocar el resto de la app.
 */
interface TalkbackProvider {
    val name: String
    fun probe(): TalkbackSupport
    fun open(): TalkSession
}

interface TalkSession : AutoCloseable {
    /** Frecuencia de muestreo que espera la cámara (normalmente 8000 Hz). */
    val sampleRate: Int
    /** Envía PCM 16 bits mono. */
    fun send(pcm: ShortArray, count: Int)
    override fun close()
}

/**
 * ONVIF Audio Backchannel (Streaming Spec, "Require: www.onvif.org/ver20/backchannel").
 * La cámara lo anuncia como una pista de audio adicional marcada "sendonly" en el SDP.
 * Solo se admiten G.711 µ-law/A-law (lo que usan casi todas las cámaras con backchannel).
 */
class OnvifBackchannelProvider(
    private val ep: RtspEndpoint,
    private val user: String,
    private val password: String
) : TalkbackProvider {
    override val name = "ONVIF backchannel"

    companion object {
        const val REQUIRE = "www.onvif.org/ver20/backchannel"
    }

    /** El canal de retorno es la pista de audio que la cámara RECIBE: "a=recvonly". */
    private fun backMedia(sdp: Sdp): SdpMedia? =
        sdp.audios.firstOrNull { it.isBackchannel } ?: sdp.audios.drop(1).firstOrNull { it.direction == "sendrecv" }

    private val G711 = setOf("PCMU", "PCMA")

    override fun probe(): TalkbackSupport {
        return try {
            RtspClient(ep.host, ep.port, user, password, connectTimeoutMs = 3000, readTimeoutMs = 4000).use { c ->
                c.connect()
                c.require = REQUIRE
                val (sdp, _) = c.describe(ep.url)
                val m = backMedia(sdp) ?: return TalkbackSupport(false, null, "La cámara no anuncia canal de retorno de audio")
                val pt = m.ptFor(G711) ?: return TalkbackSupport(false, m.codec, "Canal de retorno con códec ${m.codec} no compatible")
                val codec = m.mapFor(pt)!!.encoding.uppercase()
                TalkbackSupport(true, codec, "Compatible (ONVIF backchannel $codec)")
            }
        } catch (e: RtspException) {
            when (e.kind) {
                FailKind.UNSUPPORTED -> TalkbackSupport(false, null, "La cámara no admite ONVIF backchannel")
                FailKind.AUTH -> TalkbackSupport(false, null, "Credenciales rechazadas")
                else -> TalkbackSupport(false, null, e.message ?: "Error")
            }
        } catch (e: Exception) {
            TalkbackSupport(false, null, e.message ?: "Error")
        }
    }

    override fun open(): TalkSession {
        val c = RtspClient(ep.host, ep.port, user, password, connectTimeoutMs = 3000, readTimeoutMs = 30000)
        try {
            c.connect()
            c.require = REQUIRE
            val (sdp, base) = c.describe(ep.url)
            val m = backMedia(sdp) ?: throw RtspException("Sin canal de retorno", FailKind.UNSUPPORTED)
            val pt = m.ptFor(G711) ?: throw RtspException("Códec ${m.codec} no compatible", FailKind.UNSUPPORTED)
            val map = m.mapFor(pt)!!
            val s = c.setupTcp(Sdp.resolve(base, m.control), 10)
            c.play(ep.url)
            return OnvifTalk(c, ep.url, s.rtpChannel, pt, map.encoding.equals("PCMA", true), map.clockRate)
        } catch (e: Exception) {
            c.close(); throw e
        }
    }

    private class OnvifTalk(
        private val c: RtspClient,
        private val url: String,
        private val channel: Int,
        private val pt: Int,
        private val alaw: Boolean,
        override val sampleRate: Int
    ) : TalkSession {
        private var seq = Random().nextInt(65535)
        private var ts = Random().nextInt().toLong() and 0xffffffffL
        private val ssrc = Random().nextInt().toLong() and 0xffffffffL
        private var first = true
        @Volatile private var open = true
        private var lastKeep = System.currentTimeMillis()
        private val drain = Thread({
            try { while (open) c.readNext() } catch (_: Exception) {}
        }, "talk-drain").apply { isDaemon = true; start() }

        override fun send(pcm: ShortArray, count: Int) {
            if (!open) return
            var off = 0
            val chunk = sampleRate / 50 // 20 ms
            while (off < count) {
                val n = minOf(chunk, count - off)
                val pkt = ByteArray(12 + n)
                pkt[0] = 0x80.toByte()
                pkt[1] = ((if (first) 0x80 else 0) or pt).toByte()
                pkt[2] = (seq ushr 8).toByte(); pkt[3] = seq.toByte()
                pkt[4] = (ts ushr 24).toByte(); pkt[5] = (ts ushr 16).toByte(); pkt[6] = (ts ushr 8).toByte(); pkt[7] = ts.toByte()
                pkt[8] = (ssrc ushr 24).toByte(); pkt[9] = (ssrc ushr 16).toByte(); pkt[10] = (ssrc ushr 8).toByte(); pkt[11] = ssrc.toByte()
                for (i in 0 until n) {
                    val s = pcm[off + i].toInt()
                    pkt[12 + i] = if (alaw) G711.linearToAlaw(s) else G711.linearToUlaw(s)
                }
                c.sendInterleaved(channel, pkt, 0, pkt.size)
                first = false
                seq = (seq + 1) and 0xffff
                ts = (ts + n) and 0xffffffffL
                off += n
            }
            val now = System.currentTimeMillis()
            if (now - lastKeep > 20_000) { try { c.keepAlive(url) } catch (_: Exception) {}; lastKeep = now }
        }

        override fun close() {
            open = false
            try { c.teardown(url) } catch (_: Exception) {}
            c.close()
            drain.interrupt()
        }
    }
}

/** Registro de proveedores: se agregan fabricantes sin tocar la reproducción ni la grabación. */
object TalkbackRegistry {
    /** Fábricas por marca. Por ahora todas usan ONVIF; Yoosee/V380 usan protocolos propietarios no documentados. */
    private val factories = LinkedHashMap<String, (RtspEndpoint, String, String) -> TalkbackProvider>()

    init {
        register("ONVIF") { ep, u, p -> OnvifBackchannelProvider(ep, u, p) }
    }

    fun register(brand: String, f: (RtspEndpoint, String, String) -> TalkbackProvider) { factories[brand] = f }

    fun providerFor(brand: String?, ep: RtspEndpoint, user: String, pass: String): TalkbackProvider =
        (factories[brand] ?: factories.getValue("ONVIF"))(ep, user, pass)
}
