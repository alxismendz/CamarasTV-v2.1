package org.camarastv

import android.content.Context
import android.net.Uri
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media

/** Instancia única del motor VLC para toda la app. */
object Vlc {
    @Volatile
    private var lib: LibVLC? = null

    fun get(ctx: Context): LibVLC {
        lib?.let { return it }
        synchronized(this) {
            lib?.let { return it }
            val l = LibVLC(ctx.applicationContext, arrayListOf("--no-sub-autodetect-file", "--no-stats", "--quiet"))
            lib = l
            return l
        }
    }

    /** Media RTSP de una cámara con las opciones de red adecuadas. */
    fun cameraMedia(ctx: Context, url: String, cam: Camera, cachingMs: Int): Media {
        val m = Media(get(ctx), Uri.parse(url))
        m.setHWDecoderEnabled(true, false)
        m.addOption(":network-caching=$cachingMs")
        if (cam.tcp) m.addOption(":rtsp-tcp")
        if (cam.user.isNotEmpty()) {
            m.addOption(":rtsp-user=${cam.user}")
            m.addOption(":rtsp-pwd=${cam.password}")
        }
        return m
    }
}
