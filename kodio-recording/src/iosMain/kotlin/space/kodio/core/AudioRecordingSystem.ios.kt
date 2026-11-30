package space.kodio.core

import platform.AVFAudio.AVAudioSession
import platform.AVFAudio.AVAudioSessionPortDescription
import platform.AVFAudio.availableInputs
import space.kodio.core.logging.kodioLogger
import space.kodio.core.security.AudioPermissionDeniedException
import space.kodio.core.security.AudioPermissionManager

private val logger = kodioLogger("IosAudioRecordingSystem")

/**
 * IOS implementation for [AudioRecordingSystem].
 *
 * @see IosAudioRecordingSession for recording session implementation.
 */
actual val SystemAudioRecordingSystem: AudioRecordingSystem = object : SystemAudioRecordingSystemImpl() {

    private val audioSession get() = AVAudioSession.sharedInstance()

    override val permissionManager: AudioPermissionManager
        get() = IosAudioPermissionManager

    override suspend fun listInputDevices(): List<AudioDevice.Input> {
        return try {
            permissionManager.withMicrophonePermission {
                audioSession.availableInputs
                    ?.filterIsInstance<AVAudioSessionPortDescription>()
                    ?.map { port ->
                        AudioDevice.Input(
                            id = port.UID(),
                            name = port.portName(),
                            formatSupport = AudioFormatSupport.Unknown
                        )
                    }
                    ?: emptyList()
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
            IosAudioRecordingSession(requestedDevice, requestedFormat ?: DefaultAppleRecordingAudioFormat)
        }
}
