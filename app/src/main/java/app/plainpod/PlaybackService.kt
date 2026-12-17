package app.plainpod

import android.content.Intent
import android.os.Handler
import android.os.Looper
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService

/** Keeps audio playing in the background, with lock-screen and headset controls,
 *  and remembers where you stopped in each episode. */
class PlaybackService : MediaSessionService() {
    private var session: MediaSession? = null
    private val handler = Handler(Looper.getMainLooper())
    private var ticks = 0

    private val saver = object : Runnable {
        override fun run() {
            skipOutro()
            savePosition(persist = ++ticks % 30 == 0)
            handler.postDelayed(this, 1_000)
        }
    }

    override fun onCreate() {
        super.onCreate()
        val player = ExoPlayer.Builder(this)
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
        player.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                handler.removeCallbacks(saver)
                if (isPlaying) handler.postDelayed(saver, 1_000) else savePosition(persist = true)
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED) {
                    val id = player.currentMediaItem?.mediaId ?: return
                    Library.get(this@PlaybackService).update(id) { it.copy(played = true, positionMs = 0) }
                }
            }
        })
        session = MediaSession.Builder(this, player).build()
    }

    /** Ends the episode early when the show is set to skip its outro. */
    private fun skipOutro() {
        val p = session?.player ?: return
        val lib = Library.get(this)
        val e = lib.episodes[p.currentMediaItem?.mediaId ?: return] ?: return
        val outro = (lib.podcast(e.feedUrl)?.skipOutroSec ?: 0) * 1000L
        val dur = p.duration
        if (outro <= 0 || dur <= 0 || p.currentPosition < dur - outro) return
        p.pause()
        lib.update(e.guid) { it.copy(played = true, positionMs = 0) }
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
