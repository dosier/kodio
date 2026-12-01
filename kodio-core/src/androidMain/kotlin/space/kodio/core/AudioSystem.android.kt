package space.kodio.core

import android.content.Context
import android.media.AudioManager
import java.lang.ref.WeakReference

/**
 * Android implementation for AudioSystem.
 */
actual val SystemAudioSystem: AudioSystem = AndroidAudioSystem

object AndroidAudioSystem : SystemAudioSystemImpl() {

    private lateinit var context: WeakReference<Context>

    fun setApplicationContext(appContext: Context) {
        this.context = WeakReference(appContext.applicationContext)
    }

    override suspend fun listOutputDevices(): List<AudioDevice.Output> =
        requireContext().audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { it.toOutputDevice() }

    override suspend fun createPlaybackSession(requestedDevice: AudioDevice.Output?): AudioPlaybackSession =
        AndroidAudioPlaybackSession(requireContext(), requestedDevice)

    @InternalKodioApi
    fun requireContext(): Context =
        requireNotNull(if (this::context.isInitialized) context.get() else null) {
            "AndroidAudioSystem not initialized. Call AndroidAudioSystem.setApplicationContext(context) first."
        }
}
