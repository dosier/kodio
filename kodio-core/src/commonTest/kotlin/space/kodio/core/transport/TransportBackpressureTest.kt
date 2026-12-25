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
 * Ingest backpressure on a ring: on-demand content that does not fit the growable cap
 * must play from offset 0 with every byte, while live content keeps evict-oldest.
 *
 * 8 kHz mono 16-bit: 16 bytes per millisecond. Ring capacity is 64 bytes (4 ms):
 * ingest keeps [reserve] = 32 bytes (2 ms) behind the cursor and runs at most
 * [lookAhead] = 32 bytes ahead of it.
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
    private val reserve = 32L
    private val lookAhead = capacity - reserve
    private val total = 256
    private val config = PlaybackBufferConfig(maxBytes = capacity, maxDuration = 60.seconds)

    /** Byte expected at absolute media offset [i]. */
    private fun expected(i: Long): Byte = (i % 251).toByte()

    private fun pattern(from: Long, length: Int) = ByteArray(length) { expected(from + it) }

    private fun controller(
        knownByteCount: Long?,
        isOnDemand: Boolean = knownByteCount != null,
    ): Pair<TransportController, FakeAudioSink> {
        val buffer = PlaybackBuffer(format, knownByteCount = knownByteCount, config = config)
        val sink = FakeAudioSink()
        return TransportController(buffer, sink, config, knownByteCount, isOnDemand) to sink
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
        assertEquals(lookAhead, transport.buffer.writePosition, "ingest fills the look-ahead, then waits")
        assertTrue(job.isActive, "ingest is suspended, not finished")
        assertEquals(0L until lookAhead, transport.buffer.bufferedRange)

        drain(transport)
        job.join()
        sink.assertContiguousFrom(0L, epoch = 0L)
    }

    @Test
    fun seekInsideRing_forwardAndBack_applied() = runTest {
        val (transport, sink) = controller(knownByteCount = total.toLong())
        val job = ingest(transport)
        runCurrent()

        assertEquals(32, transport.feed(32)) // cursor 32
        runCurrent()
        assertEquals(0L until 64L, transport.buffer.bufferedRange, "ingest refilled up to cursor + look-ahead")

        assertEquals(SeekResult.Applied, transport.seekTo(3.milliseconds)) // 48: forward, inside
        assertEquals(16, transport.feed(16))
        assertEquals(48L, sink.writes.last().mediaByteOffset)
        assertContentEquals(pattern(48, 16), sink.writes.last().bytes)

        assertEquals(SeekResult.Applied, transport.seekTo(2.milliseconds)) // 32: backward, inside
        runCurrent()
        assertTrue(32L in transport.buffer.bufferedRange, "ingest must not evict the new cursor")

        drain(transport)
        job.join()
        sink.assertContiguousFrom(32L, epoch = transport.seekEpoch)
    }

    /** Regression: the ring used to refill to `[cursor, cursor + capacity)`, so any rewind failed. */
    @Test
    fun shortRewindDuringSteadyPlayback_applied() = runTest {
        val (transport, sink) = controller(knownByteCount = total.toLong())
        val job = ingest(transport)
        repeat(8) {
            runCurrent() // ingest runs between every read, as in real playback
            assertEquals(16, transport.feed(16))
        } // cursor 128
        runCurrent()
        assertEquals(128L - reserve until 128L + lookAhead, transport.buffer.bufferedRange)

        assertEquals(SeekResult.Applied, transport.seekTo(7.milliseconds)) // 112: 1 ms back
        assertEquals(112L, transport.readCursor)
        runCurrent()
        assertTrue(112L in transport.buffer.bufferedRange, "ingest must not overwrite the rewind target")

        drain(transport)
        job.join()
        sink.assertContiguousFrom(112L, epoch = transport.seekEpoch)
    }

    @Test
    fun seekBehindRing_unsupported_cursorUnchanged() = runTest {
        val (transport, sink) = controller(knownByteCount = total.toLong())
        val job = ingest(transport)
        repeat(8) {
            runCurrent()
            assertEquals(16, transport.feed(16))
        } // cursor 128, ring [96, 160)
        runCurrent()
        assertEquals(96L until 160L, transport.buffer.bufferedRange)
        val flushes = sink.flushes.size

        assertEquals(SeekResult.Unsupported, transport.seekTo(0.milliseconds))
        assertEquals(SeekResult.Unsupported, transport.seekTo(5.milliseconds)) // 80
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
        assertEquals(lookAhead, transport.buffer.writePosition)

        // 14 ms = 224 bytes, far past writePosition 32 and past the ring.
        assertEquals(SeekResult.Applied, transport.seekTo(14.milliseconds))
        assertEquals(224L, transport.readCursor)
        runCurrent()
        assertFalse(job.isActive, "ingest may skip ahead up to cursor + look-ahead, i.e. to EOS")
        assertEquals(192L until 256L, transport.buffer.bufferedRange)

        drain(transport)
        sink.assertContiguousFrom(224L, epoch = transport.seekEpoch)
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

    /** Regression: on-demand content of unknown length was treated as live and lost its start. */
    @Test
    fun unknownLengthOnDemand_ingestWaitsForReader_everyByteFromZero() = runTest {
        val (transport, sink) = controller(knownByteCount = null, isOnDemand = true)
        val job = ingest(transport)
        runCurrent()
        assertEquals(lookAhead, transport.buffer.writePosition, "ingest fills the look-ahead, then waits")

        assertEquals(SeekResult.Unsupported, transport.seekTo(14.milliseconds), "ahead of ingest, end unknown")
        assertEquals(SeekResult.Applied, transport.seekTo(1.milliseconds))
        assertEquals(SeekResult.Applied, transport.seekTo(0.milliseconds))

        drain(transport)
        job.join()
        sink.assertContiguousFrom(0L, epoch = transport.seekEpoch)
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
