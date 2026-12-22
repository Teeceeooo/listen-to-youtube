package dk.nohrs.listentoyoutube

import org.json.JSONArray
import org.json.JSONObject

/** One line under "Recent". A playlist is one line that remembers both the video and the position in it. */
data class HistoryEntry(
    val videoId: String,
    val title: String,
    val channel: String,
    val durationMs: Long? = null,
    val positionMs: Long = 0,
    val isLive: Boolean = false,
    val playlistId: String? = null,
    val playlistTitle: String? = null,
    val index: Int = 0,
    val count: Int = 0,
) {
    val key: String get() = playlistId ?: videoId

    private val isNearlyDone: Boolean
        get() = durationMs != null && durationMs > 0 && positionMs > durationMs * 0.95

    /** Where to start this video again. */
    val resumeMs: Long get() = if (isLive || isNearlyDone) 0 else positionMs

    /** The link that continues this line. A playlist that was heard to the end starts from its first video. */
    fun toLink(): YouTubeLink =
        if (playlistId != null && isNearlyDone && index == count - 1) YouTubeLink(null, playlistId)
        else YouTubeLink(videoId, playlistId, index.takeIf { playlistId != null })
}

/** The rules for the list, kept apart from the file so they can be unit tested. */
object History {
    const val MAX = 50

    /** Adds the line or moves it to the top. */
    fun put(list: List<HistoryEntry>, entry: HistoryEntry): List<HistoryEntry> =
        (listOf(entry) + list.filter { it.key != entry.key }).take(MAX)

    /** Changes the line where it stands. A line the user has removed stays removed. */
    fun update(list: List<HistoryEntry>, entry: HistoryEntry): List<HistoryEntry> =
        list.map { if (it.key == entry.key) entry else it }

    /** The position to start [link] at: its own timestamp first, then a saved position for the same video. */
    fun startMs(list: List<HistoryEntry>, link: YouTubeLink): Long =
        link.startMs ?: list.find { it.key == link.key && it.videoId == link.videoId }?.resumeMs ?: 0

    fun toJson(list: List<HistoryEntry>): String = JSONArray(
        list.map {
            JSONObject()
                .put("videoId", it.videoId)
                .put("title", it.title)
                .put("channel", it.channel)
                .putOpt("durationMs", it.durationMs)
                .put("positionMs", it.positionMs)
                .put("isLive", it.isLive)
                .putOpt("playlistId", it.playlistId)
                .putOpt("playlistTitle", it.playlistTitle)
                .put("index", it.index)
                .put("count", it.count)
        },
    ).toString()

    /** @throws org.json.JSONException when the text is damaged */
    fun fromJson(json: String): List<HistoryEntry> {
        val array = JSONArray(json)
        return List(array.length()) { i ->
            val o = array.getJSONObject(i)
            HistoryEntry(
                videoId = o.getString("videoId"),
                title = o.getString("title"),
                channel = o.getString("channel"),
                durationMs = if (o.has("durationMs")) o.getLong("durationMs") else null,
                positionMs = o.getLong("positionMs"),
                isLive = o.getBoolean("isLive"),
                playlistId = if (o.has("playlistId")) o.getString("playlistId") else null,
                playlistTitle = if (o.has("playlistTitle")) o.getString("playlistTitle") else null,
                index = o.getInt("index"),
                count = o.getInt("count"),
            )
        }.take(MAX)
    }
}
