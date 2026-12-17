package app.plainpod

import android.app.DownloadManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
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

data class Segment(val t0: Long, val t1: Long, val text: String)
data class AdRange(val start: Long, val end: Long, val reason: String)
data class Transcript(val segments: List<Segment>, val doneMs: Long, val complete: Boolean, val ads: List<AdRange>)

// ---------- speech-to-text (whisper.cpp through JNI) ----------

object Whisper {
    init { System.loadLibrary("trivialcast_whisper") }

    @JvmStatic external fun nativeInit(path: String): Long
    @JvmStatic external fun nativeTranscribe(handle: Long, samples: FloatArray, threads: Int): ByteArray
    @JvmStatic external fun nativeFree(handle: Long)

    fun transcribe(handle: Long, samples: FloatArray): List<Segment> {
        val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
        return String(nativeTranscribe(handle, samples, threads), Charsets.UTF_8).lines().mapNotNull { line ->
            val p = line.split('\t', limit = 3)
            if (p.size < 3) null else Segment(p[0].toLongOrNull() ?: 0, p[1].toLongOrNull() ?: 0, p[2].trim())
        }.filter { it.text.isNotEmpty() && !it.text.startsWith("[") }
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

    fun seekTo(ms: Long) {
        if (ms <= 0) return
        ex.seekTo(ms * 1000, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
        codec.flush()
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

    override fun close() {
        runCatching { codec.stop() }
        codec.release()
        ex.release()
    }
}

// ---------- finding ads in a transcript ----------

object AdDetector {
    private val strong = listOf(
        "brought to you by", "sponsored by", "our sponsor", "this episode is sponsored", "support for this podcast",
        "support for this show", "support for the show", "support for today's show", "today's sponsor",
        "is supported by", "thanks to our sponsor", "word from our sponsor", "message from our sponsor",
    )
    private val weak = listOf(
        "promo code", "use code", "offer code", "discount code", "percent off", "% off", "free trial", ".com/",
        "dot com slash", "slash podcast", "go to ", "visit ", "head to ", "sign up", "terms apply", "download the app",
        "first month", "free shipping", "limited time", "special offer", "money back", "subscription", "your first order",
        "exclusive offer", "risk free", "today only", "check out ", "at checkout",
    )
    private val resume = listOf("and we're back", "now back to", "back to the show", "let's get back", "back to our")

    fun detect(segs: List<Segment>): List<AdRange> {
        val score = segs.map { s ->
            val t = s.text.lowercase()
            (if (strong.any { it in t }) 3 else 0) + weak.count { it in t }
        }
        val ads = mutableListOf<AdRange>()
        var i = 0
        while (i < segs.size) {
            if (score[i] == 0) { i++; continue }
            // Grow a cluster of hits that sit within 40 seconds of each other.
            var last = i
            var total = score[i]
            var hasStrong = score[i] >= 3
            var j = i + 1
            while (j < segs.size && segs[j].t0 - segs[last].t1 <= 40_000) {
                if (score[j] > 0) { last = j; total += score[j]; if (score[j] >= 3) hasStrong = true }
                j++
            }
            val start = (segs[i].t0 - 1_000).coerceAtLeast(0)
            var end = segs[last].t1 + 1_000
            segs.subList(last + 1, segs.size).firstOrNull { s ->
                s.t0 - segs[last].t1 <= 20_000 && resume.any { it in s.text.lowercase() }
            }?.let { end = it.t0 }
            val len = end - start
            if ((hasStrong && total >= 4 || total >= 5) && len in 10_000..240_000) {
                ads += AdRange(start, end, if (hasStrong) "Sponsor read" else "Ad language")
            }
            i = last + 1
        }
        return ads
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
                (0 until s.length()).map { s.getJSONArray(it).let { r -> Segment(r.getLong(0), r.getLong(1), r.getString(2)) } },
                o.optLong("doneMs"), o.optBoolean("complete"),
                (0 until a.length()).map { a.getJSONArray(it).let { r -> AdRange(r.getLong(0), r.getLong(1), r.getString(2)) } },
            )
        }
    } catch (_: Exception) {
        null
    }

    fun save(ctx: Context, guid: String, t: Transcript) {
        val o = JSONObject()
            .put("segments", JSONArray().apply { t.segments.forEach { put(JSONArray().put(it.t0).put(it.t1).put(it.text)) } })
            .put("ads", JSONArray().apply { t.ads.forEach { put(JSONArray().put(it.start).put(it.end).put(it.reason)) } })
            .put("doneMs", t.doneMs).put("complete", t.complete)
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
                    "Ad finder ready"
                }
                DownloadManager.STATUS_FAILED -> { dm.remove(id); lib.modelDownloadId = -1; "Model download failed, toggle to retry" }
                else -> "Downloading speech model" + if (total > 0) " ${done * 100 / total}%" else ""
            }
        }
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
        val req = OneTimeWorkRequestBuilder<AdScanWorker>()
            .setConstraints(Constraints.Builder().setRequiresCharging(lib.chargingOnly && !now).build())
            .build()
        WorkManager.getInstance(ctx).enqueueUniqueWork(
            if (now) "adscan-now" else "adscan",
            if (now) ExistingWorkPolicy.KEEP else ExistingWorkPolicy.APPEND_OR_REPLACE, req,
        )
    }

    /** Transcribes one episode, resuming where an earlier run stopped, then finds its ads. */
    suspend fun scan(ctx: Context, lib: Library, e: Episode, handle: Long, stopped: () -> Boolean) {
        val prev = withContext(Dispatchers.IO) { AdStore.load(ctx, e.guid) }
        val segs = prev?.segments?.toMutableList() ?: mutableListOf()
        var doneMs = prev?.doneMs ?: 0L
        withContext(Dispatchers.Default) {
            AudioDecoder(e.localPath).use { dec ->
                dec.seekTo(doneMs)
                val total = dec.durationMs.takeIf { it > 0 } ?: (e.durationSec * 1000)
                while (!stopped()) {
                    val samples = dec.read(16_000 * 300) ?: break // five minutes at a time
                    val start = doneMs
                    if (samples.size >= 16_000) {
                        for (s in Whisper.transcribe(handle, samples)) segs += s.copy(t0 = s.t0 + start, t1 = s.t1 + start)
                    }
                    doneMs += samples.size * 1000L / 16_000
                    AdStore.save(ctx, e.guid, Transcript(segs, doneMs, false, emptyList()))
                    val frac = if (total > 0) (doneMs.toFloat() / total).coerceIn(0f, 0.99f) else 0f
                    withContext(Dispatchers.Main) { lib.adProgress[e.guid] = frac }
                }
            }
        }
        if (stopped()) return
        val ads = AdDetector.detect(segs)
        withContext(Dispatchers.IO) { AdStore.save(ctx, e.guid, Transcript(segs, doneMs, true, ads)) }
        withContext(Dispatchers.Main) {
            lib.adProgress.remove(e.guid)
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
            if (!lib.modelReady || !AdScan.modelFile(ctx).exists()) return Result.success()
            runCatching { setForeground(foregroundInfo()) }
            val handle = withContext(Dispatchers.Default) { Whisper.nativeInit(AdScan.modelFile(ctx).path) }
            if (handle == 0L) return Result.failure()
            try {
                while (!isStopped) {
                    val e = withContext(Dispatchers.Main) {
                        lib.episodes.values
                            .filter { it.adStatus in setOf("queued", "scanning") && it.localPath.isNotEmpty() }
                            .maxByOrNull { it.published }
                    } ?: break
                    withContext(Dispatchers.Main) { lib.update(e.guid) { it.copy(adStatus = "scanning") } }
                    try {
                        AdScan.scan(ctx, lib, e, handle) { isStopped }
                    } catch (ex: Exception) {
                        withContext(Dispatchers.Main) {
                            lib.adProgress.remove(e.guid)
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
