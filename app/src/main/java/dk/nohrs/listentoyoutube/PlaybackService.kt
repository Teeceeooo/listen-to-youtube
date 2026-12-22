package dk.nohrs.listentoyoutube

import android.app.PendingIntent
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.annotation.VisibleForTesting
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSession.ConnectionResult
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible

/** Owns the playback, the notification and the saved positions. */
@OptIn(UnstableApi::class)
class PlaybackService : MediaSessionService(), Player.Listener {

    /** The link being played. */
    private class Opened(val link: YouTubeLink) {
        var playlistId = link.playlistId
        var playlistTitle: String? = null
        var playlistLoaded = false

        /** Whether the link has got its line in the history. After that, a removed line stays removed. */
        var recorded = false

        /** The last known video failed or ended while more of the playlist was still being looked up. */
        var goOnWhenLoaded = false
    }

    private val scope = MainScope()
    private val resolver: AudioResolver by lazy { engine() }
    private val status = PlaybackStatus
    private lateinit var history: HistoryStore
    private lateinit var source: StreamSource
    private lateinit var player: ExoPlayer
    private lateinit var session: MediaSession

    private var opened: Opened? = null
    private var playlistJob: Job? = null
    private var progressJob: Job? = null
    private var failuresInRow = 0
    private var restartsInRow = 0
    private var liveWasPaused = false

    override fun onCreate() {
        super.onCreate()
        history = HistoryStore.get(this)
        source = StreamSource(
            // Deferred, so the engine is set up on a loading thread instead of slowing down the start.
            resolver = object : AudioResolver {
                override fun video(id: String, formatKey: String?) = resolver.video(id, formatKey)
                override fun playlist(id: String) = resolver.playlist(id)
            },
            onResolved = { video -> scope.launch { showDetails(video) } },
            onNetworkTrouble = { scope.launch { if (player.playbackState == Player.STATE_BUFFERING) noticeReconnecting() } },
        )
        player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(
                DefaultMediaSourceFactory(source.dataSourceFactory).setLoadErrorHandlingPolicy(source.errorPolicy),
            )
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(),
                /* handleAudioFocus = */ true,
            )
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true)
            .build()
        player.addListener(this)

        session = MediaSession.Builder(this, player)
            .setSessionActivity(
                PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE),
            )
            .setCallback(SessionCallback())
            .build()
        setMediaNotificationProvider(
            DefaultMediaNotificationProvider.Builder(this).build().apply { setSmallIcon(R.drawable.ic_notification) },
        )
        setListener(object : Listener {
            override fun onForegroundServiceStartNotAllowedException() {
                status.notice.value = Notice(getString(R.string.error_background_start))
            }
        })
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession = session

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (player.playWhenReady && player.playbackState in listOf(Player.STATE_READY, Player.STATE_BUFFERING)) return
        saveProgress()
        pauseAllPlayersAndStopSelf()
    }

    override fun onDestroy() {
        saveProgress()
        scope.cancel()
        status.loadingPlaylist.value = false
        status.notice.value = null
        session.release()
        player.release()
        super.onDestroy()
    }

    // region Opening a link

    private fun open(link: YouTubeLink) {
        saveProgress()
        playlistJob?.cancel()
        source.forgetAll()
        failuresInRow = 0
        restartsInRow = 0
        liveWasPaused = false
        status.notice.value = null

        // Nothing is saved while the player still holds the old video but the link is new.
        opened = null
        val now = Opened(link)
        val entries = history.entries.value
        val known = entries.find { it.key == link.key }
        now.playlistTitle = known?.playlistTitle

        if (link.videoId != null) {
            // Start at once and let the playlist grow around the video.
            val item = if (known?.videoId == link.videoId) {
                mediaItem(known.videoId, known.title, known.channel, known.durationMs, null)
            } else {
                mediaItem(link.videoId, null, null, null, null)
            }
            player.setMediaItem(item, History.startMs(entries, link))
            if (known?.videoId == link.videoId) {
                history.put(known)
                now.recorded = true
            }
            opened = now
            player.prepare()
            player.play()
        } else {
            // Keeps the service in the foreground during the lookup, so the phone can be locked right away.
            player.setMediaItem(MediaItem.fromUri(StreamSource.WAITING))
            opened = now
            player.prepare()
            player.play()
        }
        status.loadingPlaylist.value = link.videoId == null
        if (link.playlistId != null) playlistJob = scope.launch { loadPlaylist(now, link.playlistId) }
    }

    private suspend fun loadPlaylist(now: Opened, playlistId: String) {
        try {
            var page = retryingNetwork { resolver.playlist(playlistId) }
            now.playlistTitle = page.title
            val waiting = mutableListOf<PlaylistItem>()
            while (true) {
                val items = page.items.filter { !it.isLive || it.videoId == now.link.videoId }
                if (now.playlistLoaded) {
                    player.addMediaItems(items.map(::mediaItem))
                } else {
                    waiting += items
                    now.playlistLoaded = placePlaylist(now, waiting, isLastPage = page.next == null)
                }
                if (now.goOnWhenLoaded && player.hasNextMediaItem()) {
                    now.goOnWhenLoaded = false
                    playFrom(player.currentMediaItemIndex + 1)
                }
                page = retryingNetwork(page.next ?: break)
            }
            if (!now.playlistLoaded) status.notice.value = Notice(getString(R.string.error_empty_playlist))
        } catch (e: ResolveException) {
            status.notice.value = when {
                now.playlistLoaded -> Notice(getString(R.string.error_playlist_partial, e.reason), detailsFor(e))
                now.link.videoId != null -> Notice(getString(R.string.error_playlist_only_video, e.reason), detailsFor(e))
                else -> Notice(e.reason, detailsFor(e))
            }
        }
        if (now.goOnWhenLoaded) player.pause()
        if (!now.playlistLoaded && now.link.videoId == null) {
            player.stop()
            player.clearMediaItems()
        }
        status.loadingPlaylist.value = false
    }

    /** Puts the first known videos in the player. Returns false when more pages are needed to find the shared video. */
    private fun placePlaylist(now: Opened, items: List<PlaylistItem>, isLastPage: Boolean): Boolean {
        val shared = now.link.videoId
        if (shared == null) {
            if (items.isEmpty()) return false
            // Takes the place of the waiting item. A pause during the lookup still counts.
            player.setMediaItems(items.map(::mediaItem))
            player.prepare()
            status.loadingPlaylist.value = false
            saveProgress()
            return true
        }
        val hint = now.link.playlistIndex?.takeIf { items.getOrNull(it)?.videoId == shared }
        val at = hint ?: items.indexOfFirst { it.videoId == shared }
        if (at < 0 && !isLastPage) return false
        // A video that is no longer in the list is followed by the whole list.
        player.addMediaItems(0, items.take(at.coerceAtLeast(0)).map(::mediaItem))
        player.addMediaItems(items.drop(at + 1).map(::mediaItem))
        now.playlistLoaded = true
        saveProgress()
        return true
    }

    private suspend fun <T> retryingNetwork(block: () -> T): T {
        val giveUpAt = SystemClock.elapsedRealtime() + StreamSource.networkPatienceMs
        while (true) {
            try {
                return runInterruptible(Dispatchers.IO) { block() }
            } catch (e: ResolveException) {
                currentCoroutineContext().ensureActive()
                if (e.failure != Failure.NETWORK || SystemClock.elapsedRealtime() > giveUpAt) throw e
                if (status.loadingPlaylist.value) noticeReconnecting()
                delay(2_000)
            }
        }
    }

    // endregion

    // region Items

    private fun mediaItem(item: PlaylistItem) =
        mediaItem(item.videoId, item.title, item.channel, item.durationMs, item.thumbnailUrl)

    private fun mediaItem(id: String, title: String?, channel: String?, durationMs: Long?, thumbnail: String?) =
        MediaItem.Builder()
            .setMediaId(id)
            .setUri(StreamSource.placeholder(id))
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(title)
                    .setArtist(channel)
                    .setDurationMs(durationMs)
                    .setArtworkUri(thumbnail?.let(Uri::parse))
                    .build(),
            )
            .build()

    private fun metadataOf(video: ResolvedVideo) = MediaMetadata.Builder()
        .setTitle(video.title)
        .setArtist(video.channel)
        .setDurationMs(video.durationMs)
        .setArtworkUri(video.thumbnailUrl?.let(Uri::parse))
        .setExtras(Bundle().apply { putBoolean(EXTRA_LIVE, (video.source as? AudioSource.Hls)?.isLive == true) })
        .build()

    private fun showDetails(video: ResolvedVideo) {
        for (i in 0 until player.mediaItemCount) {
            val item = player.getMediaItemAt(i)
            if (item.mediaId == video.id) {
                player.replaceMediaItem(i, item.buildUpon().setMediaMetadata(metadataOf(video)).build())
            }
        }
        if (player.currentMediaItem?.mediaId == video.id) saveProgress()
    }

    private fun playFrom(index: Int, positionMs: Long = 0) {
        player.seekTo(index, positionMs)
        player.prepare()
        player.play()
    }

    // endregion

    // region Errors

    override fun onPlayerError(error: PlaybackException) {
        val causes = error.causes().toList()
        // The player loads ahead, so the error can belong to the next video.
        val failedId = source.lastFatal?.takeIf { (e, _) -> causes.any { it === e } }?.second
        val current = player.currentMediaItemIndex
        val index = failedId?.let { id ->
            (current until player.mediaItemCount).firstOrNull { player.getMediaItemAt(it).mediaId == id }
        } ?: current
        val position = if (index == current) player.currentPosition else 0

        val hls = causes.firstNotNullOfOrNull { it as? HlsStreamException }
        val resolve = causes.firstNotNullOfOrNull { it as? ResolveException }
        val isLive = player.mediaItemCount > index && player.getMediaItemAt(index).isLive()
        when {
            player.mediaItemCount == 0 -> Unit
            hls != null -> playHls(index, position, hls.video)
            error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW -> {
                player.seekToDefaultPosition()
                player.prepare()
            }
            StreamSource.isNetworkError(error) -> {
                player.pause()
                status.notice.value = Notice(getString(R.string.error_no_connection), untilPlaying = true)
            }
            // The address of a livestream has expired, or the encoding of a video was replaced: start it again.
            (isLive || resolve?.failure == Failure.STREAM_CHANGED) && restartsInRow < 2 -> {
                restartsInRow++
                val item = player.getMediaItemAt(index)
                source.forget(item.mediaId)
                player.replaceMediaItem(index, item.buildUpon().setUri(StreamSource.placeholder(item.mediaId)).setMimeType(null).build())
                player.seekTo(index, if (isLive) C.TIME_UNSET else position)
                player.prepare()
            }
            else -> giveUpOn(index, resolve, error)
        }
    }

    private fun playHls(index: Int, position: Long, video: ResolvedVideo) {
        val hls = video.source as AudioSource.Hls
        val now = opened ?: return
        if (hls.isLive && now.playlistId != null) {
            if (video.id != now.link.videoId) return goOnAfter(index, now, stopText = null)
            // The user shared the livestream itself. It has no end, so the rest of the list never comes up.
            playlistJob?.cancel()
            now.playlistId = null
            now.playlistTitle = null
            now.recorded = false
            player.removeMediaItems(index + 1, player.mediaItemCount)
            player.removeMediaItems(0, index)
        }
        val at = index.coerceAtMost(player.mediaItemCount - 1)
        val item = MediaItem.Builder()
            .setMediaId(video.id)
            .setUri(hls.url)
            .setMimeType(MimeTypes.APPLICATION_M3U8)
            .setMediaMetadata(metadataOf(video))
            .build()
        player.replaceMediaItem(at, item)
        player.seekTo(at, if (hls.isLive) C.TIME_UNSET else position)
        player.prepare()
        saveProgress()
    }

    private fun giveUpOn(index: Int, resolve: ResolveException?, error: PlaybackException) {
        val item = player.getMediaItemAt(index)
        val http = StreamSource.httpStatus(error)
        val reason = when {
            resolve != null -> resolve.reason
            http != null -> getString(R.string.error_http, http)
            else -> getString(R.string.error_playback, error.errorCodeName)
        }
        val details = if (resolve != null) detailsFor(resolve) else errorDetails(item.mediaId, error)
        val now = opened
        failuresInRow++
        when {
            now?.playlistId == null -> stopWith(Notice(reason, details))
            // The whole network is refused, so the next video would fail the same way.
            resolve?.failure == Failure.BLOCKED -> stopWith(Notice(reason, details))
            failuresInRow >= MAX_FAILURES_IN_ROW ->
                stopWith(Notice(getString(R.string.error_playlist_stopped, failuresInRow, reason), details))
            else -> {
                val title = item.mediaMetadata.title ?: item.mediaId
                status.notice.value = Notice(getString(R.string.skipped, title, reason), details)
                goOnAfter(index, now, stopText = reason)
            }
        }
    }

    /** Moves on in the playlist, or stops when there is nothing left. */
    private fun goOnAfter(index: Int, now: Opened, stopText: String?) {
        when {
            index + 1 < player.mediaItemCount -> playFrom(index + 1)
            playlistJob?.isActive == true -> now.goOnWhenLoaded = true
            else -> {
                player.pause()
                if (stopText == null) status.notice.value = Notice(getString(R.string.error_empty_playlist))
            }
        }
    }

    private fun stopWith(notice: Notice) {
        player.pause()
        // A video that was never found has nothing to show or to play again.
        if (player.currentMediaItem?.mediaMetadata?.title == null) player.clearMediaItems()
        status.notice.value = notice
    }

    private fun noticeReconnecting() {
        status.notice.value = Notice(getString(R.string.reconnecting), untilPlaying = true)
    }

    /** Only errors an update could fix are worth copying. */
    private fun detailsFor(e: ResolveException): String? =
        if (e.failure == Failure.BROKEN || e.failure == Failure.STREAM_CHANGED) errorDetails(e.id, e) else null

    // endregion

    // region Player events

    override fun onIsPlayingChanged(isPlaying: Boolean) {
        progressJob?.cancel()
        saveProgress()
        if (!isPlaying) return
        failuresInRow = 0
        if (status.notice.value?.untilPlaying == true) status.notice.value = null
        progressJob = scope.launch {
            while (true) {
                delay(SAVE_INTERVAL_MS)
                restartsInRow = 0
                saveProgress()
            }
        }
    }

    override fun onPlaybackStateChanged(playbackState: Int) {
        source.stalledSinceMs = if (playbackState == Player.STATE_BUFFERING) SystemClock.elapsedRealtime() else 0
        if (playbackState == Player.STATE_ENDED) {
            saveProgress()
            if (playlistJob?.isActive == true) opened?.goOnWhenLoaded = true
        }
    }

    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
        if (player.currentMediaItem?.isLive() != true) return
        if (playWhenReady && liveWasPaused) player.seekToDefaultPosition()
        liveWasPaused = !playWhenReady
    }

    override fun onPositionDiscontinuity(old: Player.PositionInfo, new: Player.PositionInfo, reason: Int) = saveProgress()

    override fun onTimelineChanged(timeline: Timeline, reason: Int) = updateCommands()

    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) = updateCommands()

    // endregion

    private fun saveProgress() {
        val now = opened ?: return
        val item = player.currentMediaItem ?: return
        val title = item.mediaMetadata.title?.toString() ?: return // Not found yet, so there is nothing to show
        val isLive = item.isLive()
        val inPlaylist = now.playlistId != null
        val entry = HistoryEntry(
            videoId = item.mediaId,
            title = title,
            channel = item.mediaMetadata.artist?.toString().orEmpty(),
            durationMs = if (isLive) null else player.duration.takeIf { it > 0 } ?: item.mediaMetadata.durationMs,
            positionMs = if (isLive) 0 else player.currentPosition.coerceAtLeast(0),
            isLive = isLive,
            playlistId = now.playlistId,
            playlistTitle = now.playlistTitle,
            index = if (now.playlistLoaded) player.currentMediaItemIndex else now.link.playlistIndex ?: 0,
            count = if (inPlaylist && now.playlistLoaded) player.mediaItemCount else 0,
        )
        if (now.recorded) history.update(entry) else history.put(entry)
        now.recorded = true
    }

    private fun updateCommands() {
        val commands = playerCommands()
        session.connectedControllers.forEach { session.setAvailableCommands(it, SESSION_COMMANDS, commands) }
    }

    /** Previous and next only exist in a playlist, and a livestream has no timeline to seek in. */
    private fun playerCommands(): Player.Commands = Player.Commands.Builder()
        .addAllCommands()
        .removeAll(Player.COMMAND_SET_MEDIA_ITEM, Player.COMMAND_CHANGE_MEDIA_ITEMS)
        .apply {
            if (player.mediaItemCount <= 1) {
                removeAll(
                    Player.COMMAND_SEEK_TO_PREVIOUS,
                    Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
                    Player.COMMAND_SEEK_TO_NEXT,
                    Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                )
            }
            if (player.currentMediaItem?.isLive() == true) {
                removeAll(
                    Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
                    Player.COMMAND_SEEK_BACK,
                    Player.COMMAND_SEEK_FORWARD,
                )
            }
        }
        .build()

    private inner class SessionCallback : MediaSession.Callback {
        override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): ConnectionResult =
            ConnectionResult.AcceptedResultBuilder(session, controller)
                .setAvailableSessionCommands(SESSION_COMMANDS)
                .setAvailablePlayerCommands(playerCommands())
                .build()

        override fun onCustomCommand(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand,
            args: Bundle,
        ): ListenableFuture<SessionResult> {
            // The service is open to the system and headsets, but only this app may choose what to play.
            if (controller.packageName != packageName || customCommand.customAction != ACTION_OPEN) {
                return Futures.immediateFuture(SessionResult(SessionError.ERROR_NOT_SUPPORTED))
            }
            args.toLink()?.let(::open)
            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
        }
    }

    companion object {
        private const val ACTION_OPEN = "dk.nohrs.listentoyoutube.OPEN"
        private const val EXTRA_LIVE = "live"
        private const val SAVE_INTERVAL_MS = 10_000L
        private const val MAX_FAILURES_IN_ROW = 3

        val OPEN = SessionCommand(ACTION_OPEN, Bundle.EMPTY)

        /** What finds the audio. Only tests replace it. */
        @VisibleForTesting
        var engine: () -> AudioResolver = { NewPipeResolver() }

        private val SESSION_COMMANDS = ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon().add(OPEN).build()

        fun MediaItem.isLive(): Boolean = mediaMetadata.extras?.getBoolean(EXTRA_LIVE) == true

        fun YouTubeLink.toBundle(): Bundle = Bundle().also { b ->
            b.putString("videoId", videoId)
            b.putString("playlistId", playlistId)
            playlistIndex?.let { b.putInt("playlistIndex", it) }
            startMs?.let { b.putLong("startMs", it) }
        }

        private fun Bundle.toLink(): YouTubeLink? {
            val videoId = getString("videoId")
            val playlistId = getString("playlistId")
            if (videoId == null && playlistId == null) return null
            return YouTubeLink(
                videoId,
                playlistId,
                if (containsKey("playlistIndex")) getInt("playlistIndex") else null,
                if (containsKey("startMs")) getLong("startMs") else null,
            )
        }
    }
}
