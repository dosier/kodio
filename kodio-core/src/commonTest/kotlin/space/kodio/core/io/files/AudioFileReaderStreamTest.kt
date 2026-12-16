package space.kodio.core.io.files

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.io.Buffer
import kotlinx.io.RawSource
import kotlinx.io.buffered
import space.kodio.core.AudioFlow
import space.kodio.core.io.files.flac.FlacFixtures
import space.kodio.core.io.files.flac.FlacTestEncoder
import space.kodio.core.runRealTimeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** [AudioFileReader.stream]: a cold, chunked [AudioFlow] that matches [AudioFileReader.read]. */
class AudioFileReaderStreamTest {

    /** 1.6 s of 8 kHz stereo 16-bit (51 KB of PCM): four chunks of at most 16 KiB (the minimum chunk). */
    private val flac = FlacFixtures.multiFrameTiny(80)
    private val frameBytes = FlacFixtures.TINY_FRAME_BYTES

    private suspend fun AudioFlow.pcm(): ByteArray {
        val chunks = toList()
        assertTrue(chunks.all { it.size % frameBytes == 0 }, "chunks must hold whole sample frames")
        return chunks.fold(ByteArray(0)) { acc, c -> acc + c }
    }

    /** A source over [bytes] that records whether it was closed. */
    private class TrackingSource(private val bytes: ByteArray) : RawSource {
        private var pos = 0
        var closed = false
            private set

        override fun readAtMostTo(sink: Buffer, byteCount: Long): Long {
            if (pos == bytes.size) return -1
            val n = minOf(byteCount, (bytes.size - pos).toLong(), 512L).toInt()
            sink.write(bytes, pos, pos + n)
            pos += n
            return n.toLong()
        }

        override fun close() {
            closed = true
        }
    }

    @Test
    fun streamedBytesMatchRead() = runRealTimeTest {
        val expected = AudioFileReader.read(flac)
        val flow = AudioFileReader.stream(flac)
        assertEquals(expected.format, flow.format)
        assertEquals(expected.sizeInBytes, flow.knownByteCount)
        val chunks = flow.toList()
        assertEquals(listOf(16384, 16384, 16384, 2048), chunks.map { it.size })
        assertContentEquals(expected.toByteArray(), flow.pcm())
        // Cold: a second collection decodes again from the start.
        assertContentEquals(expected.toByteArray(), flow.pcm())
    }

    @Test
    fun unknownTotalSamplesGiveNoKnownByteCount() = runRealTimeTest {
        val bytes = FlacFixtures.stream(List(4) { FlacFixtures.tinyFrame(it) }, totalSamples = 0)
        val flow = AudioFileReader.stream(bytes)
        assertNull(flow.knownByteCount)
        assertEquals(4L * FlacFixtures.TINY_BLOCK * frameBytes, flow.pcm().size.toLong())
    }

    @Test
    fun streamedSourceMatchesReadAndIsClosed() = runRealTimeTest {
        val source = TrackingSource(flac)
        val flow = AudioFileReader.stream(source.buffered())
        assertEquals(false, source.closed)
        assertContentEquals(AudioFileReader.read(flac).toByteArray(), flow.pcm())
        assertTrue(source.closed)
    }

    @Test
    fun sourceFlowIsSingleUse() = runRealTimeTest {
        val flow = AudioFileReader.stream(TrackingSource(flac).buffered())
        flow.pcm()
        val error = assertFailsWith<IllegalStateException> { flow.toList() }
        assertTrue(error.message!!.contains("only once"), error.message)
    }

    @Test
    fun cancellationClosesTheSource() = runRealTimeTest {
        // Downstream stops early.
        val early = TrackingSource(flac)
        assertEquals(1, AudioFileReader.stream(early.buffered()).take(1).toList().size)
        assertTrue(early.closed)

        // The collecting job is cancelled.
        val cancelled = TrackingSource(flac)
        val flow = AudioFileReader.stream(cancelled.buffered())
        val firstChunk = CompletableDeferred<Unit>()
        val job = launch {
            flow.collect {
                firstChunk.complete(Unit)
                kotlinx.coroutines.awaitCancellation()
            }
        }
        firstChunk.await()
        job.cancel()
        job.join()
        assertTrue(cancelled.closed)
    }

    @Test
    fun invalidHeaderFailsAtOnceAndClosesTheSource() {
        assertFailsWith<AudioFileReadError.InvalidFile> { AudioFileReader.stream(flac.copyOf(20)) }
        val source = TrackingSource(flac.copyOf(20))
        assertFailsWith<AudioFileReadError.InvalidFile> { AudioFileReader.stream(source.buffered()) }
        assertTrue(source.closed)
    }

    @Test
    fun decodeErrorsAreThrownFromTheFlowAfterEarlierChunks() = runRealTimeTest {
        // 60 good frames (about 1.2 s), then one in another sample rate.
        val frames = List(60) { FlacFixtures.tinyFrame(it) } + FlacFixtures.tinyFrame(60).also {
            it[2] = ((it[2].toInt() and 0xF0) or 5).toByte()
            FlacFixtures.fixCrcs(it, headerLength = 6)
        }
        val bytes = FlacFixtures.stream(frames, totalSamples = 61L * FlacFixtures.TINY_BLOCK)
        val received = ArrayList<ByteArray>()
        val error = assertFailsWith<AudioFileReadError.UnsupportedFormat> {
            AudioFileReader.stream(bytes).collect { received += it }
        }
        assertTrue(error.message!!.contains("8000 Hz -> 16000 Hz"), error.message)
        assertTrue(received.isNotEmpty(), "chunks decoded before the change must be emitted")

        // Mostly damaged: rejected at the end, as read() does.
        val damaged = List(3) { FlacFixtures.tinyFrame(it) }
        for (i in 0..1) damaged[i][100] = (damaged[i][100].toInt() xor 0x55).toByte()
        assertFailsWith<AudioFileReadError.InvalidFile> {
            AudioFileReader.stream(FlacFixtures.stream(damaged, totalSamples = 3L * FlacFixtures.TINY_BLOCK)).toList()
        }
    }

    /** Collects [flow] until it ends or fails; returns the bytes and the failure, if any. */
    private suspend fun collectUntilFailure(flow: AudioFlow): Pair<ByteArray, Throwable?> {
        var pcm = ByteArray(0)
        val failure = runCatching { flow.collect { pcm += it } }.exceptionOrNull()
        return pcm to failure
    }

    @Test
    fun streamNeverEmitsMoreThanItsKnownByteCount() = runRealTimeTest {
        // STREAMINFO says 0.2 s, the frames hold 2 s. Players size their buffer by knownByteCount,
        // so the flow stops there and fails instead of delivering ten times as much. (A Source
        // has no known size, which would show that the total is too small.)
        val frames = List(100) { FlacFixtures.tinyFrame(it) }
        val understated = FlacFixtures.stream(frames, totalSamples = 10L * FlacFixtures.TINY_BLOCK)
        val flow = AudioFileReader.stream(Buffer().apply { write(understated) })
        val known = 10L * FlacFixtures.TINY_BLOCK * frameBytes
        assertEquals(known, flow.knownByteCount)
        val (pcm, failure) = collectUntilFailure(flow)
        assertEquals(known, pcm.size.toLong())
        assertTrue(failure is AudioFileReadError.InvalidFile, "failure: $failure")
        assertContentEquals(AudioFileReader.read(understated).toByteArray().copyOf(known.toInt()), pcm)
    }

    @Test
    fun streamInfoTotalBelowTheFrameDataIsNotPublished() = runRealTimeTest {
        // IETF faulty/05 shape: more frame bytes than the announced PCM could take. With the size
        // known, the total is not published, and the whole file streams.
        val frames = List(100) { FlacFixtures.tinyFrame(it) }
        val understated = FlacFixtures.stream(frames, totalSamples = 10L * FlacFixtures.TINY_BLOCK)
        val flow = AudioFileReader.stream(understated)
        assertNull(flow.knownByteCount)
        val (pcm, failure) = collectUntilFailure(flow)
        assertNull(failure)
        assertContentEquals(AudioFileReader.read(understated).toByteArray(), pcm)
    }

    @Test
    fun streamDropsASmallOverrunOfItsKnownByteCount() = runRealTimeTest {
        // One frame (20 ms) more than STREAMINFO says: a stray frame, dropped without an error.
        val frames = List(100) { FlacFixtures.tinyFrame(it) }
        val oneShort = FlacFixtures.stream(frames, totalSamples = 99L * FlacFixtures.TINY_BLOCK)
        val flow = AudioFileReader.stream(oneShort)
        val (pcm, failure) = collectUntilFailure(flow)
        assertNull(failure)
        assertEquals(flow.knownByteCount, pcm.size.toLong())
    }

    @Test
    fun streamFailsOnAnOverrunOfMoreThanOneFrame() = runRealTimeTest {
        // STREAMINFO is 5 frames (20480 samples, 2.6 s) short of 1024: under 1 % of the announced
        // length, but more than a stray frame. Dropping it silently would make the stream lose
        // audio that read() returns, so the flow fails after the announced part.
        val block = 4096
        val announced = 1024L * block
        val header = FlacTestEncoder.streamHeader(8000, channels = 1, bitsPerSample = 8, blockSize = block, totalSamples = announced)
        val frames = List(1024 + 5) { FlacFixtures.constantFrame(it, block, channels = 1, value = it % 7, bits = 8) }
        val flow = AudioFileReader.stream(FlacFixtures.stream(frames, announced, header))
        val known = assertNotNull(flow.knownByteCount)
        val (pcm, failure) = collectUntilFailure(flow)
        assertEquals(known, pcm.size.toLong())
        assertTrue(failure is AudioFileReadError.InvalidFile, "failure: $failure")
    }
}
