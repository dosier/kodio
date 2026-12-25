package space.kodio.core

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Tests for the [Player] class.
 */
class PlayerTest {

    // ==================== Player Tests ====================

    @Test
    fun `Player isPlaying reflects state`() = runTest {
        val session = FakePlaybackSession()
        val player = Player(session)

        assertFalse(player.isPlaying)
        
        val recording = AudioRecording.fromPcmBytes(
            AudioQuality.Standard.format,
            byteArrayOf(1, 2, 3, 4)
        )
        player.load(recording)
        player.start()
        
        assertTrue(player.isPlaying)
    }

    @Test
    fun `Player load sets audio flow and marks ready`() = runTest {
        val session = FakePlaybackSession()
        val player = Player(session)
        
        val recording = AudioRecording.fromPcmBytes(
            AudioQuality.Standard.format,
            byteArrayOf(1, 2, 3, 4)
        )

        assertFalse(player.isReady)
        player.load(recording)
        assertTrue(player.isReady)
    }

    @Test
    fun `Player pause changes state to paused`() = runTest {
        val session = FakePlaybackSession()
        val player = Player(session)
        
        val recording = AudioRecording.fromPcmBytes(
            AudioQuality.Standard.format,
            byteArrayOf(1, 2, 3, 4)
        )

        player.load(recording)
        player.start()
        player.pause()
        
        assertTrue(player.isPaused)
        assertFalse(player.isPlaying)
    }

    @Test
    fun `Player resume after pause`() = runTest {
        val session = FakePlaybackSession()
        val player = Player(session)
        
        val recording = AudioRecording.fromPcmBytes(
            AudioQuality.Standard.format,
            byteArrayOf(1, 2, 3, 4)
        )

        player.load(recording)
        player.start()
        player.pause()
        player.resume()
        
        assertTrue(player.isPlaying)
        assertFalse(player.isPaused)
    }

    @Test
    fun `Player stop resets state`() = runTest {
        val session = FakePlaybackSession()
        val player = Player(session)
        
        val recording = AudioRecording.fromPcmBytes(
            AudioQuality.Standard.format,
            byteArrayOf(1, 2, 3, 4)
        )

        player.load(recording)
        player.start()
        player.stop()
        
        assertFalse(player.isPlaying)
        assertFalse(player.isPaused)
    }

    @Test
    fun `Player toggle starts when ready`() = runTest {
        val session = FakePlaybackSession()
        val player = Player(session)
        
        val recording = AudioRecording.fromPcmBytes(
            AudioQuality.Standard.format,
            byteArrayOf(1, 2, 3, 4)
        )

        player.load(recording)
        
        val result = player.toggle()
        assertEquals(true, result)
        assertTrue(player.isPlaying)
    }

    @Test
    fun `Player toggle pauses when playing`() = runTest {
        val session = FakePlaybackSession()
        val player = Player(session)
        
        val recording = AudioRecording.fromPcmBytes(
            AudioQuality.Standard.format,
            byteArrayOf(1, 2, 3, 4)
        )

        player.load(recording)
        player.start()
        
        val result = player.toggle()
        assertEquals(false, result)
        assertTrue(player.isPaused)
    }

    @Test
    fun `Player toggle returns null when no audio loaded`() = runTest {
        val session = FakePlaybackSession()
        val player = Player(session)

        val result = player.toggle()
        assertNull(result)
    }

    @Test
    fun `Player use extension calls stop on cleanup`() = runTest {
        val session = FakePlaybackSession()
        val player = Player(session)

        player.use {
            it.load(AudioRecording.fromPcmBytes(AudioQuality.Standard.format, byteArrayOf(1, 2)))
            it.start()
        }

        // Player.release() calls session.stop(), so state should be Idle
        assertTrue(session.stopCalled)
    }

    @Test
    fun `Player isReady includes Finished state`() = runTest {
        val session = FakePlaybackSession()
        val player = Player(session)
        
        val recording = AudioRecording.fromPcmBytes(
            AudioQuality.Standard.format,
            byteArrayOf(1, 2, 3, 4)
        )

        player.load(recording)
        session.simulateFinished()
        
        assertTrue(player.isReady)
    }

}
