package org.camarastv

import android.content.Context
import android.os.Environment
import android.os.StatFs
import java.io.File
import java.util.Locale

object Storage {
    private const val GB = 1024L * 1024L * 1024L

    class Volume(val label: String, val dir: File)

    /** Unidades que Android le da a la app sin permisos (memoria interna + USB/SD montadas). */
    fun volumes(ctx: Context): List<Volume> {
        val out = mutableListOf<Volume>()
        val dirs = try { ctx.getExternalFilesDirs(null) } catch (_: Exception) { emptyArray<File?>() }
        var n = 0
        dirs.forEachIndexed { i, f ->
            if (f == null) return@forEachIndexed
            val removable = try { Environment.isExternalStorageRemovable(f) } catch (_: Exception) { i > 0 }
            val label = if (!removable) "Memoria interna" else { n++; "USB / tarjeta SD $n" }
            out.add(Volume(label, f))
        }
        if (out.isEmpty()) out.add(Volume("Memoria interna (privada)", ctx.filesDir))
        return out
    }

    /** Raíces de USB que se pueden elegir como "ruta personalizada". */
    fun candidateRoots(): List<File> {
        val out = mutableListOf<File>()
        listOf("/storage", "/mnt/media_rw", "/mnt/usb_storage", "/mnt").forEach { base ->
            File(base).listFiles()?.forEach { f ->
                val n = f.name
                if (f.isDirectory && n != "emulated" && n != "self" && n != "sdcard" && n != "runtime" &&
                    n != "secure" && n != "asec" && n != "obb" && n != "user" && n != "appfuse" &&
                    n != "media_rw" && n != "expand" && n != "pass_through" && n != "installer" &&
                    n != "androidwritable" && n != "product" && n != "vendor"
                ) out.add(f)
            }
        }
        return out.distinctBy { it.absolutePath }
    }

    fun baseDir(ctx: Context): File {
        val s = AppSettings(ctx).storagePath
        return if (s.isNotBlank()) File(s) else (ctx.getExternalFilesDir(null) ?: ctx.filesDir)
    }

    /** Carpeta raíz de grabaciones (contiene una subcarpeta por cámara). */
    fun recordingsRoot(ctx: Context): File = File(baseDir(ctx), "grabaciones")

    fun canWrite(dir: File): Boolean = try {
        dir.mkdirs()
        val t = File(dir, ".prueba_escritura")
        t.writeText("ok")
        val ok = t.exists()
        t.delete()
        ok
    } catch (_: Exception) {
        false
    }

    fun freeBytes(dir: File): Long = try {
        var d: File? = dir
        while (d != null && !d.exists()) d = d.parentFile
        StatFs((d ?: dir).path).availableBytes
    } catch (_: Exception) { -1L }

    fun totalBytes(dir: File): Long = try {
        var d: File? = dir
        while (d != null && !d.exists()) d = d.parentFile
        StatFs((d ?: dir).path).totalBytes
    } catch (_: Exception) { -1L }

    /** Todas las grabaciones, de la más antigua a la más nueva. */
    fun allRecordings(root: File): List<File> {
        val list = mutableListOf<File>()
        root.listFiles()?.forEach { camDir ->
            if (camDir.isDirectory && camDir.name.startsWith("cam_")) {
                camDir.listFiles()?.forEach { f ->
                    if (f.isFile && (f.name.endsWith(".mkv") || f.name.endsWith(".ts") || f.name.endsWith(".mp4"))) list.add(f)
                }
            }
        }
        // El nombre es la fecha (yyyyMMdd_HHmmss), así que ordenar por nombre = ordenar por tiempo
        return list.sortedBy { it.name }
    }

    fun usedBytes(root: File): Long = allRecordings(root).sumOf { it.length() }

    /**
     * Borrado circular: elimina los videos más antiguos hasta que haya suficiente espacio libre
     * (y, si hay tope configurado, hasta quedar por debajo del tope).
     * Nunca borra los archivos que se están grabando en este momento.
     */
    fun cleanup(ctx: Context, protect: Set<String>): Int {
        val s = AppSettings(ctx)
        val root = recordingsRoot(ctx)
        if (!root.exists()) return 0
        val total = totalBytes(root)
        var minFree = (s.minFreeGb * GB).toLong()
        if (total > 0) minFree = minOf(minFree, (total * 0.3).toLong()) // evita borrar todo en discos pequeños
        val maxUsage = (s.maxUsageGb * GB).toLong()

        val files = allRecordings(root).filter { it.absolutePath !in protect }.toMutableList()
        var used = if (maxUsage > 0) usedBytes(root) else 0L
        var deleted = 0

        // Archivos vacíos de conexiones fallidas
        val now = System.currentTimeMillis()
        files.filter { it.length() < 4096 && now - it.lastModified() > 5 * 60_000 }.forEach {
            if (it.delete()) deleted++
        }
        files.removeAll { !it.exists() }

        while (files.isNotEmpty()) {
            val free = freeBytes(root)
            val needSpace = free in 0 until minFree
            val overQuota = maxUsage in 1 until used
            if (!needSpace && !overQuota) break
            val oldest = files.removeAt(0)
            val len = oldest.length()
            if (oldest.delete()) {
                deleted++
                used -= len
            }
        }
        return deleted
    }

    fun fmt(bytes: Long): String {
        if (bytes < 0) return "?"
        val gb = bytes.toDouble() / GB
        return if (gb >= 1) String.format(Locale.US, "%.1f GB", gb)
        else String.format(Locale.US, "%.0f MB", bytes.toDouble() / (1024 * 1024))
    }
}
