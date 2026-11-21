package org.camarastv

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Color
import android.text.InputType
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import org.camarastv.core.RecState

/** Diálogo para agregar/editar una cámara. Lo usan la lista de cámaras y la búsqueda en red. */
class CameraEditor(
    private val act: Activity,
    private val cam: Camera,
    private val isNew: Boolean,
    private val onSaved: (Camera) -> Unit
) {
    @Volatile private var alive = true

    fun show() = with(act) {
        val form = LinearLayout(this)
        form.orientation = LinearLayout.VERTICAL
        form.setPadding(dp(20), dp(8), dp(20), dp(8))
        val muted = Pal.MUTED

        fun field(title: String, value: String, hint: String, type: Int = InputType.TYPE_CLASS_TEXT): EditText {
            form.addView(label(title, 13f, muted), vlp(10))
            val e = EditText(this)
            e.setText(value); e.hint = hint; e.inputType = type; e.setSingleLine(true)
            form.addView(e, vlp(0))
            return e
        }

        // Estado actual (si ya existe y se está grabando)
        RecordingService.status[cam.id]?.let { st ->
            val stateText = when (st.state) {
                RecState.RECORDING -> "● Grabando"
                RecState.CONNECTING -> "Conectando"
                RecState.RETRYING -> "Sin conexión"
                RecState.AUTH_ERROR -> "Contraseña rechazada"
                RecState.STOPPED -> "Detenida"
            }
            val color = when (st.state) {
                RecState.RECORDING -> Pal.OK
                RecState.AUTH_ERROR -> Pal.DANGER
                RecState.RETRYING -> Pal.WARN
                else -> Pal.ACCENT
            }
            val box = card()
            val chips = mutableListOf(stateText.uppercase() to color)
            st.info?.let { i ->
                chips.add(i.videoText() to Pal.ACCENT)
                chips.add(i.audioText() to if (i.audioStatus == org.camarastv.core.AudioStatus.RECORDING) Pal.OK else Pal.WARN)
            }
            box.addView(chipRow(chips))
            box.addView(label(st.detail, 13f, Pal.MUTED), vlp(6))
            // Diagnóstico: qué pistas anunció la cámara y cuáles se graban
            st.info?.tracks?.takeIf { it.isNotEmpty() }?.let { box.addView(label("Pistas: " + it.replace("; ", "\n"), 12f, Pal.MUTED), vlp(6)) }
            form.addView(box, vlp(4))
        }

        form.addView(sectionTitle("Identificación"), vlp(14))
        val name = field("Nombre", cam.name, "Ej: Patio, Entrada, Sala")
        var brand = cam.brand
        form.addView(label("Marca / app de la cámara", 13f, muted), vlp(10))
        val brandBtn = tvButton("") {}
        form.addView(brandBtn, vlp(2))
        val manufacturer = field("Fabricante (opcional)", cam.manufacturer, "Ej: Yoosee, Macro-Video")
        val model = field("Modelo (opcional)", cam.model, "")
        form.addView(sectionTitle("Conexión"), vlp(20))
        val host = field("Dirección IP", cam.host, "Ej: 192.168.1.50", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        val port = field("Puerto RTSP", cam.port.toString(), "554", InputType.TYPE_CLASS_NUMBER)
        val user = field("Usuario", cam.user, "admin")
        val pass = field("Contraseña de la cámara (se guarda cifrada)", cam.password, "",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        val mainPath = field("Ruta del flujo principal (HD, se graba)", cam.mainPath, "/onvif1  o  rtsp://… completa")
        val subPath = field("Ruta del flujo secundario (liviano, cuadrícula)", cam.subPath, "/onvif2  (vacío = usar el principal)")

        var transport = cam.transport
        form.addView(label("Transporte RTSP", 13f, muted), vlp(10))
        val transportBtn = tvButton("") {}
        form.addView(transportBtn, vlp(2))
        fun refreshButtons() {
            brandBtn.text = "${brand.label}   ▾"
            transportBtn.text = if (transport == "udp") "UDP (menos latencia; falla con algunos routers)   ▾" else "TCP (recomendado por WiFi)   ▾"
        }
        refreshButtons()
        transportBtn.setOnClickListener { transport = if (transport == "udp") "tcp" else "udp"; refreshButtons() }
        brandBtn.setOnClickListener {
            val items = Brand.values().map { it.label }.toTypedArray()
            AlertDialog.Builder(this).setTitle("Marca")
                .setSingleChoiceItems(items, brand.ordinal) { d, which ->
                    val old = brand
                    brand = Brand.values()[which]
                    if (mainPath.text.isBlank() || mainPath.text.toString() == old.mainPath) mainPath.setText(brand.mainPath)
                    if (subPath.text.isBlank() || subPath.text.toString() == old.subPath) subPath.setText(brand.subPath)
                    refreshButtons(); d.dismiss()
                }.show()
        }

        form.addView(sectionTitle("Opciones"), vlp(20))
        fun check(text: String, v: Boolean) = CheckBox(this).apply { this.text = text; isChecked = v; setTextColor(Color.WHITE) }
        val record = check("Grabar esta cámara", cam.record)
        val recordAudio = check("Grabar el audio de esta cámara", cam.recordAudio)
        val useSub = check("Usar flujo secundario en la cuadrícula (más fluido)", cam.gridUsesSub)
        val visible = check("Mostrar en la pantalla principal", cam.visible)
        listOf(record, recordAudio, useSub, visible).forEachIndexed { i, cb -> form.addView(cb, vlp(if (i == 0) 12 else 2)) }

        val result = label("", 14f, Pal.ACCENT)

        fun readForm(t: Camera) {
            t.name = name.text.toString().trim()
            t.brand = brand
            t.manufacturer = manufacturer.text.toString().trim()
            t.model = model.text.toString().trim()
            t.host = host.text.toString().trim()
            t.port = port.text.toString().trim().toIntOrNull() ?: 554
            t.user = user.text.toString().trim()
            t.password = pass.text.toString()
            t.mainPath = mainPath.text.toString().trim()
            t.subPath = subPath.text.toString().trim()
            t.transport = transport
            t.record = record.isChecked
            t.recordAudio = recordAudio.isChecked
            t.gridUsesSub = useSub.isChecked
            t.visible = visible.isChecked
        }

        form.addView(sectionTitle("Prueba"), vlp(20))
        val testBtn: Button = tvButton("Probar conexión", R.drawable.ic_play, BtnStyle.PRIMARY) {}
        val scanBtn: Button = tvButton("Buscar rutas automáticamente (ONVIF / rutas conocidas)", R.drawable.ic_search) {}
        form.addView(testBtn, vlp(14))
        form.addView(scanBtn, vlp(6))
        form.addView(result, vlp(8))
        form.addView(label("Consejo: reserva la IP de cada cámara en el DHCP de tu router. Si aun así cambia, la app la vuelve a buscar sola.", 12f, muted), vlp(10))

        fun background(work: () -> ProbeReport, onDone: (ProbeReport) -> Unit) {
            testBtn.isEnabled = false; scanBtn.isEnabled = false
            Thread {
                val r = try { work() } catch (e: Exception) { ProbeReport(false, message = "✘ ${e.message}") }
                runOnUiThread {
                    if (!alive) return@runOnUiThread
                    testBtn.isEnabled = true; scanBtn.isEnabled = true
                    onDone(r)
                }
            }.start()
        }

        testBtn.setOnClickListener {
            val t = cam.copy(); readForm(t)
            if (t.host.isEmpty() && !t.mainPath.startsWith("rtsp", true)) { result.text = "Escribe la IP primero."; return@setOnClickListener }
            result.text = "Probando…"
            background({ CameraProbe.test(t) }) { r ->
                result.text = r.message
                r.signature?.let { cam.videoSignature = it }
            }
        }
        scanBtn.setOnClickListener {
            val t = cam.copy(); readForm(t)
            if (t.host.isEmpty()) { result.text = "Escribe la IP primero."; return@setOnClickListener }
            result.text = "Buscando…"
            background({ CameraProbe.findPaths(t) { p -> runOnUiThread { if (alive) result.text = p } } }) { r ->
                result.text = r.message
                if (r.ok) {
                    r.mainPath?.let { mainPath.setText(it) }
                    subPath.setText(r.subPath ?: "")
                    r.signature?.let { cam.videoSignature = it }
                    if (manufacturer.text.isBlank()) r.manufacturer?.let { manufacturer.setText(it) }
                    if (model.text.isBlank()) r.model?.let { model.setText(it) }
                }
            }
        }

        val scroll = ScrollView(this)
        scroll.addView(form)
        val dialog = AlertDialog.Builder(this)
            .setTitle(if (isNew) "Nueva cámara" else "Editar «${cam.name}»")
            .setView(scroll)
            .setPositiveButton("Guardar", null)
            .setNegativeButton("Cancelar", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                readForm(cam)
                if (cam.host.isEmpty() && !cam.mainPath.startsWith("rtsp", true)) {
                    Toast.makeText(this, "Falta la dirección IP", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                if (cam.name.isEmpty()) cam.name = cam.model.ifBlank { "Cámara ${cam.host.substringAfterLast('.')}" }
                onSaved(cam)
                dialog.dismiss()
            }
        }
        dialog.setOnDismissListener { alive = false }
        dialog.show()
        name.requestFocus()
    }
}
