package app.plainpod

import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.mp3.Mp3Extractor
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import java.io.File

/** Starts an episode where you left off (after the show's intro skip). It stays in the queue (added at the top
 *  if it wasn't there) until it finishes. */
fun startEpisode(player: Player, lib: Library, e: Episode, at: Long? = null) {
    val p = lib.podcast(e.feedUrl)
    val uri = if (e.localPath.isNotEmpty() && File(e.localPath).exists()) Uri.fromFile(File(e.localPath)) else Uri.parse(e.audioUrl)
    val item = MediaItem.Builder()
        .setMediaId(e.guid)
        .setUri(uri)
        .setMediaMetadata(
            MediaMetadata.Builder()
                .setTitle(e.title)
                .setArtist(p?.title)
                .setArtworkUri(p?.imageUrl?.takeIf { it.isNotEmpty() }?.let(Uri::parse))
                .build()
        ).build()
    val intro = (p?.skipIntroSec ?: 0) * 1000L
    val start = at ?: maxOf(if (e.played) 0L else e.positionMs, intro)
    if (e.played) lib.update(e.guid) { it.copy(played = false) }
    lib.enqueue(e.guid, top = true)
    lib.measureLength(e.guid)
    player.setMediaItem(item, start)
    player.setPlaybackSpeed(lib.speedFor(e.feedUrl)) // after the item, so the change is saved to the right show
    player.prepare()
    player.play()
}

/** Plays the first queued episode other than the current one, if any. */
fun playNext(player: Player, lib: Library): Boolean {
    val current = player.currentMediaItem?.mediaId
    lib.queue.filter { it !in lib.episodes }.forEach { lib.dequeue(it) }
    val e = lib.queue.firstOrNull { it != current }?.let { lib.episodes[it] } ?: return false
    startEpisode(player, lib, e)
    return true
}

/** Keeps audio playing in the background, with lock-screen and headset controls,
 *  and remembers where you stopped in each episode. */
class PlaybackService : MediaSessionService() {
    private var session: MediaSession? = null
    private val handler = Handler(Looper.getMainLooper())
    private var ticks = 0

    private val saver = object : Runnable {
        override fun run() {
            skipAds()
            skipOutro()
            // Position goes into the library every 5 s (not every tick, which would redraw lists) and to disk every 30 s.
            if (++ticks % 10 == 0) savePosition(persist = ticks % 60 == 0)
            handler.postDelayed(this, 500)
        }
    }

    override fun onCreate() {
        super.onCreate()
        // Index seeking makes MP3 seeks land exactly where asked, so ad skips match the transcript.
        val extractors = DefaultExtractorsFactory().setMp3ExtractorFlags(Mp3Extractor.FLAG_ENABLE_INDEX_SEEKING)
        val player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(DefaultMediaSourceFactory(this, extractors))
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_SPEECH)
                    .build(),
                true,
            )
            .setHandleAudioBecomingNoisy(true)
            .setSeekBackIncrementMs(10_000)
            .setSeekForwardIncrementMs(30_000)
            .build()
        // Playback speed is remembered across restarts of the player.
        player.setPlaybackSpeed(Library.get(this).speed)
        player.addListener(object : Player.Listener {
            override fun onPlaybackParametersChanged(playbackParameters: androidx.media3.common.PlaybackParameters) {
                val lib = Library.get(this@PlaybackService)
                val feed = player.currentMediaItem?.mediaId?.let { lib.episodes[it]?.feedUrl }
                lib.rememberSpeed(feed, playbackParameters.speed)
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                handler.removeCallbacks(saver)
                if (isPlaying) handler.postDelayed(saver, 500) else savePosition(persist = true)
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED) {
                    val id = player.currentMediaItem?.mediaId ?: return
                    val lib = Library.get(this@PlaybackService)
                    lib.markFinished(id)
                    playNext(player, lib)
                }
            }
        })
        session = MediaSession.Builder(this, QueuePlayer(player)).build()
    }

    /** Makes Next and Previous work from headphones, car stereos, the lock screen and the notification:
     *  Next plays the top of the queue (or jumps 30 s when the queue is empty), Previous jumps back 10 s. */
    private inner class QueuePlayer(p: ExoPlayer) : ForwardingPlayer(p) {
        private val extra = listOf(
            Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
        )

        override fun getAvailableCommands(): Player.Commands =
            super.getAvailableCommands().buildUpon().addAll(*extra.toIntArray()).build()

        override fun isCommandAvailable(command: Int): Boolean =
            command in extra || super.isCommandAvailable(command)

        override fun seekToNext() = playQueued()
        override fun seekToNextMediaItem() = playQueued()
        override fun seekToPrevious() = seekBack()
        override fun seekToPreviousMediaItem() = seekBack()

        private fun playQueued() {
            savePosition(persist = true)
            if (!playNext(this, Library.get(this@PlaybackService))) seekForward()
        }
    }

    /** Jumps over detected ads; the app shows an Undo for the last jump. */
    private fun skipAds() {
        val p = session?.player ?: return
        val guid = p.currentMediaItem?.mediaId ?: return
        val lib = Library.get(this)
        val pos = p.currentPosition
        val ad = lib.adsFor(guid).firstOrNull { pos >= it.start - 250 && pos < it.end - 1_500 } ?: return
        p.seekTo(ad.end)
        lib.lastSkip = Skip(guid, ad, System.currentTimeMillis())
    }

    /** Ends the episode early when the show is set to skip its outro. */
    private fun skipOutro() {
        val p = session?.player ?: return
        val lib = Library.get(this)
        val e = lib.episodes[p.currentMediaItem?.mediaId ?: return] ?: return
        val outro = (lib.podcast(e.feedUrl)?.skipOutroSec ?: 0) * 1000L
        val dur = p.duration
        if (outro <= 0 || dur <= 0 || p.currentPosition < dur - outro) return
        lib.markFinished(e.guid)
        if (!playNext(p, lib)) p.pause()
    }

    private fun savePosition(persist: Boolean) {
        val p = session?.player ?: return
        val id = p.currentMediaItem?.mediaId ?: return
        if (p.playbackState == Player.STATE_ENDED) return
        if (Library.get(this).episodes[id]?.played == true && !p.isPlaying) return
        val pos = p.currentPosition
        Library.get(this).update(id, persist) { it.copy(positionMs = pos) }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    override fun onTaskRemoved(rootIntent: Intent?) {
        val p = session?.player
        if (p == null || !p.playWhenReady || p.mediaItemCount == 0) stopSelf()
    }

    override fun onDestroy() {
        handler.removeCallbacks(saver)
        savePosition(persist = true)
        session?.run { player.release(); release() }
        session = null
        super.onDestroy()
    }
}
