package org.camarastv

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.util.VLCVideoLayout

/**
 * Reproductor en vivo de una cámara dentro de un VLCVideoLayout,
 * con reconexión automática si se cae la señal.
 */
class LivePlayer(
    private val ctx: Context,
    private val layout: VLCVideoLayout,
    private val onState: (String) -> Unit
) {
    private val handler = Handler(Looper.getMainLooper())
    private var player: MediaPlayer? = null
    private var cam: Camera? = null
    private var url: String = ""
    private var audio = false
    private var released = false
    private var gotVideo = false

    /** Volumen 0–150 (solo si se reproduce con audio). */
    var volume = 100
        set(v) { field = v; if (audio) player?.setVolume(v) }

    /** Reproductor actual (para elegir pista de audio). */
    fun current(): MediaPlayer? = player

    private val retry = Runnable { startInternal() }
    private val noVideoTimeout = Runnable {
        if (!gotVideo) fail("Sin video, reintentando…")
    }

    fun play(cam: Camera, url: String, withAudio: Boolean) {
        this.cam = cam
        this.url = url
        this.audio = withAudio
        released = false
        startInternal()
    }

    private fun startInternal() {
        handler.removeCallbacks(retry)
        handler.removeCallbacks(noVideoTimeout)
        stopPlayer()
        if (released) return
        val c = cam ?: return
        gotVideo = false
        val mp = MediaPlayer(Vlc.get(ctx))
        player = mp
        mp.attachViews(layout, null, false, false)
        mp.setVideoScale(MediaPlayer.ScaleType.SURFACE_BEST_FIT)
        val media = Vlc.cameraMedia(ctx, url, c, 500)
        if (!audio) media.addOption(":no-audio")
        mp.setMedia(media)
        media.release()
        if (audio) mp.setVolume(volume)
        mp.setEventListener(object : MediaPlayer.EventListener {
            override fun onEvent(event: MediaPlayer.Event) {
                when (event.type) {
                    MediaPlayer.Event.Vout -> handler.post {
                        if (player !== mp) return@post
                        gotVideo = true
                        handler.removeCallbacks(noVideoTimeout)
                        onState("")
                    }
                    MediaPlayer.Event.Playing -> handler.post { if (player === mp && !gotVideo) onState("Cargando…") }
                    MediaPlayer.Event.EncounteredError -> handler.post { if (player === mp) fail("Sin conexión, reintentando…") }
                    MediaPlayer.Event.EndReached -> handler.post { if (player === mp) fail("Señal perdida, reintentando…") }
                }
            }
        })
        onState("Conectando…")
        mp.play()
        handler.postDelayed(noVideoTimeout, 25_000)
    }

    private fun fail(msg: String) {
        if (released) return
        onState(msg)
        handler.removeCallbacks(noVideoTimeout)
        stopPlayer()
        handler.removeCallbacks(retry)
        handler.postDelayed(retry, 5_000)
    }

    private fun stopPlayer() {
        val mp = player ?: return
        player = null
        try {
            mp.stop()
            mp.detachViews()
            mp.release()
        } catch (_: Exception) {
        }
    }

    fun release() {
        released = true
        handler.removeCallbacksAndMessages(null)
        stopPlayer()
    }
}
