@file:OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)

package space.kodio.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.withTimeout
import kotlinx.io.Buffer
import kotlinx.io.readByteArray
import space.kodio.core.io.AudioSource
import space.kodio.core.io.files.AudioFileReadError
import space.kodio.core.io.files.AudioFileReader
import space.kodio.core.io.files.flac.FlacFixtures
import space.kodio.core.io.files.wav.writeWav
import space.kodio.core.transport.AudioSink
import space.kodio.core.transport.FakeAudioSink
import space.kodio.core.transport.VirtualClock
import space.kodio.core.transport.bytesForDuration
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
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
    fun seekAfterIngestFailure_isHonoredByTheNextPlay() = runRealTimeTest {
        // After a mid-stream decode error the session is in Error, and play() re-ingests from
        // the start. A seek accepted in Error must hold for that play, not be dropped.
        val session = FakeTransportSession()
        val pcm = ByteArray(format.bytesPerFrame * 3200) { 7 } // 200 ms
        var collections = 0
        session.load(
            AudioFlow(
                format,
                flow {
                    collections++
                    if (collections == 1) {
                        emit(pcm.copyOf(pcm.size / 2))
                        throw IllegalStateException("corrupt frame")
                    }
                    emit(pcm)
                },
                knownByteCount = pcm.size.toLong(),
            ),
        )
        session.play()
        withTimeout(5_000) { session.state.first { it is AudioPlaybackSession.State.Error } }

        assertEquals(SeekResult.Applied, session.seekTo(50.milliseconds))
        assertEquals(50.milliseconds, session.position.value)
        val writesBefore = session.sink.writes.size
        session.play()
        withTimeout(5_000) { session.state.first { it is AudioPlaybackSession.State.Finished } }
        assertEquals(2, collections)
        val replayed = session.sink.writes.drop(writesBefore)
        val seekOffset = format.bytesForDuration(50.milliseconds)
        assertTrue(replayed.isNotEmpty(), "play() after the seek wrote nothing")
        assertEquals(seekOffset, replayed.first().mediaByteOffset)
        assertEquals(pcm.size - seekOffset, replayed.sumOf { it.bytes.size.toLong() })
        session.release()
    }

    /** Regression: resume() after the failure played the old cursor and kept the seek for later. */
    @Test
    fun seekAfterIngestFailure_isHonoredByResume() = runRealTimeTest {
        val session = FakeTransportSession()
        val pcm = ByteArray(format.bytesPerFrame * 3200) { 7 } // 200 ms
        val decoded = pcm.size / 2
        session.load(
            AudioFlow(
                format,
                flow {
                    emit(pcm.copyOf(decoded))
                    throw IllegalStateException("corrupt frame")
                },
                knownByteCount = pcm.size.toLong(),
            ),
        )
        session.play()
        withTimeout(5_000) { session.state.first { it is AudioPlaybackSession.State.Error } }

        assertEquals(SeekResult.Applied, session.seekTo(50.milliseconds))
        val writesBefore = session.sink.writes.size
        session.resume() // plays what is buffered, from the seek target
        val seekOffset = format.bytesForDuration(50.milliseconds)
        withTimeout(5_000) {
            while (session.sink.writes.drop(writesBefore).sumOf { it.bytes.size.toLong() } < decoded - seekOffset) {
                delay(5)
            }
        }
        val resumed = session.sink.writes.drop(writesBefore)
        assertEquals(seekOffset, resumed.first().mediaByteOffset)
        assertEquals(decoded - seekOffset, resumed.sumOf { it.bytes.size.toLong() })
        session.release()
    }

    /** Regression: a device that failed to close made load() throw with the old flow still loaded. */
    @Test
    fun load_whenClosingTheDeviceFails_stillLoadsTheNewFlow() = runRealTimeTest {
        val session = FakeTransportSession()
        val pcm = ByteArray(format.bytesPerFrame * 160) { 5 }
        session.load(AudioFlow(format, flowOf(pcm), knownByteCount = pcm.size.toLong()))
        session.play()
        withTimeout(5_000) { session.state.first { it is AudioPlaybackSession.State.Finished } }

        session.stopFailure = IllegalStateException("device already released")
        val next = AudioFlow(format, flowOf(pcm), knownByteCount = pcm.size.toLong())
        session.load(next)
        assertTrue(next === session.audioFlow.value, "new flow must be loaded")
        assertIs<AudioPlaybackSession.State.Ready>(session.state.value)

        session.stopFailure = null
        session.play()
        withTimeout(5_000) { session.state.first { it is AudioPlaybackSession.State.Finished } }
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

    /**
     * Regression: resume() set Playing after launching the feed loop, so a loop that
     * ended at once (nothing left to play) had its Finished overwritten: stuck in Playing.
     * The loop runs undispatched, i.e. to completion inside resume(), so no timing is involved.
     */
    @Test
    fun resumeAfterFinish_loopThatEndsAtOnce_keepsFinished() = runRealTimeTest {
        val session = FakeTransportSession()
        val pcm = ByteArray(format.bytesPerFrame * 160) { 5 }
        session.load(AudioFlow(format, flowOf(pcm), knownByteCount = pcm.size.toLong()))
        session.play()
        withTimeout(2_000) { session.state.first { it is AudioPlaybackSession.State.Finished } }

        session.feedLoopUndispatched = true
        session.resume()
        assertIs<AudioPlaybackSession.State.Finished>(session.state.value)
        session.release()
    }

    /** Same race when the restarted feed loop fails at once: Error must win over Playing. */
    @Test
    fun resumeAfterFinish_loopThatFailsAtOnce_keepsError() = runRealTimeTest {
        val session = FakeTransportSession()
        val pcm = ByteArray(format.bytesPerFrame * 160) { 5 }
        session.load(AudioFlow(format, flowOf(pcm), knownByteCount = pcm.size.toLong()))
        session.play()
        withTimeout(2_000) { session.state.first { it is AudioPlaybackSession.State.Finished } }

        session.deviceReadyFailure = IllegalStateException("device gone")
        session.feedLoopUndispatched = true
        session.resume()
        val error = assertIs<AudioPlaybackSession.State.Error>(session.state.value)
        assertEquals("device gone", error.error.message)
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

    // --- Known-finite content over PlaybackBufferConfig.maxBytes (ring + backpressure) ---

    private val ringBytes = format.bytesForDuration(1.seconds) // 32 000

    /** Ingest keeps half the ring behind the cursor for rewinds; the rest is look-ahead. */
    private val lookAheadBytes = ringBytes / 2
    private val overCapConfig = PlaybackBufferConfig(maxBytes = ringBytes, maxDuration = 1.seconds)

    /** 10 s of PCM whose bytes encode their own offset, so gaps and corruption show. */
    private val longPcm = ByteArray(16_000 * 10 * format.bytesPerFrame) { (it % 251).toByte() }

    private fun longFlow(
        failAfterBytes: Int? = null,
        completion: CompletableDeferred<Throwable?>? = null,
        collections: AtomicInt? = null,
    ): AudioFlow {
        val chunk = 3_000 // not a divisor of the ring capacity
        val source = flow {
            var offset = 0
            while (offset < longPcm.size) {
                if (failAfterBytes != null && offset >= failAfterBytes) {
                    throw IllegalStateException("decode failed at $offset")
                }
                val end = minOf(offset + chunk, longPcm.size)
                emit(longPcm.copyOfRange(offset, end))
                offset = end
            }
        }.onStart { collections?.incrementAndFetch() }
            .onCompletion { completion?.complete(it) }
        return AudioFlow(format, source, knownByteCount = longPcm.size.toLong())
    }

    /** Writes of one seek epoch must be contiguous from [from] and match [source]. */
    private fun assertPlayedContiguous(
        writes: List<FakeAudioSink.WriteEvent>,
        from: Long,
        source: ByteArray = longPcm,
        until: Long = source.size.toLong(),
    ) {
        assertTrue(writes.isNotEmpty(), "nothing played")
        assertEquals(from, writes.first().mediaByteOffset, "first sink write offset")
        var next = from
        for (w in writes) {
            assertEquals(next, w.mediaByteOffset, "gap/overlap at $next")
            val want = source.copyOfRange(w.mediaByteOffset.toInt(), w.mediaByteOffset.toInt() + w.bytes.size)
            assertTrue(want.contentEquals(w.bytes), "corrupt audio at ${w.mediaByteOffset}")
            next += w.bytes.size
        }
        assertEquals(until, next, "bytes delivered to the sink")
    }

    /**
     * With [FakeTransportSession.holdFeed] set: waits until the feed loop is parked
     * (cursor frozen) and ingest filled the ring ahead of it and is waiting for space.
     */
    private suspend fun FakeTransportSession.awaitIngestWaitingForSpace() {
        withTimeout(5_000) {
            feedHeld.first { it }
            while (true) {
                val t = currentTransport()
                if (t != null && t.buffer.writePosition >= t.readCursor + lookAheadBytes) break
                delay(5)
            }
        }
        val t = assertNotNull(currentTransport())
        val parkedAt = t.buffer.writePosition
        delay(50)
        assertEquals(parkedAt, t.buffer.writePosition, "ingest must wait while the ring is full")
        assertEquals(t.readCursor + lookAheadBytes, parkedAt, "ingest never runs past cursor + look-ahead")
    }

    /** Regression: used to play only the last ring's worth and report Finished. */
    @Test
    fun finiteOverCap_playsEveryByteFromStart() = runRealTimeTest {
        val session = FakeTransportSession(bufferConfig = overCapConfig)
        session.load(longFlow())
        session.play()
        withTimeout(10_000) { session.state.first { it is AudioPlaybackSession.State.Finished } }

        assertPlayedContiguous(session.sink.writes, from = 0L)
        session.release()
    }

    @Test
    fun finiteOverCap_seekInsideRingWhileIngestWaits_thenBehindRingUnsupported() = runRealTimeTest {
        val session = FakeTransportSession(bufferConfig = overCapConfig)
        session.holdFeed.value = true
        session.load(longFlow())
        session.play()
        session.awaitIngestWaitingForSpace()

        // Ring holds [0, cursor + 0.5 s) with cursor at ~160 ms: 500 ms is inside it.
        assertEquals(SeekResult.Applied, session.seekTo(500.milliseconds))
        val epoch = assertNotNull(session.currentTransport()).seekEpoch
        session.holdFeed.value = false
        withTimeout(10_000) { session.state.first { it is AudioPlaybackSession.State.Finished } }
        assertPlayedContiguous(session.sink.writesAtEpoch(epoch), from = format.bytesForDuration(500.milliseconds))

        // After the end the ring holds only the last second: the start is gone.
        assertEquals(SeekResult.Unsupported, session.seekTo(0.milliseconds))
        assertEquals(SeekResult.Unsupported, session.seekTo(5.seconds))
        assertIs<AudioPlaybackSession.State.Finished>(session.state.value)
        assertEquals(SeekResult.Applied, session.seekTo(9_500.milliseconds))
        session.release()
    }

    @Test
    fun finiteOverCap_seekAheadOfIngest_playsFromTarget() = runRealTimeTest {
        val session = FakeTransportSession(bufferConfig = overCapConfig)
        session.holdFeed.value = true
        session.load(longFlow())
        session.play()
        session.awaitIngestWaitingForSpace()

        assertEquals(SeekResult.Applied, session.seekTo(8.seconds)) // far past the ring
        val epoch = assertNotNull(session.currentTransport()).seekEpoch
        session.holdFeed.value = false
        withTimeout(10_000) { session.state.first { it is AudioPlaybackSession.State.Finished } }
        assertPlayedContiguous(session.sink.writesAtEpoch(epoch), from = format.bytesForDuration(8.seconds))
        session.release()
    }

    @Test
    fun finiteOverCap_playAgainAfterFinished_restartsFromZero() = runRealTimeTest {
        val session = FakeTransportSession(bufferConfig = overCapConfig)
        session.load(longFlow())
        session.play()
        withTimeout(10_000) { session.state.first { it is AudioPlaybackSession.State.Finished } }
        val writesBefore = session.sink.writes.size

        session.play()
        withTimeout(10_000) { session.state.first { it is AudioPlaybackSession.State.Finished } }
        assertPlayedContiguous(session.sink.writes.drop(writesBefore), from = 0L)
        session.release()
    }

    @Test
    fun finiteOverCap_pauseWhileIngestWaits_resumePlaysEverything() = runRealTimeTest {
        val session = FakeTransportSession(bufferConfig = overCapConfig)
        session.holdFeed.value = true
        session.load(longFlow())
        session.play()
        session.awaitIngestWaitingForSpace()

        session.pause()
        session.holdFeed.value = false
        delay(100)
        assertIs<AudioPlaybackSession.State.Paused>(session.state.value)
        val t = assertNotNull(session.currentTransport())
        assertEquals(t.readCursor + lookAheadBytes, t.buffer.writePosition, "paused: ingest still waits")

        session.resume()
        withTimeout(10_000) { session.state.first { it is AudioPlaybackSession.State.Finished } }
        assertPlayedContiguous(session.sink.writes, from = 0L)
        session.release()
    }

    @Test
    fun finiteOverCap_stopWhileIngestWaits_cancelsProducer() = runRealTimeTest {
        val session = FakeTransportSession(bufferConfig = overCapConfig)
        val completion = CompletableDeferred<Throwable?>()
        session.holdFeed.value = true
        session.load(longFlow(completion = completion))
        session.play()
        session.awaitIngestWaitingForSpace()

        session.stop()
        val cause = withTimeout(2_000) { completion.await() }
        assertIs<kotlin.coroutines.cancellation.CancellationException>(cause)
        assertIs<AudioPlaybackSession.State.Idle>(session.state.value)

        // The session is still usable.
        session.holdFeed.value = false
        val pcm = ByteArray(format.bytesPerFrame * 160) { 4 }
        session.load(AudioFlow(format, flowOf(pcm), knownByteCount = pcm.size.toLong()))
        session.play()
        withTimeout(5_000) { session.state.first { it is AudioPlaybackSession.State.Finished } }
        session.release()
        assertTrue(session.scopeJob.isCancelled)
    }

    /** Regression: play() while Paused re-collected the flow and restarted at 0. */
    @Test
    fun finiteOverCap_playWhilePaused_continuesFromCursor() = runRealTimeTest {
        val session = FakeTransportSession(bufferConfig = overCapConfig)
        val collections = AtomicInt(0)
        session.holdFeed.value = true
        session.load(longFlow(collections = collections))
        session.play()
        session.awaitIngestWaitingForSpace()

        session.pause()
        val t = assertNotNull(session.currentTransport())
        val cursorAtPause = t.readCursor
        assertTrue(cursorAtPause > 0L)
        session.holdFeed.value = false

        session.play() // Player.start() after Player.pause()
        assertTrue(t === session.currentTransport(), "same generation: transport must be kept")
        assertTrue(t.readCursor >= cursorAtPause, "cursor reset to ${t.readCursor}")
        withTimeout(10_000) { session.state.first { it is AudioPlaybackSession.State.Finished } }

        assertEquals(1, collections.load(), "flow must not be collected again")
        assertPlayedContiguous(session.sink.writes, from = 0L)
        session.release()
    }

    /** Regression: a device error left a backpressured ingest suspended, holding the producer. */
    @Test
    fun finiteOverCap_feedFailure_cancelsProducer() = runRealTimeTest {
        val session = FakeTransportSession(bufferConfig = overCapConfig)
        val completion = CompletableDeferred<Throwable?>()
        session.holdFeed.value = true
        session.load(longFlow(completion = completion))
        session.play()
        session.awaitIngestWaitingForSpace()

        session.writeFailure = IllegalStateException("output route gone")
        session.holdFeed.value = false
        val terminal = withTimeout(5_000) { session.state.first { it is AudioPlaybackSession.State.Error } }
        assertEquals("output route gone", assertIs<AudioPlaybackSession.State.Error>(terminal).error.message)

        val cause = withTimeout(2_000) { completion.await() }
        assertIs<kotlin.coroutines.cancellation.CancellationException>(cause)

        // A later play() re-ingests from the start (the truncated buffer is not replayed).
        session.writeFailure = null
        val writesBefore = session.sink.writes.size
        session.play()
        withTimeout(10_000) { session.state.first { it is AudioPlaybackSession.State.Finished } }
        assertPlayedContiguous(session.sink.writes.drop(writesBefore), from = 0L)
        session.release()
    }

    /**
     * Regression: a device failure in play() waits for the producer to stop; a stop()
     * meanwhile was overwritten with State.Error once the producer finished.
     */
    @Test
    fun finiteOverCap_failedPlayWaitingForProducer_doesNotOverrideStop() = runRealTimeTest {
        val session = FakeTransportSession(bufferConfig = overCapConfig)
        val cancelling = CompletableDeferred<Unit>()
        val producerMayFinish = CompletableDeferred<Unit>()
        val slowToCancel = longFlow().onCompletion {
            if (it is kotlin.coroutines.cancellation.CancellationException) {
                cancelling.complete(Unit)
                withContext(NonCancellable) { producerMayFinish.await() } // e.g. a blocking read
            }
        }
        session.holdFeed.value = true
        session.load(AudioFlow(format, slowToCancel, knownByteCount = longPcm.size.toLong()))
        session.play()
        session.awaitIngestWaitingForSpace()
        session.pause()

        session.deviceReadyFailure = IllegalStateException("output route gone")
        val failingPlay = launch { session.play() } // continues the paused generation
        withTimeout(2_000) { cancelling.await() }
        session.stop()
        producerMayFinish.complete(Unit)
        withTimeout(2_000) { failingPlay.join() }

        assertIs<AudioPlaybackSession.State.Idle>(session.state.value)
        session.release()
    }

    /**
     * Regression: a resume() while a failed play() waits for the producer to stop
     * fed the same controller, whose cancelled ingest was never marked failed, so the
     * feed loop underran forever in Playing instead of ending.
     */
    @Test
    fun finiteOverCap_resumeWhileFailedPlayWaitsForProducer_ends() = runRealTimeTest {
        val session = FakeTransportSession(bufferConfig = overCapConfig)
        val cancelling = CompletableDeferred<Unit>()
        val producerMayFinish = CompletableDeferred<Unit>()
        val slowToCancel = longFlow().onCompletion {
            if (it is kotlin.coroutines.cancellation.CancellationException) {
                cancelling.complete(Unit)
                withContext(NonCancellable) { producerMayFinish.await() } // e.g. a blocking read
            }
        }
        session.holdFeed.value = true
        session.load(AudioFlow(format, slowToCancel, knownByteCount = longPcm.size.toLong()))
        session.play()
        session.awaitIngestWaitingForSpace()
        session.pause()

        session.deviceReadyFailure = IllegalStateException("output route gone")
        val failingPlay = launch { session.play() } // continues the paused generation
        withTimeout(2_000) { cancelling.await() }
        session.deviceReadyFailure = null
        session.resume()
        producerMayFinish.complete(Unit)
        withTimeout(2_000) { failingPlay.join() }
        session.holdFeed.value = false

        val terminal = withTimeout(10_000) {
            session.state.first { it is AudioPlaybackSession.State.Error || it is AudioPlaybackSession.State.Finished }
        }
        val error = assertIs<AudioPlaybackSession.State.Error>(terminal)
        assertEquals("output route gone", error.error.message)
        session.release()
    }

    /** Regression: load() of another flow left the old backpressured ingest suspended. */
    @Test
    fun finiteOverCap_loadWhileIngestWaits_cancelsProducer() = runRealTimeTest {
        val session = FakeTransportSession(bufferConfig = overCapConfig)
        val completion = CompletableDeferred<Throwable?>()
        session.holdFeed.value = true
        session.load(longFlow(completion = completion))
        session.play()
        session.awaitIngestWaitingForSpace()

        val pcm = ByteArray(format.bytesPerFrame * 160) { 4 }
        session.load(AudioFlow(format, flowOf(pcm), knownByteCount = pcm.size.toLong()))
        val cause = withTimeout(2_000) { completion.await() }
        assertIs<kotlin.coroutines.cancellation.CancellationException>(cause)
        assertIs<AudioPlaybackSession.State.Ready>(session.state.value)

        session.holdFeed.value = false
        session.play()
        withTimeout(5_000) { session.state.first { it is AudioPlaybackSession.State.Finished } }
        session.release()
    }

    @Test
    fun finiteOverCap_producerError_surfacesAsErrorAfterPlayingDecodedAudio() = runRealTimeTest {
        val session = FakeTransportSession(bufferConfig = overCapConfig)
        val failAt = ringBytes.toInt() * 3 // well past one ring
        session.load(longFlow(failAfterBytes = failAt))
        session.play()

        val terminal = withTimeout(10_000) {
            session.state.first { it is AudioPlaybackSession.State.Error || it is AudioPlaybackSession.State.Finished }
        }
        val error = assertIs<AudioPlaybackSession.State.Error>(terminal)
        assertTrue(error.error.message!!.startsWith("decode failed"))
        // Chunks are 3000 bytes: the failure happens at the first chunk boundary >= failAt.
        val delivered = ((failAt + 2_999) / 3_000) * 3_000L
        assertPlayedContiguous(session.sink.writes, from = 0L, until = delivered)
        session.release()
    }

    // --- Files streamed with AudioFileReader.stream() ---

    private val flac = FlacFixtures.multiFrameTiny(100) // 2 s, 64 000 bytes of PCM
    private val flacPcm = AudioFileReader.read(flac).toByteArray()

    /**
     * Plays [audio] to the end twice; all of [pcm] must reach the device, in order, both times.
     * [overCap]: the PCM does not fit the buffer, so decoding must wait for playback.
     */
    private suspend fun assertPlaysAndReplaysInFull(audio: AudioFlow, pcm: ByteArray, overCap: Boolean) {
        val session = FakeTransportSession(if (overCap) overCapConfig else PlaybackBufferConfig())
        session.load(audio)
        repeat(2) {
            val writesBefore = session.sink.writes.size
            session.holdFeed.value = overCap
            session.play()
            if (overCap) {
                session.awaitIngestWaitingForSpace()
                session.holdFeed.value = false
            }
            withTimeout(10_000) { session.state.first { it is AudioPlaybackSession.State.Finished } }
            assertPlayedContiguous(session.sink.writes.drop(writesBefore), from = 0L, source = pcm)
        }
        session.release()
    }

    @Test
    fun streamedFlac_fittingTheBuffer_playsInFull() = runRealTimeTest {
        assertPlaysAndReplaysInFull(AudioFileReader.stream(flac), flacPcm, overCap = false)
    }

    @Test
    fun streamedFlac_overCap_playsInFull() = runRealTimeTest {
        assertPlaysAndReplaysInFull(AudioFileReader.stream(flac), flacPcm, overCap = true)
    }

    @Test
    fun streamedWav_overCap_playsInFull() = runRealTimeTest {
        val wav = Buffer().also { writeWav(AudioSource.of(format, *longPcm), it) }.readByteArray()
        assertPlaysAndReplaysInFull(AudioFileReader.stream(wav), longPcm, overCap = true)
    }

    /** Regression: a file whose header gives no length was treated as live and lost its start. */
    @Test
    fun streamedFlac_unknownLength_playsInFull() = runRealTimeTest {
        val audio = AudioFileReader.stream(flac.copyOf().also { FlacFixtures.setTotalSamples(it, 0) })
        assertNull(audio.knownByteCount)
        assertPlaysAndReplaysInFull(audio, flacPcm, overCap = true)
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

    /** While `true`, the feed loop parks after each device write (simulates a slow device). */
    val holdFeed = MutableStateFlow(false)

    /** `true` while the feed loop is parked by [holdFeed]. */
    val feedHeld = MutableStateFlow(false)

    override suspend fun paceAfterTransportWrite(bytesWritten: Int, format: AudioFormat) {
        if (!holdFeed.value) return
        feedHeld.value = true
        holdFeed.first { !it }
        feedHeld.value = false
    }

    /** When set, device writes throw it (simulates a lost output route). */
    @kotlin.concurrent.Volatile
    var writeFailure: Throwable? = null

    /** When `true`, feed loops start undispatched (run inside the launching call). */
    @kotlin.concurrent.Volatile
    var feedLoopUndispatched = false

    override val feedLoopStart: CoroutineStart
        get() = if (feedLoopUndispatched) CoroutineStart.UNDISPATCHED else CoroutineStart.DEFAULT

    /** When set, re-opening the device for a retained buffer throws it. */
    @kotlin.concurrent.Volatile
    var deviceReadyFailure: Throwable? = null

    override suspend fun ensureDeviceReadyForTransport(format: AudioFormat): AudioFormat {
        deviceReadyFailure?.let { throw it }
        return format
    }

    /** When set, closing the device throws it. */
    @kotlin.concurrent.Volatile
    var stopFailure: Throwable? = null

    override fun onTransportStopped() {
        stopFailure?.let { throw it }
    }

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
            writeFailure?.let { throw it }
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
