package org.camarastv

import android.content.Context

class AppSettings(ctx: Context) {
    private val p = ctx.applicationContext.getSharedPreferences("config", Context.MODE_PRIVATE)

    /** Carpeta base de grabación. Vacío = carpeta de la app en la memoria principal. */
    var storagePath: String
        get() = p.getString("storagePath", "") ?: ""
        set(v) = p.edit().putString("storagePath", v).apply()

    var recordingEnabled: Boolean
        get() = p.getBoolean("recordingEnabled", true)
        set(v) = p.edit().putBoolean("recordingEnabled", v).apply()

    /** Duración de cada archivo de video. */
    var segmentMinutes: Int
        get() = p.getInt("segmentMinutes", 10)
        set(v) = p.edit().putInt("segmentMinutes", v).apply()

    /** Cuando el espacio libre baja de esto, se borran los videos más antiguos. */
    var minFreeGb: Float
        get() = p.getFloat("minFreeGb", 2f)
        set(v) = p.edit().putFloat("minFreeGb", v).apply()

    /** Tope de espacio total para grabaciones. 0 = sin límite (solo cuenta el espacio libre). */
    var maxUsageGb: Float
        get() = p.getFloat("maxUsageGb", 0f)
        set(v) = p.edit().putFloat("maxUsageGb", v).apply()

    /** Audio en las grabaciones (interruptor general; cada cámara tiene además el suyo). */
    var recordAudio: Boolean
        get() = p.getBoolean("recordAudio", true)
        set(v) = p.edit().putBoolean("recordAudio", v).apply()

    /** Volumen de reproducción en pantalla completa, 0–150 %. */
    var playbackVolume: Int
        get() = p.getInt("playbackVolume", 100)
        set(v) = p.edit().putInt("playbackVolume", v).apply()

    /** Volver a buscar una cámara en la red si deja de responder (cambio de IP por DHCP). */
    var relocateAuto: Boolean
        get() = p.getBoolean("relocateAuto", true)
        set(v) = p.edit().putBoolean("relocateAuto", v).apply()

    /** Rango de búsqueda: vacío = automático (la /24 de la red actual). Ej: "192.168.1.1-254". */
    var scanRange: String
        get() = p.getString("scanRange", "") ?: ""
        set(v) = p.edit().putString("scanRange", v).apply()

    /** Botón de micrófono para hablar por las cámaras compatibles. */
    var talkbackEnabled: Boolean
        get() = p.getBoolean("talkback", true)
        set(v) = p.edit().putBoolean("talkback", v).apply()

    var autostartApp: Boolean
        get() = p.getBoolean("autostartApp", false)
        set(v) = p.edit().putBoolean("autostartApp", v).apply()

    var askedNotifications: Boolean
        get() = p.getBoolean("askedNotif", false)
        set(v) = p.edit().putBoolean("askedNotif", v).apply()
}
