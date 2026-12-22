package dk.nohrs.listentoyoutube

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.annotation.OptIn
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import dk.nohrs.listentoyoutube.PlaybackService.Companion.toBundle

/** The one screen. Takes in links and controls [PlaybackService]. */
@OptIn(UnstableApi::class)
class MainActivity : ComponentActivity() {
    private val history by lazy { HistoryStore.get(this) }
    private var connection: ListenableFuture<MediaController>? = null
    private var controller by mutableStateOf<MediaController?>(null)

    /** A link that came in before the service was ready. */
    private var waitingLink: YouTubeLink? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) openShared(intent)
        setContent {
            ListenTheme {
                val entries by history.entries.collectAsStateWithLifecycle()
                val notice by PlaybackStatus.notice.collectAsStateWithLifecycle()
                val loadingPlaylist by PlaybackStatus.loadingPlaylist.collectAsStateWithLifecycle()
                PlayerScreen(
                    controller = controller,
                    history = entries,
                    notice = notice,
                    loadingPlaylist = loadingPlaylist,
                    onPaste = ::openClipboard,
                    onOpen = { open(it.toLink()) },
                    onRemove = { history.remove(it.key) },
                    onClearAll = history::clear,
                    onCopyDetails = ::copy,
                    onDismissNotice = { PlaybackStatus.notice.value = null },
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        if (connection != null) return
        val future = MediaController.Builder(this, SessionToken(this, ComponentName(this, PlaybackService::class.java))).buildAsync()
        connection = future
        future.addListener({
            if (connection !== future) return@addListener
            controller = runCatching { future.get() }.getOrNull()
            waitingLink?.let(::open)
            if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) disconnect()
        }, ContextCompat.getMainExecutor(this))
    }

    override fun onStop() {
        // When the phone is locked right after sharing, the link still has to reach the service first.
        if (waitingLink == null || controller != null) disconnect()
        super.onStop()
    }

    private fun disconnect() {
        controller = null
        connection?.let(MediaController::releaseFuture)
        connection = null
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        openShared(intent)
    }

    private fun openShared(intent: Intent) {
        if (intent.action != Intent.ACTION_SEND) return
        // Opening the app from the list of recent apps repeats the old intent.
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        openText(intent.getCharSequenceExtra(Intent.EXTRA_TEXT))
    }

    private fun openClipboard() {
        val clip = getSystemService(ClipboardManager::class.java).primaryClip
        openText(clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this))
    }

    private fun openText(text: CharSequence?) {
        val link = LinkParser.parse(text?.toString().orEmpty())
        if (link == null) PlaybackStatus.notice.value = Notice(getString(R.string.error_no_link)) else open(link)
    }

    private fun open(link: YouTubeLink) {
        val ready = controller
        if (ready == null) {
            waitingLink = link
        } else {
            waitingLink = null
            ready.sendCustomCommand(PlaybackService.OPEN, link.toBundle())
        }
    }

    private fun copy(details: String) {
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Error details", details))
    }
}
