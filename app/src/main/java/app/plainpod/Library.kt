package app.plainpod

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.util.Xml
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Locale

data class Podcast(
    val feedUrl: String,
    val title: String,
    val author: String,
    val imageUrl: String,
    val skipIntroSec: Int = 0,
    val skipOutroSec: Int = 0,
    val speed: Float = 0f, // 0 = use the app-wide speed
)

data class Episode(
    val guid: String,
    val feedUrl: String,
    val title: String,
    val published: Long,
    val audioUrl: String,
    val durationSec: Long,
    val description: String,
    val positionMs: Long = 0,
    val played: Boolean = false,
    val downloadId: Long = -1,
    val localPath: String = "",
    val adStatus: String = "", // "", queued, scanning, done, failed
    val adCount: Int = 0,
    val adCutMs: Long = 0,
    val fileMs: Long = 0, // length measured from the downloaded file; feeds often get it wrong
) {
    /** Best known length: the real file's, else what the feed claims. */
    val lengthMs: Long get() = if (fileMs > 0) fileMs else durationSec * 1000
}

/** The ad the player last jumped over, so the user can undo it. */
data class Skip(val guid: String, val ad: AdRange, val at: Long)

data class DownloadState(val fraction: Float, val label: String)

data class SearchResult(val title: String, val author: String, val feedUrl: String, val imageUrl: String)

/** Everything the app knows, kept in one JSON file. */
class Library private constructor(val context: Context) {
    val podcasts = mutableStateListOf<Podcast>()
    val episodes = mutableStateMapOf<String, Episode>() // keyed by guid
    val queue = mutableStateListOf<String>() // guids, in play order
    val adProgress = mutableStateMapOf<String, Float>()
    val adStep = mutableStateMapOf<String, String>() // what the ad finder is doing right now, per episode
    val nowRequested = mutableStateListOf<String>() // episodes the user asked to check right away
    var modelStatus by mutableStateOf("")
    var lastSkip by mutableStateOf<Skip?>(null)
    /** True when Android wouldn't let the ad finder run as a foreground job, so it runs throttled. */
    var adThrottled by mutableStateOf(false)
    private val allowedAds = mutableSetOf<Pair<String, Long>>() // ads the user chose to hear this session
    private val adCache = mutableMapOf<String, List<AdRange>>()
    private val adLoading = mutableSetOf<String>()

    /** Ad ranges to skip for an episode, or empty. */
    fun adsFor(guid: String): List<AdRange> {
        if (!adSkip) return emptyList()
        val e = episodes[guid] ?: return emptyList()
        if (e.adStatus != "done" || e.adCount == 0) return emptyList()
        val ads = adCache[guid]
        if (ads == null) {
            // Load in the background; the player checks again half a second later.
            if (adLoading.add(guid)) bg.launch {
                adCache[guid] = withContext(Dispatchers.IO) { AdStore.load(context, guid)?.ads ?: emptyList() }
                adLoading.remove(guid)
            }
            return emptyList()
        }
        return ads.filter { (guid to it.start) !in allowedAds }
    }

    fun allowAd(guid: String, start: Long) { allowedAds += guid to start }
    fun forgetAds(guid: String) { adCache.remove(guid) }

    /** Hand edit: marks start..end as an ad (merging with neighbours) or as part of the show (cutting it out of any ad). */
    /** Background work that touches files; results are applied back on the main thread. */
    private val bg = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    fun editAds(guid: String, start: Long, end: Long, isAd: Boolean) {
        val e = episodes[guid] ?: return
        bg.launch {
            val ads = withContext(Dispatchers.IO) {
                val t = AdStore.load(context, guid) ?: return@withContext null
                val ads = AdEdits.apply(t.ads, start, end, isAd)
                AdStore.save(context, guid, t.copy(ads = ads, edited = true))
                Training.logEdit(context, e, t, start, end, isAd)
                learnFrom(e.feedUrl, t, start, end, isAd, ads)
                ads
            } ?: return@launch
            forgetAds(guid)
            update(guid) { it.copy(adStatus = "done", adCount = ads.size, adCutMs = ads.sumOf { a -> a.end - a.start }) }
            recheck(e.feedUrl, except = guid)
        }
    }

    /** Teaches the show's ad finder from an edit (file work only; runs off the main thread). */
    private fun learnFrom(feed: String, t: Transcript, start: Long, end: Long, isAd: Boolean, adsNow: List<AdRange>) {
        val l = LearnStore.load(context, feed)
        val inside = t.segments.filter { it.t0 < end && it.t1 > start }
        val sh = inside.flatMap { LearnStore.shingles(it.text) }.toSet()
        if (isAd) {
            // Only phrases that don't also turn up in the show's own talk in this episode.
            val showTalk = t.segments.filter { s -> adsNow.none { s.t0 < it.end && s.t1 > it.start } }
                .flatMap { LearnStore.shingles(it.text) }.toSet()
            val add = sh - showTalk
            l.ad += add; l.notAd -= add
        } else {
            l.notAd += sh; l.ad -= sh
        }
        LearnStore.save(context, feed, l)
    }

    /** Re-runs ad finding (cheap: transcripts are saved) on a show's episodes the user hasn't edited. */
    fun recheckShow(feed: String, except: String? = null) { bg.launch { recheck(feed, except) } }

    private suspend fun recheck(feed: String, except: String? = null) {
        val todo = episodesOf(feed).filter { it.guid != except && it.adStatus == "done" }.map { it.guid }
        val changed = withContext(Dispatchers.Default) {
            val l = LearnStore.load(context, feed)
            todo.mapNotNull { guid ->
                val t = AdStore.load(context, guid) ?: return@mapNotNull null
                if (!t.complete || t.edited) return@mapNotNull null
                val ads = AdDetector.detect(t.segments, l)
                if (ads == t.ads) null else { AdStore.save(context, guid, t.copy(ads = ads)); guid to ads }
            }
        }
        for ((guid, ads) in changed) {
            forgetAds(guid)
            update(guid, persist = false) { it.copy(adCount = ads.size, adCutMs = ads.sumOf { a -> a.end - a.start }) }
        }
        if (changed.isNotEmpty()) save()
    }

    var detectorVersion: Int
        get() = prefs.getInt("detectorVersion", 1)
        set(v) { prefs.edit().putInt("detectorVersion", v).apply() }

    /** After the ad rules change, recheck every saved transcript the user hasn't edited by hand. */
    suspend fun recheckAllIfRulesChanged() {
        if (detectorVersion >= AdDetector.VERSION) return
        for (p in podcasts.toList()) recheck(p.feedUrl)
        detectorVersion = AdDetector.VERSION
    }

    /** Throws away an episode's transcript and cuts and transcribes it again from scratch. */
    fun redoTranscript(guid: String) {
        AdStore.delete(context, guid)
        forgetAds(guid)
        adProgress.remove(guid)
        adStep.remove(guid)
        update(guid) { it.copy(adStatus = "", adCount = 0, adCutMs = 0) }
        AdScan.runNow(context, this, guid)
    }

    fun learnedCount(feed: String) = LearnStore.load(context, feed).let { it.ad.size to it.notAd.size }

    fun forgetLearned(feed: String) {
        LearnStore.forget(context, feed)
        Training.forgetLog(context, feed)
        recheckShow(feed)
    }

    /** The user says a detected ad is really part of the show: stop skipping it for good. */
    fun notAnAd(guid: String, ad: AdRange) = editAds(guid, ad.start, ad.end, isAd = false)
    private val file = File(context.filesDir, "library.json")

    init { load() }

    fun episodesOf(feedUrl: String) =
        episodes.values.filter { it.feedUrl == feedUrl }.sortedByDescending { it.published }

    fun latest(limit: Int = 100) = episodes.values.sortedByDescending { it.published }.take(limit)

    /** Downloaded and still-downloading episodes, newest first. */
    /** Downloads in progress first, then finished ones in queue order, then the rest newest first. */
    fun downloaded(): List<Episode> {
        val pos = queue.withIndex().associate { (i, g) -> g to i }
        return episodes.values.filter { it.localPath.isNotEmpty() || it.downloadId >= 0 }
            .sortedWith(
                compareBy<Episode> { it.localPath.isNotEmpty() }
                    .thenBy { pos[it.guid] ?: Int.MAX_VALUE }
                    .thenByDescending { it.published }
            )
    }

    // ---------- settings ----------

    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    var autoDownload: Boolean
        get() = prefs.getBoolean("autoDownload", true)
        set(v) { prefs.edit().putBoolean("autoDownload", v).apply() }
    var wifiOnly: Boolean
        get() = prefs.getBoolean("wifiOnly", true)
        set(v) { prefs.edit().putBoolean("wifiOnly", v).apply() }
    var speed: Float
        get() = prefs.getFloat("speed", 1f)
        set(v) { prefs.edit().putFloat("speed", v).apply() }
    var queueNewAtTop: Boolean
        get() = prefs.getBoolean("queueNewAtTop", false)
        set(v) { prefs.edit().putBoolean("queueNewAtTop", v).apply() }
    var adDetect: Boolean
        get() = prefs.getBoolean("adDetect", false)
        set(v) { prefs.edit().putBoolean("adDetect", v).apply() }
    var adSkip: Boolean
        get() = prefs.getBoolean("adSkip", true)
        set(v) { prefs.edit().putBoolean("adSkip", v).apply() }
    var chargingOnly: Boolean
        get() = prefs.getBoolean("chargingOnly", true)
        set(v) { prefs.edit().putBoolean("chargingOnly", v).apply() }
    var modelReady: Boolean
        get() = prefs.getBoolean("modelReady", false)
        set(v) { prefs.edit().putBoolean("modelReady", v).apply() }
    var modelDownloadId: Long
        get() = prefs.getLong("modelDownloadId", -1)
        set(v) { prefs.edit().putLong("modelDownloadId", v).apply() }

    // ---------- play queue ----------

    fun enqueue(guid: String, top: Boolean = false) {
        if (guid in queue) return
        if (top) queue.add(0, guid) else queue.add(guid)
        save()
    }
    fun dequeue(guid: String) { if (queue.remove(guid)) save() }
    /** A finished episode is marked played and leaves the queue. */
    fun markFinished(guid: String) { update(guid) { it.copy(played = true, positionMs = 0) }; dequeue(guid) }
    fun move(guid: String, by: Int) {
        val i = queue.indexOf(guid)
        val j = i + by
        if (i < 0 || j !in queue.indices) return
        queue.removeAt(i); queue.add(j, guid); save()
    }

    fun podcast(feedUrl: String) = podcasts.firstOrNull { it.feedUrl == feedUrl }

    fun update(guid: String, persist: Boolean = true, change: (Episode) -> Episode) {
        val e = episodes[guid] ?: return
        episodes[guid] = change(e)
        if (persist) save()
    }

    // ---------- feeds ----------

    suspend fun subscribe(feedUrl: String): Podcast {
        val (p, eps) = fetchFeed(feedUrl)
        if (podcasts.none { it.feedUrl == p.feedUrl }) podcasts.add(p)
        merge(eps)
        save()
        return p
    }

    fun setShowSpeed(feedUrl: String, speed: Float) {
        val i = podcasts.indexOfFirst { it.feedUrl == feedUrl }
        if (i < 0) return
        podcasts[i] = podcasts[i].copy(speed = speed)
        save()
    }

    /** The speed to play an episode at: its show's own speed if set, else the app-wide one. */
    fun speedFor(feedUrl: String?): Float = feedUrl?.let { podcast(it)?.speed }?.takeIf { it > 0f } ?: speed

    /** Saves a speed change made while playing: to the show if it has its own speed, else app-wide. */
    fun rememberSpeed(feedUrl: String?, s: Float) {
        val p = feedUrl?.let { podcast(it) }
        if (p != null && p.speed > 0f) { if (p.speed != s) setShowSpeed(p.feedUrl, s) } else speed = s
    }

    fun setSkips(feedUrl: String, intro: Int, outro: Int) {
        val i = podcasts.indexOfFirst { it.feedUrl == feedUrl }
        if (i < 0) return
        podcasts[i] = podcasts[i].copy(skipIntroSec = intro.coerceAtLeast(0), skipOutroSec = outro.coerceAtLeast(0))
        save()
    }

    fun unsubscribe(feedUrl: String) {
        episodesOf(feedUrl).forEach { deleteDownload(it.guid, save = false, keepTranscript = false); episodes.remove(it.guid); queue.remove(it.guid) }
        podcasts.removeAll { it.feedUrl == feedUrl }
        save()
    }

    /** Refresh every feed. Returns the number of feeds that failed. */
    suspend fun refreshAll(): Int {
        var failed = 0
        for (p in podcasts.toList()) {
            try {
                val (fresh, eps) = fetchFeed(p.feedUrl)
                val i = podcasts.indexOfFirst { it.feedUrl == p.feedUrl }
                if (i >= 0) podcasts[i] = fresh.copy(
                    feedUrl = p.feedUrl, skipIntroSec = podcasts[i].skipIntroSec, skipOutroSec = podcasts[i].skipOutroSec,
                    speed = podcasts[i].speed,
                )
                val added = merge(eps.map { it.copy(feedUrl = p.feedUrl) })
                if (autoDownload) {
                    // Only genuinely new episodes from the last week, so a feed rewrite never pulls a whole back catalogue.
                    val weekAgo = System.currentTimeMillis() - 7L * 24 * 3600 * 1000
                    added.mapNotNull { episodes[it] }.filter { it.published > weekAgo }
                        .sortedByDescending { it.published }.take(3)
                        .forEach { download(it.guid, auto = true) }
                }
            } catch (e: Exception) {
                failed++
            }
        }
        save()
        return failed
    }

    /** Adds or updates episodes and returns the guids that are new. */
    private fun merge(fresh: List<Episode>): List<String> {
        val added = mutableListOf<String>()
        for (e in fresh) {
            val old = episodes[e.guid]
            if (old == null) added += e.guid
            episodes[e.guid] = if (old == null) e else e.copy(
                positionMs = old.positionMs, played = old.played,
                downloadId = old.downloadId, localPath = old.localPath,
                adStatus = old.adStatus, adCount = old.adCount, adCutMs = old.adCutMs, fileMs = old.fileMs,
            )
        }
        return added
    }

    private suspend fun fetchFeed(feedUrl: String): Pair<Podcast, List<Episode>> = withContext(Dispatchers.IO) {
        val conn = open(feedUrl)
        conn.inputStream.use { input ->
            val parser = Xml.newPullParser()
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
            parser.setInput(input, null)
            parseFeed(parser, feedUrl)
        }
    }

    private fun parseFeed(x: XmlPullParser, feedUrl: String): Pair<Podcast, List<Episode>> {
        var title = ""; var author = ""; var image = ""
        val eps = mutableListOf<Episode>()
        var inItem = false; var inImage = false
        var it = mutableMapOf<String, String>()
        var ev = x.eventType
        while (ev != XmlPullParser.END_DOCUMENT) {
            when (ev) {
                XmlPullParser.START_TAG -> when (x.name) {
                    "item" -> { inItem = true; it = mutableMapOf() }
                    "image" -> if (!inItem) inImage = true
                    "itunes:image" -> {
                        val href = x.getAttributeValue(null, "href") ?: ""
                        if (inItem) it["image"] = href else if (href.isNotEmpty()) image = href
                    }
                    "enclosure" -> if (inItem) {
                        it["url"] = x.getAttributeValue(null, "url") ?: ""
                    }
                    "title", "guid", "pubDate", "itunes:duration", "description",
                    "itunes:summary", "itunes:author", "url" -> {
                        val name = x.name
                        val text = readText(x)
                        if (inItem) {
                            if (name !in it || it[name].isNullOrEmpty()) it[name] = text
                        } else when (name) {
                            "title" -> if (!inImage && title.isEmpty()) title = text
                            "itunes:author" -> author = text
                            "url" -> if (inImage && image.isEmpty()) image = text
                        }
                    }
                }
                XmlPullParser.END_TAG -> when (x.name) {
                    "image" -> inImage = false
                    "item" -> {
                        inItem = false
                        val url = it["url"].orEmpty()
                        if (url.isNotEmpty()) eps.add(
                            Episode(
                                guid = it["guid"]?.takeIf { g -> g.isNotBlank() } ?: url,
                                feedUrl = feedUrl,
                                title = it["title"].orEmpty().ifEmpty { "Untitled" },
                                published = parseDate(it["pubDate"].orEmpty()),
                                audioUrl = url,
                                durationSec = parseDuration(it["itunes:duration"].orEmpty()),
                                description = stripHtml(it["description"]?.takeIf { d -> d.isNotBlank() }
                                    ?: it["itunes:summary"].orEmpty()).take(3000),
                            )
                        )
                    }
                }
            }
            ev = x.next()
        }
        return Podcast(feedUrl, title.ifEmpty { feedUrl }, author, image) to eps
    }

    private fun readText(x: XmlPullParser): String {
        val sb = StringBuilder()
        var depth = 1
        while (depth > 0) {
            when (x.next()) {
                XmlPullParser.TEXT, XmlPullParser.CDSECT -> sb.append(x.text)
                XmlPullParser.START_TAG -> depth++
                XmlPullParser.END_TAG -> depth--
                XmlPullParser.END_DOCUMENT -> return sb.toString().trim()
            }
        }
        return sb.toString().trim()
    }

    // ---------- search (Apple's public podcast directory) ----------

    suspend fun search(term: String): List<SearchResult> = withContext(Dispatchers.IO) {
        val q = URLEncoder.encode(term, "UTF-8")
        val body = open("https://itunes.apple.com/search?media=podcast&limit=30&term=$q")
            .inputStream.bufferedReader().use { r -> r.readText() }
        val arr = JSONObject(body).optJSONArray("results") ?: JSONArray()
        (0 until arr.length()).mapNotNull { i ->
            val o = arr.getJSONObject(i)
            val feed = o.optString("feedUrl")
            if (feed.isEmpty()) null else SearchResult(
                o.optString("collectionName"), o.optString("artistName"), feed, o.optString("artworkUrl600"),
            )
        }
    }

    // ---------- downloads ----------

    private val dm get() = context.getSystemService(DownloadManager::class.java)

    fun download(guid: String, auto: Boolean = false) {
        val e = episodes[guid] ?: return
        if (e.downloadId >= 0 || e.localPath.isNotEmpty()) return
        val name = "ep_" + Integer.toHexString(guid.hashCode()) + ".mp3"
        val req = DownloadManager.Request(Uri.parse(e.audioUrl))
            .setTitle(e.title)
            .setDestinationInExternalFilesDir(context, Environment.DIRECTORY_PODCASTS, name)
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE)
            .setAllowedOverMetered(!(auto && wifiOnly))
        val id = dm.enqueue(req)
        update(guid) { it.copy(downloadId = id) }
    }

    /** Reads the real length from the downloaded file (once), off the main thread. */
    fun measureLength(guid: String) {
        val path = episodes[guid]?.localPath?.takeIf { it.isNotEmpty() } ?: return
        if ((episodes[guid]?.fileMs ?: 0) > 0) return
        bg.launch {
            val ms = withContext(Dispatchers.IO) {
                runCatching {
                    val r = android.media.MediaMetadataRetriever()
                    try {
                        r.setDataSource(path)
                        r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                    } finally { r.release() }
                }.getOrDefault(0L)
            }
            if (ms > 0) update(guid) { it.copy(fileMs = ms) }
        }
    }

    /** Live state of each unfinished download, keyed by guid. Also finalises finished ones. */
    fun pollDownloads(): Map<String, DownloadState> {
        val pending = episodes.values.filter { it.downloadId >= 0 }
        if (pending.isEmpty()) return emptyMap()
        val states = mutableMapOf<String, DownloadState>()
        for (e in pending) {
            dm.query(DownloadManager.Query().setFilterById(e.downloadId)).use { c ->
                if (!c.moveToFirst()) { update(e.guid) { it.copy(downloadId = -1) }; return@use }
                val status = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                val reason = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON))
                val done = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
                val total = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
                val fraction = if (total > 0) done.toFloat() / total else 0f
                when (status) {
                    DownloadManager.STATUS_SUCCESSFUL -> {
                        val uri = c.getString(c.getColumnIndexOrThrow(DownloadManager.COLUMN_LOCAL_URI))
                        val path = Uri.parse(uri).path.orEmpty()
                        update(e.guid) { it.copy(downloadId = -1, localPath = path) }
                        measureLength(e.guid)
                        if (!e.played) enqueue(e.guid, top = queueNewAtTop)
                        if (adDetect) AdScan.queue(context, this, e.guid)
                    }
                    DownloadManager.STATUS_FAILED -> {
                        dm.remove(e.downloadId)
                        update(e.guid) { it.copy(downloadId = -1) }
                    }
                    DownloadManager.STATUS_PENDING -> states[e.guid] = DownloadState(0f, "Queued")
                    DownloadManager.STATUS_PAUSED -> states[e.guid] = DownloadState(
                        fraction,
                        when (reason) {
                            DownloadManager.PAUSED_QUEUED_FOR_WIFI -> "Waiting for Wi-Fi"
                            DownloadManager.PAUSED_WAITING_FOR_NETWORK -> "Waiting for a connection"
                            DownloadManager.PAUSED_WAITING_TO_RETRY -> "Retrying soon"
                            else -> "Paused"
                        } + sizeText(done, total),
                    )
                    else -> states[e.guid] = DownloadState(
                        fraction,
                        "Downloading" + (if (total > 0) " ${(fraction * 100).toInt()}%" else "") + sizeText(done, total),
                    )
                }
            }
        }
        return states
    }

    private fun sizeText(done: Long, total: Long): String {
        fun mb(b: Long) = "%.1f".format(b / 1_048_576.0)
        return if (total > 0) " · ${mb(done)} of ${mb(total)} MB" else if (done > 0) " · ${mb(done)} MB" else ""
    }

    /** Deletes the audio. A finished transcript and its ad cuts are kept (they're small), so
     *  streaming still skips ads and a re-download needn't be transcribed again. */
    fun deleteDownload(guid: String, save: Boolean = true, keepTranscript: Boolean = true) {
        val e = episodes[guid] ?: return
        if (e.downloadId >= 0) dm.remove(e.downloadId)
        if (e.localPath.isNotEmpty()) File(e.localPath).delete()
        adProgress.remove(guid)
        adStep.remove(guid)
        nowRequested.remove(guid)
        queue.remove(guid) // a deleted download leaves the queue too
        if (keepTranscript && e.adStatus == "done") {
            episodes[guid] = e.copy(downloadId = -1, localPath = "")
        } else {
            AdStore.delete(context, guid)
            forgetAds(guid)
            episodes[guid] = e.copy(downloadId = -1, localPath = "", adStatus = "", adCount = 0, adCutMs = 0)
        }
        if (save) save()
    }

    // ---------- storage ----------

    private val writer = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val savePending = java.util.concurrent.atomic.AtomicBoolean(false)
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    /** Saves soon, in the background. Many changes in quick succession become one write. */
    fun save() {
        if (!savePending.compareAndSet(false, true)) return
        mainHandler.postDelayed({
            savePending.set(false)
            val snap = Snap(podcasts.toList(), episodes.values.toList(), queue.toList())
            writer.execute { write(snap) }
        }, 500)
    }

    /** Saves right now and waits for the write (before a backup, or when a worker finishes). */
    fun saveNow() {
        savePending.set(false)
        val snap = Snap(podcasts.toList(), episodes.values.toList(), queue.toList())
        writer.submit { write(snap) }.get()
    }

    private class Snap(val podcasts: List<Podcast>, val episodes: List<Episode>, val queue: List<String>)

    private fun write(snap: Snap) {
        val root = JSONObject()
        root.put("podcasts", JSONArray().apply {
            snap.podcasts.forEach { p ->
                put(JSONObject().put("feedUrl", p.feedUrl).put("title", p.title)
                    .put("author", p.author).put("imageUrl", p.imageUrl)
                    .put("skipIntroSec", p.skipIntroSec).put("skipOutroSec", p.skipOutroSec)
                    .put("speed", p.speed.toDouble()))
            }
        })
        root.put("episodes", JSONArray().apply {
            snap.episodes.forEach { e ->
                put(JSONObject().put("guid", e.guid).put("feedUrl", e.feedUrl).put("title", e.title)
                    .put("published", e.published).put("audioUrl", e.audioUrl)
                    .put("durationSec", e.durationSec).put("description", e.description)
                    .put("positionMs", e.positionMs).put("played", e.played)
                    .put("downloadId", e.downloadId).put("localPath", e.localPath)
                    .put("adStatus", e.adStatus).put("adCount", e.adCount).put("adCutMs", e.adCutMs)
                    .put("fileMs", e.fileMs))
            }
        })
        root.put("queue", JSONArray().apply { snap.queue.forEach { put(it) } })
        val tmp = File(file.path + ".tmp")
        tmp.writeText(root.toString())
        tmp.renameTo(file)
    }

    /** Re-reads everything from disk, after a restore. Downloads that aren't on this phone are forgotten. */
    fun reload() {
        podcasts.clear(); episodes.clear(); queue.clear()
        adCache.clear(); adProgress.clear(); adStep.clear(); nowRequested.clear()
        load()
        for (e in episodes.values.toList()) {
            val missing = e.localPath.isNotEmpty() && !File(e.localPath).exists()
            if (missing || e.downloadId >= 0) {
                episodes[e.guid] = e.copy(downloadId = -1, localPath = if (missing) "" else e.localPath,
                    adStatus = if (missing && e.adStatus != "done") "" else e.adStatus)
            }
        }
        save()
    }

    private fun load() {
        if (!file.exists()) return
        try {
            val root = JSONObject(file.readText())
            val ps = root.getJSONArray("podcasts")
            for (i in 0 until ps.length()) {
                val o = ps.getJSONObject(i)
                podcasts.add(
                    Podcast(
                        o.getString("feedUrl"), o.optString("title"), o.optString("author"), o.optString("imageUrl"),
                        o.optInt("skipIntroSec"), o.optInt("skipOutroSec"), o.optDouble("speed", 0.0).toFloat(),
                    )
                )
            }
            val es = root.getJSONArray("episodes")
            for (i in 0 until es.length()) {
                val o = es.getJSONObject(i)
                val e = Episode(
                    o.getString("guid"), o.getString("feedUrl"), o.optString("title"), o.optLong("published"),
                    o.optString("audioUrl"), o.optLong("durationSec"), o.optString("description"),
                    o.optLong("positionMs"), o.optBoolean("played"), o.optLong("downloadId", -1), o.optString("localPath"),
                    o.optString("adStatus").let { if (it == "scanning") "queued" else it }, o.optInt("adCount"), o.optLong("adCutMs"),
                    o.optLong("fileMs"),
                )
                episodes[e.guid] = e
            }
            val q = root.optJSONArray("queue") ?: JSONArray()
            for (i in 0 until q.length()) q.getString(i).let { if (it in episodes && it !in queue) queue.add(it) }
        } catch (_: Exception) {
        }
    }

    companion object {
        @Volatile private var instance: Library? = null

        fun get(context: Context): Library =
            instance ?: synchronized(this) {
                instance ?: Library(context.applicationContext).also { instance = it }
            }

        fun open(url: String): HttpURLConnection {
            var u = URL(url)
            repeat(5) {
                val c = u.openConnection() as HttpURLConnection
                c.connectTimeout = 15000
                c.readTimeout = 30000
                c.setRequestProperty("User-Agent", "TrivialCast/1.0")
                c.instanceFollowRedirects = true
                val code = c.responseCode
                if (code in 300..399) {
                    // Java won't follow http<->https redirects on its own.
                    val loc = c.getHeaderField("Location") ?: throw Exception("Bad redirect")
                    u = URL(u, loc); c.disconnect()
                } else if (code >= 400) {
                    throw Exception("HTTP $code")
                } else return c
            }
            throw Exception("Too many redirects")
        }

        private val dateFormats = listOf(
            "EEE, dd MMM yyyy HH:mm:ss Z", "EEE, dd MMM yyyy HH:mm:ss zzz", "EEE, d MMM yyyy HH:mm:ss Z",
            "dd MMM yyyy HH:mm:ss Z", "EEE, dd MMM yyyy HH:mm Z", "yyyy-MM-dd'T'HH:mm:ssXXX",
        )

        fun parseDate(s: String): Long {
            for (f in dateFormats) {
                try {
                    return SimpleDateFormat(f, Locale.US).parse(s.trim())?.time ?: continue
                } catch (_: Exception) {
                }
            }
            return 0
        }

        fun parseDuration(s: String): Long {
            val parts = s.trim().split(":").map { it.trim().toDoubleOrNull() ?: return 0 }
            return parts.fold(0.0) { acc, v -> acc * 60 + v }.toLong()
        }

        fun stripHtml(s: String): String =
            android.text.Html.fromHtml(s, android.text.Html.FROM_HTML_MODE_COMPACT).toString().trim()
    }
}
