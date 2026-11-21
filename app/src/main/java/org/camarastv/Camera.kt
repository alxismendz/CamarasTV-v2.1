package org.camarastv

import android.content.Context
import org.camarastv.core.RtspEndpoint
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Marcas con sus rutas RTSP más comunes. Para agregar un fabricante nuevo basta con
 * añadir una entrada aquí (y, si tiene audio de retorno propio, un proveedor en TalkbackRegistry).
 */
enum class Brand(
    val label: String,
    val mainPath: String,
    val subPath: String,
    val candidates: List<String>
) {
    V380(
        "V380 Pro", "/live/ch00_0", "/live/ch00_1",
        listOf("/live/ch00_0", "/live/ch00_1", "/onvif1", "/onvif2", "/11", "/12", "/h264_stream", "/ch0_0.h264", "/0")
    ),
    YOOSEE(
        "Yoosee", "/onvif1", "/onvif2",
        listOf("/onvif1", "/onvif2", "/11", "/12", "/live/ch00_0", "/live/ch00_1", "/0")
    ),
    HIKVISION(
        "Hikvision / HiLook / EZVIZ", "/Streaming/Channels/101", "/Streaming/Channels/102",
        listOf("/Streaming/Channels/101", "/Streaming/Channels/102", "/h264/ch1/main/av_stream", "/h264/ch1/sub/av_stream")
    ),
    DAHUA(
        "Dahua / Imou / Amcrest", "/cam/realmonitor?channel=1&subtype=0", "/cam/realmonitor?channel=1&subtype=1",
        listOf("/cam/realmonitor?channel=1&subtype=0", "/cam/realmonitor?channel=1&subtype=1")
    ),
    REOLINK(
        "Reolink", "/h264Preview_01_main", "/h264Preview_01_sub",
        listOf("/h264Preview_01_main", "/h264Preview_01_sub", "/h265Preview_01_main", "/Preview_01_main", "/Preview_01_sub")
    ),
    TAPO(
        "TP-Link Tapo / VIGI", "/stream1", "/stream2",
        listOf("/stream1", "/stream2")
    ),
    GENERIC(
        "ONVIF / RTSP genérica", "", "",
        listOf("/onvif1", "/onvif2", "/live/ch00_0", "/live/ch00_1", "/11", "/12", "/stream1", "/stream2", "/h264", "/live", "/0", "/1")
    );

    companion object {
        fun from(name: String?): Brand = values().firstOrNull { it.name == name } ?: V380
        fun fromGuess(g: String?): Brand = when (g) {
            "Yoosee" -> YOOSEE
            "V380" -> V380
            "Hikvision", "EZVIZ" -> HIKVISION
            "Dahua" -> DAHUA
            "Reolink" -> REOLINK
            "TP-Link" -> TAPO
            else -> GENERIC
        }
    }
}

class Camera(
    val id: String = UUID.randomUUID().toString().replace("-", "").substring(0, 8),
    var name: String = "",
    var brand: Brand = Brand.V380,
    var manufacturer: String = "",
    var model: String = "",
    var host: String = "",
    var port: Int = 554,
    var user: String = "admin",
    var password: String = "",
    var mainPath: String = Brand.V380.mainPath,
    var subPath: String = Brand.V380.subPath,
    /** "tcp" o "udp" */
    var transport: String = "tcp",
    var record: Boolean = true,
    var recordAudio: Boolean = true,
    var gridUsesSub: Boolean = true,
    var visible: Boolean = true,
    // Identidad para relocalizarla si cambia de IP
    var onvifEndpoint: String = "",
    var onvifUrl: String = "",
    var mac: String = "",
    var videoSignature: String = ""
) {
    val folderName: String get() = "cam_$id"
    val tcp: Boolean get() = transport != "udp"

    /** Ruta efectiva → dirección RTSP sin credenciales (admite URL completa en el campo de ruta). */
    fun endpoint(path: String): RtspEndpoint {
        val t = path.trim()
        if (t.startsWith("rtsp", true)) RtspEndpoint.parse(t)?.let { return it.first }
        return RtspEndpoint(host.trim(), port, t.ifEmpty { brand.mainPath })
    }

    val mainEndpoint: RtspEndpoint get() = endpoint(mainPath.ifBlank { brand.mainPath })
    val subEndpoint: RtspEndpoint get() = if (subPath.isBlank()) mainEndpoint else endpoint(subPath)

    /**
     * URL para VLC SIN credenciales: usuario y contraseña van como opciones :rtsp-user/:rtsp-pwd
     * (ver Vlc.cameraMedia), así no pueden aparecer en los registros de VLC.
     */
    fun vlcUrl(ep: RtspEndpoint): String = ep.url

    val mainUrl: String get() = vlcUrl(mainEndpoint)
    val subUrl: String get() = vlcUrl(subEndpoint)
    val gridUrl: String get() = if (gridUsesSub) subUrl else mainUrl

    fun toJson(ctx: Context): JSONObject = JSONObject()
        .put("id", id).put("name", name).put("brand", brand.name)
        .put("manufacturer", manufacturer).put("model", model)
        .put("host", host).put("port", port).put("user", user)
        .put("password", SecretStore.encrypt(ctx, password))
        .put("mainPath", mainPath).put("subPath", subPath).put("transport", transport)
        .put("record", record).put("recordAudio", recordAudio)
        .put("gridUsesSub", gridUsesSub).put("visible", visible)
        .put("onvifEndpoint", onvifEndpoint).put("onvifUrl", onvifUrl).put("mac", mac).put("videoSignature", videoSignature)

    fun copy(): Camera = Camera(id, name, brand, manufacturer, model, host, port, user, password, mainPath, subPath, transport,
        record, recordAudio, gridUsesSub, visible, onvifEndpoint, onvifUrl, mac, videoSignature)

    companion object {
        fun fromJson(ctx: Context, o: JSONObject): Camera = Camera(
            id = o.optString("id", UUID.randomUUID().toString().substring(0, 8)),
            name = o.optString("name"),
            brand = Brand.from(o.optString("brand")),
            manufacturer = o.optString("manufacturer"),
            model = o.optString("model"),
            host = o.optString("host"),
            port = o.optInt("port", 554),
            user = o.optString("user", "admin"),
            password = SecretStore.decrypt(ctx, o.optString("password")),
            mainPath = o.optString("mainPath"),
            subPath = o.optString("subPath"),
            transport = o.optString("transport", "tcp"),
            record = o.optBoolean("record", true),
            recordAudio = o.optBoolean("recordAudio", true),
            gridUsesSub = o.optBoolean("gridUsesSub", true),
            visible = o.optBoolean("visible", true),
            onvifEndpoint = o.optString("onvifEndpoint"),
            onvifUrl = o.optString("onvifUrl"),
            mac = o.optString("mac"),
            videoSignature = o.optString("videoSignature")
        )
    }
}

object CameraStore {
    private const val PREFS = "cameras"
    private const val KEY = "list"
    private val lock = Any()

    fun load(ctx: Context): MutableList<Camera> = synchronized(lock) {
        val raw = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, "[]") ?: "[]"
        val out = mutableListOf<Camera>()
        var hadPlain = false
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val p = o.optString("password")
                if (p.isNotEmpty() && !p.startsWith("k1:") && !p.startsWith("p1:")) hadPlain = true
                out.add(Camera.fromJson(ctx, o))
            }
        } catch (_: Exception) {
        }
        if (hadPlain) saveLocked(ctx, out) // migra contraseñas antiguas en texto plano
        out
    }

    fun save(ctx: Context, list: List<Camera>) = synchronized(lock) { saveLocked(ctx, list) }

    private fun saveLocked(ctx: Context, list: List<Camera>) {
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson(ctx)) }
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY, arr.toString()).commit()
    }

    /** Actualiza una sola cámara (p. ej. nueva IP tras relocalizarla). */
    fun update(ctx: Context, id: String, change: (Camera) -> Unit) = synchronized(lock) {
        val list = load(ctx)
        list.firstOrNull { it.id == id }?.let { change(it); saveLocked(ctx, list) }
    }

    fun nameForFolder(ctx: Context, folder: String): String =
        load(ctx).firstOrNull { it.folderName == folder }?.name ?: folder
}
