package space.kodio.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * JVM → Panama → K/N playback of audio that does not fit the buffer. The K/N
 * ingest waits for playback, so while paused the JVM ingest blocks inside the native
 * append. Replacing or stopping the stream must release it (and its producer).
 *
 * Every test pauses right after play(); the audio is silence.
 */
class NativeMacosLongPlaybackTest {

    private val format = AudioFormat(
        sampleRate = 48_000,
        channels = Channels.Stereo,
        encoding = SampleEncoding.PcmInt(
            bitDepth = IntBitDepth.Sixteen,
            endianness = Endianness.Little,
            signed = true,
            layout = SampleLayout.Interleaved,
        ),
    )

    /** 400 s of silence: ~77 MB, over the 64 MB cap. */
    private val totalBytes = format.sampleRate.toLong() * format.bytesPerFrame * 400

    private class Producer {
        val emitted = AtomicLong(0)
        val completion = CompletableDeferred<Throwable?>()
    }

    private fun longFlow(producer: Producer, knownByteCount: Long? = totalBytes): AudioFlow {
        val chunk = ByteArray(format.sampleRate / 10 * format.bytesPerFrame) // 100 ms
        val data = flow {
            var sent = 0L
            while (sent < totalBytes) {
                emit(chunk.copyOf())
                sent += chunk.size
                producer.emitted.addAndGet(chunk.size.toLong())
            }
        }.onCompletion { producer.completion.complete(it) }
        return AudioFlow(format, data, knownByteCount, isOnDemand = true)
    }

    private fun nativeAvailable(): Boolean =
        System.getProperty("os.name").lowercase().contains("mac") &&
            NativeMacosAudioSystem.isAvailable &&
            !isJavaSoundForced()

    /** Waits until the producer stopped being pulled: ingest is blocked on backpressure. */
    private suspend fun Producer.awaitBlocked() {
        withTimeout(15.seconds) {
            var last = -1L
            while (true) {
                val now = emitted.get()
                if (now > 0 && now == last) break
                last = now
                delay(500)
            }
        }
        assertTrue(emitted.get() < totalBytes, "ingest must wait for playback, not read everything")
    }

    private suspend fun playPausedUntilBlocked(
        session: AudioPlaybackSession,
        producer: Producer,
        knownByteCount: Long? = totalBytes,
    ) {
        session.load(longFlow(producer, knownByteCount))
        session.play()
        session.pause()
        producer.awaitBlocked()
    }

    /** Regression: a file of unknown length was treated as live, so only its last minute played. */
    @Test
    fun unknownLengthOnDemand_ingestWaitsForPlayback() {
        if (!nativeAvailable()) return
        runBlocking {
            val session = SystemAudioSystem.createPlaybackSession(null)
            try {
                playPausedUntilBlocked(session, Producer(), knownByteCount = null)
            } finally {
                session.release()
            }
        }
    }

    /** Regression: stop() left the JVM ingest blocked in the native append forever. */
    @Test
    fun stopWhileIngestBlocked_releasesProducer() {
        if (!nativeAvailable()) return
        runBlocking {
            val session = SystemAudioSystem.createPlaybackSession(null)
            try {
                val producer = Producer()
                playPausedUntilBlocked(session, producer)

                session.stop()
                val cause = withTimeout(5.seconds) { producer.completion.await() }
                assertIs<CancellationException>(cause)
            } finally {
                session.release()
            }
        }
    }

    /** Regression: load() of another flow left the old ingest blocked in the native append. */
    @Test
    fun loadWhileIngestBlocked_releasesProducer() {
        if (!nativeAvailable()) return
        runBlocking {
            val session = SystemAudioSystem.createPlaybackSession(null)
            try {
                val producer = Producer()
                playPausedUntilBlocked(session, producer)

                session.load(longFlow(Producer()))
                val cause = withTimeout(5.seconds) { producer.completion.await() }
                assertIs<CancellationException>(cause)
                assertIs<AudioPlaybackSession.State.Ready>(session.state.value)
            } finally {
                session.release()
            }
        }
    }

    /**
     * Regression: after load() + a pre-play seek, play() took the old flow's
     * still-running ingest for the new stream's and never collected the new flow.
     */
    @Test
    fun loadSeekPlay_feedsTheNewFlow() {
        if (!nativeAvailable()) return
        runBlocking {
            val session = SystemAudioSystem.createPlaybackSession(null)
            try {
                playPausedUntilBlocked(session, Producer())

                val next = Producer()
                session.load(longFlow(next))
                assertIs<SeekResult.Applied>(session.seekTo(5.seconds))
                session.play()
                session.pause()
                withTimeout(5.seconds) {
                    while (next.emitted.get() == 0L) delay(20)
                }
            } finally {
                session.release()
            }
        }
    }

    /**
     * Regression: a cancelled ingest whose upstream then threw (e.g. a blocking read
     * of a resource closed under it) reported its failure into, and ended, the
     * stream of the next play().
     */
    @Test
    fun cancelledIngestFailure_doesNotFailTheNextStream() {
        if (!nativeAvailable()) return
        runBlocking {
            val session = SystemAudioSystem.createPlaybackSession(null)
            val reading = CountDownLatch(1)
            val readMayFail = CountDownLatch(1)
            try {
                val chunk = ByteArray(format.sampleRate / 10 * format.bytesPerFrame)
                val stale = flow {
                    emit(chunk.copyOf())
                    reading.countDown()
                    readMayFail.await(10, TimeUnit.SECONDS) // a blocking read cancel cannot interrupt
                    throw IOException("resource closed under read")
                }
                session.load(AudioFlow(format, stale, knownByteCount = totalBytes))
                session.play()
                assertTrue(reading.await(5, TimeUnit.SECONDS))
                session.stop()

                val pcm = ByteArray(format.sampleRate * format.bytesPerFrame) // 1 s
                session.load(AudioFlow(format, flowOf(pcm), knownByteCount = pcm.size.toLong()))
                session.play()
                readMayFail.countDown()

                val terminal = withTimeout(10.seconds) {
                    session.state.first {
                        it is AudioPlaybackSession.State.Finished || it is AudioPlaybackSession.State.Error
                    }
                }
                assertIs<AudioPlaybackSession.State.Finished>(terminal)
            } finally {
                readMayFail.countDown()
                session.release()
            }
        }
    }
}
