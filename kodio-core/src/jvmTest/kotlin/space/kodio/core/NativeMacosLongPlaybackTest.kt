package space.kodio.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * JVM → Panama → K/N playback of known-length audio over the buffer cap. The K/N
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

    private fun longFlow(producer: Producer): AudioFlow {
        val chunk = ByteArray(format.sampleRate / 10 * format.bytesPerFrame) // 100 ms
        val data = flow {
            var sent = 0L
            while (sent < totalBytes) {
                emit(chunk.copyOf())
                sent += chunk.size
                producer.emitted.addAndGet(chunk.size.toLong())
            }
        }.onCompletion { producer.completion.complete(it) }
        return AudioFlow(format, data, knownByteCount = totalBytes)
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

    private suspend fun playPausedUntilBlocked(session: AudioPlaybackSession, producer: Producer) {
        session.load(longFlow(producer))
        session.play()
        session.pause()
        producer.awaitBlocked()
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
}
