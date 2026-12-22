package dk.nohrs.listentoyoutube

import java.io.IOException

/** Turns YouTube ids into something playable. All calls block and throw [ResolveException]. */
interface AudioResolver {
    /**
     * @param formatKey the [AudioSource.Stream.formatKey] of an earlier answer. When set, exactly that encoding is
     * returned, because a half-read file can only be continued by the same bytes.
     */
    fun video(id: String, formatKey: String? = null): ResolvedVideo

    /** The first page of a playlist; follow [PlaylistPage.next] for the rest. */
    fun playlist(id: String): PlaylistPage
}

data class ResolvedVideo(
    val id: String,
    val title: String,
    val channel: String,
    val durationMs: Long?,
    val thumbnailUrl: String?,
    val source: AudioSource,
)

sealed interface AudioSource {
    val url: String
    val userAgent: String

    data class Stream(override val url: String, override val userAgent: String, val formatKey: String) : AudioSource

    data class Hls(override val url: String, override val userAgent: String, val isLive: Boolean) : AudioSource
}

class PlaylistPage(
    val title: String,
    val channel: String,
    val items: List<PlaylistItem>,
    /** Fetches the following page, or null on the last one. */
    val next: (() -> PlaylistPage)?,
)

data class PlaylistItem(
    val videoId: String,
    val title: String,
    val channel: String,
    val durationMs: Long?,
    val thumbnailUrl: String?,
    val isLive: Boolean,
)

enum class Failure {
    /** No connection; worth retrying. */
    NETWORK,

    /** Private, deleted, age-restricted, blocked in the country and so on. */
    UNAVAILABLE,

    /** YouTube asks for a sign-in or captcha from this network. */
    BLOCKED,

    /** The extraction no longer matches YouTube. */
    BROKEN,

    /** The encoding being played has been replaced; start over from the current position. */
    STREAM_CHANGED,
}

/** @property reason text for the user */
class ResolveException(
    val failure: Failure,
    val id: String,
    val reason: String,
    cause: Throwable? = null,
) : IOException("$reason [$failure, $id]", cause)
