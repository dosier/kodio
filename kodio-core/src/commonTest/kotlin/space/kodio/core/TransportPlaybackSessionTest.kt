@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package space.kodio.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.withTimeout
import space.kodio.core.io.files.AudioFileReadError
import space.kodio.core.transport.AudioSink
import space.kodio.core.transport.FakeAudioSink
import space.kodio.core.transport.VirtualClock
import space.kodio.core.transport.bytesForDuration
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Base-session transport wiring: ingest ⊥ feed, seek semantics, hot-flow guard.
 *
 * Uses [runRealTimeTest] (not runTest virtual time) because [BaseAudioPlaybackSession]
 * schedules ingest/feed on [Dispatchers.Default].
 */
class TransportPlaybackSessionTest {

    private val format = AudioFormat(
        sampleRate = 16_000,
        channels = Channels.Mono,
        encoding = SampleEncoding.PcmInt(
            bitDepth = IntBitDepth.Sixteen,
            endianness = Endianness.Little,
            signed = true,
            layout = SampleLayout.Interleaved,
        ),
    )

    @Test
    fun finiteSeek_zeroMidEnd_applied() = runRealTimeTest {
        val frames = 1600
        val pcm = ByteArray(frames * format.bytesPerFrame) { 1 }
        val session = FakeTransportSession(bufferConfig = PlaybackBufferConfig(maxBytes = 1L shl 20))
        session.load(AudioFlow(format, flowOf(pcm), knownByteCount = pcm.size.toLong()))

        session.play()
        withTimeout(2_000) { session.firstWrite.await() }

        assertEquals(SeekResult.Applied, session.seekTo(0.milliseconds))
        assertEquals(SeekResult.Applied, session.seekTo(50.milliseconds))
        val endMinusOneFrame = format.durationOfByteOffset((frames - 1L) * format.bytesPerFrame)
        assertEquals(SeekResult.Applied, session.seekTo(endMinusOneFrame))

        session.stop()
    }

    @Test
    fun finiteSeek_beforePlay_appliedAsPendingCursor() = runRealTimeTest {
        val frames = 1600
        val pcm = ByteArray(frames * format.bytesPerFrame) { 1 }
        val session = FakeTransportSession(bufferConfig = PlaybackBufferConfig(maxBytes = 1L shl 20))
        session.load(AudioFlow(format, flowOf(pcm), knownByteCount = pcm.size.toLong()))

        assertTrue(session.supportsTransportSeek)
        assertEquals(SeekResult.Applied, session.seekTo(50.milliseconds))
        assertEquals(50.milliseconds, session.position.value)

        session.play()
        withTimeout(2_000) { session.firstWrite.await() }

        // Pending seek must land on the transport cursor (no bytes before 50ms).
        val writes = session.sink.writes
        assertTrue(writes.isNotEmpty())
        assertTrue(
            writes.all { it.mediaByteOffset >= format.bytesForDuration(50.milliseconds) },
            "expected no pre-seek bytes after pending seek; got $writes",
        )

        session.stop()
    }

    @Test
    fun liveSeek_insideWindow_applied_pastEdge_unsupported() = runRealTimeTest {
        val config = PlaybackBufferConfig(
            maxBytes = format.bytesForDuration(10.seconds),
            maxDuration = 10.seconds,
        )
        val session = FakeTransportSession(bufferConfig = config)
        val hot = MutableSharedFlow<ByteArray>(
            extraBufferCapacity = 1024,
            onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST,
        )
        session.load(AudioFlow(format, hot.asSharedFlow()))

        session.play()
        withTimeout(5_000) { session.ingestStarted.await() }

        val chunkFrames = 160 // 10ms
        val chunk = ByteArray(chunkFrames * format.bytesPerFrame) { 2 }
        // Emit until the retained window clearly covers 2s (schedulers / DROP_OLDEST vary).
        withTimeout(8_000) {
            while (session.bufferedRange.value.endExclusive < 2.seconds) {
                hot.tryEmit(chunk)
                delay(1)
            }
        }

        assertEquals(SeekResult.Applied, session.seekTo(1.seconds))
        val pastEdge = session.bufferedRange.value.endExclusive + 1.seconds
        assertEquals(SeekResult.Unsupported, session.seekTo(pastEdge))

        session.stop()
    }

    @Test
    fun hotFlow_neverDrainedBeforePlaybackStarts() = runRealTimeTest {
        val session = FakeTransportSession()
        val started = CompletableDeferred<Unit>()
        val neverCompletes = AudioFlow(
            format,
            flow {
                started.complete(Unit)
                emit(ByteArray(format.bytesPerFrame * 16) { 3 })
                kotlinx.coroutines.awaitCancellation()
            },
        )
        session.load(neverCompletes)
        session.play()
        withTimeout(2_000) { started.await() }
        withTimeout(2_000) { session.firstWrite.await() }
        assertFalse(session.sink.writes.isEmpty())
        session.stop()
    }

    @Test
    fun seekAfterFinish_retainsBuffer_applied() = runRealTimeTest {
        val pcm = ByteArray(format.bytesPerFrame * 80) { 4 }
        val session = FakeTransportSession()
        session.load(AudioFlow(format, flowOf(pcm), knownByteCount = pcm.size.toLong()))
        session.play()
        withTimeout(5_000) {
            while (session.state.value !is AudioPlaybackSession.State.Finished) {
                delay(5)
            }
        }
        assertIs<AudioPlaybackSession.State.Finished>(session.state.value)
        assertEquals(SeekResult.Applied, session.seekTo(1.milliseconds))
        assertIs<AudioPlaybackSession.State.Paused>(session.state.value)
        session.stop()
    }

    @Test
    fun pendingCursor_finiteAheadOfIngest_applied() = runRealTimeTest {
        val session = FakeTransportSession()
        val gate = CompletableDeferred<Unit>()
        val pcm = ByteArray(format.bytesPerFrame * 160) { 5 } // 10ms
        val flow = AudioFlow(
            format,
            flow {
                gate.await()
                emit(pcm)
            },
            knownByteCount = pcm.size.toLong(),
        )
        session.load(flow)
        session.play()
        withTimeout(2_000) { session.ingestStarted.await() }

        assertEquals(SeekResult.Applied, session.seekTo(5.milliseconds))

        gate.complete(Unit)
        withTimeout(2_000) { session.firstWrite.await() }
        val first = session.sink.writes.first()
        // 5ms at 16 kHz mono s16 ≈ 160 bytes
        assertTrue(
            first.mediaByteOffset >= 160L - format.bytesPerFrame,
            "expected feed from pending cursor, got offset=${first.mediaByteOffset}",
        )
        session.stop()
    }

    @Test
    fun ingestFailure_playsDecodedPcmThenErrors() = runRealTimeTest {
        val session = FakeTransportSession()
        val pcm = ByteArray(format.bytesPerFrame * 160) { 6 } // 10ms decoded before the failure
        val decodeError = IllegalStateException("corrupt frame")
        session.load(
            AudioFlow(
                format,
                flow {
                    emit(pcm)
                    throw decodeError
                },
                knownByteCount = pcm.size * 10L, // promised more than was delivered
            ),
        )
        session.play()

        val terminal = withTimeout(5_000) {
            session.state.first { it is AudioPlaybackSession.State.Error || it is AudioPlaybackSession.State.Finished }
        }
        val error = assertIs<AudioPlaybackSession.State.Error>(terminal)
        assertEquals(decodeError.message, error.error.message)
        assertEquals(pcm.size, session.sink.writes.sumOf { it.bytes.size })
        session.release()
    }

    @Test
    fun kodioPlay_flowFailingMidStream_throwsAfterPlayingDecodedPcm() = runRealTimeTest {
        // Kodio.play(AudioFileReader(path).stream()) on a file damaged halfway: the audio before
        // the damage plays, then the call throws instead of returning as if all went well.
        val session = FakeTransportSession()
        val pcm = ByteArray(format.bytesPerFrame * 160) { 6 }
        val decodeError = AudioFileReadError.InvalidFile("FLAC stream is too damaged")
        val flow = AudioFlow(
            format,
            flow {
                emit(pcm)
                throw decodeError
            },
            knownByteCount = pcm.size * 10L,
        )
        val thrown = assertFailsWith<AudioError> {
            withTimeout(5_000) { Kodio.playAudioFlow(Player(session), flow) }
        }
        assertEquals(decodeError.message, thrown.cause?.message)
        assertEquals(pcm.size, session.sink.writes.sumOf { it.bytes.size })
    }

    @Test
    fun kodioPlay_completeFlow_returnsNormally() = runRealTimeTest {
        val session = FakeTransportSession()
        val pcm = ByteArray(format.bytesPerFrame * 160) { 6 }
        withTimeout(5_000) {
            Kodio.playAudioFlow(Player(session), AudioFlow(format, flowOf(pcm), knownByteCount = pcm.size.toLong()))
        }
        assertEquals(pcm.size, session.sink.writes.sumOf { it.bytes.size })
    }

    @Test
    fun playAfterIngestFailure_reingestsInsteadOfReplayingTruncatedBuffer() = runRealTimeTest {
        val session = FakeTransportSession()
        val pcm = ByteArray(format.bytesPerFrame * 160) { 7 }
        var collections = 0
        session.load(
            AudioFlow(
                format,
                flow {
                    collections++
                    emit(pcm)
                    if (collections == 1) throw IllegalStateException("transient")
                },
                knownByteCount = pcm.size.toLong(),
            ),
        )
        session.play()
        withTimeout(5_000) { session.state.first { it is AudioPlaybackSession.State.Error } }

        session.play()
        withTimeout(5_000) { session.state.first { it is AudioPlaybackSession.State.Finished } }
        assertEquals(2, collections)
        session.release()
    }

    @Test
    fun release_cancelsSessionScope() = runRealTimeTest {
        val session = FakeTransportSession()
        session.load(
            AudioFlow(
                format,
                flow {
                    emit(ByteArray(format.bytesPerFrame * 16) { 8 })
                    kotlinx.coroutines.awaitCancellation()
                },
            ),
        )
        session.play()
        withTimeout(2_000) { session.firstWrite.await() }

        session.release()

        assertIs<AudioPlaybackSession.State.Idle>(session.state.value)
        assertTrue(session.scopeJob.isCancelled)
    }

    /** play() again after Finished replays from the start (no instant re-finish). */
    @Test
    fun playAgainAfterFinish_replaysFromStart() = runRealTimeTest {
        val session = FakeTransportSession()
        val pcm = ByteArray(format.bytesPerFrame * 160) { 5 }
        session.load(AudioFlow(format, flowOf(pcm), knownByteCount = pcm.size.toLong()))
        session.play()
        withTimeout(2_000) { session.state.first { it is AudioPlaybackSession.State.Finished } }

        val writesBefore = session.sink.writes.size
        session.play()
        withTimeout(2_000) { session.state.first { it is AudioPlaybackSession.State.Finished } }
        val replayed = session.sink.writes.drop(writesBefore)
        assertTrue(replayed.isNotEmpty(), "second play() wrote nothing")
        assertEquals(0L, replayed.first().mediaByteOffset)
        assertEquals(pcm.size, replayed.sumOf { it.bytes.size })
        session.release()
    }

    /** Finished waits until the device has played what it holds (no cut-off tail). */
    @Test
    fun finished_waitsForDeviceDrain() = runRealTimeTest {
        val session = FakeTransportSession()
        val pcm = ByteArray(format.bytesPerFrame * 160) { 3 }
        session.queuedFrames.store(1_000L)
        session.load(AudioFlow(format, flowOf(pcm), knownByteCount = pcm.size.toLong()))
        session.play()
        withTimeout(2_000) { session.firstWrite.await() }

        delay(200) // all PCM fed long ago; device still "playing" its queue
        assertIs<AudioPlaybackSession.State.Playing>(session.state.value)

        session.queuedFrames.store(0L)
        withTimeout(2_000) { session.state.first { it is AudioPlaybackSession.State.Finished } }
        session.release()
    }

    /** A seek during the end-of-stream drain keeps playing from the new position. */
    @Test
    fun seekDuringDrain_keepsPlaying() = runRealTimeTest {
        val session = FakeTransportSession()
        val pcm = ByteArray(format.bytesPerFrame * 160) { 4 }
        session.queuedFrames.store(1_000L)
        session.load(AudioFlow(format, flowOf(pcm), knownByteCount = pcm.size.toLong()))
        session.play()
        withTimeout(2_000) { session.firstWrite.await() }
        delay(100)

        val writesBefore = session.writeCount.load()
        assertEquals(SeekResult.Applied, session.seekTo(0.milliseconds))
        withTimeout(2_000) { while (session.writeCount.load() <= writesBefore) delay(5) }
        assertIs<AudioPlaybackSession.State.Playing>(session.state.value)

        session.queuedFrames.store(0L)
        withTimeout(2_000) { session.state.first { it is AudioPlaybackSession.State.Finished } }
        session.release()
    }

    /** After pause → resume, newly ingested PCM must keep reaching the device. */
    @Test
    fun pauseThenResume_keepsFeedingDevice() = runRealTimeTest {
        val session = FakeTransportSession()
        val hot = MutableSharedFlow<ByteArray>(extraBufferCapacity = 64)
        session.load(AudioFlow(format, hot.asSharedFlow()))
        session.play()
        withTimeout(2_000) { session.ingestStarted.await() }

        val chunk = ByteArray(format.bytesPerFrame * 160) { 9 }
        withTimeout(2_000) {
            while (session.writeCount.load() == 0) {
                hot.tryEmit(chunk)
                delay(5)
            }
        }

        // Immediate resume: the old feed loop may still be alive when resume() runs.
        repeat(200) {
            session.pause()
            session.resume()
            assertIs<AudioPlaybackSession.State.Playing>(session.state.value)

            // Thread-safe counter: sink.writes is not safe to read while the feed loop runs.
            val writesAtResume = session.writeCount.load()
            withTimeout(2_000) {
                while (session.writeCount.load() <= writesAtResume) {
                    hot.tryEmit(chunk)
                    delay(1)
                }
            }
        }
        session.release()
    }

    /**
     * A streamed FLAC file plays from offset 0 to its end. Kept far below
     * [PlaybackBufferConfig.maxBytes]: until the transport makes ingest wait for space, a longer
     * flow keeps only its last part.
     */
    @Test
    fun streamedFlac_playsEveryByteFromStart() = runRealTimeTest {
        val flac = space.kodio.core.io.files.flac.FlacFixtures.multiFrameTiny(100) // 2 s, 64 KB of PCM
        val expected = space.kodio.core.io.files.AudioFileReader.read(flac).toByteArray()
        val audio = space.kodio.core.io.files.AudioFileReader.stream(flac)
        assertEquals(expected.size.toLong(), audio.knownByteCount)

        val session = FakeTransportSession()
        session.load(audio)
        session.play()
        withTimeout(10_000) { session.state.first { it is AudioPlaybackSession.State.Finished } }

        val writes = session.sink.writes
        assertEquals(0L, writes.first().mediaByteOffset)
        var offset = 0L
        val played = ByteArray(writes.sumOf { it.bytes.size })
        for (w in writes) {
            assertEquals(offset, w.mediaByteOffset, "writes must be contiguous")
            w.bytes.copyInto(played, offset.toInt())
            offset += w.bytes.size
        }
        assertContentEquals(expected, played)
        session.release()
    }
}

private class FakeTransportSession(
    override val bufferConfig: PlaybackBufferConfig = PlaybackBufferConfig(),
) : BaseAudioPlaybackSession() {

    val clock = VirtualClock()
    val sink = FakeAudioSink(clock)
    val firstWrite = CompletableDeferred<Unit>()
    val ingestStarted = CompletableDeferred<Unit>()
    val scopeJob: Job get() = scope.coroutineContext[Job]!!

    val writeCount = AtomicInt(0)

    /** Simulated frames still held by the device (see deviceQueuedFrames). */
    val queuedFrames = kotlin.concurrent.atomics.AtomicLong(0L)

    override fun deviceQueuedFrames(): Long = queuedFrames.load()

    override fun useTransportPlayback(): Boolean = true

    override fun createAudioSink(format: AudioFormat): AudioSink = object : AudioSink {
        override fun write(
            data: ByteArray,
            offset: Int,
            length: Int,
            seekEpoch: Long,
            mediaByteOffset: Long,
        ) {
            sink.write(data, offset, length, seekEpoch, mediaByteOffset)
            writeCount.incrementAndFetch()
            firstWrite.complete(Unit)
        }

        override fun flush(seekEpoch: Long) = sink.flush(seekEpoch)
    }

    override suspend fun preparePlayback(format: AudioFormat): AudioFormat {
        ingestStarted.complete(Unit)
        return format
    }

    override suspend fun playBlocking(audioFlow: AudioFlow) {
        error("unused")
    }

    override fun onPause() = Unit
    override fun onResume() = Unit
    override fun onStop() = Unit
}
