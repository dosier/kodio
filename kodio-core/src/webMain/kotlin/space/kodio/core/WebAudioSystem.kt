package space.kodio.core

import js.array.toList
import space.kodio.core.util.namedLogger
import web.mediadevices.MediaDeviceInfo
import web.mediadevices.MediaDeviceKind
import web.mediadevices.audiooutput
import web.mediadevices.enumerateDevices
import web.navigator.navigator

private val logger = namedLogger("WebAudioSystem")

open class WebAudioSystem : SystemAudioSystemImpl() {

    /**
     * Lists the output devices the browser reports.
     *
     * Browsers only reveal output devices (and their labels) once the page holds the
     * microphone permission, so this is empty until then. It never asks for the
     * permission itself: that is `kodio-recording`'s job.
     */
    override suspend fun listOutputDevices(): List<AudioDevice.Output> =
        navigator
            .mediaDevices
            .enumerateDevices()
            .toList()
            .filter { it.kind == MediaDeviceKind.audiooutput }
            .filter { it.deviceId.isNotEmpty() }
            .map(::toOutputDevice)
            .also { devices ->
                logger.debug {
                    "Enumerated ${devices.size} output device(s): " +
                        devices.joinToString { "${it.name.ifBlank { "<no-label>" }}(${it.id.take(12)})" }
                }
            }

    override suspend fun createPlaybackSession(requestedDevice: AudioDevice.Output?): AudioPlaybackSession {
        // Output routing via AudioContext.setSinkId is Chrome/Edge-only; keep unsupported for now.
        if (requestedDevice != null) {
            throw AudioError.DeviceSelectionUnsupported(AudioError.DeviceSelectionUnsupported.Kind.Output)
        }
        return WebAudioPlaybackSession()
    }
}

private fun toOutputDevice(info: MediaDeviceInfo): AudioDevice.Output = AudioDevice.Output(
    id = info.deviceId,
    name = info.label.ifBlank { "Audio output (${info.deviceId.take(8)})" },
    formatSupport = AudioFormatSupport.Unknown
)
