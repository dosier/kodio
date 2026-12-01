package space.kodio.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class RecordingSessionStateTest {

    // ==================== Recording State Conversion Tests ====================

    @Test
    fun `Recording Idle converts to SessionState Idle`() {
        val state = AudioRecordingSession.State.Idle
        assertEquals(AudioSessionState.Idle, state.toSessionState())
    }

    @Test
    fun `Recording Recording converts to SessionState Active`() {
        val state = AudioRecordingSession.State.Recording
        assertEquals(AudioSessionState.Active, state.toSessionState())
    }

    @Test
    fun `Recording Stopped converts to SessionState Complete`() {
        val state = AudioRecordingSession.State.Stopped
        assertEquals(AudioSessionState.Complete, state.toSessionState())
    }

    @Test
    fun `Recording Error converts to SessionState Failed with wrapped error`() {
        val cause = RuntimeException("Test error")
        val state = AudioRecordingSession.State.Error(cause)
        val result = state.toSessionState()
        
        assertIs<AudioSessionState.Failed>(result)
        assertIs<AudioError.Unknown>(result.error)
    }
}
