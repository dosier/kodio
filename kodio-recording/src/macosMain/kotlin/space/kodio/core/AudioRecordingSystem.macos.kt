package space.kodio.core

import platform.CoreAudio.kAudioObjectPropertyScopeInput
import space.kodio.core.logging.kodioLogger
import space.kodio.core.security.AudioPermissionDeniedException
import space.kodio.core.security.AudioPermissionManager

private val logger = kodioLogger("MacosAudioRecordingSystem")

/**
 * macOS implementation for [AudioRecordingSystem].
 *
 * Enumerates devices via CoreAudio HAL:
 *  - listInputDevices(): devices with any input channels
 *
 * @see MacosAudioRecordingSession
 */
actual val SystemAudioRecordingSystem: AudioRecordingSystem = object : SystemAudioRecordingSystemImpl() {

    override val permissionManager: AudioPermissionManager
        get() = MacosAudioPermissionManager

    override suspend fun listInputDevices(): List<AudioDevice.Input> {
        // Listing itself doesn’t require mic permission on macOS,
        // but if your app policy wants a permission gate, keep it.
        return try {
            permissionManager.withMicrophonePermission {
                enumerateDevices(scope = kAudioObjectPropertyScopeInput)
                    .map {
                        AudioDevice.Input(
                            id = it.uid,
                            name = it.name,
                            formatSupport = it.formatSupport
                        )
                    }
            }
        } catch (e: AudioPermissionDeniedException) {
            logger.warn(e) { "Cannot list input devices: microphone permission denied" }
            emptyList()
        }
    }

    override suspend fun createRecordingSession(
        requestedDevice: AudioDevice.Input?,
        requestedFormat: AudioFormat?,
    ): AudioRecordingSession =
        permissionManager.withMicrophonePermission {
            MacosAudioRecordingSession(requestedDevice, requestedFormat)
        }
}
