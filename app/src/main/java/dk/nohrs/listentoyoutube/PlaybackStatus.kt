package dk.nohrs.listentoyoutube

import android.os.Build
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Something the user should know.
 *
 * @property details technical text for the "Copy details" button, when an app update may be needed
 * @property untilPlaying goes away by itself once there is sound again
 */
data class Notice(val text: String, val details: String? = null, val untilPlaying: Boolean = false)

/** What the screen shows besides the player's own state. The service and the screen share one process. */
object PlaybackStatus {
    val notice = MutableStateFlow<Notice?>(null)

    /** True while a playlist is being looked up and there is nothing to play yet. */
    val loadingPlaylist = MutableStateFlow(false)
}

fun errorDetails(videoId: String?, e: Throwable): String = buildString {
    appendLine("Listen to YouTube ${BuildConfig.VERSION_NAME}, NewPipeExtractor ${BuildConfig.EXTRACTOR_VERSION}")
    appendLine("Android ${Build.VERSION.RELEASE}, ${Build.MANUFACTURER} ${Build.MODEL}")
    if (videoId != null) appendLine("Video: $videoId")
    append(e.stackTraceToString().take(6_000))
}
