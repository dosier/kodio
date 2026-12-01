package space.kodio.core

import platform.AVFAudio.AVAudioSession
import platform.AVFAudio.AVAudioSessionPortDescription
import platform.AVFAudio.availableInputs
import platform.AVFAudio.currentRoute
import space.kodio.core.security.AudioPermissionDeniedException
import space.kodio.core.security.AudioPermissionManager
import space.kodio.core.IosAudioPermissionManager
import space.kodio.core.util.namedLogger

/**
 * IOS implementation for [AudioSystem].
 *
 * @see IosAudioPlaybackSession for playback session implementation.
 * @see IosAudioRecordingSession for recording session implementation.
 */
private val logger = namedLogger("IosAudioSystem")

actual val SystemAudioSystem: AudioSystem = object : SystemAudioSystemImpl() {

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

    override suspend fun listOutputDevices(): List<AudioDevice.Output> {
        return audioSession.currentRoute.outputs
            .filterIsInstance<AVAudioSessionPortDescription>()
            .map { port ->
                AudioDevice.Output(
                    id = port.UID(),
                    name = port.portName(),
                    formatSupport = AudioFormatSupport.Unknown
                )
            }
    }

    override suspend fun createRecordingSession(
        requestedDevice: AudioDevice.Input?,
        requestedFormat: AudioFormat?,
    ): AudioRecordingSession {
        requireRecordableFormat(requestedFormat)
        return permissionManager.withMicrophonePermission {
            IosAudioRecordingSession(requestedDevice, requestedFormat ?: DefaultAppleRecordingAudioFormat)
        }
    }

    /**
     * In IOS, there is no control over the output device, so we ignore it.
     */
    override suspend fun createPlaybackSession(requestedDevice: AudioDevice.Output?): AudioPlaybackSession =
        IosAudioPlaybackSession()
}