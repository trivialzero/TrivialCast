package app.plainpod

import android.app.DownloadManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.provider.Settings
import android.content.pm.ServiceInfo
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

data class Word(val t0: Long, val t1: Long, val text: String)

data class Segment(val t0: Long, val t1: Long, val text: String, val words: List<Word> = emptyList()) {
    /** Word timings: real ones from the speech model, or spread evenly by length for older transcripts. */
    fun timedWords(): List<Word> {
        if (words.isNotEmpty()) return words
        val parts = text.split(' ').filter { it.isNotBlank() }
        val total = parts.sumOf { it.length + 1 }.coerceAtLeast(1)
        var at = t0
        return parts.map { w ->
            val len = (t1 - t0) * (w.length + 1) / total
            Word(at, at + len, w).also { at += len }
        }
    }

    fun shifted(by: Long) = copy(t0 = t0 + by, t1 = t1 + by, words = words.map { it.copy(t0 = it.t0 + by, t1 = it.t1 + by) })
}
data class AdRange(val start: Long, val end: Long, val reason: String)
data class Transcript(
    val segments: List<Segment>, val doneMs: Long, val complete: Boolean, val ads: List<AdRange>,
    val edited: Boolean = false, // true once the user changed the cuts by hand
)

/** Phrases learned from the user's edits for one show. */
data class Learned(val ad: MutableSet<String> = mutableSetOf(), val notAd: MutableSet<String> = mutableSetOf())

object LearnStore {
    private val stop = setOf(
        "the", "a", "an", "and", "or", "but", "to", "of", "in", "on", "for", "with", "is", "it", "that", "this", "i", "you",
        "we", "they", "he", "she", "be", "was", "are", "so", "like", "just", "know", "yeah", "um", "uh", "at", "as", "do",
        "not", "have", "my", "your", "our", "me", "if", "all", "what", "there", "can", "about", "from",
    )

    /** Three-word phrases, skipping ones made only of filler words. */
    fun shingles(text: String): Set<String> {
        val w = text.lowercase().replace(Regex("[^a-z0-9.%/' ]"), " ").split(Regex("\\s+")).map { it.trim('.', '\'') }.filter { it.isNotEmpty() }
        return (0..w.size - 3).map { w.subList(it, it + 3) }.filter { g -> g.any { it !in stop } }.map { it.joinToString(" ") }.toSet()
    }

    private fun file(ctx: Context, feedUrl: String) =
        File(File(ctx.filesDir, "learned").apply { mkdirs() }, Integer.toHexString(feedUrl.hashCode()) + ".json")

    fun load(ctx: Context, feedUrl: String): Learned {
        val mine = try {
            val o = JSONObject(file(ctx, feedUrl).readText())
            fun set(k: String) = o.getJSONArray(k).let { a -> (0 until a.length()).map { a.getString(it) }.toMutableSet() }
            Learned(set("ad"), set("notAd"))
        } catch (_: Exception) {
            Learned()
        }
        // Built-in training from the repo fills in, but this phone's own edits win.
        Training.defaultsFor(ctx, feedUrl)?.let { d ->
            mine.ad += d.ad - mine.notAd
            mine.notAd += d.notAd - mine.ad
        }
        return mine
    }

    fun save(ctx: Context, feedUrl: String, l: Learned) {
        // Keep the newest phrases if a show piles up too many.
        val o = JSONObject().put("ad", JSONArray(l.ad.toList().takeLast(1500))).put("notAd", JSONArray(l.notAd.toList().takeLast(1500)))
        file(ctx, feedUrl).writeText(o.toString())
    }

    fun forget(ctx: Context, feedUrl: String) { file(ctx, feedUrl).delete() }
}

// ---------- speech-to-text (whisper.cpp through JNI) ----------

object Whisper {
    init { System.loadLibrary("trivialcast_whisper") }

    @JvmStatic external fun nativeInit(path: String): Long
    @JvmStatic external fun nativeTranscribe(handle: Long, samples: FloatArray, threads: Int, careful: Int): ByteArray
    @JvmStatic external fun nativeFree(handle: Long)

    fun transcribe(handle: Long, samples: FloatArray, careful: Boolean = false): List<Segment> {
        val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
        val segs = mutableListOf<Segment>()
        var cur: Segment? = null
        val words = mutableListOf<Word>()
        fun flush() { cur?.let { segs += it.copy(words = words.toList()) }; words.clear() }
        for (line in String(nativeTranscribe(handle, samples, threads, if (careful) 1 else 0), Charsets.UTF_8).lines()) {
            val p = line.split('\t', limit = 4)
            if (p.size < 4) continue
            val t0 = p[1].toLongOrNull() ?: 0
            val t1 = p[2].toLongOrNull() ?: 0
            when (p[0]) {
                "S" -> { flush(); cur = Segment(t0, t1, p[3].trim()) }
                "T" -> {
                    val tok = p[3]
                    if (tok.startsWith(" ") || words.isEmpty()) words += Word(t0, t1, tok.trim())
                    else words[words.lastIndex] = words.last().let { it.copy(t1 = t1, text = it.text + tok) }
                }
            }
        }
        flush()
        return segs.map { s -> s.copy(words = s.words.filter { it.text.isNotBlank() }) }
            .filter { it.text.isNotEmpty() && !it.text.startsWith("[") }
    }
}

/** Decodes any audio file Android can play into 16 kHz mono floats, a chunk at a time. */
class AudioDecoder(path: String) : Closeable {
    private val ex = MediaExtractor().apply { setDataSource(path) }
    private val track = (0 until ex.trackCount).first {
        ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
    }
    private val fmt = ex.getTrackFormat(track)
    val durationMs = if (fmt.containsKey(MediaFormat.KEY_DURATION)) fmt.getLong(MediaFormat.KEY_DURATION) / 1000 else 0L
    private val codec = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!)
    private var channels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
    private var rate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
    private var inputDone = false
    private var outputDone = false
    private var acc = 0.0
    private var cnt = 0
    private var t = 0.0
    private var leftover = FloatArray(0)

    init {
        ex.selectTrack(track)
        codec.configure(fmt, null, null, 0)
        codec.start()
    }

    /** Seeks near ms and returns where decoding really restarts, since MP3 seeking is approximate. */
    fun seekTo(ms: Long): Long {
        if (ms <= 0) return 0
        ex.seekTo(ms * 1000, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        codec.flush()
        return (ex.sampleTime / 1000).coerceAtLeast(0)
    }

    /** Up to n samples, or null at the end of the file. */
    fun read(n: Int): FloatArray? {
        val out = FloatArray(n)
        var size = leftover.size.coerceAtMost(n)
        leftover.copyInto(out, 0, 0, size)
        leftover = leftover.copyOfRange(size, leftover.size)
        val extra = ArrayList<Float>()
        val info = MediaCodec.BufferInfo()
        while (size < n && !outputDone) {
            if (!inputDone) {
                val i = codec.dequeueInputBuffer(10_000)
                if (i >= 0) {
                    val buf = codec.getInputBuffer(i)!!
                    val sz = ex.readSampleData(buf, 0)
                    if (sz < 0) {
                        codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        codec.queueInputBuffer(i, 0, sz, ex.sampleTime, 0)
                        ex.advance()
                    }
                }
            }
            val o = codec.dequeueOutputBuffer(info, 10_000)
            if (o >= 0) {
                val buf = codec.getOutputBuffer(o)!!
                buf.position(info.offset)
                buf.limit(info.offset + info.size)
                val sb = buf.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                val step = rate / 16000.0
                val frames = sb.remaining() / channels.coerceAtLeast(1)
                for (f in 0 until frames) {
                    var s = 0f
                    for (c in 0 until channels) s += sb.get()
                    // Box-filter downsample to 16 kHz.
                    acc += s / channels / 32768f
                    cnt++
                    t += 1.0
                    if (t >= step) {
                        val v = (acc / cnt).toFloat()
                        if (size < n) out[size++] = v else extra.add(v)
                        acc = 0.0; cnt = 0; t -= step
                    }
                }
                codec.releaseOutputBuffer(o, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
            } else if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                channels = codec.outputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                rate = codec.outputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            }
        }
        if (extra.isNotEmpty()) leftover += extra.toFloatArray()
        return if (size == 0) null else out.copyOf(size)
    }

    /** Hands samples back so the next read starts with them. */
    fun unread(samples: FloatArray) { leftover = samples + leftover }

    override fun close() {
        runCatching { codec.stop() }
        codec.release()
        ex.release()
    }
}

// ---------- chunking and gap repair ----------

object Chunking {
    private const val RATE = 16_000

    private fun rms(a: FloatArray, from: Int, to: Int): Double {
        var sum = 0.0
        for (i in from until to) sum += a[i] * a[i]
        return if (to > from) kotlin.math.sqrt(sum / (to - from)) else 0.0
    }

    /** The quietest 100 ms point in the last 10 seconds of the chunk. */
    fun quietSplit(a: FloatArray): Int {
        val win = RATE / 10
        var best = a.size
        var bestRms = Double.MAX_VALUE
        var i = (a.size - RATE * 10).coerceAtLeast(0)
        while (i + win <= a.size) {
            val r = rms(a, i, i + win)
            if (r < bestRms) { bestRms = r; best = i + win / 2 }
            i += win / 2
        }
        return best.coerceIn(RATE, a.size)
    }

    /**
     * Transcribes a chunk, then looks for stretches of 5+ seconds with sound but no text
     * (the speech model sometimes skips a window) and retries just those more carefully.
     */
    fun transcribeWithRetry(handle: Long, a: FloatArray): List<Segment> {
        val first = Whisper.transcribe(handle, a)
        val lenMs = a.size * 1000L / RATE
        val edges = listOf(0L) + first.flatMap { listOf(it.t0, it.t1) } + listOf(lenMs)
        val added = mutableListOf<Segment>()
        for (k in edges.indices step 2) {
            val g0 = edges[k]
            val g1 = edges.getOrNull(k + 1) ?: break
            if (g1 - g0 < 5_000) continue
            val from = ((g0 - 500).coerceAtLeast(0) * RATE / 1000).toInt()
            val to = ((g1 + 500).coerceAtMost(lenMs) * RATE / 1000).toInt().coerceAtMost(a.size)
            if (to - from < RATE || rms(a, from, to) < 0.01) continue // silence, not missed talk
            val offset = from * 1000L / RATE
            Whisper.transcribe(handle, a.copyOfRange(from, to), careful = true)
                .map { it.shifted(offset) }
                .filter { s -> first.none { it.t0 < s.t1 && it.t1 > s.t0 } }
                .let { added += it }
        }
        return (first + added).sortedBy { it.t0 }
    }
}

// ---------- finding ads in a transcript ----------

object AdDetector {
    /** Bump when the rules change, so saved transcripts get rechecked. */
    const val VERSION = 3

    // Lines that are a sponsor message on their own, with nothing else around them needed.
    private val certain = listOf(
        "this message comes from", "this episode's sponsor", "this episode is sponsored", "this podcast is sponsored",
        "brought to you by", "sponsored by", "which offers the following message", "stay tuned for the following announcements",
        "the following announcements and messages", "support for this podcast comes from", "support for this show comes from",
        "support for npr", "and the following message", "talk about our sponsor", "our sponsor this week",
    )
    private val strong = certain + listOf(
        "brought to you by", "sponsored by", "our sponsor", "this episode is sponsored", "this podcast is sponsored",
        "support for this podcast", "support for this show", "support for the show", "support for today's",
        "support comes from", "today's sponsor", "is supported by", "thanks to our sponsor", "word from our sponsor",
        "message from our sponsor", "this message comes from", "presented by", "in partnership with", "paid for by",
        "the following is a paid", "this is a paid", "advertisement", "funding for this", "made possible by",
    )
    private val weak = listOf(
        "promo code", "use code", "offer code", "discount code", "code at checkout", "percent off", "% off",
        "dollars off", "save up to", "free trial", "try it free", "start your free", ".com", "dot com", "slash podcast",
        "go to ", "visit ", "head to ", "head over to", "learn more at", "find out more", "sign up", "terms apply",
        "terms and conditions", "conditions apply", "restrictions apply", "see site for details", "member fdic",
        "not available in all states", "download the app", "app store", "google play", "first month", "first order",
        "free shipping", "limited time", "special offer", "exclusive offer", "money back", "risk free", "today only",
        "at checkout", "new customers", "order now", "shop now", "sign up today", "get started today", "cash back",
        "1-800", "eight hundred", "coverage may vary", "coverage varies", "coverage vary", "vary by state",
        "cannot be combined", "check with your plan", "book your", "get a quote", "a quote from", "insurance plan",
        "not valid in", "eligibility", "learn more at", "available now", "available wherever", "subscription", "listeners get", "our listeners",
        "special deal", "for a limited", "act now", "call now", "get yours", "unlock", "upgrade your", "per month",
    )
    // Host lines that lead into or out of a break: the ad starts after / ends before them.
    private val breakIn = listOf(
        "right back", "after the break", "after this break", "quick break", "short break", "stick around",
        "after these messages", "take a break", "a quick word from", "pay the bills",
    )
    private val resume = listOf(
        "and we're back", "we're back", "now back to", "back to the show", "let's get back", "back to our",
        "back to the episode", "welcome back", "back to our conversation", "back to the interview",
    )

    // The show talking about itself: credits, intros, how to reach or support it. Never ad language.
    private val showTalk = listOf(
        "produced by", "fact checked", "fact-checked", "edited by", "engineering by", "engineered by", "thanks for listening",
        "today on the show", "on the show today", "send an email to", "send us an email", "get in touch", "email us at",
        "patreon", "support the show", "this is planet money", "the indicator from planet money", "you're listening to",
        "send your questions", "visit us at",
    )

    private fun score(s: Segment, learned: Learned?): Int {
        val t = s.text.lowercase()
        if (showTalk.any { it in t } && certain.none { it in t }) return 0
        val base = (if (strong.any { it in t }) 3 else 0) + weak.count { it in t }
        if (learned == null || (learned.ad.isEmpty() && learned.notAd.isEmpty())) return base
        val sh = LearnStore.shingles(s.text)
        val adHits = sh.count { it in learned.ad }
        val notHits = sh.count { it in learned.notAd }
        return when {
            adHits >= 2 -> maxOf(base, 3) + 1 // a sponsor this show has run before
            notHits >= 2 && adHits == 0 -> 0 // the user said this kind of talk is the show
            else -> base + adHits
        }
    }

    private data class Cut(val a: Int, val b: Int, val why: String, val certain: Boolean)

    fun detect(segs: List<Segment>, learned: Learned? = null): List<AdRange> {
        val sc = segs.map { score(it, learned) }
        fun lower(i: Int) = segs[i].text.lowercase()
        // Clusters of ad-ish lines within 45 seconds of each other, as [first, last] line indexes.
        val found = mutableListOf<Cut>()
        var i = 0
        while (i < segs.size) {
            if (sc[i] == 0) { i++; continue }
            var last = i
            var total = sc[i]
            var hits = 1
            var strongHit = sc[i] >= 3
            var certainHit = certain.any { it in lower(i) }
            var j = i + 1
            while (j < segs.size && segs[j].t0 - segs[last].t1 <= 45_000) {
                if (sc[j] > 0) {
                    last = j; total += sc[j]; hits++
                    if (sc[j] >= 3) strongHit = true
                    if (certain.any { it in lower(j) }) certainHit = true
                }
                j++
            }
            if (certainHit || strongHit && total >= 4 || total >= 4 && hits >= 2) {
                var a = i
                var b = last
                // Start right after a "we'll be right back" line just before the cluster.
                for (k in i - 1 downTo 0) {
                    if (segs[i].t0 - segs[k].t1 > 25_000) break
                    if (breakIn.any { it in lower(k) }) { a = k + 1; break }
                }
                // End right before a "we're back" line shortly after it.
                for (k in last + 1 until segs.size) {
                    if (segs[k].t0 - segs[last].t1 > 25_000) break
                    if (resume.any { it in lower(k) }) { b = k - 1; break }
                }
                val learnedHit = learned != null && (a..b).any { k -> LearnStore.shingles(segs[k].text).count { it in learned.ad } >= 2 }
                found += Cut(a, maxOf(a, b), if (learnedHit) "Learned from your edits" else if (certainHit) "Sponsor message" else if (strongHit) "Sponsor read" else "Ad language", certainHit)
            }
            i = last + 1
        }
        // Back-to-back ads become one cut. Cuts line up with whole transcript lines, so what's
        // highlighted is exactly what gets skipped.
        val merged = mutableListOf<Cut>()
        for (f in found) {
            val p = merged.lastOrNull()
            if (p != null && segs[f.a].t0 - segs[p.b].t1 <= 10_000) merged[merged.lastIndex] = p.copy(b = f.b, certain = p.certain || f.certain)
            else merged += f
        }
        // Short cuts are only kept when a line plainly says it's a sponsor message (NPR's "stay tuned for the
        // following announcements" is a 2-3 second line of its own).
        return merged.filter { segs[it.b].t1 - segs[it.a].t0 in (if (it.certain) 1_500L else 8_000L)..300_000L }
            .map { AdRange(segs[it.a].t0, segs[it.b].t1, it.why) }
    }
}

private fun fmtMs(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, (s % 3600) / 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
}

/** Hand edits to a list of ad cuts. Pure, so it's covered by unit tests. */
object AdEdits {
    /** Marks start..end as an ad (merging with neighbours) or as show (trimming or splitting cuts). */
    fun apply(ads: List<AdRange>, start: Long, end: Long, isAd: Boolean): List<AdRange> {
        val out = mutableListOf<AdRange>()
        for (a in ads) {
            if (a.end <= start || a.start >= end) { out += a; continue }
            if (a.start < start) out += a.copy(end = start, reason = "Edited by you")
            if (a.end > end) out += a.copy(start = end, reason = "Edited by you")
        }
        if (isAd) out += AdRange(start, end, "Marked by you")
        val merged = mutableListOf<AdRange>()
        for (a in out.sortedBy { it.start }) {
            val last = merged.lastOrNull()
            if (last != null && a.start <= last.end + 500) {
                merged[merged.lastIndex] = last.copy(end = maxOf(last.end, a.end), reason = "Edited by you")
            } else merged += a
        }
        return merged.filter { it.end - it.start >= 1_000 }
    }
}

// ---------- saved transcripts ----------

object AdStore {
    private fun file(ctx: Context, guid: String) =
        File(File(ctx.filesDir, "transcripts").apply { mkdirs() }, Integer.toHexString(guid.hashCode()) + "_" + guid.length + ".json")

    fun load(ctx: Context, guid: String): Transcript? = try {
        val f = file(ctx, guid)
        if (!f.exists()) null else {
            val o = JSONObject(f.readText())
            val s = o.getJSONArray("segments")
            val a = o.getJSONArray("ads")
            Transcript(
                (0 until s.length()).map {
                    s.getJSONArray(it).let { r ->
                        val w = r.optJSONArray(3)
                        Segment(r.getLong(0), r.getLong(1), r.getString(2),
                            if (w == null) emptyList() else (0 until w.length()).map { k ->
                                w.getJSONArray(k).let { x -> Word(x.getLong(0), x.getLong(1), x.getString(2)) }
                            })
                    }
                },
                o.optLong("doneMs"), o.optBoolean("complete"),
                (0 until a.length()).map { a.getJSONArray(it).let { r -> AdRange(r.getLong(0), r.getLong(1), r.getString(2)) } },
                o.optBoolean("edited"),
            )
        }
    } catch (_: Exception) {
        null
    }

    fun save(ctx: Context, guid: String, t: Transcript) {
        val o = JSONObject()
            .put("segments", JSONArray().apply {
                t.segments.forEach { s ->
                    val row = JSONArray().put(s.t0).put(s.t1).put(s.text)
                    if (s.words.isNotEmpty()) row.put(JSONArray().apply { s.words.forEach { put(JSONArray().put(it.t0).put(it.t1).put(it.text)) } })
                    put(row)
                }
            })
            .put("ads", JSONArray().apply { t.ads.forEach { put(JSONArray().put(it.start).put(it.end).put(it.reason)) } })
            .put("doneMs", t.doneMs).put("complete", t.complete).put("edited", t.edited)
        val f = file(ctx, guid)
        val tmp = File(f.path + ".tmp")
        tmp.writeText(o.toString())
        tmp.renameTo(f)
    }

    fun delete(ctx: Context, guid: String) { file(ctx, guid).delete() }
}

// ---------- model download and scheduling ----------

object AdScan {
    const val MODEL_NAME = "ggml-base.en-q5_1.bin"
    private const val MODEL_URL = "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/$MODEL_NAME"

    fun modelFile(ctx: Context) = File(ctx.getExternalFilesDir("models"), MODEL_NAME)

    /** Starts the one-time speech model download if needed. */
    fun ensureModel(ctx: Context, lib: Library) {
        if (lib.modelReady || lib.modelDownloadId >= 0) return
        modelFile(ctx).delete()
        val dm = ctx.getSystemService(DownloadManager::class.java)
        lib.modelDownloadId = dm.enqueue(
            DownloadManager.Request(Uri.parse(MODEL_URL))
                .setTitle("TrivialCast ad finder (speech model)")
                .setDestinationInExternalFilesDir(ctx, "models", MODEL_NAME)
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE)
        )
    }

    /** Status text for Settings while the model downloads; also marks it ready when done. */
    fun pollModel(ctx: Context, lib: Library): String {
        if (lib.modelReady) return "Ad finder ready"
        val id = lib.modelDownloadId
        if (id < 0) return if (lib.adDetect) "Speech model not downloaded" else ""
        val dm = ctx.getSystemService(DownloadManager::class.java)
        dm.query(DownloadManager.Query().setFilterById(id)).use { c ->
            if (!c.moveToFirst()) { lib.modelDownloadId = -1; return "Model download was cancelled" }
            val status = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
            val done = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
            val total = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
            return when (status) {
                DownloadManager.STATUS_SUCCESSFUL -> {
                    lib.modelReady = true
                    lib.modelDownloadId = -1
                    schedule(ctx, lib)
                    if (lib.nowRequested.isNotEmpty()) schedule(ctx, lib, now = true)
                    "Ad finder ready"
                }
                DownloadManager.STATUS_FAILED -> {
                    val reason = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON))
                    dm.remove(id); lib.modelDownloadId = -1
                    "Speech model download failed (code $reason). Tap Find ads now to retry"
                }
                DownloadManager.STATUS_PAUSED -> "Speech model download paused, waiting for a connection"
                DownloadManager.STATUS_PENDING -> "Speech model download starting"
                else -> "Downloading speech model" + (if (total > 0) " ${done * 100 / total}%" else "") +
                    " · ${done / 1_048_576} of ${if (total > 0) total / 1_048_576 else 57} MB"
            }
        }
    }

    /** Android only lets a closed app run full-speed background work if battery use is "Unrestricted". */
    fun unrestricted(ctx: Context): Boolean =
        ctx.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(ctx.packageName)

    /** Shows Android's own "Let app always run in background?" prompt. */
    fun askUnrestricted(ctx: Context) {
        if (unrestricted(ctx)) return
        val ask = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${ctx.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { ctx.startActivity(ask) }.onFailure {
            runCatching {
                ctx.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        }
    }

    /** "Find ads now": downloads the model first if needed, then runs without waiting for the charger. */
    fun runNow(ctx: Context, lib: Library, guid: String) {
        val e = lib.episodes[guid] ?: return
        if (e.localPath.isEmpty()) return
        lib.adStep.remove(guid)
        if (guid !in lib.nowRequested) lib.nowRequested.add(guid)
        lib.update(guid) { it.copy(adStatus = "queued") }
        if (!lib.modelReady || !modelFile(ctx).exists()) {
            lib.modelReady = false
            ensureModel(ctx, lib)
            lib.modelStatus = pollModel(ctx, lib)
            return
        }
        schedule(ctx, lib, now = true)
    }

    /** Marks an episode for ad finding and makes sure the worker will run. */
    fun queue(ctx: Context, lib: Library, guid: String) {
        val e = lib.episodes[guid] ?: return
        if (e.localPath.isEmpty() || e.adStatus == "done") return
        lib.update(guid) { it.copy(adStatus = "queued") }
        schedule(ctx, lib)
    }

    /** Queues every downloaded episode not yet checked. */
    fun queueAll(ctx: Context, lib: Library) {
        lib.episodes.values.filter { it.localPath.isNotEmpty() && it.adStatus.isEmpty() }
            .forEach { e -> lib.update(e.guid, persist = false) { it.copy(adStatus = "queued") } }
        lib.save()
        schedule(ctx, lib)
    }

    fun schedule(ctx: Context, lib: Library, now: Boolean = false) {
        if (!lib.adDetect || !lib.modelReady) return
        if (now) WorkManager.getInstance(ctx).cancelUniqueWork("adscan-now")
        val req = OneTimeWorkRequestBuilder<AdScanWorker>()
            .setConstraints(Constraints.Builder().setRequiresCharging(lib.chargingOnly && !now).build())
            .build()
        WorkManager.getInstance(ctx).enqueueUniqueWork(
            if (now) "adscan-now" else "adscan",
            if (now) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.APPEND_OR_REPLACE, req,
        )
    }

    /** Transcribes one episode, resuming where an earlier run stopped, then finds its ads. */
    suspend fun scan(ctx: Context, lib: Library, e: Episode, handle: Long, stopped: () -> Boolean) {
        val prev = withContext(Dispatchers.IO) { AdStore.load(ctx, e.guid) }
        val segs = prev?.segments?.toMutableList() ?: mutableListOf()
        var doneMs = prev?.doneMs ?: 0L
        suspend fun step(text: String, frac: Float? = null) = withContext(Dispatchers.Main) {
            lib.adStep[e.guid] = text
            if (frac != null) lib.adProgress[e.guid] = frac
        }
        step("Step 2 of 3: Opening audio")
        withContext(Dispatchers.Default) {
            AudioDecoder(e.localPath).use { dec ->
                if (doneMs > 0) {
                    // Drop any lines past the real restart point so nothing is doubled.
                    doneMs = dec.seekTo(doneMs)
                    segs.removeAll { it.t1 > doneMs }
                }
                val total = dec.durationMs.takeIf { it > 0 } ?: (e.durationSec * 1000)
                fun pct() = if (total > 0) (doneMs * 100 / total).coerceIn(0, 99) else 0
                while (!stopped()) {
                    step("Step 2 of 3: Transcribing ${fmtMs(doneMs)} of ${fmtMs(total)} · ${pct()}%")
                    var samples = dec.read(16_000 * 120) ?: break // about two minutes at a time
                    if (samples.size == 16_000 * 120) {
                        // End the chunk at a quiet moment so no words are cut in half.
                        val cut = Chunking.quietSplit(samples)
                        dec.unread(samples.copyOfRange(cut, samples.size))
                        samples = samples.copyOf(cut)
                    }
                    val start = doneMs
                    if (samples.size >= 16_000) {
                        for (s in Chunking.transcribeWithRetry(handle, samples)) segs += s.shifted(start)
                    }
                    doneMs += samples.size * 1000L / 16_000
                    AdStore.save(ctx, e.guid, Transcript(segs, doneMs, false, emptyList()))
                    step("Step 2 of 3: Transcribing ${fmtMs(doneMs)} of ${fmtMs(total)} · ${pct()}%", pct() / 100f)
                }
            }
        }
        if (stopped()) return
        step("Step 3 of 3: Finding ads in the transcript")
        val ads = AdDetector.detect(segs, withContext(Dispatchers.IO) { LearnStore.load(ctx, e.feedUrl) })
        withContext(Dispatchers.IO) { AdStore.save(ctx, e.guid, Transcript(segs, doneMs, true, ads)) }
        withContext(Dispatchers.Main) {
            lib.adProgress.remove(e.guid)
            lib.adStep.remove(e.guid)
            lib.nowRequested.remove(e.guid)
            lib.forgetAds(e.guid)
            lib.update(e.guid) { it.copy(adStatus = "done", adCount = ads.size, adCutMs = ads.sumOf { a -> a.end - a.start }) }
        }
    }
}

class AdScanWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        if (!running.compareAndSet(false, true)) return Result.success()
        try {
            val ctx = applicationContext
            val lib = withContext(Dispatchers.Main) { Library.get(ctx) }
            suspend fun failAll(msg: String) = withContext(Dispatchers.Main) {
                lib.episodes.values.filter { it.adStatus in setOf("queued", "scanning") }.forEach { e ->
                    lib.adStep[e.guid] = msg
                    lib.nowRequested.remove(e.guid)
                    lib.update(e.guid) { it.copy(adStatus = "failed") }
                }
            }
            if (!lib.modelReady || !AdScan.modelFile(ctx).exists()) {
                withContext(Dispatchers.Main) { lib.modelReady = false; AdScan.ensureModel(ctx, lib) }
                return Result.success()
            }
            // Without the foreground notification Android throttles the job and stops it after ~10 minutes.
            val fg = runCatching { setForeground(foregroundInfo()) }.isSuccess
            withContext(Dispatchers.Main) { lib.adThrottled = !fg }
            withContext(Dispatchers.Main) {
                lib.episodes.values.filter { it.adStatus in setOf("queued", "scanning") && it.guid in lib.nowRequested }
                    .forEach { lib.adStep[it.guid] = "Step 1 of 3: Loading speech model" }
            }
            val handle = try {
                withContext(Dispatchers.Default) { Whisper.nativeInit(AdScan.modelFile(ctx).path) }
            } catch (t: Throwable) {
                failAll("Couldn't start the speech engine: ${t.message ?: t.javaClass.simpleName}")
                return Result.success()
            }
            if (handle == 0L) {
                withContext(Dispatchers.Main) { lib.modelReady = false; lib.modelDownloadId = -1 }
                failAll("The speech model file is damaged. Tap Find ads now to download it again")
                return Result.success()
            }
            try {
                while (!isStopped) {
                    val e = withContext(Dispatchers.Main) {
                        lib.episodes.values
                            .filter { it.adStatus in setOf("queued", "scanning") && it.localPath.isNotEmpty() }
                            .maxByOrNull { it.published }
                    } ?: break
                    withContext(Dispatchers.Main) {
                        lib.adStep[e.guid] = "Step 1 of 3: Loading speech model"
                        lib.update(e.guid) { it.copy(adStatus = "scanning") }
                    }
                    try {
                        AdScan.scan(ctx, lib, e, handle) { isStopped }
                    } catch (t: Throwable) {
                        withContext(Dispatchers.Main) {
                            lib.adProgress.remove(e.guid)
                            lib.nowRequested.remove(e.guid)
                            lib.adStep[e.guid] = t.message ?: t.javaClass.simpleName
                            lib.update(e.guid) { it.copy(adStatus = "failed") }
                        }
                    }
                }
            } finally {
                Whisper.nativeFree(handle)
            }
            return Result.success()
        } finally {
            running.set(false)
        }
    }

    private fun foregroundInfo(): ForegroundInfo {
        val nm = applicationContext.getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(NotificationChannel("adscan", "Finding ads", NotificationManager.IMPORTANCE_LOW))
        }
        val n = NotificationCompat.Builder(applicationContext, "adscan")
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Finding ads in downloaded episodes")
            .setOngoing(true)
            .build()
        return if (Build.VERSION.SDK_INT >= 29) ForegroundInfo(7, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else ForegroundInfo(7, n)
    }

    companion object {
        private val running = AtomicBoolean(false)
    }
}

/** Notices a finished download right away, even with the app closed, so ad finding can start. */
class DownloadDoneReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action != DownloadManager.ACTION_DOWNLOAD_COMPLETE) return
        val lib = Library.get(ctx.applicationContext)
        lib.pollDownloads()
        if (lib.adDetect) AdScan.schedule(ctx.applicationContext, lib)
    }
}
