package space.kodio.core

import platform.AVFAudio.AVAudioSession
import platform.AVFAudio.AVAudioSessionPortDescription
import platform.AVFAudio.currentRoute

/**
 * IOS implementation for [AudioSystem].
 *
 * @see IosAudioPlaybackSession for playback session implementation.
 */
actual val SystemAudioSystem: AudioSystem = object : SystemAudioSystemImpl() {

    private val audioSession get() = AVAudioSession.sharedInstance()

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

    /**
     * In IOS, there is no control over the output device, so we ignore it.
     */
    override suspend fun createPlaybackSession(requestedDevice: AudioDevice.Output?): AudioPlaybackSession =
        IosAudioPlaybackSession()
}
