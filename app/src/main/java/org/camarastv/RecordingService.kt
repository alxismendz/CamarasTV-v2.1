package org.camarastv

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import org.camarastv.core.CameraLocator
import org.camarastv.core.CameraRecorder
import org.camarastv.core.LocateTarget
import org.camarastv.core.RecState
import org.camarastv.core.RecorderConfig
import org.camarastv.core.RecorderListener
import org.camarastv.core.RtspEndpoint
import org.camarastv.core.StreamInfo
import java.io.File
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/** Estado visible de una cámara (lo leen las pantallas). */
class CamStatus(val state: RecState, val detail: String, val info: StreamInfo?)

/**
 * Servicio en primer plano que graba las cámaras marcadas con "Grabar".
 * Cada cámara tiene su propio CameraRecorder (hilo y sockets propios), así que una cámara
 * caída nunca detiene a las demás. Si una cámara deja de responder, se busca su nueva IP.
 */
class RecordingService : Service() {

    companion object {
        private const val CHANNEL = "grabacion"
        private const val NOTIF_ID = 380

        @Volatile var running = false

        val status = ConcurrentHashMap<String, CamStatus>()
        val activeFiles: MutableSet<String> = Collections.synchronizedSet(HashSet())

        @Volatile var lastInfo: String = ""

        fun reload(ctx: Context) {
            val i = Intent(ctx, RecordingService::class.java)
            try {
                if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
            } catch (_: Exception) {
            }
        }

        fun stop(ctx: Context) {
            try { ctx.stopService(Intent(ctx, RecordingService::class.java)) } catch (_: Exception) {}
        }

        fun startIfNeeded(ctx: Context) {
            val s = AppSettings(ctx)
            if (s.recordingEnabled && CameraStore.load(ctx).any { it.record }) reload(ctx) else if (running) stop(ctx)
        }

        fun activeSnapshot(): Set<String> = synchronized(activeFiles) { HashSet(activeFiles) }

        fun isRecording(id: String) = status[id]?.state == RecState.RECORDING
    }

    private lateinit var thread: HandlerThread
    private lateinit var h: Handler
    private val main = Handler(Looper.getMainLooper())
    private val recorders = HashMap<String, Pair<String, CameraRecorder>>() // id -> (clave de config, grabador)
    /** IP vigente por cámara: el grabador la consulta en cada reconexión. */
    private val hosts = ConcurrentHashMap<String, String>()
    private val locating = ConcurrentHashMap<String, Long>()
    private val locator = Executors.newSingleThreadExecutor()
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var tick = 0
    @Volatile private var root: File? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        AppNet.installLog()
        running = true
        thread = HandlerThread("grabacion-control")
        thread.start()
        h = Handler(thread.looper)
        goForeground("Iniciando grabación…")
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CamarasTV:grabacion").apply { setReferenceCounted(false); acquire() }
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "CamarasTV:wifi").apply { setReferenceCounted(false); acquire() }
        } catch (_: Exception) {
        }
        h.postDelayed(housekeeping, 30_000)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        goForeground(if (lastInfo.isEmpty()) "Iniciando grabación…" else lastInfo)
        h.post { sync() }
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        h.removeCallbacks(housekeeping)
        val all = recorders.values.map { it.second }
        recorders.clear()
        // Detener en paralelo fuera del hilo principal (cada stop espera a su hilo)
        Thread { all.forEach { it.stop(3000) } }.start()
        status.clear()
        activeFiles.clear()
        locator.shutdownNow()
        thread.quitSafely()
        try { wakeLock?.release() } catch (_: Exception) {}
        try { wifiLock?.release() } catch (_: Exception) {}
        lastInfo = ""
        super.onDestroy()
    }

    private fun configKey(c: Camera, s: AppSettings, rootPath: String): String =
        listOf(c.mainEndpoint.port, c.mainEndpoint.path, c.user, c.password, c.transport, c.recordAudio && s.recordAudio, s.segmentMinutes, rootPath).joinToString("|")

    private fun sync() {
        val s = AppSettings(this)
        val cams = CameraStore.load(this).filter { it.record }
        if (!s.recordingEnabled || cams.isEmpty()) {
            stopAll()
            main.post { stopSelf() }
            return
        }
        val r = Storage.recordingsRoot(this)
        if (!Storage.canWrite(r)) {
            lastInfo = "⚠ No se puede escribir en la unidad elegida. Revisa Ajustes."
            updateNotification()
            stopAll()
            return
        }
        root = r
        if (lastInfo.startsWith("⚠")) lastInfo = ""
        Storage.cleanup(this, activeSnapshot())

        val wanted = cams.associateBy { it.id }
        val iter = recorders.entries.iterator()
        while (iter.hasNext()) {
            val e = iter.next()
            val c = wanted[e.key]
            if (c == null || configKey(c, s, r.absolutePath) != e.value.first) {
                val rec = e.value.second
                Thread { rec.stop() }.start()
                status.remove(e.key)
                iter.remove()
            }
        }
        for (c in cams) {
            hosts[c.id] = c.mainEndpoint.host
            if (recorders.containsKey(c.id)) continue
            val ep0 = c.mainEndpoint
            val cfg = RecorderConfig(
                name = c.name.ifBlank { c.id },
                endpoint = { RtspEndpoint(hosts[c.id] ?: ep0.host, ep0.port, ep0.path) },
                user = c.user,
                password = c.password,
                tcp = c.tcp,
                recordAudio = c.recordAudio && s.recordAudio,
                outputDir = File(r, c.folderName),
                segmentMs = s.segmentMinutes.coerceIn(1, 120) * 60_000L
            )
            val rec = CameraRecorder(cfg, Listener(c.id))
            recorders[c.id] = configKey(c, s, r.absolutePath) to rec
            rec.start()
        }
        updateNotification()
    }

    private fun stopAll() {
        val all = recorders.values.map { it.second }
        recorders.clear()
        Thread { all.forEach { it.stop() } }.start()
        status.clear()
    }

    private inner class Listener(val id: String) : RecorderListener {
        @Volatile var info: StreamInfo? = null

        override fun onState(state: RecState, detail: String) {
            status[id] = CamStatus(state, detail, info)
        }

        override fun onStreamInfo(info: StreamInfo) {
            this.info = info
            status[id]?.let { status[id] = CamStatus(it.state, it.detail, info) }
        }

        override fun onFileOpened(file: File) {
            activeFiles.add(file.absolutePath)
        }

        override fun onFileClosed(file: File) {
            activeFiles.remove(file.absolutePath)
        }

        override fun onUnreachable(consecutive: Int) {
            if (consecutive >= 3) maybeRelocate(id)
        }
    }

    /** La cámara no responde: buscarla en la red (ONVIF → MAC → RTSP con sus credenciales). */
    private fun maybeRelocate(id: String) {
        if (!AppSettings(this).relocateAuto) return
        val now = System.currentTimeMillis()
        val last = locating[id] ?: 0L
        if (now - last < 5 * 60_000L) return // como mucho cada 5 minutos por cámara
        locating[id] = now
        locator.execute {
            try {
                val all = CameraStore.load(this)
                val c = all.firstOrNull { it.id == id } ?: return@execute
                val ep = c.mainEndpoint
                val others = all.filter { it.id != id }.map { hosts[it.id] ?: it.mainEndpoint.host }.toSet()
                val target = LocateTarget(ep.host, ep.port, ep.path, c.user, c.password,
                    c.onvifEndpoint.ifBlank { null }, c.mac.ifBlank { null }, c.videoSignature.ifBlank { null })
                val scope = AppNet.scanScope(this)
                val res = AppNet.withMulticast(this) { CameraLocator.locate(target, scope.hosts, others) }
                val newHost = res.host
                if (newHost != null && newHost != ep.host) {
                    hosts[id] = newHost
                    // Si la IP estaba dentro de una URL completa no se reescribe: solo el campo IP
                    CameraStore.update(this, id) { cam -> if (!cam.mainPath.startsWith("rtsp", true)) cam.host = newHost }
                    status[id] = CamStatus(RecState.CONNECTING, "Nueva IP $newHost (encontrada por ${res.method})", status[id]?.info)
                } else if (res.candidates.size > 1) {
                    status[id] = CamStatus(RecState.RETRYING, "Sin respuesta. Posibles IP: ${res.candidates.joinToString()} — elige en Cámaras", status[id]?.info)
                }
            } catch (_: Exception) {
            }
        }
    }

    private val housekeeping = object : Runnable {
        override fun run() {
            tick++
            if (tick % 2 == 0 && root != null) Storage.cleanup(this@RecordingService, activeSnapshot())
            updateNotification()
            h.postDelayed(this, 30_000)
        }
    }

    private fun updateNotification() {
        val r = root
        if (r != null && !lastInfo.startsWith("⚠")) {
            val okCount = recorders.keys.count { isRecording(it) }
            lastInfo = "Grabando $okCount de ${recorders.size} cámaras · Libre: ${Storage.fmt(Storage.freeBytes(r))}"
        }
        goForeground(lastInfo)
    }

    private fun goForeground(text: String) {
        val n = buildNotification(text)
        try {
            if (Build.VERSION.SDK_INT >= 34) startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            else startForeground(NOTIF_ID, n)
        } catch (_: Exception) {
        }
    }

    @Suppress("DEPRECATION")
    private fun buildNotification(text: String): Notification {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Grabación", NotificationManager.IMPORTANCE_LOW))
        }
        val piFlags = if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0
        val pi = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), piFlags)
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL) else Notification.Builder(this)
        return b.setContentTitle("Cámaras TV")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_rec)
            .setOngoing(true)
            .setContentIntent(pi)
            .build()
    }
}
