package org.camarastv

import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import org.videolan.libvlc.util.VLCVideoLayout
import kotlin.math.ceil
import kotlin.math.sqrt

/** Pantalla principal: todas las cámaras en cuadrícula, en vivo. */
class MainActivity : Activity() {

    private lateinit var grid: LinearLayout
    private lateinit var statusText: TextView
    private lateinit var btnCams: View
    private val players = mutableListOf<LivePlayer>()
    private val recBadges = mutableMapOf<String, TextView>()
    private val audioBadges = mutableMapOf<String, TextView>()
    private val handler = Handler(Looper.getMainLooper())

    private val refresher = object : Runnable {
        override fun run() {
            refreshStatus()
            handler.postDelayed(this, 5_000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppNet.installLog()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(Pal.BG)

        statusText = label("", 13f, Pal.MUTED)
        btnCams = tvButton("Cámaras", R.drawable.ic_cam) { startActivity(Intent(this, CamerasActivity::class.java)) }
        val bar = header(
            "Cámaras TV",
            statusText,
            btnCams,
            tvButton("Grabaciones", R.drawable.ic_play) { startActivity(Intent(this, RecordingsActivity::class.java)) },
            tvButton("Ajustes", R.drawable.ic_tune) { startActivity(Intent(this, SettingsActivity::class.java)) }
        )
        root.addView(bar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        grid = LinearLayout(this)
        grid.orientation = LinearLayout.VERTICAL
        grid.setPadding(dp(10), dp(2), dp(10), dp(10))
        root.addView(grid, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)

        askNotificationPermission()
    }

    override fun onStart() {
        super.onStart()
        buildGrid()
        RecordingService.startIfNeeded(this)
        handler.post(refresher)
    }

    override fun onStop() {
        handler.removeCallbacks(refresher)
        releasePlayers()
        super.onStop()
    }

    private fun releasePlayers() {
        players.forEach { it.release() }
        players.clear()
        recBadges.clear()
        audioBadges.clear()
        grid.removeAllViews()
    }

    private fun buildGrid() {
        releasePlayers()
        val cams = CameraStore.load(this).filter { it.visible }
        if (cams.isEmpty()) {
            val search = tvButton("Buscar cámaras en mi red", R.drawable.ic_search, BtnStyle.PRIMARY) {
                startActivity(Intent(this, DiscoveryActivity::class.java))
            }
            grid.addView(
                emptyState(R.drawable.ic_cam, "Todavía no hay cámaras", "La app las encuentra en tu WiFi o red cableada. También puedes agregarlas a mano en «Cámaras».", search),
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.MATCH_PARENT)
            )
            search.requestFocus()
            return
        }
        val n = cams.size
        val cols = ceil(sqrt(n.toDouble())).toInt().coerceAtLeast(1)
        val rows = ceil(n / cols.toDouble()).toInt()
        var idx = 0
        var first: View? = null
        for (r in 0 until rows) {
            val row = LinearLayout(this)
            row.orientation = LinearLayout.HORIZONTAL
            grid.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
            for (c in 0 until cols) {
                val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
                lp.setMargins(dp(6), dp(6), dp(6), dp(6))
                if (idx < n) {
                    val tile = makeTile(cams[idx])
                    if (first == null) first = tile
                    row.addView(tile, lp)
                } else {
                    row.addView(View(this), lp)
                }
                idx++
            }
        }
        first?.requestFocus()
    }

    private fun makeTile(cam: Camera): View {
        val tile = FrameLayout(this)
        // Marco: gris en reposo, azul con zoom al elegirla con el control remoto
        tile.background = focusBg(Color.BLACK, Color.BLACK, 14, Pal.STROKE)
        tile.setPadding(dp(3), dp(3), dp(3), dp(3))
        tile.isFocusable = true
        tile.isClickable = true
        tile.focusZoom(1.03f)
        tile.setOnClickListener {
            startActivity(Intent(this, FullscreenActivity::class.java).putExtra(FullscreenActivity.EXTRA_CAM, cam.id))
        }

        val video = VLCVideoLayout(this)
        tile.addView(video, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

        // Estado (conectando / sin señal) en una píldora centrada
        val state = label("Conectando…", 14f, Pal.TEXT, bold = true)
        state.gravity = Gravity.CENTER
        state.background = rounded(withAlpha(Color.BLACK, 0xB0), 20)
        state.setPadding(dp(14), dp(7), dp(14), dp(7))
        tile.addView(state, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER))

        // Barra inferior con degradado: nombre + datos
        val bottom = LinearLayout(this)
        bottom.orientation = LinearLayout.HORIZONTAL
        bottom.gravity = Gravity.CENTER_VERTICAL
        bottom.background = android.graphics.drawable.GradientDrawable(
            android.graphics.drawable.GradientDrawable.Orientation.BOTTOM_TOP, intArrayOf(withAlpha(Color.BLACK, 0xCC), Color.TRANSPARENT)
        )
        bottom.setPadding(dp(12), dp(18), dp(12), dp(8))
        bottom.addView(label(cam.name, 15f, Color.WHITE, bold = true), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val audio = chip("SIN AUDIO", Pal.WARN)
        audio.visibility = View.GONE
        bottom.addView(audio)
        audioBadges[cam.id] = audio
        tile.addView(bottom, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))

        val rec = chip("● REC", Pal.DANGER, solid = true)
        rec.visibility = View.GONE
        val rlp = FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END)
        rlp.setMargins(0, dp(10), dp(10), 0)
        tile.addView(rec, rlp)
        recBadges[cam.id] = rec

        val player = LivePlayer(this, video) { s ->
            state.text = s
            state.visibility = if (s.isEmpty()) View.GONE else View.VISIBLE
        }
        players.add(player)
        player.play(cam, cam.gridUrl, withAudio = false)
        return tile
    }

    private fun refreshStatus() {
        val s = AppSettings(this)
        val cams = CameraStore.load(this)
        val recCount = cams.count { RecordingService.isRecording(it.id) }
        val wanted = cams.count { it.record }
        statusText.text = when {
            !s.recordingEnabled -> "Grabación apagada"
            RecordingService.running -> {
                val info = RecordingService.lastInfo
                if (info.startsWith("⚠")) info else {
                    val free = Storage.freeBytes(Storage.recordingsRoot(this))
                    "● Grabando $recCount de $wanted cámaras  ·  ${Storage.fmt(free)} libres"
                }
            }
            else -> "Sin cámaras para grabar"
        }
        statusText.setTextColor(if (recCount > 0) Pal.OK else Pal.MUTED)
        recBadges.forEach { (id, v) ->
            v.visibility = if (RecordingService.isRecording(id)) View.VISIBLE else View.GONE
        }
        audioBadges.forEach { (id, v) ->
            val a = RecordingService.status[id]?.info?.audioStatus
            v.visibility = if (a == org.camarastv.core.AudioStatus.NO_AUDIO || a == org.camarastv.core.AudioStatus.UNSUPPORTED) View.VISIBLE else View.GONE
        }
    }

    private fun askNotificationPermission() {
        val s = AppSettings(this)
        if (Build.VERSION.SDK_INT >= 33 && !s.askedNotifications &&
            checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED
        ) {
            s.askedNotifications = true
            requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), 1)
        }
    }
}
