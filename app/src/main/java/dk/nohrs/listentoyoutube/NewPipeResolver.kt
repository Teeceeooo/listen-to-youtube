package dk.nohrs.listentoyoutube

import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.Image
import org.schabi.newpipe.extractor.ListExtractor.InfoItemsPage
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.exceptions.AccountTerminatedException
import org.schabi.newpipe.extractor.exceptions.AgeRestrictedContentException
import org.schabi.newpipe.extractor.exceptions.ContentNotAvailableException
import org.schabi.newpipe.extractor.exceptions.GeographicRestrictionException
import org.schabi.newpipe.extractor.exceptions.PaidContentException
import org.schabi.newpipe.extractor.exceptions.PrivateContentException
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import org.schabi.newpipe.extractor.exceptions.SignInConfirmNotBotException
import org.schabi.newpipe.extractor.exceptions.YoutubeMusicPremiumContentException
import org.schabi.newpipe.extractor.localization.ContentCountry
import org.schabi.newpipe.extractor.localization.Localization
import org.schabi.newpipe.extractor.playlist.PlaylistExtractor
import org.schabi.newpipe.extractor.services.youtube.YoutubeParsingHelper
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.AudioTrackType
import org.schabi.newpipe.extractor.stream.DeliveryMethod
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import org.schabi.newpipe.extractor.stream.StreamType
import java.io.IOException
import java.io.InterruptedIOException
import java.util.Locale

/** The only class that knows NewPipeExtractor, so the engine can be replaced in one place. */
class NewPipeResolver(client: OkHttpClient = OkHttpClient()) : AudioResolver {

    init {
        // English answers, because the library recognises some errors by their English text.
        val country = Locale.getDefault().country.takeIf { it.length == 2 } ?: "DK"
        NewPipe.init(OkHttpDownloader(client), Localization("en", "GB"), ContentCountry(country))
        // Without this, YouTube answers with its consent page in the EU.
        YoutubeParsingHelper.setConsentAccepted(true)
    }

    override fun video(id: String, formatKey: String?): ResolvedVideo = translateErrors(id) {
        val extractor = ServiceList.YouTube.getStreamExtractor("https://www.youtube.com/watch?v=$id")
        extractor.fetchPage()
        val type = extractor.streamType
        val isLive = type == StreamType.LIVE_STREAM || type == StreamType.AUDIO_LIVE_STREAM
        val stream = if (isLive) null else pickAudio(extractor.audioStreams, id, formatKey)
        val hlsUrl = if (stream == null) extractor.hlsUrl else ""
        val source = when {
            stream != null -> AudioSource.Stream(stream.content, userAgentFor(stream.content), stream.formatKey())
            // Also covers a stream that ended moments ago and has no ordinary audio file yet.
            hlsUrl.isNotEmpty() -> AudioSource.Hls(hlsUrl, YoutubeParsingHelper.getVisionOsUserAgent(null), isLive)
            else -> throw ResolveException(Failure.BROKEN, id, BROKEN, IllegalStateException("No audio stream, type $type"))
        }
        ResolvedVideo(
            id = id,
            title = extractor.name,
            channel = runCatching { extractor.uploaderName }.getOrDefault(""),
            durationMs = extractor.length.takeIf { it > 0 && !isLive }?.times(1000),
            thumbnailUrl = runCatching { extractor.thumbnails }.getOrDefault(emptyList()).best(),
            source = source,
        )
    }

    override fun playlist(id: String): PlaylistPage = translateErrors(id) {
        val extractor = ServiceList.YouTube.getPlaylistExtractor("https://www.youtube.com/playlist?list=$id")
        extractor.fetchPage()
        page(id, extractor, extractor.name, runCatching { extractor.uploaderName }.getOrNull().orEmpty(), extractor.initialPage)
    }

    private fun page(
        id: String,
        extractor: PlaylistExtractor,
        title: String,
        channel: String,
        page: InfoItemsPage<StreamInfoItem>,
    ): PlaylistPage = PlaylistPage(
        title = title,
        channel = channel,
        items = page.items.mapNotNull { item ->
            LinkParser.parse(item.url)?.videoId?.let { videoId ->
                PlaylistItem(
                    videoId = videoId,
                    title = item.name.orEmpty(),
                    channel = item.uploaderName.orEmpty(),
                    durationMs = item.duration.takeIf { it > 0 }?.times(1000),
                    thumbnailUrl = item.thumbnails.best(),
                    isLive = item.streamType == StreamType.LIVE_STREAM || item.streamType == StreamType.AUDIO_LIVE_STREAM,
                )
            }
        },
        next = if (!page.hasNextPage()) null else {
            { translateErrors(id) { page(id, extractor, title, channel, extractor.getPage(page.nextPage)) } }
        },
    )

    private fun pickAudio(streams: List<AudioStream>, id: String, formatKey: String?): AudioStream? {
        val playable = streams.filter { it.isUrl && it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP }
        if (formatKey != null) {
            return playable.find { it.formatKey() == formatKey }
                ?: throw ResolveException(Failure.STREAM_CHANGED, id, "The audio stream has changed")
        }
        val original = playable.filter { it.audioTrackType == null || it.audioTrackType == AudioTrackType.ORIGINAL }
        return original.ifEmpty { playable }.maxByOrNull { it.averageBitrate }
    }

    private fun AudioStream.formatKey() = "$itag/${audioTrackId.orEmpty()}"

    private fun userAgentFor(url: String) =
        if (YoutubeParsingHelper.isVisionOsStreamingUrl(url)) YoutubeParsingHelper.getVisionOsUserAgent(null) else BROWSER

    /** Big enough for a lock screen, without fetching the largest picture on mobile data. */
    private fun List<Image>.best(): String? =
        (filter { it.width in 1..720 }.maxByOrNull { it.width } ?: firstOrNull())?.url

    private inline fun <T> translateErrors(id: String, block: () -> T): T = try {
        block()
    } catch (e: ResolveException) {
        throw e
    } catch (e: InterruptedIOException) {
        // Either a cancelled load or a timeout; the player only listens to the answer after a timeout.
        throw ResolveException(Failure.NETWORK, id, NO_CONNECTION, e)
    } catch (e: OutOfMemoryError) {
        throw e
    } catch (e: Throwable) {
        // Throwable, since Rhino can overflow the stack on a new player script. That must not crash the app.
        throw classify(id, e)
    }

    private fun classify(id: String, e: Throwable): ResolveException {
        val (failure, reason) = when (e) {
            is PrivateContentException -> Failure.UNAVAILABLE to "This is private"
            is AgeRestrictedContentException -> Failure.UNAVAILABLE to "This video is age-restricted and needs a login"
            is GeographicRestrictionException -> Failure.UNAVAILABLE to "This video is blocked in your country"
            is YoutubeMusicPremiumContentException -> Failure.UNAVAILABLE to "This needs YouTube Music Premium"
            is PaidContentException -> Failure.UNAVAILABLE to "This video is only for members or buyers"
            is AccountTerminatedException -> Failure.UNAVAILABLE to "The channel has been closed"
            is ContentNotAvailableException -> Failure.UNAVAILABLE to youTubesOwnReason(e)
            is SignInConfirmNotBotException, is ReCaptchaException ->
                Failure.BLOCKED to "YouTube is refusing requests from this network. Try again later or on another network."
            else ->
                if (generateSequence(e) { it.cause }.any { it is IOException }) Failure.NETWORK to NO_CONNECTION
                else Failure.BROKEN to BROKEN
        }
        return ResolveException(failure, id, reason, e)
    }

    /** The library wraps YouTube's text as `Got error ERROR: "This video is unavailable"`. */
    private fun youTubesOwnReason(e: Throwable): String =
        e.message?.substringAfter(": \"", "")?.substringBeforeLast('"')?.takeIf { it.isNotBlank() && it != "null" }
            ?: "This is not available"

    companion object {
        const val BROKEN = "YouTube changed something – the app needs an update"
        const val NO_CONNECTION = "No connection"
        const val BROWSER = "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:140.0) Gecko/20100101 Firefox/140.0"
    }
}

private class OkHttpDownloader(private val client: OkHttpClient) : Downloader() {
    override fun execute(request: Request): Response {
        if (request.url().contains("/youtubei/v1/next")) return emptyNext(request.url())
        val builder = okhttp3.Request.Builder()
            .url(request.url())
            .method(request.httpMethod(), request.dataToSend()?.toRequestBody())
            .header("User-Agent", NewPipeResolver.BROWSER)
        request.headers().forEach { (name, values) ->
            builder.removeHeader(name)
            values.forEach { builder.addHeader(name, it) }
        }
        client.newCall(builder.build()).execute().use { response ->
            if (response.code == 429) throw ReCaptchaException("HTTP 429", request.url())
            return Response(
                response.code,
                response.message,
                response.headers.toMultimap(),
                response.body.string(),
                response.request.url.toString(),
            )
        }
    }

    /**
     * The library always asks for related videos, likes and live chat too. That takes most of a second before the
     * sound can start, and nothing here uses it. The filler gets past the library's check for truncated answers.
     */
    private fun emptyNext(url: String) =
        Response(200, "OK", mapOf("content-type" to listOf("application/json; charset=UTF-8")), """{"filler":"${"-".repeat(60)}"}""", url)
}
