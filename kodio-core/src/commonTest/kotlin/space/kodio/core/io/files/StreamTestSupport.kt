package space.kodio.core.io.files

import kotlin.test.assertTrue
import kotlinx.coroutines.flow.toList
import kotlinx.io.Buffer
import kotlinx.io.IOException
import kotlinx.io.RawSource
import space.kodio.core.AudioFlow

/** A source over [bytes], served at most [maxRead] bytes per read, that records whether it was closed. */
internal class TrackingSource(private val bytes: ByteArray, private val maxRead: Int) : RawSource {
    private var pos = 0
    var closed = false
        private set

    override fun readAtMostTo(sink: Buffer, byteCount: Long): Long {
        if (pos == bytes.size) return -1
        val n = minOf(byteCount, (bytes.size - pos).toLong(), maxRead.toLong()).toInt()
        sink.write(bytes, pos, pos + n)
        pos += n
        return n.toLong()
    }

    override fun close() {
        closed = true
    }
}

/**
 * Serves [bytes] up to [failAt], at most [maxRead] bytes per read, then fails with an [IOException]
 * as a broken connection or device would.
 */
internal class FailingSource(
    private val bytes: ByteArray,
    private val failAt: Int,
    private val maxRead: Int = Int.MAX_VALUE,
) : RawSource {
    private var pos = 0

    override fun readAtMostTo(sink: Buffer, byteCount: Long): Long {
        if (pos >= failAt) throw IOException("read failed at $pos")
        val n = minOf(byteCount, (failAt - pos).toLong(), maxRead.toLong()).toInt()
        sink.write(bytes, pos, pos + n)
        pos += n
        return n.toLong()
    }

    override fun close() = Unit
}

/** [chunks] joined into one array. */
internal fun concat(chunks: List<ByteArray>): ByteArray {
    val out = ByteArray(chunks.sumOf { it.size })
    var p = 0
    for (c in chunks) {
        c.copyInto(out, p)
        p += c.size
    }
    return out
}

/** Collects the flow's PCM, checking that every chunk is non-empty and holds whole sample frames. */
internal suspend fun AudioFlow.pcm(): ByteArray {
    val chunks = toList()
    assertTrue(chunks.all { it.isNotEmpty() && it.size % format.bytesPerFrame == 0 }, "chunks must hold whole sample frames")
    return concat(chunks)
}

/** Collects [flow] until it ends or fails; returns the bytes and the failure, if any. */
internal suspend fun collectUntilFailure(flow: AudioFlow): Pair<ByteArray, Throwable?> {
    val chunks = ArrayList<ByteArray>()
    val failure = runCatching { flow.collect { chunks += it } }.exceptionOrNull()
    return concat(chunks) to failure
}
