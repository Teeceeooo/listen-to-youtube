package dk.nohrs.listentoyoutube

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LinkParserTest {
    private val v = "dQw4w9WgXcQ"
    private val list = "PLFgquLnL59alCl_2TQvOiD5Vgm1hCaGSI"

    private fun check(text: String, expected: YouTubeLink?) = assertEquals(text, expected, LinkParser.parse(text))

    @Test
    fun `ordinary videos`() {
        val video = YouTubeLink(v)
        listOf(
            "https://www.youtube.com/watch?v=$v",
            "https://youtube.com/watch?v=$v",
            "http://m.youtube.com/watch?v=$v",
            "https://music.youtube.com/watch?v=$v&si=abc",
            "https://www.youtube.com/watch?app=desktop&v=$v",
            "https://youtu.be/$v",
            "https://youtu.be/$v?si=Zx_-1",
            "https://www.youtube.com/shorts/$v",
            "https://m.youtube.com/shorts/$v?feature=share",
            "https://www.youtube.com/embed/$v",
            "youtube.com/watch?v=$v",
            "HTTPS://YouTube.com/watch?v=$v",
        ).forEach { check(it, video) }
    }

    @Test
    fun `live links`() = check("https://www.youtube.com/live/$v?si=x", YouTubeLink(v))

    @Test
    fun `playlists`() {
        check("https://www.youtube.com/playlist?list=$list", YouTubeLink(null, list))
        check("https://music.youtube.com/playlist?list=$list&si=x", YouTubeLink(null, list))
        check("https://www.youtube.com/watch?v=$v&list=$list", YouTubeLink(v, list))
        check("https://youtu.be/$v?list=$list", YouTubeLink(v, list))
        check("https://www.youtube.com/watch?v=$v&list=$list&index=3", YouTubeLink(v, list, playlistIndex = 2))
    }

    @Test
    fun `mixes play only the shared video`() {
        check("https://www.youtube.com/watch?v=$v&list=RD$v&start_radio=1", YouTubeLink(v))
        check("https://www.youtube.com/watch?v=$v&list=RDMM&index=2", YouTubeLink(v))
        check("https://www.youtube.com/playlist?list=RD$v", YouTubeLink(v))
        check("https://music.youtube.com/playlist?list=RDAMVM$v", YouTubeLink(v))
    }

    @Test
    fun `private lists fall back to the video`() {
        check("https://www.youtube.com/watch?v=$v&list=WL&index=4", YouTubeLink(v))
        check("https://www.youtube.com/playlist?list=WL", YouTubeLink(null, "WL"))
    }

    @Test
    fun `timestamps`() {
        fun at(ms: Long) = YouTubeLink(v, startMs = ms)
        check("https://youtu.be/$v?t=90", at(90_000))
        check("https://youtu.be/$v?t=90s", at(90_000))
        check("https://www.youtube.com/watch?v=$v&t=1h2m3s", at(3_723_000))
        check("https://www.youtube.com/watch?v=$v&t=2m", at(120_000))
        check("https://www.youtube.com/watch?v=$v#t=1m30s", at(90_000))
        check("https://www.youtube.com/embed/$v?start=45", at(45_000))
        check("https://youtu.be/$v?t=0", at(0))
        check("https://youtu.be/$v?t=abc", YouTubeLink(v))
        check("https://youtu.be/$v?t=99999999999999999999", YouTubeLink(v))
        check("https://www.youtube.com/watch?v=$v&list=$list&t=30", YouTubeLink(v, list, startMs = 30_000))
    }

    @Test
    fun `links inside other text`() {
        check("Hør den her: https://youtu.be/$v. God, ikke?", YouTubeLink(v))
        check("(https://youtu.be/$v)", YouTubeLink(v))
        check("Title\nhttps://www.youtube.com/watch?v=$v\n", YouTubeLink(v))
        check("https://example.com/a https://youtu.be/$v https://youtu.be/aaaaaaaaaaa", YouTubeLink(v))
        // A channel can't be played, so the search goes on.
        check("https://www.youtube.com/@LofiGirl https://youtu.be/$v", YouTubeLink(v))
    }

    @Test
    fun `everything else is refused`() {
        listOf(
            "",
            "no link here",
            "https://vimeo.com/123456",
            "https://notyoutube.com/watch?v=$v",
            "https://evil.com/youtube.com/watch?v=$v",
            "https://youtube.com.evil.com/watch?v=$v",
            "https://evil.com/?u=youtube.com/watch?v=$v",
            "https://www.youtube.com/",
            "https://www.youtube.com/@LofiGirl",
            "https://www.youtube.com/watch?v=short",
            "https://www.youtube.com/watch?v=${v}toolong",
            "https://www.youtube.com/watch",
            "https://www.youtube.com/watch?v=%F0%9F%98%80",
        ).forEach { assertNull(it, LinkParser.parse(it)) }
    }
}
