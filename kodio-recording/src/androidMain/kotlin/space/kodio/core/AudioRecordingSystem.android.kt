package space.kodio.core

import android.content.Context
import android.media.AudioManager
import space.kodio.core.security.AudioPermissionManager

/**
 * Android implementation for [AudioRecordingSystem].
 * IMPORTANT: You must add the `RECORD_AUDIO` permission to your AndroidManifest.xml
 * and handle the runtime permission request in your application.
 *
 * It uses the application context set on [AndroidAudioSystem]
 * (`Kodio.initialize(...)`).
 */
actual val SystemAudioRecordingSystem: AudioRecordingSystem = AndroidAudioRecordingSystem

internal object AndroidAudioRecordingSystem : SystemAudioRecordingSystemImpl() {

    override val permissionManager: AudioPermissionManager
        get() = AndroidAudioPermissionManager

    override suspend fun listInputDevices(): List<AudioDevice.Input> =
        (AndroidAudioSystem.requireContext().getSystemService(Context.AUDIO_SERVICE) as AudioManager)
            .getDevices(AudioManager.GET_DEVICES_INPUTS)
            .map { it.toInputDevice() }

    override suspend fun createRecordingSession(
        requestedDevice: AudioDevice.Input?,
        requestedFormat: AudioFormat?,
    ): AudioRecordingSession =
        permissionManager.withMicrophonePermission {
            AndroidAudioRecordingSession(
                AndroidAudioSystem.requireContext(),
                requestedDevice,
                requestedFormat ?: DefaultAndroidRecordingAudioFormat,
            )
        }
}
