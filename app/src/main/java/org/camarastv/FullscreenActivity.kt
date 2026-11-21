package org.camarastv

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.util.VLCVideoLayout
import java.io.File
import java.util.Locale

/**
 * Pantalla completa.
 * - En vivo: ◀ ▶ cambian de cámara.
 * - Grabación: OK pausa, ◀ ▶ retrocede/avanza 10 s, ▲ ▼ archivo anterior/siguiente.
 */
class FullscreenActivity : Activity() {

    companion object {
        const val EXTRA_CAM = "cam"
        const val EXTRA_FILES = "files"
        const val EXTRA_INDEX = "index"
    }

    private lateinit var video: VLCVideoLayout
    private lateinit var info: TextView
    private lateinit var center: TextView
    private val handler = Handler(Looper.getMainLooper())

    // En vivo
    private var cams: List<Camera> = emptyList()
    private var camIndex = 0
    private var live: LivePlayer? = null

    // Grabaciones
    private var files: Array<String> = emptyArray()
    private var fileIndex = 0
    private var filePlayer: MediaPlayer? = null

    private val isLive get() = files.isEmpty()

    // Audio
    private lateinit var settings: AppSettings
    private lateinit var talkBtn: TextView
    private var talk: TalkController? = null
    private var talkState = TalkState.DISABLED

    private val ticker = object : Runnable {
        override fun run() {
            updateFileInfo()
            handler.postDelayed(this, 1000)
        }
    }
    private val hideHint = Runnable { center.visibility = View.GONE }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val root = FrameLayout(this)
        root.setBackgroundColor(Color.BLACK)
        video = VLCVideoLayout(this)
        root.addView(video, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

        info = label("", 17f, Color.WHITE, bold = true)
        info.background = android.graphics.drawable.GradientDrawable(
            android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(withAlpha(Color.BLACK, 0xCC), Color.TRANSPARENT)
        )
        info.setPadding(dp(24), dp(16), dp(24), dp(36))
        root.addView(info, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP))

        center = label("", 17f, Color.WHITE, bold = true)
        center.gravity = Gravity.CENTER
        center.background = rounded(withAlpha(Color.BLACK, 0xC0), 24)
        center.setPadding(dp(22), dp(12), dp(22), dp(12))
        root.addView(center, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER))

        // Botón de micrófono (mantener pulsado para hablar)
        talkBtn = label("Micrófono", 15f, Color.WHITE, bold = true)
        talkBtn.background = rounded(withAlpha(Color.BLACK, 0xC0), 28)
        talkBtn.setPadding(dp(18), dp(10), dp(20), dp(10))
        talkBtn.compoundDrawablePadding = dp(8)
        getDrawable(R.drawable.ic_mic)?.mutate()?.let { d -> d.setTint(Color.WHITE); d.setBounds(0, 0, dp(20), dp(20)); talkBtn.setCompoundDrawables(d, null, null, null) }
        talkBtn.visibility = View.GONE
        talkBtn.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> talkStart()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> talkStop()
            }
            true
        }
        val tlp = FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.END)
        tlp.setMargins(0, 0, dp(16), dp(16))
        root.addView(talkBtn, tlp)
        setContentView(root)
        settings = AppSettings(this)

        files = intent.getStringArrayExtra(EXTRA_FILES) ?: emptyArray()
        fileIndex = intent.getIntExtra(EXTRA_INDEX, 0)
        if (isLive) {
            cams = CameraStore.load(this).filter { it.visible }
            val id = intent.getStringExtra(EXTRA_CAM)
            camIndex = cams.indexOfFirst { it.id == id }.coerceAtLeast(0)
        }
    }

    override fun onStart() {
        super.onStart()
        if (isLive) {
            live = LivePlayer(this, video) { s -> showCenter(s, 0) }.also { it.volume = settings.playbackVolume }
            talk = TalkController(this) { st, text -> onTalkState(st, text) }
            playLive()
            showCenter((if (cams.size > 1) "◀ ▶ cambiar de cámara · " else "") + "▲ ▼ volumen · MENÚ pista de audio", 3500)
        } else {
            playFile()
            handler.post(ticker)
            showCenter("OK pausa · ◀ ▶ 10 s · ▲ ▼ archivo anterior/siguiente · MENÚ pista de audio", 4000)
        }
    }

    override fun onStop() {
        handler.removeCallbacksAndMessages(null)
        talk?.release()
        talk = null
        live?.release()
        live = null
        releaseFilePlayer()
        super.onStop()
    }

    // ---------- En vivo ----------

    private fun playLive() {
        val c = cams.getOrNull(camIndex) ?: run { finish(); return }
        val st = RecordingService.status[c.id]?.info
        info.text = "●  EN VIVO   ${c.name}" + (st?.let { "    ·    ${it.videoText()}  ·  ${it.audioText()}" } ?: "")
        live?.play(c, c.mainUrl, withAudio = true)
        talk?.bind(c)
    }

    // ---------- Audio: volumen, pista, micrófono ----------

    private fun changeVolume(delta: Int) {
        val v = (settings.playbackVolume + delta).coerceIn(0, 150)
        settings.playbackVolume = v
        live?.volume = v
        filePlayer?.setVolume(v)
        showCenter("Volumen $v %", 1000)
    }

    private fun chooseAudioTrack() {
        val mp = live?.current() ?: filePlayer ?: return
        val tracks = try { mp.audioTracks } catch (_: Exception) { null }
        if (tracks == null || tracks.size <= 1) {
            showCenter(if (tracks.isNullOrEmpty()) "Esta transmisión no tiene audio" else "Solo hay una pista de audio", 2000)
            return
        }
        val current = mp.audioTrack
        val names = tracks.map { it.name ?: "Pista ${it.id}" }.toTypedArray()
        android.app.AlertDialog.Builder(this).setTitle("Pista de audio")
            .setSingleChoiceItems(names, tracks.indexOfFirst { it.id == current }) { d, w -> mp.setAudioTrack(tracks[w].id); d.dismiss() }
            .show()
    }

    private fun onTalkState(st: TalkState, text: String) {
        talkState = st
        talkBtn.visibility = if (isLive) View.VISIBLE else View.GONE
        talkBtn.text = when (st) {
            TalkState.CHECKING -> "Comprobando micrófono…"
            TalkState.UNSUPPORTED -> "Dispositivo no compatible"
            TalkState.DISABLED -> "Micrófono desactivado"
            TalkState.READY -> "Mantén OK para hablar"
            TalkState.CONNECTING -> "Conectando…"
            TalkState.TALKING -> "Transmitiendo audio"
        }
        val bg = when (st) {
            TalkState.TALKING -> Pal.DANGER
            TalkState.READY, TalkState.CONNECTING -> Pal.ACCENT
            else -> withAlpha(Color.BLACK, 0xC0)
        }
        talkBtn.background = rounded(bg, 28)
        talkBtn.alpha = if (st == TalkState.UNSUPPORTED || st == TalkState.DISABLED) 0.7f else 1f
        // Silenciar la cámara mientras se habla para evitar eco
        live?.volume = if (st == TalkState.TALKING || st == TalkState.CONNECTING) 0 else settings.playbackVolume
        if (st == TalkState.UNSUPPORTED || (st == TalkState.READY && text.startsWith("No se pudo"))) showCenter(text, 3000)
    }

    private fun talkStart() { if (talkState == TalkState.READY) talk?.start() else if (talkState == TalkState.UNSUPPORTED) showCenter("Esta cámara no admite audio de retorno", 2000) }

    private fun talkStop() { talk?.stop() }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (isLive && (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER)) { talkStop(); return true }
        return super.onKeyUp(keyCode, event)
    }

    private fun switchCam(delta: Int) {
        if (cams.size < 2) return
        camIndex = (camIndex + delta + cams.size) % cams.size
        playLive()
    }

    // ---------- Grabaciones ----------

    private fun playFile() {
        releaseFilePlayer()
        val path = files.getOrNull(fileIndex) ?: run { finish(); return }
        val mp = MediaPlayer(Vlc.get(this))
        mp.attachViews(video, null, false, false)
        mp.setVideoScale(MediaPlayer.ScaleType.SURFACE_BEST_FIT)
        val media = Media(Vlc.get(this), path)
        media.setHWDecoderEnabled(true, false)
        mp.setMedia(media)
        media.release()
        mp.setVolume(settings.playbackVolume)
        mp.setEventListener(object : MediaPlayer.EventListener {
            override fun onEvent(event: MediaPlayer.Event) {
                if (event.type == MediaPlayer.Event.EndReached) handler.post {
                    if (filePlayer === mp) nextFile(1)
                }
            }
        })
        filePlayer = mp
        mp.play()
        updateFileInfo()
    }

    private fun releaseFilePlayer() {
        val mp = filePlayer ?: return
        filePlayer = null
        try {
            mp.stop()
            mp.detachViews()
            mp.release()
        } catch (_: Exception) {
        }
    }

    private fun nextFile(delta: Int) {
        val ni = fileIndex + delta
        if (ni < 0 || ni >= files.size) {
            showCenter(if (ni < 0) "Es el primer archivo" else "Es el último archivo", 2000)
            return
        }
        fileIndex = ni
        playFile()
    }

    private fun seek(ms: Long) {
        val mp = filePlayer ?: return
        val len = mp.length
        var t = mp.time + ms
        if (t < 0) t = 0
        if (len > 0 && t > len - 1000) t = len - 1000
        mp.setTime(t)
        showCenter(if (ms > 0) "+${ms / 1000} s" else "${ms / 1000} s", 800)
    }

    private fun togglePause() {
        val mp = filePlayer ?: return
        if (mp.isPlaying) {
            mp.pause(); showCenter("Pausa", 0)
        } else {
            mp.play(); showCenter("▶", 600)
        }
    }

    private fun updateFileInfo() {
        val path = files.getOrNull(fileIndex) ?: return
        val f = File(path)
        val camName = CameraStore.nameForFolder(this, f.parentFile?.name ?: "")
        val mp = filePlayer
        val pos = if (mp != null) "${fmtTime(mp.time)} / ${fmtTime(mp.length)}" else ""
        info.text = "$camName  ·  ${RecordingsActivity.prettyName(f.name)}  ·  $pos  ·  ${fileIndex + 1}/${files.size}"
    }

    private fun fmtTime(ms: Long): String {
        if (ms <= 0) return "--:--"
        val s = ms / 1000
        return String.format(Locale.US, "%d:%02d", s / 60, s % 60)
    }

    // ---------- Control remoto / táctil ----------

    private fun showCenter(text: String, hideAfterMs: Long) {
        handler.removeCallbacks(hideHint)
        center.text = text
        center.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
        if (hideAfterMs > 0) handler.postDelayed(hideHint, hideAfterMs)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (isLive) {
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_CHANNEL_DOWN -> { switchCam(-1); return true }
                KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_CHANNEL_UP -> { switchCam(1); return true }
                KeyEvent.KEYCODE_DPAD_UP -> { changeVolume(10); return true }
                KeyEvent.KEYCODE_DPAD_DOWN -> { changeVolume(-10); return true }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> { if (event.repeatCount == 0) talkStart(); return true }
                KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_MEDIA_AUDIO_TRACK -> { chooseAudioTrack(); return true }
            }
        } else {
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                KeyEvent.KEYCODE_SPACE -> { togglePause(); return true }
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_REWIND -> { seek(-10_000); return true }
                KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { seek(10_000); return true }
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_MEDIA_PREVIOUS -> { nextFile(-1); return true }
                KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_MEDIA_NEXT -> { nextFile(1); return true }
                KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_MEDIA_AUDIO_TRACK -> { chooseAudioTrack(); return true }
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    /** En celular: tocar a la izquierda/derecha = ◀ ▶, al centro = OK. */
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.action == MotionEvent.ACTION_UP) {
            val w = window.decorView.width.coerceAtLeast(1)
            val third = when {
                event.x < w / 3f -> -1
                event.x > 2 * w / 3f -> 1
                else -> 0
            }
            if (isLive) {
                if (third != 0) switchCam(third)
            } else {
                when (third) {
                    -1 -> seek(-10_000)
                    1 -> seek(10_000)
                    else -> togglePause()
                }
            }
            return true
        }
        return true
    }
}
