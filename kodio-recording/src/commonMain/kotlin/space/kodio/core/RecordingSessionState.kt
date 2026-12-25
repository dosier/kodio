package space.kodio.core

/**
 * Extension to convert legacy recording session states to the unified state.
 */
fun AudioRecordingSession.State.toSessionState(): AudioSessionState = when (this) {
    is AudioRecordingSession.State.Idle -> AudioSessionState.Idle
    is AudioRecordingSession.State.Recording -> AudioSessionState.Active
    is AudioRecordingSession.State.Paused -> AudioSessionState.Paused
    is AudioRecordingSession.State.Stopped -> AudioSessionState.Complete
    is AudioRecordingSession.State.Error -> AudioSessionState.Failed(AudioError.from(error))
}
