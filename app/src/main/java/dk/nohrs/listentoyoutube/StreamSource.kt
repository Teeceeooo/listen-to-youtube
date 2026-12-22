package dk.nohrs.listentoyoutube

import android.net.Uri
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.annotation.VisibleForTesting
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy.LoadErrorInfo
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.CountDownLatch

/** The video turned out to need HLS instead of a single file, so the player item has to be replaced. */
class HlsStreamException(val video: ResolvedVideo) : IOException("${video.id} is an HLS stream")

/**
 * Feeds the player from placeholders such as `listen://video/dQw4w9WgXcQ`. The real address is looked up when the
 * player opens the video, only lives in memory, and is looked up again when YouTube has let it expire.
 *
 * @param onResolved called on a loading thread with each newly found video
 * @param onNetworkTrouble called on a loading thread each time a load fails for lack of connection
 */
@OptIn(UnstableApi::class)
class StreamSource(
    private val resolver: AudioResolver,
    private val onResolved: (ResolvedVideo) -> Unit,
    private val onNetworkTrouble: () -> Unit,
) {
    private val resolved = HashMap<String, ResolvedVideo>()
    private val formats = HashMap<String, String>()
    private val refusals = HashMap<String, Int>()

    /** When playback ran out of buffered sound ([SystemClock.elapsedRealtime]), or 0 while it has some. */
    @Volatile
    var stalledSinceMs = 0L

    /** The error that last ended a load, and the video it belongs to. That may be the next one in a playlist. */
    @Volatile
    var lastFatal: Pair<IOException, String?>? = null
        private set

    @Volatile
    private var hlsUserAgent: String? = null

    val dataSourceFactory: DataSource.Factory =
        DefaultHttpDataSource.Factory().let { http -> ResolvingDataSource.Factory({ ChunkedDataSource(http.createDataSource()) }, ::resolve) }

    val errorPolicy = object : DefaultLoadErrorHandlingPolicy() {
        // This policy alone decides when to stop. The player then plays out its buffer before it reports the error.
        override fun getMinimumLoadableRetryCount(dataType: Int) = Int.MAX_VALUE

        override fun getRetryDelayMsFor(info: LoadErrorInfo): Long {
            val id = videoId(info.loadEventInfo.dataSpec.uri)
            val delay = retryDelay(info, id)
            if (delay == C.TIME_UNSET) lastFatal = info.exception to id
            return delay
        }

        private fun retryDelay(info: LoadErrorInfo, id: String?): Long {
            val e = info.exception
            return when {
                isNetworkError(e) -> {
                    onNetworkTrouble()
                    val stalled = stalledSinceMs
                    if (stalled != 0L && SystemClock.elapsedRealtime() - stalled > networkPatienceMs) C.TIME_UNSET
                    else NETWORK_RETRY_MS
                }
                e is ResolveException || e is HlsStreamException -> C.TIME_UNSET
                id != null && httpStatus(e) in ADDRESS_REFUSED -> {
                    forgetAddress(id)
                    if (countRefusal(id, info.errorCount) <= MAX_NEW_ADDRESSES) 0 else C.TIME_UNSET
                }
                info.errorCount > DEFAULT_MIN_LOADABLE_RETRY_COUNT -> C.TIME_UNSET
                else -> super.getRetryDelayMsFor(info)
            }
        }
    }

    /** Makes the next load of [id] fetch a new address for the same encoding. */
    fun forgetAddress(id: String): Unit = synchronized(this) { resolved.remove(id) }

    /** Also lets go of the encoding, for when the player starts the file from scratch. */
    fun forget(id: String): Unit = synchronized(this) {
        resolved.remove(id)
        formats.remove(id)
    }

    fun forgetAll(): Unit = synchronized(this) {
        resolved.clear()
        formats.clear()
        refusals.clear()
    }

    private fun resolve(spec: DataSpec): DataSpec {
        if (spec.uri == WAITING) waitForReplacement()
        val id = videoId(spec.uri)
            ?: return hlsUserAgent?.let { spec.withAdditionalHeaders(mapOf("User-Agent" to it)) } ?: spec
        val (known, format) = synchronized(this) { resolved[id] to formats[id] }
        val video = known ?: resolver.video(id, format).also {
            synchronized(this) {
                resolved[id] = it
                (it.source as? AudioSource.Stream)?.let { s -> formats[id] = s.formatKey }
            }
            onResolved(it)
        }
        return when (val source = video.source) {
            is AudioSource.Stream -> spec.buildUpon()
                .setUri(source.url)
                .setHttpRequestHeaders(mapOf("User-Agent" to source.userAgent))
                .setCustomData(ChunkedDataSource.CHUNKED)
                .build()
            is AudioSource.Hls -> {
                hlsUserAgent = source.userAgent
                throw HlsStreamException(video)
            }
        }
    }

    private fun waitForReplacement(): Nothing = try {
        CountDownLatch(1).await()
        error("Never released")
    } catch (e: InterruptedException) {
        throw InterruptedIOException()
    }

    /** Counts refusals in a row; the player restarts [errorCount] at 1 once data has come through. */
    private fun countRefusal(id: String, errorCount: Int): Int = synchronized(this) {
        val count = if (errorCount <= 1) 1 else (refusals[id] ?: 0) + 1
        refusals[id] = count
        count
    }

    companion object {
        /** How long to keep trying without a connection once there is no more buffered sound. */
        @VisibleForTesting
        @Volatile
        var networkPatienceMs = 120_000L

        private const val SCHEME = "listen"
        private const val NETWORK_RETRY_MS = 2_000L
        private const val MAX_NEW_ADDRESSES = 2
        private val ADDRESS_REFUSED = setOf(403, 404, 410)

        /** An item that loads until another one takes its place, for while a playlist is being looked up. */
        val WAITING: Uri = Uri.parse("$SCHEME://waiting")

        fun placeholder(videoId: String): Uri = Uri.parse("$SCHEME://video/$videoId")

        private fun videoId(uri: Uri): String? = if (uri.scheme == SCHEME) uri.lastPathSegment else null

        fun httpStatus(e: Throwable): Int? =
            e.causes().filterIsInstance<HttpDataSource.InvalidResponseCodeException>().firstOrNull()?.responseCode

        fun isNetworkError(e: Throwable): Boolean {
            e.causes().filterIsInstance<ResolveException>().firstOrNull()?.let { return it.failure == Failure.NETWORK }
            return httpStatus(e) == null &&
                e.causes().any { it is HttpDataSource.HttpDataSourceException && it !is HttpDataSource.InvalidContentTypeException }
        }
    }
}

fun Throwable.causes(): Sequence<Throwable> = generateSequence(this) { it.cause }
