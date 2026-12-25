package space.kodio.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf

internal class FakeRecordingSession(
    private val testData: ByteArray = byteArrayOf(1, 2, 3, 4),
) : AudioRecordingSession {
    private val _state = MutableStateFlow<AudioRecordingSession.State>(AudioRecordingSession.State.Idle)
    override val state: StateFlow<AudioRecordingSession.State> = _state

    private val _audioFlow = MutableStateFlow<AudioFlow?>(null)
    override val audioFlow: StateFlow<AudioFlow?> = _audioFlow

    var resetCalled = false
    var pauseCalled = false
    var resumeCalled = false
    private val format = AudioQuality.Standard.format

    override suspend fun start() {
        _state.value = AudioRecordingSession.State.Recording
        _audioFlow.value = AudioFlow(format, flowOf(testData))
    }

    override suspend fun pause() {
        pauseCalled = true
        _state.value = AudioRecordingSession.State.Paused
    }

    override suspend fun resume() {
        resumeCalled = true
        _state.value = AudioRecordingSession.State.Recording
    }

    override fun stop() {
        _state.value = AudioRecordingSession.State.Stopped
    }

    override fun reset() {
        resetCalled = true
        _state.value = AudioRecordingSession.State.Idle
        _audioFlow.value = null
    }
}
