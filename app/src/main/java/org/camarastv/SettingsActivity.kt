package org.camarastv

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.util.Locale

class SettingsActivity : Activity() {

    private lateinit var s: AppSettings
    private lateinit var box: LinearLayout
    private lateinit var info: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        s = AppSettings(this)
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(Pal.BG)
        root.addView(header("Ajustes", label("Grabación, almacenamiento, audio y red", 13f, Pal.MUTED)))

        val scroll = ScrollView(this)
        box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        box.setPadding(dp(28), dp(0), dp(28), dp(28))
        scroll.addView(box)
        root.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        build()
    }

    private fun gb(v: Float): String =
        if (v == 0f) "Sin límite" else if (v >= 1000f) String.format(Locale.US, "%.0f TB", v / 1000f) else String.format(Locale.US, "%.0f GB", v)

    private fun build() {
        box.removeAllViews()
        var first: View? = null
        // "Nombre:  valor" → fila con el valor a la derecha
        fun item(text: String, onClick: () -> Unit) {
            val i = text.indexOf(":  ")
            val b = if (i > 0) settingRow(text.substring(0, i), text.substring(i + 3).trim(), onClick) else settingRow(text, "", onClick)
            if (first == null) first = b
            box.addView(b, vlp(8))
        }
        fun section(t: String) = box.addView(sectionTitle(t), vlp(26))

        section("GRABACIÓN")
        item("Grabación continua:  ${if (s.recordingEnabled) "ACTIVADA" else "apagada"}") {
            s.recordingEnabled = !s.recordingEnabled
            if (s.recordingEnabled) RecordingService.startIfNeeded(this) else RecordingService.stop(this)
            build()
        }
        item("Unidad de almacenamiento:  ${storageLabel()}") { chooseStorage() }
        item("Duración de cada archivo:  ${s.segmentMinutes} min") {
            val opts = intArrayOf(5, 10, 15, 30, 60)
            choose("Duración de cada archivo", opts.map { "$it minutos" }, opts.indexOf(s.segmentMinutes)) {
                s.segmentMinutes = opts[it]; RecordingService.startIfNeeded(this); build()
            }
        }

        section("BORRADO AUTOMÁTICO (los videos más antiguos se borran primero)")
        item("Mantener siempre libre al menos:  ${gb(s.minFreeGb)}") {
            val opts = floatArrayOf(1f, 2f, 5f, 10f, 20f, 50f)
            choose("Espacio libre mínimo", opts.map { gb(it) }, opts.indexOfFirst { it == s.minFreeGb }) {
                s.minFreeGb = opts[it]; build()
            }
        }
        item("Espacio máximo para grabaciones:  ${gb(s.maxUsageGb)}") {
            val opts = floatArrayOf(0f, 8f, 16f, 32f, 64f, 128f, 256f, 500f, 1000f, 2000f)
            choose("Espacio máximo para grabaciones", opts.map { gb(it) }, opts.indexOfFirst { it == s.maxUsageGb }) {
                s.maxUsageGb = opts[it]; build()
            }
        }
        item("Liberar espacio ahora") {
            Thread {
                val n = Storage.cleanup(this, RecordingService.activeSnapshot())
                runOnUiThread {
                    Toast.makeText(this, if (n == 0) "No hizo falta borrar nada." else "Se borraron $n archivos antiguos.", Toast.LENGTH_LONG).show()
                    build()
                }
            }.start()
        }

        section("AUDIO")
        item("Audio en las grabaciones:  ${if (s.recordAudio) "Sí" else "No"}") {
            s.recordAudio = !s.recordAudio; RecordingService.startIfNeeded(this); build()
        }
        item("Volumen de reproducción:  ${s.playbackVolume} %") {
            val opts = intArrayOf(0, 25, 50, 75, 100, 125, 150)
            choose("Volumen de reproducción", opts.map { "$it %" }, opts.indexOf(s.playbackVolume)) {
                s.playbackVolume = opts[it]; build()
            }
        }
        item("Hablar por la cámara (si es compatible):  ${if (s.talkbackEnabled) "Sí" else "No"}") {
            s.talkbackEnabled = !s.talkbackEnabled; build()
        }
        val audioInfo = CameraStore.load(this).joinToString("\n") { c ->
            val st = RecordingService.status[c.id]?.info
            "• ${c.name}: " + (st?.audioText() ?: if (!c.record) "no se graba" else "se sabrá al conectar")
        }
        if (audioInfo.isNotEmpty()) box.addView(card().apply {
            addView(label("Audio por cámara", 14f, Pal.TEXT, bold = true))
            addView(label(audioInfo, 13f, Pal.MUTED), vlp(4))
        }, vlp(8))

        section("RED Y ARRANQUE")
        item("Volver a buscar una cámara si cambia de IP:  ${if (s.relocateAuto) "Sí" else "No"}") {
            s.relocateAuto = !s.relocateAuto; build()
        }
        item("Rango de búsqueda:  ${s.scanRange.ifBlank { "automático (" + AppNet.scanScope(this).description + ")" }}") { chooseRange() }
        item("Abrir la app al encender el equipo:  ${if (s.autostartApp) "Sí" else "No"}") {
            s.autostartApp = !s.autostartApp; build()
        }

        section("ESTADO")
        info = label("", 14f, Pal.MUTED)
        val infoCard = card()
        infoCard.addView(info)
        box.addView(infoCard, vlp(8))
        val dir = Storage.recordingsRoot(this)
        val used = Storage.usedBytes(dir)
        info.text = "Carpeta: ${dir.absolutePath}\n" +
            "Grabaciones: ${Storage.fmt(used)} · Libre: ${Storage.fmt(Storage.freeBytes(dir))} de ${Storage.fmt(Storage.totalBytes(dir))}\n" +
            "Servicio de grabación: ${if (RecordingService.running) "funcionando" else "detenido"}" +
            (if (RecordingService.lastInfo.isNotEmpty()) "\n${RecordingService.lastInfo}" else "")
        first?.requestFocus()
    }

    private fun chooseRange() {
        val form = LinearLayout(this)
        form.orientation = LinearLayout.VERTICAL
        form.setPadding(dp(20), dp(8), dp(20), dp(8))
        form.addView(label("Vacío = automático (la subred /24 de tu WiFi o cable).\nEjemplos: 192.168.1.1-254 · 192.168.1.0/24 · 192.168.1.20,192.168.1.21\nSolo se aceptan direcciones de red privada.", 13f, Pal.MUTED))
        val e = EditText(this)
        e.setSingleLine(true)
        e.setText(s.scanRange)
        form.addView(e, vlp(10))
        AlertDialog.Builder(this).setTitle("Rango de búsqueda").setView(form)
            .setPositiveButton("Guardar") { _, _ ->
                val v = e.text.toString().trim()
                val n = try { if (v.isEmpty()) -1 else org.camarastv.core.NetInfo.parseRange(v).size } catch (_: Exception) { 0 }
                if (n == 0) Toast.makeText(this, "Rango no válido o fuera de la red local", Toast.LENGTH_LONG).show()
                else { s.scanRange = v; build() }
            }
            .setNegativeButton("Cancelar", null).show()
    }

    private fun storageLabel(): String {
        val p = s.storagePath
        if (p.isBlank()) return "Memoria interna (carpeta de la app)"
        val v = Storage.volumes(this).firstOrNull { it.dir.absolutePath == p }
        return v?.label ?: p
    }

    private fun choose(title: String, items: List<String>, selected: Int, onPick: (Int) -> Unit) {
        AlertDialog.Builder(this)
            .setTitle(title)
            .setSingleChoiceItems(items.toTypedArray(), selected) { d, which -> d.dismiss(); onPick(which) }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun chooseStorage() {
        val vols = Storage.volumes(this)
        val labels = vols.map { v ->
            "${v.label}\n   libre ${Storage.fmt(Storage.freeBytes(v.dir))} de ${Storage.fmt(Storage.totalBytes(v.dir))}"
        }.toMutableList()
        labels.add("Ruta personalizada en USB… (las grabaciones no se borran si desinstalas la app)")
        val current = vols.indexOfFirst { it.dir.absolutePath == s.storagePath }
            .let { if (it < 0 && s.storagePath.isBlank()) 0 else if (it < 0) labels.size - 1 else it }
        choose("¿Dónde guardar las grabaciones?", labels, current) { i ->
            if (i < vols.size) {
                val dir = vols[i].dir
                if (!Storage.canWrite(File(dir, "grabaciones"))) {
                    Toast.makeText(this, "No se puede escribir en esa unidad.", Toast.LENGTH_LONG).show()
                } else {
                    s.storagePath = if (i == 0 && vols[i].label == "Memoria interna") "" else dir.absolutePath
                    RecordingService.startIfNeeded(this)
                    build()
                }
            } else customPath()
        }
    }

    private fun hasAllFilesAccess(): Boolean = when {
        Build.VERSION.SDK_INT >= 30 -> Environment.isExternalStorageManager()
        Build.VERSION.SDK_INT >= 23 -> checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        else -> true
    }

    private fun requestAllFilesAccess() {
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
            } catch (_: Exception) {
                try {
                    startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                } catch (_: Exception) {
                    Toast.makeText(this, "Este equipo no permite dar ese permiso. Usa la opción «USB / tarjeta SD» de la lista.", Toast.LENGTH_LONG).show()
                }
            }
        } else if (Build.VERSION.SDK_INT >= 23) {
            requestPermissions(arrayOf(android.Manifest.permission.WRITE_EXTERNAL_STORAGE), 2)
        }
    }

    private fun customPath() {
        if (!hasAllFilesAccess()) {
            AlertDialog.Builder(this)
                .setTitle("Permiso necesario")
                .setMessage("Para grabar directamente en la raíz del USB, Android pide el permiso «Acceso a todos los archivos». Actívalo para Cámaras TV y vuelve a esta pantalla.")
                .setPositiveButton("Abrir permiso") { _, _ -> requestAllFilesAccess() }
                .setNegativeButton("Cancelar", null)
                .show()
            return
        }
        val roots = Storage.candidateRoots()
        val form = LinearLayout(this)
        form.orientation = LinearLayout.VERTICAL
        form.setPadding(dp(20), dp(8), dp(20), dp(8))
        form.addView(label("Unidades detectadas (elige una o escribe la ruta):", 13f, Pal.MUTED))
        val edit = EditText(this)
        edit.setSingleLine(true)
        edit.setText(if (s.storagePath.isNotBlank()) s.storagePath else roots.firstOrNull()?.let { File(it, "CamarasTV").absolutePath } ?: "/storage/")
        roots.forEach { r ->
            form.addView(tvButton("${r.absolutePath}   (libre ${Storage.fmt(Storage.freeBytes(r))})") {
                edit.setText(File(r, "CamarasTV").absolutePath)
            }, vlp(6))
        }
        if (roots.isEmpty()) form.addView(label("No se detectaron unidades USB. Conecta el disco y vuelve a abrir.", 14f), vlp(6))
        form.addView(edit, vlp(12))
        val scroll = ScrollView(this)
        scroll.addView(form)
        AlertDialog.Builder(this)
            .setTitle("Ruta personalizada")
            .setView(scroll)
            .setPositiveButton("Usar esta ruta") { _, _ ->
                val dir = File(edit.text.toString().trim())
                if (Storage.canWrite(File(dir, "grabaciones"))) {
                    s.storagePath = dir.absolutePath
                    RecordingService.startIfNeeded(this)
                    build()
                    Toast.makeText(this, "Guardando en ${dir.absolutePath}", Toast.LENGTH_LONG).show()
                } else {
                    Toast.makeText(this, "No se puede escribir en esa ruta.", Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }
}
