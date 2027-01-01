package com.hpplay.cluster

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.hpplay.iap2.message.Iap2NowPlayingState
import com.hpplay.iap2.message.Iap2PlaybackStatus

/** Snapshot of the iPhone's iAP2 Now Playing state, rendered on the cluster's Now Playing page. */
data class ClusterNowPlaying(
    val title: String? = null,
    val artist: String? = null,
    val album: String? = null,
    val appName: String? = null,
    val playing: Boolean = false,
    val elapsedMillis: Long = 0L,
    /** System.nanoTime()/1e6 of the last iAP2 position update (0 = unknown). */
    val positionAtMs: Long = 0L,
    val durationMillis: Long? = null,
    val artworkId: Int? = null,
    val artwork: Bitmap? = null,
) {
    val hasTrack: Boolean
        get() = !title.isNullOrBlank() || !artist.isNullOrBlank() ||
            !album.isNullOrBlank() || artwork != null

    /** Playback position extrapolated from [positionAtMs] while playing. */
    fun elapsedAt(nowMs: Long): Long {
        val base = elapsedMillis.coerceAtLeast(0L)
        val grown = if (playing && positionAtMs > 0L) {
            base + (nowMs - positionAtMs).coerceAtLeast(0L)
        } else {
            base
        }
        val duration = durationMillis
        return if (duration != null && duration > 0L) grown.coerceAtMost(duration) else grown
    }
}

/** Process-local feed from the iAP2 Now Playing owner to the cluster overlay renderer. */
object ClusterMediaFeed {
    @Volatile var current: ClusterNowPlaying? = null
        private set

    private var artworkId: Int? = null
    private var artwork: Bitmap? = null

    /** Debug/preview override; when non-null, live iAP2 updates are ignored. */
    private var debugOverride: ClusterNowPlaying? = null

    /** Preview hook for local QA (`adb shell am broadcast -a com.hpplay.DEBUG_CLUSTER_PAGE --es media ...`). */
    fun overrideForDebug(value: ClusterNowPlaying?) {
        debugOverride = value
        current = value
    }

    internal fun sync(state: Iap2NowPlayingState?, artworkBytes: ByteArray?) {
        if (debugOverride != null) return
        if (state == null) {
            clear()
            return
        }
        val id = state.artworkFileTransferId
        if (id != artworkId) {
            artworkId = id
            artwork = null
        }
        if (id != null && artwork == null && artworkBytes != null && artworkBytes.isNotEmpty()) {
            artwork = runCatching {
                BitmapFactory.decodeByteArray(artworkBytes, 0, artworkBytes.size)
            }.getOrNull()
        }
        val active = state.status == Iap2PlaybackStatus.PLAYING ||
            state.status == Iap2PlaybackStatus.SEEKING_FORWARD ||
            state.status == Iap2PlaybackStatus.SEEKING_BACKWARD
        current = ClusterNowPlaying(
            title = state.title?.trim()?.takeIf { it.isNotEmpty() },
            artist = state.artist?.trim()?.takeIf { it.isNotEmpty() },
            album = state.album?.trim()?.takeIf { it.isNotEmpty() },
            appName = state.appName?.trim()?.takeIf { it.isNotEmpty() },
            playing = active,
            elapsedMillis = state.elapsedMillis,
            positionAtMs = state.positionUpdateRealtimeMillis,
            durationMillis = state.durationMillis?.takeIf { it > 0L },
            artworkId = id,
            artwork = artwork,
        )
    }

    internal fun clear() {
        artworkId = null
        artwork = null
        current = debugOverride
    }
}
