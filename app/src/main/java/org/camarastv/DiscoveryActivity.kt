package org.camarastv

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Color
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.ProgressBar
import android.widget.Toast
import org.camarastv.core.DiscoveryScanner
import org.camarastv.core.FoundDevice
import org.camarastv.core.ScanOptions

/**
 * Busca cámaras en la red local: ONVIF WS-Discovery + escaneo TCP de puertos de vigilancia +
 * sondeo RTSP/HTTP. No envía contraseñas durante la búsqueda.
 */
class DiscoveryActivity : Activity() {

    private lateinit var info: TextView
    private lateinit var progress: TextView
    private lateinit var list: ListView
    private lateinit var adapter: RowAdapter
    private lateinit var bar: ProgressBar
    private lateinit var searchBtn: View
    private var shown = listOf<FoundDevice>()
    private var scanner: DiscoveryScanner? = null
    @Volatile private var alive = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(Pal.BG)
        searchBtn = tvButton("BUSCAR CÁMARAS EN MI RED", R.drawable.ic_search, BtnStyle.PRIMARY) { startScan() }
        info = label("", 13f, Pal.MUTED)
        root.addView(header("Buscar cámaras", info, searchBtn))

        // Estado de la búsqueda
        val status = card()
        progress = label("Pulsa el botón para revisar tu red local.", 14f, Pal.TEXT, bold = true)
        status.addView(progress)
        bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal)
        bar.max = 100
        bar.visibility = View.GONE
        status.addView(bar, vlp(8))
        val slp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        slp.setMargins(dp(16), dp(4), dp(16), dp(8))
        root.addView(status, slp)

        list = styledList()
        adapter = RowAdapter(this)
        list.adapter = adapter
        list.setOnItemClickListener { _, _, pos, _ -> shown.getOrNull(pos)?.let { details(it) } }
        root.addView(list, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(label(
            "¿No aparece? El router puede aislar los equipos WiFi («aislamiento AP»), usar otra red/VLAN (p. ej. invitados) o bloquear multicast. " +
                "Agrégala a mano con la IP que ves en la lista de clientes del router.",
            12f, Pal.MUTED
        ).apply { setPadding(dp(20), dp(4), dp(20), dp(12)) })
        setContentView(root)

        info.text = AppNet.scanScope(this).description
        searchBtn.requestFocus()
    }

    override fun onDestroy() {
        alive = false
        scanner?.cancel()
        super.onDestroy()
    }

    private fun startScan() {
        val scope = AppNet.scanScope(this)
        info.text = scope.description
        if (scope.hosts.isEmpty()) { progress.text = "No hay direcciones para revisar."; return }
        scanner?.cancel()
        val s = DiscoveryScanner(ScanOptions(scope.hosts))
        scanner = s
        searchBtn.isEnabled = false
        progress.text = "Buscando… (ONVIF + escaneo de ${scope.hosts.size} direcciones)"
        bar.progress = 0
        bar.visibility = View.VISIBLE
        Thread {
            val result = AppNet.withMulticast(this) {
                s.run({ done, total ->
                    if (done % 16 == 0 || done == total) runOnUiThread {
                        if (alive) {
                            progress.text = "Revisadas $done de $total direcciones · ${s.devices.values.count { it.isLikelyCamera }} posibles cámaras"
                            bar.progress = done * 100 / total.coerceAtLeast(1)
                        }
                    }
                }) { _ -> runOnUiThread { if (alive) render(s.devices.values.toList()) } }
            }
            runOnUiThread {
                if (!alive) return@runOnUiThread
                searchBtn.isEnabled = true
                bar.visibility = View.GONE
                render(result)
                val n = result.count { it.isLikelyCamera }
                progress.text = if (n == 0) "No se encontraron cámaras. Revisa que estén encendidas y en la misma red." else "Listo: $n posibles cámaras. Elige una para probarla o agregarla."
                if (shown.isNotEmpty()) list.requestFocus()
            }
        }.start()
    }

    private fun configuredMatch(d: FoundDevice): Camera? = CameraStore.load(this).firstOrNull { c ->
        c.mainEndpoint.host == d.ip || (c.onvifEndpoint.isNotBlank() && c.onvifEndpoint == d.onvif?.endpoint) ||
            (c.mac.isNotBlank() && d.mac != null && c.mac.equals(d.mac, true))
    }

    private fun render(all: List<FoundDevice>) {
        shown = all.sortedWith(compareByDescending<FoundDevice> { it.isLikelyCamera }.thenBy { DiscoveryScanner.ipKey(it.ip) })
        adapter.set(shown.map { d ->
            val known = configuredMatch(d)
            val chips = mutableListOf<Pair<String, Int>>()
            chips.add(when {
                known != null && known.mainEndpoint.host != d.ip -> "CAMBIÓ DE IP" to Pal.WARN
                known != null -> "YA AGREGADA" to Pal.OK
                d.isLikelyCamera -> "NUEVA" to Pal.ACCENT
                else -> "NO PARECE CÁMARA" to Pal.MUTED
            })
            d.rtspPort?.let { chips.add("RTSP :$it" to Pal.OK) }
            if (d.onvif != null) chips.add("ONVIF" to Pal.OK)
            d.mac?.let { chips.add(it to Pal.MUTED) }
            val maker = listOfNotNull(d.brandGuess, d.manufacturer, d.model).distinct().joinToString(" · ").ifBlank { "Fabricante desconocido" }
            val extra = known?.let { "  ·  «${it.name}»" } ?: ""
            Row(d.displayName, "${d.ip}  ·  $maker  ·  puertos ${d.openPorts.joinToString(", ")}$extra", chips,
                if (d.isLikelyCamera) R.drawable.ic_cam else R.drawable.ic_search)
        })
    }

    private fun details(d: FoundDevice) {
        val known = configuredMatch(d)
        val msg = buildString {
            append("IP: ${d.ip}\n")
            d.mac?.let { append("MAC: $it\n") }
            append("Fabricante probable: ${d.brandGuess ?: "desconocido"}\n")
            d.onvif?.let { o ->
                append("ONVIF: sí (${o.name ?: "sin nombre"}${o.hardware?.let { " · $it" } ?: ""})\n")
            } ?: append("ONVIF: no respondió\n")
            append("RTSP: ${d.rtspPort?.let { "puerto $it" + if (d.rtspNeedsAuth) " (pide contraseña)" else "" } ?: "no encontrado"}\n")
            d.rtspServer?.let { append("Servidor RTSP: $it\n") }
            d.rtspRealm?.let { append("Realm: $it\n") }
            d.httpTitle?.let { append("Web: $it\n") }
            append("Puertos abiertos: ${d.openPorts.joinToString(", ")}")
        }
        val b = AlertDialog.Builder(this).setTitle(d.displayName).setMessage(msg)
            .setNegativeButton("Cerrar", null)
        if (d.isLikelyCamera) {
            b.setPositiveButton(if (known != null) "Actualizar «${known.name}»" else "Probar y agregar") { _, _ -> askCredentials(d, known) }
        }
        b.show()
    }

    /** Pide las credenciales RTSP (nunca se adivinan) y abre el editor con todo prellenado. */
    private fun askCredentials(d: FoundDevice, known: Camera?) {
        if (known != null) {
            // Cámara ya configurada que cambió de IP: solo actualizar dirección e identidad
            CameraStore.update(this, known.id) { c ->
                c.host = d.ip
                d.onvif?.endpoint?.let { c.onvifEndpoint = it }
                d.onvif?.xaddrs?.firstOrNull()?.let { c.onvifUrl = it }
                d.mac?.let { c.mac = it }
            }
            RecordingService.startIfNeeded(this)
            Toast.makeText(this, "«${known.name}» ahora usa ${d.ip}", Toast.LENGTH_LONG).show()
            render(shown)
            return
        }
        val form = LinearLayout(this)
        form.orientation = LinearLayout.VERTICAL
        form.setPadding(dp(20), dp(8), dp(20), dp(8))
        form.addView(label("Usuario y contraseña RTSP de la cámara.\nYoosee: usuario admin y la contraseña de «conexión NVR/RTSP».\nV380 Pro: el usuario y la contraseña que pusiste a la cámara.", 13f, Pal.MUTED))
        val user = EditText(this).apply { setText("admin"); setSingleLine(true) }
        val pass = EditText(this).apply { hint = "Contraseña"; setSingleLine(true); inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD }
        form.addView(user, vlp(10)); form.addView(pass, vlp(6))
        AlertDialog.Builder(this).setTitle("Credenciales de ${d.ip}").setView(form)
            .setPositiveButton("Probar") { _, _ ->
                val c = Camera(
                    brand = Brand.fromGuess(d.brandGuess),
                    host = d.ip,
                    port = d.rtspPort ?: 554,
                    user = user.text.toString().trim(),
                    password = pass.text.toString(),
                    manufacturer = d.manufacturer ?: (d.brandGuess ?: ""),
                    model = d.model ?: (d.onvif?.hardware ?: ""),
                    onvifEndpoint = d.onvif?.endpoint ?: "",
                    onvifUrl = d.onvif?.xaddrs?.firstOrNull() ?: "",
                    mac = d.mac ?: ""
                )
                c.mainPath = c.brand.mainPath
                c.subPath = c.brand.subPath
                c.name = d.onvif?.name ?: d.brandGuess?.let { "$it ${d.ip.substringAfterLast('.')}" } ?: "Cámara ${d.ip.substringAfterLast('.')}"
                probeAndEdit(c)
            }
            .setNegativeButton("Cancelar", null).show()
        pass.requestFocus()
    }

    private fun probeAndEdit(c: Camera) {
        progress.text = "Probando ${c.host}…"
        Thread {
            val r = try { CameraProbe.findPaths(c) { p -> runOnUiThread { if (alive) progress.text = p } } } catch (e: Exception) { ProbeReport(false, message = "✘ ${e.message}") }
            runOnUiThread {
                if (!alive) return@runOnUiThread
                progress.text = r.message.replace('\n', ' ')
                if (r.ok) {
                    r.mainPath?.let { c.mainPath = it }
                    c.subPath = r.subPath ?: ""
                    r.signature?.let { c.videoSignature = it }
                    r.manufacturer?.let { if (c.manufacturer.isBlank() || c.manufacturer == "Yoosee" || c.manufacturer == "V380") c.manufacturer = it }
                    r.model?.let { c.model = it }
                }
                if (!r.ok && r.authFailed) {
                    Toast.makeText(this, "Contraseña rechazada. Revísala y vuelve a intentar.", Toast.LENGTH_LONG).show()
                    return@runOnUiThread
                }
                // Abrir el editor para revisar y guardar (aunque no se hayan encontrado rutas)
                CameraEditor(this, c, true) { saved ->
                    val list = CameraStore.load(this)
                    list.add(saved)
                    CameraStore.save(this, list)
                    RecordingService.startIfNeeded(this)
                    Toast.makeText(this, "«${saved.name}» agregada", Toast.LENGTH_LONG).show()
                    render(shown)
                }.show()
            }
        }.start()
    }
}
