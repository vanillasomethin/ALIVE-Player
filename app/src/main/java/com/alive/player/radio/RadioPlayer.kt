package com.alive.player.radio

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.alive.player.download.AssetDownloader
import com.alive.player.playback.PlaybackEngine
import com.alive.player.schedule.PlanItem
import com.alive.player.settings.DevicePrefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File
import java.time.LocalTime

/**
 * In-store radio (studio Store.radioEnabled, the plan's top-level `radio`): audio under the
 * loop, between the shop's own daily windows. The plan is read from [DevicePrefs] at every item
 * boundary, like the offer rail, so a volume or window change needs no new plan download.
 *
 * Rules (see [RadioPolicy]): silent unless the plan carries a radio; only inside its windows
 * (India time); never while an item is being heard (the Sound Ad keeps the speaker to itself);
 * volume capped. Tracks are downloaded through [AssetDownloader] (checksum-verified, atomic
 * rename) and played from disk on one small audio-only player that loops the list.
 *
 * It does not take audio focus: the ad players are muted, and a focus request from here would
 * pause or be paused by them.
 */
class RadioPlayer(private val context: Context, private val engine: () -> PlaybackEngine?) {
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var player: ExoPlayer? = null
    private var config: RadioConfig? = null
    private var loadedSignature: String? = null
    private var downloading: Job? = null

    /** Called on the main thread whenever the engine starts an item. */
    fun onItem(@Suppress("UNUSED_PARAMETER") item: PlanItem?) {
        refresh()
        // The engine decides whether the item is heard as it renders it; look again once it
        // has, so radio never starts over the Sound Ad on the strength of a stale answer.
        main.postDelayed({ refresh() }, 1200)
    }

    fun release() {
        main.removeCallbacksAndMessages(null)
        scope.cancel()
        player?.let { runCatching { it.release() } }
        player = null
    }

    private fun refresh() {
        val cfg = RadioPolicy.parse(DevicePrefs(context).getRadio())
        config = cfg
        if (cfg == null) { stop(); return }
        val now = LocalTime.now(IST)
        val heard = engine()?.itemHeard == true
        if (!RadioPolicy.shouldPlay(cfg, now.hour * 60 + now.minute, heard)) { pause(); return }
        ensurePlaylist(cfg)
        player?.let {
            it.volume = cfg.volume
            if (!it.isPlaying && it.mediaItemCount > 0) { it.playWhenReady = true }
        }
    }

    private fun pause() { player?.playWhenReady = false }

    private fun stop() {
        player?.let { runCatching { it.release() } }
        player = null
        loadedSignature = null
    }

    private fun ensurePlaylist(cfg: RadioConfig) {
        if (loadedSignature == cfg.signature && player != null) return
        val files = filesFor(cfg)
        if (files.size < cfg.tracks.size && downloading?.isActive != true) {
            // Fetch what is missing, then look again; playing whatever is already on disk meanwhile.
            downloading = scope.launch {
                val dl = AssetDownloader(context)
                for (t in cfg.tracks) {
                    if (AssetDownloader.getCachedFile(context, "radio", t.id, t.sha, t.ext) != null) continue
                    runCatching { dl.download("radio", t.id, t.sha, t.url, t.ext) }
                        .onFailure { Log.w(TAG, "radio download ${t.id} failed: ${it.message}") }
                }
                main.post { loadedSignature = null; refresh() }
            }
        }
        if (files.isEmpty()) return
        val p = player ?: ExoPlayer.Builder(context).build().also {
            it.setAudioAttributes(
                AudioAttributes.Builder().setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).setUsage(C.USAGE_MEDIA).build(),
                /* handleAudioFocus = */ false,
            )
            it.repeatMode = Player.REPEAT_MODE_ALL
            player = it
        }
        p.setMediaItems(files.map { MediaItem.fromUri(android.net.Uri.fromFile(it)) })
        p.prepare()
        loadedSignature = if (files.size == cfg.tracks.size) cfg.signature else null
    }

    private fun filesFor(cfg: RadioConfig): List<File> =
        cfg.tracks.mapNotNull { AssetDownloader.getCachedFile(context, "radio", it.id, it.sha, it.ext) }

    companion object {
        private const val TAG = "RadioPlayer"
        private val IST: java.time.ZoneId = java.time.ZoneId.of("Asia/Kolkata")
    }
}
