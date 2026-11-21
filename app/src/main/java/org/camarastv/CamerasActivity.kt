package org.camarastv

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import org.camarastv.core.AudioStatus
import org.camarastv.core.RecState

/** Lista de cámaras: buscar en la red, agregar a mano, editar, probar y eliminar. */
class CamerasActivity : Activity() {

    private var cams = mutableListOf<Camera>()
    private lateinit var list: ListView
    private lateinit var adapter: RowAdapter
    private lateinit var empty: View

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(Pal.BG)

        val search = tvButton("Buscar en mi red", R.drawable.ic_search, BtnStyle.PRIMARY) { startActivity(Intent(this, DiscoveryActivity::class.java)) }
        val add = tvButton("Agregar a mano", R.drawable.ic_add) { editCamera(null) }
        root.addView(header("Cámaras", label("OK: editar y probar  ·  mantener OK: eliminar", 13f, Pal.MUTED), search, add))

        list = styledList()
        adapter = RowAdapter(this)
        list.adapter = adapter
        list.setOnItemClickListener { _, _, pos, _ -> editCamera(cams[pos]) }
        list.setOnItemLongClickListener { _, _, pos, _ -> confirmDelete(cams[pos]); true }
        root.addView(list, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        empty = emptyState(R.drawable.ic_search, "Sin cámaras", "Pulsa «Buscar en mi red»: no necesitas las apps Yoosee ni V380.", null)
        root.addView(empty, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
        if (CameraStore.load(this).isEmpty()) search.requestFocus() else list.requestFocus()
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun refresh() {
        cams = CameraStore.load(this)
        empty.visibility = if (cams.isEmpty()) View.VISIBLE else View.GONE
        list.visibility = if (cams.isEmpty()) View.GONE else View.VISIBLE
        adapter.set(cams.map { c ->
            val st = RecordingService.status[c.id]
            val state: Pair<String, Int> = when (st?.state) {
                RecState.RECORDING -> "● GRABANDO" to Pal.OK
                RecState.CONNECTING -> "CONECTANDO" to Pal.ACCENT
                RecState.RETRYING -> "SIN CONEXIÓN" to Pal.WARN
                RecState.AUTH_ERROR -> "CONTRASEÑA RECHAZADA" to Pal.DANGER
                else -> (if (c.record) "EN ESPERA" else "NO GRABA") to Pal.MUTED
            }
            val audio: Pair<String, Int> = when (st?.info?.audioStatus) {
                AudioStatus.RECORDING -> "AUDIO ✔" to Pal.OK
                AudioStatus.NO_AUDIO -> "SIN AUDIO" to Pal.WARN
                AudioStatus.UNSUPPORTED -> "AUDIO NO COMPATIBLE" to Pal.WARN
                AudioStatus.DISABLED -> "AUDIO APAGADO" to Pal.MUTED
                else -> (if (c.recordAudio) "AUDIO: POR COMPROBAR" else "AUDIO APAGADO") to Pal.MUTED
            }
            val ep = c.mainEndpoint
            val chips = mutableListOf(state, audio, c.transport.uppercase() to Pal.MUTED)
            st?.info?.let { if (it.width > 0) chips.add(it.videoText() to Pal.ACCENT) }
            Row(
                c.name,
                "${c.brand.label}${if (c.model.isNotBlank()) " · ${c.model}" else ""}  ·  ${ep.host}:${ep.port}",
                chips,
                R.drawable.ic_cam
            )
        })
    }

    private fun confirmDelete(c: Camera) {
        AlertDialog.Builder(this)
            .setTitle("Eliminar «${c.name}»")
            .setMessage("Se quitará la cámara. Sus grabaciones ya guardadas NO se borran.")
            .setPositiveButton("Eliminar") { _, _ ->
                cams.removeAll { it.id == c.id }
                CameraStore.save(this, cams)
                RecordingService.status.remove(c.id)
                refresh()
                RecordingService.startIfNeeded(this)
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun editCamera(existing: Camera?) {
        val cam = existing?.copy() ?: Camera()
        CameraEditor(this, cam, existing == null) { saved ->
            val list = CameraStore.load(this)
            val i = list.indexOfFirst { it.id == saved.id }
            if (i >= 0) list[i] = saved else list.add(saved)
            CameraStore.save(this, list)
            refresh()
            RecordingService.startIfNeeded(this)
        }.show()
    }
}
