package space.kodio.core

public expect val SystemAudioSystem: AudioSystem

/**
 * Manages audio output devices and playback sessions.
 *
 * Recording lives in the `kodio-recording` artifact (`AudioRecordingSystem`), so an
 * iOS app that only plays audio does not link any microphone API.
 */
public sealed interface AudioSystem {

    /** Lists all available audio output devices. */
    suspend fun listOutputDevices(): List<AudioDevice.Output>

    /**
     * Creates a playback session with the specified output device.
     *
     * @param requestedDevice The requested output device to play to (not all platforms support this).
     */
    suspend fun createPlaybackSession(requestedDevice: AudioDevice.Output? = null): AudioPlaybackSession
}

abstract class SystemAudioSystemImpl : AudioSystem
