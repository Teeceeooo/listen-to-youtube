package dk.nohrs.listentoyoutube

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import java.io.EOFException

/**
 * Reads a file as a row of requests for 1 MB each. YouTube sends at about 8 kB/s, slower than the sound plays, when a
 * request is open-ended or very large, but at full speed when it asks for a limited range.
 *
 * Only affects requests marked with [CHUNKED]; everything else goes straight through.
 */
@OptIn(UnstableApi::class)
class ChunkedDataSource(private val upstream: DataSource) : DataSource by upstream {
    private var spec: DataSpec? = null
    private var position = 0L

    /** The first byte not to read, or [Long.MAX_VALUE] while the size of the file is unknown. */
    private var end = 0L
    private var leftInChunk = 0L

    override fun open(dataSpec: DataSpec): Long {
        if (dataSpec.customData !== CHUNKED) {
            spec = null
            return upstream.open(dataSpec)
        }
        spec = dataSpec
        position = dataSpec.position
        end = if (dataSpec.length == C.LENGTH_UNSET.toLong()) Long.MAX_VALUE else position + dataSpec.length
        openChunk(dataSpec)
        return if (end == Long.MAX_VALUE) C.LENGTH_UNSET.toLong() else (end - position).coerceAtLeast(0)
    }

    private fun openChunk(whole: DataSpec) {
        leftInChunk = minOf(CHUNK_BYTES, end - position)
        upstream.open(whole.buildUpon().setPosition(position).setLength(leftInChunk).build())
        fileSize()?.let { end = minOf(end, it) }
        leftInChunk = minOf(leftInChunk, end - position)
    }

    /** From `Content-Range: bytes 0-1048575/3433755`. */
    private fun fileSize(): Long? = upstream.responseHeaders.entries
        .firstOrNull { (name, _) -> name.equals("Content-Range", ignoreCase = true) }
        ?.value?.firstOrNull()?.substringAfterLast('/')?.toLongOrNull()

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val whole = spec ?: return upstream.read(buffer, offset, length)
        if (length == 0) return 0
        if (position >= end) return C.RESULT_END_OF_INPUT
        if (leftInChunk <= 0) {
            upstream.close()
            openChunk(whole)
            if (position >= end) return C.RESULT_END_OF_INPUT
        }
        val count = upstream.read(buffer, offset, minOf(length.toLong(), leftInChunk).toInt())
        if (count == C.RESULT_END_OF_INPUT) {
            if (end == Long.MAX_VALUE) return count
            throw EOFException("The connection ended at $position of $end")
        }
        position += count
        leftInChunk -= count
        return count
    }

    override fun close() {
        spec = null
        upstream.close()
    }

    companion object {
        /** About a minute of sound. */
        const val CHUNK_BYTES = 1L shl 20

        val CHUNKED = Any()
    }
}
