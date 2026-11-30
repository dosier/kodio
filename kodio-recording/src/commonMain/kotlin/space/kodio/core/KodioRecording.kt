package space.kodio.core

import kotlinx.coroutines.delay
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import space.kodio.core.security.AudioPermissionManager

// Recording entry points for [Kodio]. They are extensions because they live in
// `kodio-recording`: `kodio-core` holds the object and must not reference any
// microphone API.

// ==================== DEVICE LISTING ====================

/**
 * Lists all available audio input devices (microphones).
 */
suspend fun Kodio.listInputDevices(): List<AudioDevice.Input> =
    SystemAudioRecordingSystem.listInputDevices()

// ==================== PERMISSIONS ====================

private val sharedMicrophonePermission: MicrophonePermission by lazy {
    MicrophonePermission(SystemAudioRecordingSystem.permissionManager)
}

/**
 * The current state of the microphone permission.
 * This is a singleton instance for consistent state tracking.
 */
val Kodio.microphonePermission: MicrophonePermission
    get() = sharedMicrophonePermission

/**
 * Wrapper around the permission manager for a cleaner API.
 */
class MicrophonePermission internal constructor(
    private val manager: AudioPermissionManager
) {
    /** Current permission state as a StateFlow */
    val state get() = manager.state

    /** Whether permission is currently granted */
    val isGranted: Boolean
        get() = manager.state.value == AudioPermissionManager.State.Granted

    /** Request microphone permission from the user */
    suspend fun request() = manager.requestPermission()

    /** Refresh and return the current permission state */
    suspend fun refresh() = manager.refreshState()
}

// ==================== RECORDER CREATION ====================

/**
 * Creates a new [Recorder] instance for recording audio.
 *
 * @param quality The audio quality preset (default: Standard)
 * @param device Optional specific input device to use
 * @param inputProcessing Platform processing of the mic signal (see [InputProcessing])
 * @return A new Recorder ready to start recording
 * @throws AudioError if session creation fails
 */
suspend fun Kodio.recorder(
    quality: AudioQuality = AudioQuality.Default,
    device: AudioDevice.Input? = null,
    inputProcessing: InputProcessing = InputProcessing.PlatformDefault,
): Recorder {
    return try {
        val session = SystemAudioRecordingSystem.createRecordingSession(
            requestedDevice = device,
            requestedFormat = quality.format,
            inputProcessing = inputProcessing,
        )
        Recorder(session, quality)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        throw AudioError.from(e)
    }
}

/**
 * Creates a new [Recorder] with custom configuration.
 *
 * @param config Configuration block for advanced options
 * @return A new Recorder ready to start recording
 * @throws AudioError if session creation fails
 */
suspend fun Kodio.recorder(config: RecorderConfig.() -> Unit): Recorder {
    val cfg = RecorderConfig().apply(config)
    return recorder(quality = cfg.quality, device = cfg.device, inputProcessing = cfg.inputProcessing)
}

// ==================== CONVENIENCE METHODS ====================

/**
 * Records audio for a specified duration.
 *
 * This is a convenience method that handles session lifecycle automatically.
 *
 * ```kotlin
 * val recording = Kodio.record(duration = 5.seconds)
 * ```
 *
 * @param duration How long to record
 * @param quality The audio quality preset
 * @param device Optional specific input device
 * @param inputProcessing Platform processing of the mic signal (see [InputProcessing])
 * @return The recorded audio
 * @throws AudioError if recording fails
 */
suspend fun Kodio.record(
    duration: Duration,
    quality: AudioQuality = AudioQuality.Default,
    device: AudioDevice.Input? = null,
    inputProcessing: InputProcessing = InputProcessing.PlatformDefault,
): AudioRecording {
    return record(quality = quality, device = device, inputProcessing = inputProcessing) { recorder ->
        recorder.start()
        delay(duration)
        recorder.stop()
        recorder.getRecording() ?: throw AudioError.NoRecordingData()
    }
}

/**
 * Records audio with manual control via a lambda.
 *
 * The recorder is automatically cleaned up when the block exits.
 *
 * ```kotlin
 * Kodio.record { recorder ->
 *     recorder.start()
 *     // ... wait for user action
 *     recorder.stop()
 *     recorder.getRecording() // access the result
 * }
 * ```
 *
 * @param quality The audio quality preset
 * @param device Optional specific input device
 * @param inputProcessing Platform processing of the mic signal (see [InputProcessing])
 * @param block The recording logic
 * @return The result from the block
 * @throws AudioError if recording fails
 */
suspend fun <T> Kodio.record(
    quality: AudioQuality = AudioQuality.Default,
    device: AudioDevice.Input? = null,
    inputProcessing: InputProcessing = InputProcessing.PlatformDefault,
    block: suspend (Recorder) -> T
): T {
    val recorder = recorder(quality = quality, device = device, inputProcessing = inputProcessing)
    return try {
        block(recorder)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        throw AudioError.from(e)
    } finally {
        recorder.release()
    }
}

/**
 * Configuration for creating a Recorder.
 */
class RecorderConfig {
    /** Audio quality preset */
    var quality: AudioQuality = AudioQuality.Default

    /** Specific input device to use (null for default) */
    var device: AudioDevice.Input? = null

    /** Platform processing of the mic signal (see [InputProcessing]) */
    var inputProcessing: InputProcessing = InputProcessing.PlatformDefault
}
