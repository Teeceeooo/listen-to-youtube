package dk.nohrs.listentoyoutube

import android.content.ComponentName
import android.content.Intent
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.Util
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dk.nohrs.listentoyoutube.PlaybackService.Companion.toBundle
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/** The rows of the error table in docs/SPEC.md, played by the real service from [FakeYouTube]. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@RunWith(AndroidJUnit4::class)
class PlaybackServiceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val youTube = FakeYouTube()
    private lateinit var controller: MediaController
    private val played = CopyOnWriteArrayList<String>()

    @Before
    fun connect() {
        // The service can outlive a test, so it always asks the current fake.
        current = youTube
        PlaybackService.engine = {
            object : AudioResolver {
                override fun video(id: String, formatKey: String?) = current.video(id, formatKey)
                override fun playlist(id: String) = current.playlist(id)
            }
        }
        // Android only lets an app take the sound while it is visible or already playing.
        context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        instrumentation.waitForIdleSync()
        val token = SessionToken(context, ComponentName(context, PlaybackService::class.java))
        controller = MediaController.Builder(context, token).setApplicationLooper(context.mainLooper).buildAsync().get(10, TimeUnit.SECONDS)
        onMain {
            HistoryStore.get(context).clear()
            controller.addListener(object : Player.Listener {
                override fun onIsPlayingChanged(isPlaying: Boolean) = note()
                override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) = note()
                private fun note() {
                    val id = controller.currentMediaItem?.mediaId ?: return
                    if (controller.isPlaying && played.lastOrNull() != id) played += id
                }
            })
        }
    }

    @After
    fun disconnect() {
        onMain {
            controller.pause()
            controller.release()
        }
        youTube.close()
        StreamSource.networkPatienceMs = 120_000
        Thread.sleep(300)
    }

    @Test
    fun anExpiredAddressIsReplacedWithoutTheListenerNoticing() {
        youTube.videos["long"] = FakeYouTube.Video(seconds = 300)
        youTube.expireAfterBytes = 100 * FakeYouTube.BYTES_PER_SECOND
        open(YouTubeLink("long"))
        waitUntil { isPlaying }
        onMain { controller.seekTo(95_000) }
        waitUntil(20) { isPlaying && currentPosition > 101_000 }
        assertTrue("${youTube.lookups}", youTube.lookups.size >= 2)
        assertNull(notice())
    }

    @Test
    fun aLongFileArrivesFasterThanItPlays() {
        youTube.videos["long"] = FakeYouTube.Video(seconds = 300)
        // Starts just before the end of a chunk, so the next one has to be asked for.
        val chunkEndMs = ChunkedDataSource.CHUNK_BYTES * 1000 / FakeYouTube.BYTES_PER_SECOND
        open(YouTubeLink("long", startMs = chunkEndMs - 3_000))
        waitUntil { isPlaying }
        waitUntil { bufferedPosition > chunkEndMs + 30_000 }
        waitUntil { isPlaying && currentPosition > chunkEndMs + 1_000 }
        onMain { controller.seekTo(297_000) }
        waitUntil { playbackState == Player.STATE_ENDED }
        assertEquals(1, youTube.lookups.size)
        assertNull(notice())
    }

    @Test
    fun twoNewAddressesAreTriedBeforeGivingUp() {
        youTube.videos["a"] = FakeYouTube.Video()
        youTube.refuseAll = true
        open(YouTubeLink("a"))
        waitForNotice("HTTP 403")
        assertEquals(3, youTube.lookups.size)
        // It was found, so it stays on the screen and can be tried again.
        onMain { assertEquals("a", controller.currentMediaItem?.mediaId) }
        onMain { assertFalse(controller.playWhenReady) }
    }

    @Test
    fun aPrivateVideoInAPlaylistIsSkipped() {
        playlist("one", "private", "three", "four", "five")
        youTube.videos["private"] = FakeYouTube.Video(failure = Failure.UNAVAILABLE)
        open(YouTubeLink(null, "PL"))
        waitUntil(30) { playbackState == Player.STATE_ENDED }
        assertEquals(listOf("one", "three", "four", "five"), played)
        assertTrue(notice()!!.text, notice()!!.text.contains("Skipped “Title private”"))
        val line = HistoryStore.get(context).entries.value.single()
        assertEquals("List PL", line.playlistTitle)
        assertEquals(YouTubeLink(null, "PL"), line.toLink())
    }

    @Test
    fun aPlaylistStopsAfterThreeFailuresInARow() {
        playlist("one", "x1", "x2", "x3", "five")
        listOf("x1", "x2", "x3").forEach { youTube.videos[it] = FakeYouTube.Video(failure = Failure.UNAVAILABLE) }
        open(YouTubeLink(null, "PL"))
        waitForNotice("Stopped after 3")
        assertEquals(listOf("one"), played)
        onMain { assertFalse(controller.playWhenReady) }
    }

    @Test
    fun aLivestreamInAPlaylistIsSkipped() {
        playlist("one", "live", "three")
        youTube.videos["live"] = FakeYouTube.Video(live = true)
        open(YouTubeLink(null, "PL"))
        waitUntil(20) { playbackState == Player.STATE_ENDED }
        assertEquals(listOf("one", "three"), played)
    }

    @Test
    fun theSharedVideoStartsAtOnceAndTheListGrowsAroundIt() {
        playlist("one", "two", "three", "four", "five")
        youTube.videos["three"] = FakeYouTube.Video(seconds = 60)
        youTube.playlistDelayMs = 3_000
        open(YouTubeLink("three", "PL"))
        waitUntil { isPlaying && mediaItemCount == 1 }
        waitUntil { mediaItemCount == 5 && currentMediaItemIndex == 2 && isPlaying }
        onMain { controller.seekToNext() }
        waitUntil { currentMediaItem?.mediaId == "four" && isPlaying }
    }

    @Test
    fun aSharedVideoThatFailsGoesOnWhenTheListArrives() {
        playlist("one", "gone", "three")
        youTube.videos["gone"] = FakeYouTube.Video(failure = Failure.UNAVAILABLE)
        youTube.playlistDelayMs = 2_000
        open(YouTubeLink("gone", "PL"))
        waitUntil { currentMediaItem?.mediaId == "three" && isPlaying }
        assertTrue(notice()!!.text.contains("Skipped"))
    }

    @Test
    fun aShortLossOfNetworkOnlyInterrupts() {
        youTube.videos["a"] = FakeYouTube.Video(seconds = 60)
        youTube.dropAfterBytes = 5 * FakeYouTube.BYTES_PER_SECOND
        open(YouTubeLink("a"))
        waitUntil { isPlaying }
        waitForNotice("Trying again", seconds = 20)
        onMain { assertTrue("${controller.currentPosition}", controller.currentPosition > 3_000) }
        youTube.dropAfterBytes = Int.MAX_VALUE
        youTube.offline = false
        waitUntil(15) { isPlaying && currentPosition > 6_000 }
        assertNull(notice())
    }

    @Test
    fun aLongLossOfNetworkPausesInPlace() {
        StreamSource.networkPatienceMs = 4_000
        youTube.videos["a"] = FakeYouTube.Video(seconds = 60)
        youTube.dropAfterBytes = 5 * FakeYouTube.BYTES_PER_SECOND
        open(YouTubeLink("a"))
        waitForNotice("Playback is paused", seconds = 25)
        val paused = onMain { assertFalse(controller.playWhenReady); controller.currentPosition }
        assertTrue("$paused", paused in 3_000..5_500)
        youTube.dropAfterBytes = Int.MAX_VALUE
        youTube.offline = false
        onMain { Util.handlePlayPauseButtonAction(controller) }
        waitUntil { isPlaying && currentPosition >= paused }
        assertNull(notice())
    }

    @Test
    fun aBrokenEngineAsksForAnUpdateWithDetails() {
        youTube.videos["a"] = FakeYouTube.Video(failure = Failure.BROKEN)
        open(YouTubeLink("a"))
        waitForNotice("Reason BROKEN")
        waitUntil { mediaItemCount == 0 }
        val details = notice()!!.details
        assertNotNull(details)
        assertTrue(details!!, details.contains("NewPipeExtractor v") && details.contains("IllegalStateException: engine"))
    }

    @Test
    fun aNewLinkTakesOverAndTheOldOneContinuesFromTheList() {
        youTube.videos["old"] = FakeYouTube.Video(seconds = 100)
        youTube.videos["new"] = FakeYouTube.Video(seconds = 100)
        open(YouTubeLink("old", startMs = 30_000))
        waitUntil { isPlaying && currentPosition > 31_000 }
        open(YouTubeLink("new"))
        waitUntil { isPlaying && currentMediaItem?.mediaId == "new" }
        val history = HistoryStore.get(context).entries
        assertEquals(listOf("new", "old"), history.value.map { it.key })
        onMain { assertTrue(controller.currentPosition < 5_000) }
        open(history.value[1].toLink())
        waitUntil { isPlaying && currentMediaItem?.mediaId == "old" && currentPosition > 31_000 }
        assertEquals(listOf("old", "new"), history.value.map { it.key })
    }

    @Test
    fun aRemovedLineStaysRemovedWhileItsVideoPlays() {
        youTube.videos["a"] = FakeYouTube.Video(seconds = 60)
        open(YouTubeLink("a"))
        waitUntil { isPlaying }
        onMain {
            HistoryStore.get(context).remove("a")
            controller.pause()
        }
        waitUntil { !isPlaying }
        Thread.sleep(300)
        assertTrue(HistoryStore.get(context).entries.value.isEmpty())
    }

    @Test
    fun previousAndNextOnlyExistInPlaylists() {
        playlist("one", "two", "three")
        youTube.videos["one"] = FakeYouTube.Video(seconds = 60)
        open(YouTubeLink("one"))
        waitUntil { isPlaying && !isCommandAvailable(Player.COMMAND_SEEK_TO_NEXT) && !isCommandAvailable(Player.COMMAND_SEEK_TO_PREVIOUS) }
        open(YouTubeLink("one", "PL"))
        waitUntil { isPlaying && isCommandAvailable(Player.COMMAND_SEEK_TO_NEXT) && isCommandAvailable(Player.COMMAND_SEEK_TO_PREVIOUS) }
        onMain { assertFalse(controller.isCommandAvailable(Player.COMMAND_CHANGE_MEDIA_ITEMS)) }
    }

    private companion object {
        @Volatile
        lateinit var current: FakeYouTube
    }

    private fun playlist(vararg ids: String) {
        youTube.playlists["PL"] = ids.toList()
        ids.forEach { youTube.videos[it] = FakeYouTube.Video() }
    }

    private fun open(link: YouTubeLink) {
        onMain { controller.sendCustomCommand(PlaybackService.OPEN, link.toBundle()) }
    }

    private fun notice() = PlaybackStatus.notice.value

    private fun waitForNotice(text: String, seconds: Int = 15) = waitUntil(seconds) { notice()?.text?.contains(text) == true }

    private fun waitUntil(seconds: Int = 12, condition: MediaController.() -> Boolean) {
        val end = System.nanoTime() + seconds * 1_000_000_000L
        while (System.nanoTime() < end) {
            if (onMain { controller.condition() }) return
            Thread.sleep(50)
        }
        val state = onMain { "item=${controller.currentMediaItem?.mediaId} state=${controller.playbackState} playing=${controller.isPlaying} at=${controller.currentPosition} of ${controller.duration.takeIf { it != C.TIME_UNSET }}" }
        throw AssertionError("Timed out: $state notice=${notice()} played=$played lookups=${youTube.lookups}")
    }

    private fun <T> onMain(block: () -> T): T {
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(block) }
        return result!!.getOrThrow()
    }
}
