package dk.nohrs.listentoyoutube

import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.net.HttpURLConnection
import java.net.URI

/**
 * Checks the engine against the real YouTube: `gradlew testDebugUnitTest -Plive --tests "*LiveExtractionTest"`.
 * Run it first when playback stops working or before moving to a new NewPipeExtractor version.
 */
class LiveExtractionTest {
    private val resolver by lazy {
        // Shows where the time goes, since a link has to turn into sound within 5 seconds.
        NewPipeResolver(OkHttpClient.Builder().addInterceptor { chain ->
            val start = System.nanoTime()
            chain.proceed(chain.request()).also { println("${(System.nanoTime() - start) / 1_000_000} ms ${chain.request().url.encodedPath}") }
        }.build())
    }

    @Before
    fun onlyWhenAsked() = assumeTrue(System.getProperty("live") == "true")

    @Test
    fun `video gives audio bytes from start to end`() {
        val video = resolver.video("dQw4w9WgXcQ")
        println("$video")
        val source = video.source as AudioSource.Stream
        assertEquals(206, status(source, "bytes=0-99999"))
        // Late ranges are what YouTube refuses first when a token or signature is missing.
        assertEquals(206, status(source, "bytes=2500000-2600000"))
        assertEquals(source.formatKey, (resolver.video("dQw4w9WgXcQ", source.formatKey).source as AudioSource.Stream).formatKey)
    }

    @Test
    fun `long video is sent faster than it plays`() {
        val source = resolver.video("L_LUpnjgPso").source as AudioSource.Stream
        val c = URI(source.url).toURL().openConnection() as HttpURLConnection
        c.setRequestProperty("User-Agent", source.userAgent)
        // The same kind of request as ChunkedDataSource. An open-ended one gives 8 kB/s.
        c.setRequestProperty("Range", "bytes=300000000-301048575")
        val start = System.nanoTime()
        val bytes = c.inputStream.use { it.readBytes().size }
        val kBps = bytes / ((System.nanoTime() - start) / 1_000_000)
        println("$kBps kB/s")
        assertTrue("$kBps kB/s", kBps > 60)
    }

    @Test
    fun `playlist gives its videos page by page`() {
        val first = resolver.playlist("PLFgquLnL59alCl_2TQvOiD5Vgm1hCaGSI")
        println("${first.title} / ${first.channel}: ${first.items.size} items, more=${first.next != null}")
        println(first.items.take(3))
        assertTrue(first.items.isNotEmpty())
        first.next?.let { assertTrue(it().items.isNotEmpty()) }
    }

    @Test
    fun `livestream gives an HLS address`() {
        // A news channel is always on air, but its video id changes.
        val page = URI("https://www.youtube.com/@SkyNews/live").toURL().openConnection()
        page.setRequestProperty("User-Agent", NewPipeResolver.BROWSER)
        page.setRequestProperty("Cookie", "SOCS=CAISAiAD")
        val html = page.getInputStream().bufferedReader().readText()
        val live = resolver.video(LinkParser.parse(html.substringAfter("rel=\"canonical\" href="))!!.videoId!!)
        println("$live")
        val source = live.source as AudioSource.Hls
        assertTrue(source.isLive)
        assertEquals(200, status(source, null))
    }

    @Test
    fun `missing video gives YouTube's reason`() {
        val e = runCatching { resolver.video("aaaaaaaaaaa") }.exceptionOrNull() as ResolveException
        println("${e.failure}: ${e.reason}")
        assertEquals(Failure.UNAVAILABLE, e.failure)
        assertNotNull(e.cause)
    }

    private fun status(source: AudioSource, range: String?): Int {
        val c = URI(source.url).toURL().openConnection() as HttpURLConnection
        c.setRequestProperty("User-Agent", source.userAgent)
        range?.let { c.setRequestProperty("Range", it) }
        return c.responseCode.also { println("HTTP $it, ${c.contentType}, ${c.getHeaderField("Content-Range")}") }
    }
}
