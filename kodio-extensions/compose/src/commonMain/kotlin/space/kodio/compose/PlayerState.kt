package space.kodio.compose

import androidx.compose.runtime.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import space.kodio.compose.internal.pcmDuration
import space.kodio.compose.internal.seekByteOffset
import space.kodio.core.*
import space.kodio.core.logging.kodioLogger
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

private val logger = kodioLogger("PlayerState")

/**
 * State holder for audio playback in Compose.
 *
 * Provides a simplified, reactive API for playing audio that integrates
 * with Compose's state management.
 *
 * ## Example Usage
 * ```kotlin
 * @Composable
 * fun AudioPlayer(recording: AudioRecording) {
 *     val playerState = rememberPlayerState(recording)
 *
 *     Column {
 *         // Show playback status
 *         Text(
 *             when {
 *                 playerState.isLoading -> "Loading..."
 *                 playerState.isPlaying -> "Playing"
 *                 playerState.isPaused -> "Paused"
 *                 playerState.isFinished -> "Finished"
 *                 else -> "Ready"
 *             }
 *         )
 *
 *         // Play/Pause button
 *         Button(
 *             onClick = { playerState.toggle() },
 *             enabled = playerState.isReady && !playerState.isLoading
 *         ) {
 *             Text(if (playerState.isPlaying) "Pause" else "Play")
 *         }
 *
 *         // Stop button
 *         Button(onClick = { playerState.stop() }) {
 *             Text("Stop")
 *         }
 *     }
 * }
 * ```
 */
@Stable
class PlayerState internal constructor(
    private val scope: CoroutineScope,
    private val device: AudioDevice.Output?,
    private val getOnPlaybackComplete: () -> (() -> Unit)?,
    private val playerFactory: (suspend () -> Player)? = null,
) {
    private var _player: Player? = null
    private var _isPlaying = mutableStateOf(false)
    private var _isPaused = mutableStateOf(false)
    private var _isReady = mutableStateOf(false)
    private var _isLoading = mutableStateOf(false)
    private var _isFinished = mutableStateOf(false)
    private var _error = mutableStateOf<AudioError?>(null)
    private var _loadedRecording = mutableStateOf<AudioRecording?>(null)
    private var _progress = mutableFloatStateOf(0f)
    private var stateObserverJob: Job? = null
    private var progressJob: Job? = null
    private var seekJob: Job? = null
    private var playJob: Job? = null

    /** Full source recording (not a seek slice). */
    private var sourceRecording: AudioRecording? = null

    /**
     * Remembers that playback was active when a scrub/seek began so rapid
     * intermediate seeks (which stop the player) still resume afterward.
     *
     * Exposed to Compose via [isPlaying] so transport UI keeps showing the
     * pause icon while the session briefly passes through Idle/Ready.
     */
    private val _resumeAfterSeek = mutableStateOf(false)

    /**
     * Once the session is known to support transport seek ([Player.supportsTransportSeek]
     * or a non-empty [Player.bufferedRange]), PCM-window reload must not run:
     * [SeekResult.Unsupported] means out-of-window, not "use the Compose fallback".
     */
    private var transportBufferSeen: Boolean = false

    /**
     * User-facing transport intent. Cleared by [pause]/[stop] so a late
     * [AudioPlaybackSession.State.Playing] from an in-flight [playAsync] cannot
     * resurrect the UI after the user paused.
     */
    private var desiredPlaying: Boolean = false

    // Mutex for thread-safe state transitions
    private val stateMutex = Mutex()

    /**
     * Whether the player is currently playing, or seeking with intent to resume.
     *
     * While scrubbing during playback the underlying session is stopped and
     * reloaded; this stays `true` for that window so UI does not flicker to Play.
     */
    val isPlaying: Boolean
        get() = _isPlaying.value || _resumeAfterSeek.value

    /**
     * Whether the player is paused.
     */
    val isPaused: Boolean by _isPaused

    /**
     * Whether the player is ready (has audio loaded and can play).
     */
    val isReady: Boolean by _isReady

    /**
     * Whether the player is loading audio.
     */
    val isLoading: Boolean by _isLoading

    /**
     * Whether playback has finished.
     */
    val isFinished: Boolean by _isFinished

    /**
     * The most recent error, if any.
     */
    val error: AudioError? by _error

    /**
     * Whether there is an error.
     */
    val hasError: Boolean
        get() = _error.value != null

    /**
     * The currently loaded recording (full source, not a seek window).
     */
    val recording: AudioRecording? by _loadedRecording

    /**
     * Whether a recording is loaded.
     */
    val hasRecording: Boolean
        get() = _loadedRecording.value != null

    /**
     * Normalized playback position in `0f..1f` across the full [recording].
     */
    val progress: Float by _progress

    /**
     * Duration of the loaded recording from the PCM frame clock, or [Duration.ZERO]
     * if none / unknown. Uses frames (not container metadata) so [progress],
     * [position], and [seekTo] stay aligned.
     */
    val duration: Duration
        get() {
            val source = sourceRecording ?: return Duration.ZERO
            return pcmDuration(source.format, source.frameCount)
        }

    /**
     * Estimated playback position derived from [progress] and [duration].
     */
    val position: Duration
        get() {
            val totalMs = duration.inWholeMilliseconds
            if (totalMs <= 0L) return Duration.ZERO
            return (totalMs * _progress.floatValue.toDouble()).toLong().milliseconds
        }

    /**
     * Loads an [AudioRecording] for playback.
     */
    fun load(recording: AudioRecording) {
        scope.launch {
            loadAsync(recording)
        }
    }

    /**
     * Loads an [AudioRecording] for playback (suspend version).
     */
    suspend fun loadAsync(recording: AudioRecording) {
        stateMutex.withLock {
            _error.value = null
            _isLoading.value = true
            _isFinished.value = false
            _progress.floatValue = 0f
            stopProgressTicker()
        }

        try {
            // Create new player if needed, or reuse existing one after stopping
            val player = stateMutex.withLock {
                _player?.also { it.stop() } ?: createPlayer().also { _player = it }
            }

            sourceRecording = recording
            transportBufferSeen = player.supportsTransportSeek
            player.load(recording)

            stateMutex.withLock {
                _loadedRecording.value = recording
                _isReady.value = true
                _isPlaying.value = false
                _isPaused.value = false
                _isLoading.value = false
                _progress.floatValue = 0f
            }

            observePlayerState(player)
        } catch (e: CancellationException) {
            // Don't leave the state stuck loading, which would keep the play button disabled.
            _isLoading.value = false
            throw e
        } catch (e: Throwable) {
            logger.error(e) { "Error loading recording: ${e.message}" }
            stateMutex.withLock {
                _error.value = AudioError.from(e)
                _isLoading.value = false
            }
        }
    }

    /**
     * Starts or resumes playback.
     */
    fun play() {
        desiredPlaying = true
        playJob?.cancel()
        playJob = scope.launch {
            playAsync()
        }
    }

    /**
     * Starts or resumes playback (suspend version).
     */
    suspend fun playAsync() {
        val player = _player ?: return
        desiredPlaying = true

        try {
            if (_isPaused.value) {
                if (!desiredPlaying) return
                player.resume()
                if (!desiredPlaying) {
                    player.pause()
                }
                return
            }
            if (_isFinished.value || _progress.floatValue >= 1f) {
                _progress.floatValue = 0f
                sourceRecording?.let { player.load(it) }
            } else if (_progress.floatValue > 0f && !transportBufferSeen) {
                // Unmigrated sessions only: ensure load at scrub via PCM window.
                loadPlaybackWindow(_progress.floatValue)
            }
            if (!desiredPlaying) return
            _isFinished.value = false
            val scrubProgress = _progress.floatValue
            player.start()
            // Transport: apply scrub-before-play after the session creates its buffer.
            if (transportBufferSeen && scrubProgress > 0f && scrubProgress < 1f) {
                val totalMs = duration.inWholeMilliseconds
                if (totalMs > 0L) {
                    val position = (totalMs * scrubProgress.toDouble()).toLong().milliseconds
                    when (player.seekTo(position)) {
                        is SeekResult.Applied -> _progress.floatValue = scrubProgress
                        is SeekResult.Unsupported -> Unit
                    }
                }
            }
            // Pause won while start()/prepare was in flight.
            if (!desiredPlaying) {
                player.pause()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            logger.error(e) { "Error starting playback: ${e.message}" }
            _error.value = AudioError.from(e)
        }
    }

    /**
     * Pauses playback.
     *
     * Cancels any in-flight [playAsync] and clears [desiredPlaying] so a late
     * session [AudioPlaybackSession.State.Playing] cannot overwrite the pause.
     */
    fun pause() {
        val wasPlayingOrSeeking = isPlaying
        desiredPlaying = false
        _resumeAfterSeek.value = false
        playJob?.cancel()
        playJob = null
        seekJob?.cancel()
        seekJob = null
        stopProgressTicker()
        // Optimistic UI update: mid-seek the session may already be Idle/Ready,
        // so [Player.pause] alone would not clear the derived [isPlaying] flag.
        _isPlaying.value = false
        if (wasPlayingOrSeeking) {
            _isPaused.value = true
        }
        _player?.pause()
    }

    /**
     * Stops playback and resets to the beginning of the full recording.
     */
    fun stop() {
        desiredPlaying = false
        _resumeAfterSeek.value = false
        playJob?.cancel()
        playJob = null
        seekJob?.cancel()
        seekJob = null
        stopProgressTicker()
        _player?.stop()
        _isPlaying.value = false
        _isPaused.value = false
        _isFinished.value = false
        _progress.floatValue = 0f
        scope.launch {
            reloadSourceAsync()
        }
    }

    /**
     * Stops playback and resets to the beginning (suspend version).
     */
    suspend fun stopAsync() {
        desiredPlaying = false
        _resumeAfterSeek.value = false
        playJob?.cancel()
        playJob = null
        seekJob?.cancel()
        seekJob = null
        stopProgressTicker()
        _player?.stop()
        _isPlaying.value = false
        _isPaused.value = false
        _isFinished.value = false
        _progress.floatValue = 0f
        reloadSourceAsync()
    }

    private suspend fun reloadSourceAsync() {
        val player = _player ?: return
        val source = sourceRecording ?: return
        try {
            player.load(source)
            _isReady.value = true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            logger.error(e) { "Error reloading source recording: ${e.message}" }
            _error.value = AudioError.from(e)
        }
    }

    /**
     * Seeks within the loaded recording.
     *
     * [progress] is normalized (`0f..1f`) over the full source duration and
     * goes to [Player.seekTo]. Every built-in session seeks in its playback
     * buffer: a target outside it (for audio longer than the buffer, more than
     * about 30 s behind the play position at the defaults) is rejected, playback
     * does not move, and [progress] snaps back to the playing position. Only a
     * session without transport seek falls back to reloading a clipped PCM
     * window via [AudioRecording.fromPcmBytes]. Rapid scrub updates cancel
     * prior in-flight seeks but preserve the play-through-seek intent from
     * the first press.
     */
    fun seekTo(progress: Float) {
        if (isPlaying) {
            _resumeAfterSeek.value = true
        }
        seekJob?.cancel()
        seekJob = scope.launch {
            seekToAsync(progress)
        }
    }

    /**
     * Seeks within the loaded recording (suspend version).
     */
    suspend fun seekToAsync(progress: Float) {
        val source = sourceRecording ?: return
        val player = _player ?: return
        val clamped = progress.coerceIn(0f, 1f)
        if (isPlaying) {
            _resumeAfterSeek.value = true
        }
        val shouldResume = _resumeAfterSeek.value

        stopProgressTicker()

        try {
            if (clamped >= 1f) {
                stateMutex.withLock {
                    player.stop()
                    _isPlaying.value = false
                    _isPaused.value = false
                    _isFinished.value = false
                    _progress.floatValue = 1f
                }
                _resumeAfterSeek.value = false
                desiredPlaying = false
                player.load(source)
                _isReady.value = true
                _isPlaying.value = false
                _isFinished.value = true
                return
            }

            val totalMs = duration.inWholeMilliseconds
            val position = if (totalMs <= 0L) {
                Duration.ZERO
            } else {
                (totalMs * clamped.toDouble()).toLong().milliseconds
            }

            if (player.supportsTransportSeek || !player.bufferedRange.value.isEmpty) {
                transportBufferSeen = true
            }

            // Prefer transport seek. PCM-window reload is only for unmigrated
            // sessions that never support transport seek.
            when (player.seekTo(position)) {
                is SeekResult.Applied -> {
                    _progress.floatValue = clamped
                    _isFinished.value = false
                    _isReady.value = true
                    if (shouldResume && (desiredPlaying || _resumeAfterSeek.value)) {
                        desiredPlaying = true
                        _resumeAfterSeek.value = false
                        if (player.isPaused) {
                            player.resume()
                        }
                        if (desiredPlaying) {
                            startProgressTicker()
                        }
                    } else {
                        _resumeAfterSeek.value = false
                    }
                    return
                }
                is SeekResult.Unsupported -> {
                    if (transportBufferSeen || player.supportsTransportSeek ||
                        !player.bufferedRange.value.isEmpty
                    ) {
                        // Out-of-window on a transport session: the seek was rejected
                        // and playback did not move. Do not invent a clipped PCM
                        // timeline; snap the scrubber back to the real position and
                        // keep it tracking playback (the session stays Playing, so
                        // observePlayerState will not restart the ticker for us).
                        transportBufferSeen = true
                        _resumeAfterSeek.value = false
                        if (totalMs > 0L) {
                            _progress.floatValue = (player.position.value.inWholeMilliseconds.toFloat() /
                                totalMs.toFloat()).coerceIn(0f, 1f)
                        }
                        if (_isPlaying.value) startProgressTicker()
                        logger.debug {
                            "seek Unsupported on transport session; position unchanged"
                        }
                        return
                    }
                }
            }

            stateMutex.withLock {
                player.stop()
                // Session leaves Playing; keep [isPlaying] true via [_resumeAfterSeek]
                // so transport UI does not flicker while the seek window reloads.
                _isPlaying.value = false
                _isPaused.value = false
                _isFinished.value = false
                _progress.floatValue = clamped
            }

            loadPlaybackWindow(clamped)
            _isReady.value = true

            // Re-check intent: [pause] may have won while the window was reloading.
            if (shouldResume && (desiredPlaying || _resumeAfterSeek.value)) {
                desiredPlaying = true
                player.start()
                if (!desiredPlaying) {
                    player.pause()
                }
            } else {
                _resumeAfterSeek.value = false
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            logger.error(e) { "Error seeking: ${e.message}" }
            _resumeAfterSeek.value = false
            _isPlaying.value = false
            _error.value = AudioError.from(e)
        }
    }

    /**
     * Toggles between playing and paused states.
     */
    fun toggle() {
        scope.launch {
            toggleAsync()
        }
    }

    /**
     * Toggles between playing and paused states (suspend version).
     * @return true if now playing, false if paused/stopped, null if no action taken
     */
    suspend fun toggleAsync(): Boolean? {
        val player = _player ?: return null

        return when {
            isPlaying -> {
                pause()
                false
            }
            _isPaused.value -> {
                desiredPlaying = true
                player.resume()
                if (!desiredPlaying) {
                    player.pause()
                    false
                } else {
                    true
                }
            }
            _isReady.value || _isFinished.value -> {
                playAsync()
                desiredPlaying
            }
            else -> null
        }
    }

    /**
     * Clears the current error.
     */
    fun clearError() {
        _error.value = null
    }

    /**
     * Resets the player state and unloads any recording.
     */
    fun reset() {
        scope.launch {
            resetAsync()
        }
    }

    /**
     * Resets the player state and unloads any recording (suspend version).
     */
    suspend fun resetAsync() {
        stateMutex.withLock {
            desiredPlaying = false
            _resumeAfterSeek.value = false
            playJob?.cancel()
            playJob = null
            seekJob?.cancel()
            seekJob = null
            stopProgressTicker()
            stateObserverJob?.cancel()
            stateObserverJob = null
            _player?.release()
            _player = null
            sourceRecording = null
            transportBufferSeen = false
            _loadedRecording.value = null
            _isReady.value = false
            _isPlaying.value = false
            _isPaused.value = false
            _isLoading.value = false
            _isFinished.value = false
            _error.value = null
            _progress.floatValue = 0f
        }
    }

    /**
     * Cleans up resources. Called automatically when the composable leaves composition.
     */
    internal fun release() {
        desiredPlaying = false
        _resumeAfterSeek.value = false
        playJob?.cancel()
        playJob = null
        seekJob?.cancel()
        seekJob = null
        stopProgressTicker()
        stateObserverJob?.cancel()
        stateObserverJob = null
        _player?.release()
        _player = null
        sourceRecording = null
    }

    private suspend fun createPlayer(): Player {
        return playerFactory?.invoke() ?: Kodio.player(device)
    }

    /**
     * Exotic-path fallback for sessions that still return [SeekResult.Unsupported]
     * and never publish [Player.bufferedRange] (unmigrated external implementors).
     * Transport platforms must not reach this after [transportBufferSeen].
     */
    private suspend fun loadPlaybackWindow(progress: Float) {
        val source = sourceRecording ?: return
        val player = _player ?: return
        val frames = source.frameCount
        val bytesPerFrame = source.format.bytesPerFrame
        if (frames <= 0L || bytesPerFrame <= 0) {
            player.load(source)
            return
        }

        val bytes = source.toByteArray()
        val offsetBytes = seekByteOffset(
            progress = progress,
            frameCount = frames,
            bytesPerFrame = bytesPerFrame,
            byteCount = bytes.size,
        )
        if (offsetBytes <= 0) {
            player.load(source)
            return
        }
        if (offsetBytes >= bytes.size) {
            player.load(source)
            return
        }

        logger.debug { "PCM-window fallback at progress=$progress offset=$offsetBytes" }
        val window = AudioRecording.fromPcmBytes(
            format = source.format,
            data = bytes.copyOfRange(offsetBytes, bytes.size),
        )
        player.load(window)
    }

    private fun observePlayerState(player: Player) {
        stateObserverJob?.cancel()
        stateObserverJob = scope.launch {
            player.stateFlow.collectLatest { state ->
                when (state) {
                    is AudioPlaybackSession.State.Playing -> {
                        if (!desiredPlaying && !_resumeAfterSeek.value) {
                            // Late Playing from an aborted play after pause — force pause.
                            _isPlaying.value = false
                            _isPaused.value = true
                            _isFinished.value = false
                            stopProgressTicker()
                            player.pause()
                            return@collectLatest
                        }
                        _resumeAfterSeek.value = false
                        _isPlaying.value = true
                        _isPaused.value = false
                        _isFinished.value = false
                        startProgressTicker()
                    }
                    is AudioPlaybackSession.State.Paused -> {
                        if (_resumeAfterSeek.value) {
                            // Ignore transient non-playing states while a
                            // play-through seek reloads the PCM window.
                            return@collectLatest
                        }
                        _isPlaying.value = false
                        _isPaused.value = true
                        _isFinished.value = false
                        stopProgressTicker()
                    }
                    is AudioPlaybackSession.State.Finished -> {
                        _resumeAfterSeek.value = false
                        stopProgressTicker()
                        _isPlaying.value = false
                        _isPaused.value = false
                        _isFinished.value = true
                        _progress.floatValue = 1f
                        // Use the latest callback reference
                        getOnPlaybackComplete()?.invoke()
                    }
                    is AudioPlaybackSession.State.Error -> {
                        _resumeAfterSeek.value = false
                        stopProgressTicker()
                        _isPlaying.value = false
                        _isPaused.value = false
                        _error.value = AudioError.from(state.error)
                    }
                    is AudioPlaybackSession.State.Ready -> {
                        _isReady.value = true
                        if (!_resumeAfterSeek.value) {
                            _isPlaying.value = false
                            _isPaused.value = false
                        }
                    }
                    is AudioPlaybackSession.State.Idle -> {
                        stopProgressTicker()
                        if (_resumeAfterSeek.value) {
                            // Keep derived [isPlaying] / ready UI stable across
                            // the stop→reload gap of a play-through seek.
                            return@collectLatest
                        }
                        _isPlaying.value = false
                        _isPaused.value = false
                        _isReady.value = false
                        _isFinished.value = false
                    }
                }
            }
        }
    }

    private fun startProgressTicker() {
        stopProgressTicker()
        val totalMs = duration.inWholeMilliseconds
        if (totalMs <= 0L) return

        val player = _player
        val startProgress = _progress.floatValue
        val mark = TimeSource.Monotonic.markNow()
        progressJob = scope.launch {
            while (_isPlaying.value) {
                val range = player?.bufferedRange?.value
                if (range != null && !range.isEmpty) {
                    // Transport session: drive scrubber from published media time.
                    val posMs = player.position.value.inWholeMilliseconds
                    _progress.floatValue =
                        (posMs.toFloat() / totalMs.toFloat()).coerceIn(0f, 1f)
                } else {
                    // Unmigrated session: wall-clock estimate from last scrub point.
                    val elapsedMs = mark.elapsedNow().inWholeMilliseconds
                    _progress.floatValue =
                        (startProgress + elapsedMs.toFloat() / totalMs).coerceIn(0f, 1f)
                }
                if (_progress.floatValue >= 1f) break
                delay(50.milliseconds)
            }
        }
    }

    private fun stopProgressTicker() {
        progressJob?.cancel()
        progressJob = null
    }
}

/**
 * Creates and remembers a [PlayerState] for audio playback.
 *
 * @param device Optional specific output device
 * @param onPlaybackComplete Callback when playback finishes
 * @return A remembered PlayerState
 */
@Composable
fun rememberPlayerState(
    device: AudioDevice.Output? = null,
    onPlaybackComplete: (() -> Unit)? = null
): PlayerState {
    val scope = rememberCoroutineScope()

    // Use rememberUpdatedState to always have the latest callback
    val currentCallback by rememberUpdatedState(onPlaybackComplete)

    val state = remember(device) {
        PlayerState(
            scope = scope,
            device = device,
            getOnPlaybackComplete = { currentCallback }
        )
    }

    // Cleanup on disposal
    DisposableEffect(state) {
        onDispose {
            state.release()
        }
    }

    return state
}

/**
 * Creates and remembers a [PlayerState] pre-loaded with an [AudioRecording].
 *
 * @param recording The recording to load
 * @param device Optional specific output device
 * @param onPlaybackComplete Callback when playback finishes
 * @return A remembered PlayerState with the recording loaded
 */
@Composable
fun rememberPlayerState(
    recording: AudioRecording,
    device: AudioDevice.Output? = null,
    onPlaybackComplete: (() -> Unit)? = null
): PlayerState {
    val state = rememberPlayerState(
        device = device,
        onPlaybackComplete = onPlaybackComplete
    )

    // Load the recording when it changes
    LaunchedEffect(recording) {
        state.loadAsync(recording)
    }

    return state
}
