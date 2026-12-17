package app.plainpod

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** Whole-library backup: shows, episodes, queue, positions, settings, transcripts and ad training. Not the audio. */
object Backup {
    private val dirs = listOf("transcripts", "learned")

    fun export(ctx: Context, lib: Library) {
        lib.saveNow()
        val out = File(File(ctx.cacheDir, "exports").apply { mkdirs() },
            "trivialcast-backup-" + SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date()) + ".zip")
        ZipOutputStream(out.outputStream().buffered()).use { z ->
            fun add(f: File, name: String) {
                if (!f.isFile) return
                z.putNextEntry(ZipEntry(name)); f.inputStream().use { it.copyTo(z) }; z.closeEntry()
            }
            add(File(ctx.filesDir, "library.json"), "library.json")
            for (d in dirs) File(ctx.filesDir, d).listFiles()?.forEach { add(it, "$d/${it.name}") }
            val prefs = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE).all
                .filterKeys { it !in setOf("modelReady", "modelDownloadId") }
            z.putNextEntry(ZipEntry("settings.json"))
            z.write(JSONObject(prefs.mapValues { it.value }).toString().toByteArray())
            z.closeEntry()
        }
        val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".files", out)
        val send = Intent(Intent.ACTION_SEND).setType("application/zip")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        ctx.startActivity(Intent.createChooser(send, "Save backup").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    /** Replaces this phone's library with the backup. Returns the number of shows restored. */
    fun restore(ctx: Context, lib: Library, uri: Uri): Int {
        var sawLibrary = false
        val staging = File(ctx.cacheDir, "restore").apply { deleteRecursively(); mkdirs() }
        ctx.contentResolver.openInputStream(uri)?.use { input ->
            ZipInputStream(input.buffered()).use { z ->
                while (true) {
                    val e = z.nextEntry ?: break
                    val name = e.name
                    val ok = name == "library.json" || name == "settings.json" ||
                        dirs.any { name.startsWith("$it/") && !name.contains("..") && name.count { c -> c == '/' } == 1 }
                    if (!ok || e.isDirectory) continue
                    if (name == "library.json") sawLibrary = true
                    val f = File(staging, name).apply { parentFile?.mkdirs() }
                    f.outputStream().use { z.copyTo(it) }
                }
            }
        }
        if (!sawLibrary) throw Exception("That file isn't a TrivialCast backup")
        for (d in dirs) {
            File(ctx.filesDir, d).deleteRecursively()
            File(staging, d).takeIf { it.isDirectory }?.copyRecursively(File(ctx.filesDir, d))
        }
        File(staging, "library.json").copyTo(File(ctx.filesDir, "library.json"), overwrite = true)
        File(staging, "settings.json").takeIf { it.isFile }?.let { f ->
            val o = JSONObject(f.readText())
            val ed = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE).edit()
            for (k in o.keys()) when (val v = o.get(k)) {
                is Boolean -> ed.putBoolean(k, v)
                is Int -> ed.putInt(k, v)
                is Long -> ed.putLong(k, v)
                is String -> ed.putString(k, v)
            }
            ed.apply()
        }
        staging.deleteRecursively()
        lib.reload()
        RefreshWorker.schedule(ctx, lib.autoDownload)
        return lib.podcasts.size
    }
}
