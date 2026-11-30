package space.kodio.core

import kotlinx.cinterop.ExperimentalForeignApi
import platform.CoreAudio.kAudioObjectPropertyScopeOutput

/**
 * macOS implementation for [AudioSystem].
 *
 * Enumerates devices via CoreAudio HAL:
 *  - listOutputDevices(): devices with any output channels
 *
 * @see MacosAudioPlaybackSession
 */
actual val SystemAudioSystem: AudioSystem = object : SystemAudioSystemImpl() {

    override suspend fun listOutputDevices(): List<AudioDevice.Output> {
        val outputs = enumerateDevices(scope = kAudioObjectPropertyScopeOutput)
        return outputs.map {
            AudioDevice.Output(
                id = it.uid,
                name = it.name,
                formatSupport = it.formatSupport
            )
        }
    }

    @ExperimentalForeignApi
    override suspend fun createPlaybackSession(requestedDevice: AudioDevice.Output?): AudioPlaybackSession =
        MacosAudioPlaybackSession(requestedDevice)
}
