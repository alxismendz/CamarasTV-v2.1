package org.camarastv

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import java.io.File

/** Explorador de grabaciones: filtra por cámara y reproduce. */
class RecordingsActivity : Activity() {

    companion object {
        private const val MAX_ITEMS = 3000

        /** 20261120_153000.ts -> "20/11/2026  15:30:00" */
        fun prettyName(n: String): String {
            val b = n.substringBeforeLast('.')
            return if (b.length >= 15 && b[8] == '_') {
                "${b.substring(6, 8)}/${b.substring(4, 6)}/${b.substring(0, 4)}  ${b.substring(9, 11)}:${b.substring(11, 13)}:${b.substring(13, 15)}"
            } else n
        }
    }

    private lateinit var list: ListView
    private lateinit var adapter: RowAdapter
    private lateinit var info: TextView
    private lateinit var filters: LinearLayout
    private var shown: List<File> = emptyList()
    private var filter: String? = null // carpeta de cámara o null = todas

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(Pal.BG)
        info = label("", 13f, Pal.MUTED)
        root.addView(header("Grabaciones", info, tvButton("Actualizar") { load() }))

        val hs = HorizontalScrollView(this)
        hs.isHorizontalScrollBarEnabled = false
        filters = LinearLayout(this)
        filters.orientation = LinearLayout.HORIZONTAL
        filters.setPadding(dp(16), dp(2), dp(16), dp(10))
        hs.addView(filters)
        root.addView(hs)

        list = styledList()
        adapter = RowAdapter(this)
        list.adapter = adapter
        list.setOnItemClickListener { _, _, pos, _ ->
            val arr = shown.map { it.absolutePath }.toTypedArray()
            startActivity(
                Intent(this, FullscreenActivity::class.java)
                    .putExtra(FullscreenActivity.EXTRA_FILES, arr)
                    .putExtra(FullscreenActivity.EXTRA_INDEX, pos)
            )
        }
        list.setOnItemLongClickListener { _, _, pos, _ -> confirmDelete(shown[pos]); true }
        root.addView(list, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        load()
    }

    private fun load() {
        val rootDir = Storage.recordingsRoot(this)
        val all = Storage.allRecordings(rootDir)
        val active = RecordingService.activeSnapshot()

        // Botones de filtro
        filters.removeAllViews()
        val folders = all.mapNotNull { it.parentFile?.name }.distinct()
        fun addFilter(text: String, value: String?) {
            val b = tvButton(text, if (value == null) R.drawable.ic_play else R.drawable.ic_cam, if (filter == value) BtnStyle.PRIMARY else BtnStyle.SECONDARY) { filter = value; load() }
            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            lp.rightMargin = dp(8)
            filters.addView(b, lp)
        }
        addFilter("Todas", null)
        folders.forEach { addFilter(CameraStore.nameForFolder(this, it), it) }

        // Más recientes primero
        shown = all.asReversed()
            .filter { filter == null || it.parentFile?.name == filter }
            .take(MAX_ITEMS)

        val names = HashMap<String, String>()
        adapter.set(shown.map { f ->
            val folder = f.parentFile?.name ?: ""
            val cam = names.getOrPut(folder) { CameraStore.nameForFolder(this, folder) }
            val chips = mutableListOf(Storage.fmt(f.length()) to Pal.MUTED)
            if (f.absolutePath in active) chips.add(0, "● GRABANDO AHORA" to Pal.DANGER)
            Row(prettyName(f.name), cam, chips, R.drawable.ic_play)
        })

        val used = all.sumOf { it.length() }
        info.text = if (all.isEmpty()) "Todavía no hay grabaciones" else
            "${all.size} archivos · ${Storage.fmt(used)} · ${Storage.fmt(Storage.freeBytes(rootDir))} libres  ·  OK reproducir · mantener OK borrar"
    }

    private fun confirmDelete(f: File) {
        if (f.absolutePath in RecordingService.activeSnapshot()) {
            Toast.makeText(this, "Ese archivo se está grabando ahora.", Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Borrar grabación")
            .setMessage(prettyName(f.name))
            .setPositiveButton("Borrar") { _, _ -> f.delete(); load() }
            .setNegativeButton("Cancelar", null)
            .show()
    }
}
