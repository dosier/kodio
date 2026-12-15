package space.kodio.core.transport

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import space.kodio.core.AudioFormat
import space.kodio.core.Channels
import space.kodio.core.Endianness
import space.kodio.core.IntBitDepth
import space.kodio.core.PlaybackBufferConfig
import space.kodio.core.SampleEncoding
import space.kodio.core.SampleLayout
import space.kodio.core.SeekResult
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Ingest backpressure on a ring: known-finite content over the growable cap must
 * play from offset 0 with every byte, while live content keeps evict-oldest.
 *
 * 8 kHz mono 16-bit: 16 bytes per millisecond. Ring capacity is 64 bytes (4 ms).
 */
class TransportBackpressureTest {

    private val format = AudioFormat(
        sampleRate = 8_000,
        channels = Channels.Mono,
        encoding = SampleEncoding.PcmInt(
            bitDepth = IntBitDepth.Sixteen,
            endianness = Endianness.Little,
            layout = SampleLayout.Interleaved,
            signed = true,
        ),
    )

    private val capacity = 64L
    private val total = 256
    private val config = PlaybackBufferConfig(maxBytes = capacity, maxDuration = 60.seconds)

    /** Byte expected at absolute media offset [i]. */
    private fun expected(i: Long): Byte = (i % 251).toByte()

    private fun pattern(from: Long, length: Int) = ByteArray(length) { expected(from + it) }

    private fun controller(knownByteCount: Long?): Pair<TransportController, FakeAudioSink> {
        val buffer = PlaybackBuffer(format, knownByteCount = knownByteCount, config = config)
        val sink = FakeAudioSink()
        return TransportController(buffer, sink, config, knownByteCount) to sink
    }

    /** Ingests the whole pattern in 48-byte chunks (not a divisor of the capacity). */
    private fun CoroutineScope.ingest(transport: TransportController): Job = launch {
        var offset = 0L
        while (offset < total) {
            val n = minOf(48, total - offset.toInt())
            transport.appendAwaitingSpace(pattern(offset, n))
            offset += n
        }
        transport.markIngestComplete()
    }

    /** Feeds until EOS, letting ingest run between reads. */
    private fun TestScope.drain(transport: TransportController) {
        var idle = 0
        while (true) {
            runCurrent()
            when (transport.feed(16)) {
                -1 -> return
                0 -> check(++idle < 1_000) { "feed stalled at cursor ${transport.readCursor}" }
                else -> idle = 0
            }
        }
    }

    private fun FakeAudioSink.assertContiguousFrom(start: Long, epoch: Long, end: Long = total.toLong()) {
        val events = writesAtEpoch(epoch)
        assertEquals(start, events.first().mediaByteOffset, "first write offset")
        var next = start
        for (e in events) {
            assertEquals(next, e.mediaByteOffset, "gap or overlap in sink writes")
            assertContentEquals(pattern(e.mediaByteOffset, e.bytes.size), e.bytes, "corrupt bytes at ${e.mediaByteOffset}")
            next += e.bytes.size
        }
        assertEquals(end, next, "sink must receive every byte up to $end")
    }

    @Test
    fun finiteOverCap_ingestWaitsForReader_everyByteFromZero() = runTest {
        val (transport, sink) = controller(knownByteCount = total.toLong())
        assertTrue(transport.hasBackpressure)

        val job = ingest(transport)
        runCurrent()
        assertEquals(capacity, transport.buffer.writePosition, "ingest fills the ring, then waits")
        assertTrue(job.isActive, "ingest is suspended, not finished")
        assertEquals(0L until capacity, transport.buffer.bufferedRange)

        drain(transport)
        job.join()
        sink.assertContiguousFrom(0L, epoch = 0L)
    }

    @Test
    fun seekInsideRing_forwardAndBack_applied() = runTest {
        val (transport, sink) = controller(knownByteCount = total.toLong())
        val job = ingest(transport)
        runCurrent()

        assertEquals(48, transport.feed(48)) // cursor 48
        runCurrent()
        assertEquals(48L until 112L, transport.buffer.bufferedRange, "ingest refilled up to cursor + capacity")

        assertEquals(SeekResult.Applied, transport.seekTo(4.milliseconds)) // 64: forward, inside
        assertEquals(16, transport.feed(16))
        assertEquals(64L, sink.writes.last().mediaByteOffset)
        assertContentEquals(pattern(64, 16), sink.writes.last().bytes)

        // Ingest has not run since: 48 is still retained (ring [48, 112)).
        val range = transport.buffer.bufferedRange
        assertTrue(48L in range, "48 still retained: $range")
        assertEquals(SeekResult.Applied, transport.seekTo(3.milliseconds)) // 48: backward, inside
        runCurrent()
        assertEquals(48L, transport.buffer.bufferedRange.first, "ingest must not evict the new cursor")

        drain(transport)
        job.join()
        sink.assertContiguousFrom(48L, epoch = transport.seekEpoch)
    }

    @Test
    fun seekBehindRing_unsupported_cursorUnchanged() = runTest {
        val (transport, sink) = controller(knownByteCount = total.toLong())
        val job = ingest(transport)
        repeat(8) {
            runCurrent()
            assertEquals(16, transport.feed(16))
        } // cursor 128, ring [128, 192)
        runCurrent()
        assertEquals(128L until 192L, transport.buffer.bufferedRange)
        val flushes = sink.flushes.size

        assertEquals(SeekResult.Unsupported, transport.seekTo(0.milliseconds))
        assertEquals(SeekResult.Unsupported, transport.seekTo(7.milliseconds)) // 112
        assertEquals(128L, transport.readCursor)
        assertEquals(0L, transport.seekEpoch)
        assertEquals(flushes, sink.flushes.size, "rejected seek must not flush the device")

        drain(transport)
        job.join()
        sink.assertContiguousFrom(0L, epoch = 0L)
    }

    @Test
    fun seekAheadOfIngest_pendingCursor_ingestCatchesUpWithoutDeadlock() = runTest {
        val (transport, sink) = controller(knownByteCount = total.toLong())
        val job = ingest(transport)
        runCurrent()
        assertEquals(capacity, transport.buffer.writePosition)

        // 12 ms = 192 bytes, far past writePosition 64 and past the ring.
        assertEquals(SeekResult.Applied, transport.seekTo(12.milliseconds))
        assertEquals(192L, transport.readCursor)
        runCurrent()
        assertFalse(job.isActive, "ingest may skip ahead up to cursor + capacity, i.e. to EOS")
        assertEquals(192L until 256L, transport.buffer.bufferedRange)

        drain(transport)
        sink.assertContiguousFrom(192L, epoch = transport.seekEpoch)
    }

    @Test
    fun cancelWhileIngestSuspended_doesNotHang() = runTest {
        val (transport, sink) = controller(knownByteCount = total.toLong())
        val job = ingest(transport)
        runCurrent()
        assertTrue(job.isActive)

        job.cancel()
        job.join()
        assertTrue(job.isCancelled)
        assertFalse(transport.isIngestComplete)

        // What was buffered is still readable.
        assertEquals(16, transport.feed(16))
        assertContentEquals(pattern(0, 16), sink.writes.single().bytes)
    }

    @Test
    fun live_neverWaits_evictsOldestAndClampsCursor() = runTest {
        val (transport, sink) = controller(knownByteCount = null)
        assertFalse(transport.hasBackpressure)

        val job = ingest(transport)
        runCurrent()
        assertFalse(job.isActive, "live ingest never waits for the reader")
        assertEquals(192L until 256L, transport.buffer.bufferedRange)

        assertEquals(16, transport.feed(16))
        assertEquals(192L, sink.writes.single().mediaByteOffset, "cursor clamped to the oldest retained byte")
        assertTrue(transport.underrunCount > 0, "eviction is counted as an underrun")
    }
}
