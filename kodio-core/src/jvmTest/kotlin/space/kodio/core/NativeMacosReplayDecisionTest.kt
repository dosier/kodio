package space.kodio.core

import space.kodio.core.NativeMacosAudioPlaybackSession.Companion.needsFreshNativeStream
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The native macOS bridge feeds a single-use channel-backed AudioFlow. "Play again"
 * after Finished may only replay the retained native buffer while it still starts
 * at 0; otherwise the JVM side must begin a new native stream.
 */
class NativeMacosReplayDecisionTest {

    private val finished = AudioPlaybackSession.State.Finished

    @Test
    fun finishedRingWithoutStart_needsFreshStream() {
        assertTrue(needsFreshNativeStream(finished, BufferedRange(540.seconds, 600.seconds)))
    }

    @Test
    fun finishedWholeBuffer_replaysRetained() {
        assertFalse(needsFreshNativeStream(finished, BufferedRange(Duration.ZERO, 30.seconds)))
        assertFalse(needsFreshNativeStream(finished, BufferedRange.Empty))
    }

    @Test
    fun pausedAfterSeekIntoTail_replaysRetained() {
        // A seek after Finished moves to Paused: resume must play the retained tail.
        assertFalse(
            needsFreshNativeStream(AudioPlaybackSession.State.Paused, BufferedRange(540.seconds, 600.seconds)),
        )
    }
}
