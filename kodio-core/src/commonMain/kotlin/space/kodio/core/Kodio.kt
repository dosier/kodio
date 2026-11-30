package space.kodio.core

import kotlin.coroutines.cancellation.CancellationException

/**
 * Main entry point for the Kodio audio library.
 *
 * Provides a simplified, discoverable API for audio playback with sensible
 * defaults and progressive disclosure of advanced options.
 *
 * Recording (`Kodio.record`, `Kodio.recorder`, `Kodio.microphonePermission` and
 * `Kodio.listInputDevices`) comes from the `kodio-recording` artifact, as
 * extensions of this object. An iOS app that only depends on `kodio-core` links
 * no microphone API.
 *
 * ## Quick Start
 *
 * ```kotlin
 * // Play a recording
 * Kodio.play(recording)
 *
 * // Play with control
 * Kodio.play(recording) { player ->
 *     player.start()
 *     delay(2.seconds)
 *     player.pause()
 *     // ...
 * }
 * ```
 *
 * ### Platform Initialization
 *
 * **Android** - Call `Kodio.initialize(context)` once, from your `Application`
 * or `Activity`, before creating a player. Apps that record call the `Activity`
 * overload from `kodio-recording`, which also wires up the permission request.
 *
 * Other platforms (JVM, iOS, JS) work without explicit initialization.
 */
object Kodio {

    // ==================== LOGGING ====================

    /**
     * Configure Kodio's logging. Silent by default; see [space.kodio.core.logging.KodioLogging].
     *
     * ```
     * Kodio.configureLogging {
     *     minLevel = space.kodio.core.logging.LogLevel.Debug
     *     addWriter(space.kodio.core.logging.platformLogWriter())
     * }
     * ```
     */
    fun configureLogging(block: space.kodio.core.logging.KodioLogging.() -> Unit) =
        space.kodio.core.logging.KodioLogging.configure(block)

    // ==================== DEVICE LISTING ====================

    /**
     * Lists all available audio output devices (speakers).
     */
    suspend fun listOutputDevices(): List<AudioDevice.Output> =
        SystemAudioSystem.listOutputDevices()

    // ==================== PLAYER CREATION ====================

    /**
     * Creates a new [Player] instance for audio playback.
     * 
     * @param device Optional specific output device to use
     * @return A new Player ready for playback
     * @throws AudioError if session creation fails
     */
    suspend fun player(device: AudioDevice.Output? = null): Player {
        return try {
            val session = SystemAudioSystem.createPlaybackSession(device)
            Player(session)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw AudioError.from(e)
        }
    }

    /**
     * Creates a new [Player] with custom configuration.
     * 
     * @param config Configuration block for advanced options
     * @return A new Player ready for playback
     * @throws AudioError if session creation fails
     */
    suspend fun player(config: PlayerConfig.() -> Unit): Player {
        val cfg = PlayerConfig().apply(config)
        return player(device = cfg.device)
    }

    // ==================== CONVENIENCE METHODS ====================

    /**
     * Plays an [AudioRecording] to completion.
     * 
     * @param recording The audio to play
     * @param device Optional specific output device
     * @throws AudioError if playback fails
     */
    suspend fun play(
        recording: AudioRecording,
        device: AudioDevice.Output? = null
    ) {
        play(recording, device) { player ->
            player.start()
            player.awaitComplete()
        }
    }

    /**
     * Plays an [AudioRecording] with manual control via a lambda.
     * 
     * The player is automatically cleaned up when the block exits.
     * 
     * @param recording The audio to play
     * @param device Optional specific output device
     * @param block The playback control logic
     * @return The result from the block
     * @throws AudioError if playback fails
     */
    suspend fun <T> play(
        recording: AudioRecording,
        device: AudioDevice.Output? = null,
        block: suspend (Player) -> T
    ): T {
        val player = player(device)
        return try {
            player.load(recording)
            block(player)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw AudioError.from(e)
        } finally {
            player.release()
        }
    }

    /**
     * Plays an [AudioFlow] to completion (legacy compatibility).
     * 
     * @param audioFlow The audio flow to play
     * @param device Optional specific output device
     * @throws AudioError if playback fails
     */
    suspend fun play(
        audioFlow: AudioFlow,
        device: AudioDevice.Output? = null
    ) {
        val player = player(device)
        try {
            player.loadAudioFlow(audioFlow)
            player.start()
            player.awaitComplete()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw AudioError.from(e)
        } finally {
            player.release()
        }
    }
}

/**
 * Configuration for creating a Player.
 */
class PlayerConfig {
    /** Specific output device to use (null for default) */
    var device: AudioDevice.Output? = null
}
