package space.kodio.core.io.files.flac

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.io.Buffer
import kotlinx.io.RawSource
import kotlinx.io.buffered

/**
 * The streaming header read of a source that never ends (JVM only, where passing the 2 GiB of
 * metadata takes about 0.1 s).
 */
class FlacStreamHeaderBoundTest {

    /**
     * `fLaC` and a STREAMINFO block that is not last, then non-last 16 MiB PADDING blocks without
     * end. Reading more than [limit] bytes fails the test, instead of hanging it.
     */
    private class EndlessPadding(private val limit: Long) : RawSource {
        private val prefix = FlacFixtures.tinyFlac().copyOf(4 + 4 + 34)
        private val blockHeader = byteArrayOf(1, -1, -1, -1)
        private val period = blockHeader.size + 0xFFFFFFL
        private val zeros = ByteArray(1 shl 16)
        private var delivered = 0L

        override fun readAtMostTo(sink: Buffer, byteCount: Long): Long {
            if (delivered >= limit) throw AssertionError("read $delivered bytes of metadata without stopping")
            val n: Int
            if (delivered < prefix.size) {
                n = minOf(byteCount, prefix.size - delivered).toInt()
                sink.write(prefix, delivered.toInt(), delivered.toInt() + n)
            } else {
                val at = (delivered - prefix.size) % period
                if (at < blockHeader.size) {
                    n = minOf(byteCount, blockHeader.size - at).toInt()
                    sink.write(blockHeader, at.toInt(), at.toInt() + n)
                } else {
                    n = minOf(byteCount, period - at, zeros.size.toLong()).toInt()
                    sink.write(zeros, 0, n)
                }
            }
            delivered += n
            return n.toLong()
        }

        override fun close() = Unit
    }

    @Test
    fun endlessMetadataStopsAtTwoGibibytes() {
        val source = EndlessPadding(limit = (1L shl 31) + (32L shl 20))
        val e = assertFailsWith<FlacFormatException> { readFlacStreamHeader(source.buffered()) }
        assertEquals("FLAC metadata is larger than 2 GiB", e.message)
    }
}
