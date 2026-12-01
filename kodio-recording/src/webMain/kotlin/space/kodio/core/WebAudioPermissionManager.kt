package space.kodio.core

import js.array.toList
import space.kodio.core.security.AudioPermissionManager
import web.events.Event
import web.events.EventHandler
import web.mediadevices.getUserMedia
import web.navigator.navigator
import space.kodio.core.logging.kodioLogger
import web.permissions.*

private val logger = kodioLogger("WebPermissions")

open class WebAudioPermissionManager : AudioPermissionManager() {

    override suspend fun requestPermission() {
        try {
            val constraints = createMediaStreamConstraints(
                audio = createMediaTrackConstraints(deviceId = null, sampleRate = 48000, channelCount = 1)
            )
            logger.debug { "Requesting microphone permission via getUserMedia" }
            val stream = navigator.mediaDevices.getUserMedia(constraints)
            stream.getTracks().toList().forEach { it.stop() }
            logger.debug { "Microphone permission granted" }
            setState(State.Granted)
        } catch (e: Throwable) {
            logger.warn(e) { "Microphone permission request failed" }
            setState(State.Denied)
        }
        registerOnChangeListener()
    }

    private suspend fun registerOnChangeListener() {
        val status = navigator.permissions.query(microphonePermissionDescriptor)
        status.onchange = EventHandler { a: Event ->
            runCatching {
                val currentState = a.currentTarget as PermissionStatus
                setState(toState(currentState))
            }.onFailure {
                logger.error(it) { "Permission change handling failed" }
                setState(State.Unknown)
            }
        }
    }

    override fun requestRedirectToSettings() {
        throw Error.SettingsRedirectionNotSupported
    }

    override suspend fun checkState(): State {
        val status = navigator.permissions.query(microphonePermissionDescriptor)
        return toState(status)
    }

    private fun toState(result: PermissionStatus): State = when (result.state) {
        PermissionState.denied -> State.Denied
        PermissionState.granted -> State.Granted
        PermissionState.prompt -> State.Unknown
    }
}
