package app.plainpod

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Ad training data: what the ad finder learned per show, plus a log of every hand edit.
 * Exported as one JSON file so it can be committed to the repo; the copy committed at
 * app/src/main/assets/ad-training.json ships inside the app as built-in defaults.
 */
object Training {
    private fun logFile(ctx: Context, feedUrl: String) =
        File(File(ctx.filesDir, "learned").apply { mkdirs() }, Integer.toHexString(feedUrl.hashCode()) + ".edits.jsonl")

    /** Remembers one hand edit, with the transcript text it covered. */
    fun logEdit(ctx: Context, e: Episode, t: Transcript, start: Long, end: Long, isAd: Boolean) {
        val text = t.segments.filter { it.t0 < end && it.t1 > start }.joinToString(" ") { it.text }
        val o = JSONObject().put("episode", e.title).put("guid", e.guid).put("start", start).put("end", end)
            .put("isAd", isAd).put("text", text).put("at", System.currentTimeMillis())
        logFile(ctx, e.feedUrl).appendText(o.toString() + "\n")
    }

    fun forgetLog(ctx: Context, feedUrl: String) { logFile(ctx, feedUrl).delete() }

    private var defaults: Map<String, Learned>? = null

    /** Built-in learned phrases per feed, from the repo's assets/ad-training.json. */
    fun defaultsFor(ctx: Context, feedUrl: String): Learned? {
        val d = defaults ?: try {
            ctx.assets.open("ad-training.json").bufferedReader().use { r -> parse(JSONObject(r.readText())) }
        } catch (_: Exception) {
            emptyMap()
        }.also { defaults = it }
        return d[feedUrl]
    }

    private fun parse(root: JSONObject): Map<String, Learned> {
        val out = mutableMapOf<String, Learned>()
        val shows = root.optJSONArray("shows") ?: return out
        for (i in 0 until shows.length()) {
            val s = shows.getJSONObject(i)
            val l = s.optJSONObject("learned") ?: continue
            fun set(k: String) = l.optJSONArray(k)?.let { a -> (0 until a.length()).map { a.getString(it) }.toMutableSet() } ?: mutableSetOf()
            out[s.getString("feedUrl")] = Learned(set("ad"), set("notAd"))
        }
        return out
    }

    /** Writes the export file and opens the share sheet. */
    fun export(ctx: Context, lib: Library) {
        val shows = JSONArray()
        for (p in lib.podcasts) {
            val l = LearnStore.load(ctx, p.feedUrl)
            val log = logFile(ctx, p.feedUrl).takeIf { it.exists() }?.readLines()?.filter { it.isNotBlank() } ?: emptyList()
            if (l.ad.isEmpty() && l.notAd.isEmpty() && log.isEmpty()) continue
            shows.put(
                JSONObject().put("feedUrl", p.feedUrl).put("title", p.title)
                    .put("learned", JSONObject().put("ad", JSONArray(l.ad.sorted())).put("notAd", JSONArray(l.notAd.sorted())))
                    .put("edits", JSONArray().apply { log.forEach { line -> runCatching { put(JSONObject(line)) } } })
            )
        }
        val root = JSONObject().put("app", "TrivialCast").put("version", 1)
            .put("exportedAt", System.currentTimeMillis()).put("shows", shows)
        val dir = File(ctx.cacheDir, "exports").apply { mkdirs() }
        val f = File(dir, "trivialcast-ad-training.json")
        f.writeText(root.toString(2))
        val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".files", f)
        val send = Intent(Intent.ACTION_SEND).setType("application/json")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .putExtra(Intent.EXTRA_SUBJECT, "TrivialCast ad training")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        ctx.startActivity(Intent.createChooser(send, "Export ad training").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    /** Merges an exported file into this phone's learned phrases. Returns how many shows were updated. */
    fun import(ctx: Context, lib: Library, uri: Uri): Int {
        val text = ctx.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() } ?: return 0
        val incoming = parse(JSONObject(text))
        for ((feed, l) in incoming) {
            val mine = LearnStore.load(ctx, feed)
            mine.ad += l.ad - mine.notAd
            mine.notAd += l.notAd - mine.ad
            LearnStore.save(ctx, feed, mine)
            lib.recheckShow(feed)
        }
        return incoming.size
    }
}
