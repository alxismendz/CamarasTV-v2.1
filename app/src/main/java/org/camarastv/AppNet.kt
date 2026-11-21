package org.camarastv

import android.content.Context
import android.net.wifi.WifiManager
import android.util.Log
import org.camarastv.core.CoreLog
import org.camarastv.core.NetInfo

/** Puente entre el núcleo de red (Kotlin puro) y Android. */
object AppNet {
    @Volatile private var logInstalled = false

    /** Los mensajes del núcleo ya llegan sin contraseñas (CoreLog.redact). */
    fun installLog() {
        if (logInstalled) return
        logInstalled = true
        CoreLog.sink = { Log.i("CamarasTV", it) }
    }

    /** WS-Discovery necesita un MulticastLock: Android descarta multicast para ahorrar batería. */
    fun <T> withMulticast(ctx: Context, block: () -> T): T {
        val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val lock = try { wm?.createMulticastLock("CamarasTV:descubrir")?.apply { setReferenceCounted(false); acquire() } } catch (_: Exception) { null }
        try {
            return block()
        } finally {
            try { lock?.release() } catch (_: Exception) {}
        }
    }

    class ScanScope(val description: String, val hosts: List<String>)

    /** Direcciones a revisar: el rango configurado o la /24 de la red actual. Nunca fuera de la red privada. */
    fun scanScope(ctx: Context): ScanScope {
        val custom = AppSettings(ctx).scanRange.trim()
        if (custom.isNotEmpty()) {
            val hosts = try { NetInfo.parseRange(custom) } catch (_: Exception) { emptyList() }
            return ScanScope("Rango configurado: $custom (${hosts.size} direcciones)", hosts)
        }
        val iface = NetInfo.ipv4Interfaces().firstOrNull()
            ?: return ScanScope("Sin red local: conecta el equipo por WiFi o cable", emptyList())
        val hosts = NetInfo.hosts(iface)
        return ScanScope("Red ${iface.name} ${iface.cidr} · ${hosts.size} direcciones", hosts)
    }
}
