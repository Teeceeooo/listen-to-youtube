package dk.nohrs.listentoyoutube

import android.text.format.DateUtils
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import dk.nohrs.listentoyoutube.PlaybackService.Companion.isLive
import kotlinx.coroutines.delay

@Composable
fun ListenTheme(content: @Composable () -> Unit) {
    val context = LocalContext.current
    MaterialTheme(
        colorScheme = if (isSystemInDarkTheme()) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context),
        content = content,
    )
}

/** What the player shows, read in one go each time it reports a change. */
private data class NowPlaying(
    val videoId: String,
    val title: String?,
    val channel: String?,
    val isLive: Boolean,
    val durationMs: Long,
    val canSeek: Boolean,
    val index: Int,
    val count: Int,
    val showPause: Boolean,
    val isWaiting: Boolean,
    val isPlaying: Boolean,
)

@OptIn(UnstableApi::class)
private fun Player.nowPlaying(): NowPlaying? {
    val item = currentMediaItem ?: return null
    return NowPlaying(
        videoId = item.mediaId,
        title = mediaMetadata.title?.toString(),
        channel = mediaMetadata.artist?.toString(),
        isLive = item.isLive(),
        durationMs = duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: item.mediaMetadata.durationMs ?: 0,
        canSeek = isCommandAvailable(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM) && isCurrentMediaItemSeekable,
        index = currentMediaItemIndex,
        count = mediaItemCount,
        showPause = !Util.shouldShowPlayButton(this),
        isWaiting = playbackState == Player.STATE_BUFFERING && playWhenReady,
        isPlaying = isPlaying,
    )
}

@Composable
private fun rememberNowPlaying(player: Player?): NowPlaying? {
    var state by remember(player) { mutableStateOf(player?.nowPlaying()) }
    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) {
                state = player.nowPlaying()
            }
        }
        player?.addListener(listener)
        onDispose { player?.removeListener(listener) }
    }
    return state
}

@OptIn(UnstableApi::class)
@Composable
fun PlayerScreen(
    controller: Player?,
    history: List<HistoryEntry>,
    notice: Notice?,
    loadingPlaylist: Boolean,
    onPaste: () -> Unit,
    onOpen: (HistoryEntry) -> Unit,
    onRemove: (HistoryEntry) -> Unit,
    onClearAll: () -> Unit,
    onCopyDetails: (String) -> Unit,
    onDismissNotice: () -> Unit,
) {
    val now = rememberNowPlaying(controller)
    var confirmClear by rememberSaveable { mutableStateOf(false) }

    Scaffold { insets ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = insets,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            item(key = "paste") {
                Button(
                    onClick = onPaste,
                    modifier = Modifier
                        .width()
                        .padding(horizontal = 20.dp, vertical = 16.dp)
                        .heightIn(min = 56.dp),
                ) {
                    Icon(painterResource(R.drawable.ic_paste), contentDescription = null, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(10.dp))
                    Text(stringResource(R.string.paste_link), style = MaterialTheme.typography.titleMedium)
                }
            }
            if (notice != null) {
                item(key = "notice") { NoticeCard(notice, onCopyDetails, onDismissNotice) }
            }
            item(key = "player") {
                Box(
                    Modifier
                        .width()
                        .padding(horizontal = 20.dp)
                        .heightIn(min = 264.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    when {
                        loadingPlaylist -> Waiting(stringResource(R.string.finding_playlist))
                        controller != null && now != null -> PlayerPanel(controller, now)
                        else -> NothingPlaying()
                    }
                }
            }
            item(key = "recent") {
                Row(
                    Modifier
                        .width()
                        .padding(start = 20.dp, end = 8.dp)
                        .heightIn(min = 48.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        stringResource(R.string.recent),
                        Modifier
                            .weight(1f)
                            .semantics { heading() },
                        style = MaterialTheme.typography.titleMedium,
                    )
                    if (history.isNotEmpty()) {
                        TextButton(onClick = { confirmClear = true }) { Text(stringResource(R.string.clear_all)) }
                    }
                }
            }
            if (history.isEmpty()) {
                item(key = "recent-empty") {
                    Text(
                        stringResource(R.string.recent_empty),
                        Modifier
                            .width()
                            .padding(horizontal = 20.dp, vertical = 8.dp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            items(history, key = { "link:" + it.key }) { entry ->
                HistoryRow(entry, { onOpen(entry) }, { onRemove(entry) }, Modifier.animateItem())
            }
        }
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text(stringResource(R.string.clear_title)) },
            text = { Text(stringResource(R.string.clear_text)) },
            confirmButton = {
                TextButton(onClick = { confirmClear = false; onClearAll() }) { Text(stringResource(R.string.clear_all)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmClear = false }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
}

/** Full width on a phone, but still readable in landscape and on a tablet. */
private fun Modifier.width() = widthIn(max = 640.dp).fillMaxWidth()

@Composable
private fun NoticeCard(notice: Notice, onCopyDetails: (String) -> Unit, onDismiss: () -> Unit) {
    Surface(
        modifier = Modifier
            .width()
            .padding(horizontal = 20.dp)
            .padding(bottom = 12.dp)
            .semantics { liveRegion = LiveRegionMode.Polite },
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.errorContainer,
    ) {
        Row(Modifier.padding(start = 16.dp, top = 4.dp, bottom = 4.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(
                Modifier
                    .weight(1f)
                    .padding(vertical = 10.dp),
            ) {
                Text(notice.text)
                if (notice.details != null) {
                    TextButton(
                        onClick = { onCopyDetails(notice.details) },
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp),
                    ) { Text(stringResource(R.string.copy_details), color = MaterialTheme.colorScheme.onErrorContainer, fontWeight = FontWeight.Bold) }
                }
            }
            IconButton(onClick = onDismiss) {
                Icon(painterResource(R.drawable.ic_close), stringResource(R.string.dismiss), Modifier.size(20.dp))
            }
        }
    }
}

@Composable
private fun NothingPlaying() {
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.empty_title), style = MaterialTheme.typography.headlineSmall)
        Text(
            stringResource(R.string.empty_text),
            Modifier.widthIn(max = 320.dp),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun Waiting(text: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
        CircularProgressIndicator()
        Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@OptIn(UnstableApi::class)
@Composable
private fun PlayerPanel(player: Player, now: NowPlaying) {
    Column(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (now.count > 1) {
            Text(
                stringResource(R.string.playlist_position, now.index + 1, now.count),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
            )
            Spacer(Modifier.height(6.dp))
        }
        Text(
            now.title ?: stringResource(if (now.isWaiting) R.string.finding_audio else R.string.unknown_title),
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            now.channel.orEmpty(),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(12.dp))
        if (now.isLive) LiveBadge() else Timeline(player, now)
        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(20.dp)) {
            if (now.count > 1) {
                IconButton(onClick = player::seekToPrevious, modifier = Modifier.size(56.dp)) {
                    Icon(painterResource(R.drawable.ic_previous), stringResource(R.string.previous), Modifier.size(32.dp))
                }
            }
            Box(contentAlignment = Alignment.Center) {
                FilledIconButton(
                    onClick = { Util.handlePlayPauseButtonAction(player) },
                    modifier = Modifier.size(76.dp),
                    shape = CircleShape,
                ) {
                    Icon(
                        painterResource(if (now.showPause) R.drawable.ic_pause else R.drawable.ic_play),
                        stringResource(if (now.showPause) R.string.pause else R.string.play),
                        Modifier.size(40.dp),
                    )
                }
                if (now.isWaiting) CircularProgressIndicator(Modifier.size(88.dp), strokeWidth = 3.dp)
            }
            if (now.count > 1) {
                IconButton(
                    onClick = player::seekToNext,
                    enabled = now.index < now.count - 1,
                    modifier = Modifier.size(56.dp),
                ) {
                    Icon(painterResource(R.drawable.ic_next), stringResource(R.string.next), Modifier.size(32.dp))
                }
            }
        }
    }
}

@Composable
private fun LiveBadge() {
    Row(
        Modifier.height(64.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            Modifier
                .size(10.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.error),
        )
        Text(stringResource(R.string.live), style = MaterialTheme.typography.titleMedium)
    }
}

@Composable
private fun Timeline(player: Player, now: NowPlaying) {
    var positionMs by remember(now.videoId, now.index) { mutableLongStateOf(player.currentPosition) }
    var dragged by remember(now.videoId, now.index) { mutableFloatStateOf(-1f) }
    LaunchedEffect(now) {
        while (true) {
            positionMs = player.currentPosition
            if (!now.isPlaying) break
            delay(500)
        }
    }
    val shownMs = if (dragged >= 0) (dragged * now.durationMs).toLong() else positionMs
    val label = stringResource(R.string.timeline)
    val spoken = stringResource(R.string.time_of_total, clock(shownMs), clock(now.durationMs))
    Column(Modifier.fillMaxWidth()) {
        Slider(
            value = if (now.durationMs > 0) (shownMs.toFloat() / now.durationMs).coerceIn(0f, 1f) else 0f,
            onValueChange = { dragged = it },
            onValueChangeFinished = {
                if (dragged >= 0) {
                    positionMs = (dragged * now.durationMs).toLong()
                    player.seekTo(positionMs)
                    dragged = -1f
                }
            },
            enabled = now.canSeek && now.durationMs > 0,
            modifier = Modifier.semantics {
                contentDescription = label
                stateDescription = spoken
            },
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            val style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum")
            Text(clock(shownMs), style = style, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(if (now.durationMs > 0) clock(now.durationMs) else "", style = style, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun HistoryRow(entry: HistoryEntry, onOpen: () -> Unit, onRemove: () -> Unit, modifier: Modifier) {
    val removeLabel = stringResource(R.string.remove)
    SwipeToDismissBox(
        state = rememberSwipeToDismissBoxState(),
        onDismiss = { onRemove() },
        modifier = modifier.width(),
        backgroundContent = {
            Row(
                Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.errorContainer)
                    .padding(horizontal = 20.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                repeat(2) { Text(removeLabel, color = MaterialTheme.colorScheme.onErrorContainer) }
            }
        },
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.background)
                .clickable(onClick = onOpen)
                .semantics { customActions = listOf(CustomAccessibilityAction(removeLabel) { onRemove(); true }) }
                .padding(horizontal = 20.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(entry.playlistTitle ?: entry.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    if (entry.playlistId == null) entry.channel
                    else listOfNotNull(
                        entry.count.takeIf { it > 0 }?.let { stringResource(R.string.playlist_position, entry.index + 1, it) },
                        entry.title,
                    ).joinToString(" · "),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val duration = entry.durationMs ?: 0
                if (duration > 0 && entry.positionMs > 0) {
                    LinearProgressIndicator(
                        progress = { (entry.positionMs.toFloat() / duration).coerceIn(0f, 1f) },
                        modifier = Modifier
                            .padding(top = 6.dp)
                            .fillMaxWidth()
                            .height(3.dp),
                        drawStopIndicator = {},
                    )
                }
            }
            Spacer(Modifier.width(16.dp))
            Text(
                when {
                    entry.isLive -> stringResource(R.string.live)
                    entry.durationMs == null -> ""
                    else -> stringResource(R.string.time_of_total, clock(entry.positionMs), clock(entry.durationMs))
                },
                style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private fun clock(ms: Long): String = DateUtils.formatElapsedTime(ms / 1000)
