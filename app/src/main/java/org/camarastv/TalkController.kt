package org.camarastv

import android.app.Activity
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import org.camarastv.core.TalkSession
import org.camarastv.core.TalkbackRegistry
import org.camarastv.core.TalkbackSupport
import java.util.concurrent.ConcurrentHashMap

enum class TalkState { CHECKING, UNSUPPORTED, DISABLED, READY, CONNECTING, TALKING }

/**
 * Botón "mantener para hablar": micrófono del equipo (o USB) → G.711 → canal de retorno de la cámara.
 * Solo se habilita si la cámara anuncia un canal de retorno compatible (ONVIF backchannel).
 */
class TalkController(private val act: Activity, private val onState: (TalkState, String) -> Unit) {

    companion object {
        /** Resultado de la comprobación por cámara durante la sesión de la app. */
        private val cache = ConcurrentHashMap<String, TalkbackSupport>()
        const val PERMISSION_REQUEST = 77
    }

    private var cam: Camera? = null
    private var support: TalkbackSupport? = null
    @Volatile private var talking = false
    private var worker: Thread? = null

    fun bind(c: Camera) {
        stop()
        cam = c
        support = null
        if (!AppSettings(act).talkbackEnabled) { post(TalkState.DISABLED, "Micrófono desactivado en Ajustes"); return }
        cache[c.id]?.let { apply(it); return }
        post(TalkState.CHECKING, "Comprobando si la cámara admite audio de retorno…")
        Thread {
            val ep = c.mainEndpoint
            val s = try { TalkbackRegistry.providerFor(c.manufacturer.ifBlank { null }, ep, c.user, c.password).probe() }
            catch (e: Exception) { TalkbackSupport(false, null, e.message ?: "error") }
            if (cam?.id == c.id) { cache[c.id] = s; act.runOnUiThread { apply(s) } }
        }.start()
    }

    private fun apply(s: TalkbackSupport) {
        support = s
        if (s.supported) post(TalkState.READY, "Mantén OK (o el botón) para hablar") else post(TalkState.UNSUPPORTED, "Dispositivo no compatible: ${s.reason}")
    }

    private fun hasMicPermission(): Boolean =
        Build.VERSION.SDK_INT < 23 || act.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    fun start() {
        val c = cam ?: return
        if (support?.supported != true || talking) return
        if (!hasMicPermission()) {
            if (Build.VERSION.SDK_INT >= 23) act.requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), PERMISSION_REQUEST)
            post(TalkState.READY, "Permite el micrófono y vuelve a intentar")
            return
        }
        talking = true
        post(TalkState.CONNECTING, "Conectando con el parlante…")
        worker = Thread({ talkLoop(c) }, "talk").apply { start() }
    }

    fun stop() {
        talking = false
        worker?.join(1500)
        worker = null
    }

    fun release() { stop(); cam = null }

    private fun talkLoop(c: Camera) {
        var session: TalkSession? = null
        var rec: AudioRecord? = null
        try {
            session = TalkbackRegistry.providerFor(c.manufacturer.ifBlank { null }, c.mainEndpoint, c.user, c.password).open()
            val rate = session.sampleRate
            val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            if (min <= 0) throw IllegalStateException("Este equipo no tiene micrófono (conecta uno USB)")
            rec = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, rate / 5 * 2))
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                rec.release()
                rec = AudioRecord(MediaRecorder.AudioSource.MIC, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, rate / 5 * 2))
            }
            if (rec.state != AudioRecord.STATE_INITIALIZED) throw IllegalStateException("No se pudo abrir el micrófono")
            rec.startRecording()
            act.runOnUiThread { if (talking) onState(TalkState.TALKING, "🔴 Transmitiendo audio…") }
            val buf = ShortArray(rate / 50) // 20 ms
            while (talking) {
                val n = rec.read(buf, 0, buf.size)
                if (n > 0) session.send(buf, n)
            }
            post(TalkState.READY, "Mantén OK (o el botón) para hablar")
        } catch (e: Exception) {
            talking = false
            post(TalkState.READY, "No se pudo hablar: ${e.message}")
        } finally {
            try { rec?.stop() } catch (_: Exception) {}
            try { rec?.release() } catch (_: Exception) {}
            try { session?.close() } catch (_: Exception) {}
        }
    }

    private fun post(s: TalkState, text: String) = act.runOnUiThread { onState(s, text) }
}
