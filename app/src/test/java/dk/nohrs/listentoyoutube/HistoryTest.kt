package dk.nohrs.listentoyoutube

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HistoryTest {
    private fun video(id: String, position: Long = 0) = HistoryEntry(id, "Title $id", "Channel", 100_000, position)
    private fun inList(index: Int, position: Long) =
        HistoryEntry("v$index", "Title", "Channel", 100_000, position, playlistId = "PL1", playlistTitle = "List", index = index, count = 3)

    @Test
    fun `opening again moves the line to the top`() {
        val list = listOf(video("a"), video("b"), video("c"))
        assertEquals(listOf("c", "a", "b"), History.put(list, video("c", 5)).map { it.key })
    }

    @Test
    fun `keeps the latest 50`() {
        val list = (1..60).fold(emptyList<HistoryEntry>()) { acc, i -> History.put(acc, video("v$i")) }
        assertEquals(50, list.size)
        assertEquals("v60", list.first().key)
    }

    @Test
    fun `a playlist is one line`() {
        val list = History.put(listOf(inList(0, 10)), inList(1, 20))
        assertEquals(listOf(inList(1, 20)), list)
    }

    @Test
    fun `saving a position does not bring back a removed line`() {
        assertTrue(History.update(emptyList(), video("a", 10)).isEmpty())
    }

    @Test
    fun `resumes unless nearly done`() {
        assertEquals(95_000, video("a", 95_000).resumeMs)
        assertEquals(0, video("a", 95_001).resumeMs)
        assertEquals(0, video("a", 5_000).copy(isLive = true).resumeMs)
    }

    @Test
    fun `a timestamp wins over a saved position`() {
        val list = listOf(video("a", 40_000))
        assertEquals(40_000, History.startMs(list, YouTubeLink("a")))
        assertEquals(7_000, History.startMs(list, YouTubeLink("a", startMs = 7_000)))
        assertEquals(0, History.startMs(list, YouTubeLink("b")))
    }

    @Test
    fun `a playlist position only counts for the video it belongs to`() {
        val list = listOf(inList(1, 40_000))
        assertEquals(40_000, History.startMs(list, YouTubeLink("v1", "PL1")))
        assertEquals(0, History.startMs(list, YouTubeLink("v2", "PL1")))
    }

    @Test
    fun `a playlist continues in the same video and starts over after the last`() {
        assertEquals(YouTubeLink("v1", "PL1", 1), inList(1, 40_000).toLink())
        assertEquals(YouTubeLink("v1", "PL1", 1), inList(1, 99_000).toLink())
        assertEquals(YouTubeLink(null, "PL1"), inList(2, 99_000).toLink())
        assertEquals(YouTubeLink("a"), video("a", 10).toLink())
    }

    @Test
    fun `survives a round trip`() {
        val list = listOf(video("a", 5), inList(1, 7), HistoryEntry("l", "\"Live\" æøå 🎧", "", isLive = true))
        assertEquals(list, History.fromJson(History.toJson(list)))
    }
}
