package dk.nohrs.listentoyoutube

import java.io.BufferedReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/** An engine and a server in one, which can fail in the ways YouTube and mobile networks do. */
class FakeYouTube : AudioResolver {
    class Video(val seconds: Int = 2, val failure: Failure? = null, val live: Boolean = false)

    val videos = ConcurrentHashMap<String, Video>()
    val playlists = ConcurrentHashMap<String, List<String>>()

    /** Every address handed out, in order. */
    val lookups = CopyOnWriteArrayList<String>()

    @Volatile var offline = false

    /** Refuse every address, as when YouTube blocks the client. */
    @Volatile var refuseAll = false

    /** Cut the connection once an address has given this many bytes, and treat the address as expired from then on. */
    @Volatile var expireAfterBytes = Int.MAX_VALUE

    /** Go offline once this many bytes of a file have been sent. */
    @Volatile var dropAfterBytes = Int.MAX_VALUE

    @Volatile var playlistDelayMs = 0L

    private val sent = ConcurrentHashMap<String, Int>()
    private val expired = ConcurrentHashMap.newKeySet<String>()
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))

    init {
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                thread(isDaemon = true) { runCatching { socket.use(::serve) } }
            }
        }
    }

    fun close() = server.close()

    override fun video(id: String, formatKey: String?): ResolvedVideo {
        if (offline) throw ResolveException(Failure.NETWORK, id, "No connection")
        lookups += id
        val video = videos[id] ?: Video(failure = Failure.UNAVAILABLE)
        video.failure?.let { throw ResolveException(it, id, "Reason $it", IllegalStateException("engine")) }
        val url = "http://127.0.0.1:${server.localPort}/$id/${lookups.size}"
        return ResolvedVideo(
            id, "Title $id", "Channel", video.seconds * 1000L, null,
            if (video.live) AudioSource.Hls(url, "test", isLive = true) else AudioSource.Stream(url, "test", "wav"),
        )
    }

    override fun playlist(id: String): PlaylistPage {
        Thread.sleep(playlistDelayMs)
        // Two to a page, so paging is always part of the test.
        val pages = playlists.getValue(id).map { PlaylistItem(it, "Title $it", "Channel", 2000, null, false) }.chunked(2)
        fun page(i: Int): PlaylistPage = PlaylistPage("List $id", "Channel", pages[i], if (i == pages.lastIndex) null else ({ page(i + 1) }))
        return page(0)
    }

    private fun serve(socket: Socket) {
        val reader: BufferedReader = socket.getInputStream().bufferedReader()
        val path = reader.readLine().split(' ')[1]
        var from = 0
        var to = Int.MAX_VALUE
        while (true) {
            val line = reader.readLine() ?: return
            if (line.isEmpty()) break
            if (line.startsWith("Range:", ignoreCase = true)) {
                from = line.substringAfter("bytes=").substringBefore('-').toInt()
                to = line.substringAfterLast('-').toIntOrNull()?.plus(1) ?: Int.MAX_VALUE
            }
        }
        if (offline) return
        val out = socket.getOutputStream()
        if (refuseAll || path in expired) {
            out.write("HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
            return
        }
        val file = wav(videos.getValue(path.split('/')[1]).seconds)
        val isOpenEnded = to == Int.MAX_VALUE
        to = minOf(to, file.size)
        val left = expireAfterBytes.toLong() - (sent[path] ?: 0)
        val end = minOf(to.toLong(), from + left, dropAfterBytes.toLong()).toInt()
        out.write(
            ("HTTP/1.1 206 Partial Content\r\nContent-Type: audio/wav\r\nContent-Length: ${to - from}\r\n" +
                "Content-Range: bytes $from-${to - 1}/${file.size}\r\nConnection: close\r\n\r\n").toByteArray(),
        )
        if (isOpenEnded) {
            // As YouTube does it: half the speed of the sound.
            for (at in from until end step FakeYouTube.BYTES_PER_SECOND / 2) {
                out.write(file, at, minOf(FakeYouTube.BYTES_PER_SECOND / 2, end - at))
                out.flush()
                Thread.sleep(1_000)
            }
        } else if (end > from) {
            out.write(file, from, end - from)
        }
        out.flush()
        sent.merge(path, (end - from).coerceAtLeast(0), Int::plus)
        if (end < to) {
            if (end == dropAfterBytes) offline = true else expired += path
        }
    }

    companion object {
        const val BYTES_PER_SECOND = 16_000

        private fun wav(seconds: Int): ByteArray {
            val data = seconds * BYTES_PER_SECOND
            return ByteBuffer.allocate(44 + data).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("RIFF".toByteArray()).putInt(36 + data).put("WAVEfmt ".toByteArray())
                putInt(16).putShort(1).putShort(1).putInt(8_000).putInt(BYTES_PER_SECOND).putShort(2).putShort(16)
                put("data".toByteArray()).putInt(data)
            }.array()
        }
    }
}
