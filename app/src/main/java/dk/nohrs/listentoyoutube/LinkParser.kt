package dk.nohrs.listentoyoutube

/**
 * What a YouTube link points at. At least one of [videoId] and [playlistId] is set.
 *
 * @property playlistIndex zero-based position from the link's `index=`; only a hint, since playlists change
 * @property startMs the link's own timestamp, which wins over a saved position
 */
data class YouTubeLink(
    val videoId: String?,
    val playlistId: String? = null,
    val playlistIndex: Int? = null,
    val startMs: Long? = null,
) {
    /** One line in the history per playlist, or per video outside a playlist. */
    val key: String get() = playlistId ?: videoId!!
}

/** Finds the first playable YouTube link in a text. Free of Android so it can be unit tested. */
object LinkParser {

    // The lookbehind rejects hosts such as notyoutube.com and evil.com/youtube.com.
    private val url = Regex(
        """(?<![\w.\-@/=%])(?:https?://)?(?:(?:www\.|m\.|music\.)?youtube\.com|(?:www\.)?youtube-nocookie\.com|(?:www\.)?youtu\.be)/[^\s<>"]*""",
        RegexOption.IGNORE_CASE,
    )
    private val idStart = Regex("""^[A-Za-z0-9_-]+""")
    private val clock = Regex("""^(?:(\d+)h)?(?:(\d+)m)?(?:(\d+)s?)?""")
    private val mixWithVideo = Regex("""^RD(?:MM|AMVM)?([A-Za-z0-9_-]{11})$""")

    /** Watch later, Liked videos and Liked music only exist for the signed-in user. */
    private val privateLists = setOf("WL", "LL", "LM")

    fun parse(text: String): YouTubeLink? = url.findAll(text).firstNotNullOfOrNull { parseUrl(it.value) }

    private fun parseUrl(link: String): YouTubeLink? {
        val afterHost = link.replace(Regex("^https?://", RegexOption.IGNORE_CASE), "")
        val host = afterHost.substringBefore('/').lowercase()
        val rest = afterHost.substringAfter('/')
        val path = rest.substringBefore('#').substringBefore('?').split('/').filter { it.isNotEmpty() }
        val params = params(rest.substringBefore('#').substringAfter('?', ""))
        val fragment = params(rest.substringAfter('#', ""))

        val videoId = when {
            host.endsWith("youtu.be") -> path.firstOrNull()
            path.firstOrNull() == "watch" -> params["v"]
            path.firstOrNull() in setOf("shorts", "live", "embed") -> path.getOrNull(1)
            else -> null
        }.asVideoId()
        val list = params["list"]?.let { idStart.find(it)?.value }

        val startMs = (params["t"] ?: params["start"] ?: fragment["t"])?.let(::parseTime)
        // A mix never ends, so only its video is played.
        val mixVideo = list?.let { mixWithVideo.find(it)?.groupValues?.get(1) }
        val playlistId = list?.takeUnless { videoId != null && (it.startsWith("RD") || it in privateLists) }
        return when {
            videoId == null && mixVideo != null -> YouTubeLink(mixVideo, startMs = startMs)
            videoId != null -> YouTubeLink(
                videoId = videoId,
                playlistId = playlistId,
                playlistIndex = params["index"]?.toIntOrNull()?.minus(1)?.takeIf { playlistId != null && it >= 0 },
                startMs = startMs,
            )
            playlistId != null && path.firstOrNull() in setOf("playlist", "watch") -> YouTubeLink(null, playlistId)
            else -> null
        }
    }

    private fun String?.asVideoId(): String? = this?.let { idStart.find(it)?.value }?.takeIf { it.length == 11 }

    private fun params(query: String): Map<String, String> = query.split('&').mapNotNull {
        val name = it.substringBefore('=')
        val value = it.substringAfter('=', "")
        if (name.isEmpty() || value.isEmpty()) null else name to value
    }.toMap()

    /** Reads `90`, `90s`, `1m30s` and `1h2m3s`. */
    private fun parseTime(value: String): Long? {
        val parts = clock.find(value)?.groupValues?.drop(1) ?: return null
        if (parts.all { it.isEmpty() }) return null
        val (h, m, s) = parts.map { if (it.isEmpty()) 0L else it.toLongOrNull() ?: return null }
        return ((h * 60 + m) * 60 + s) * 1000
    }
}
