[//]: # (title: API Reference)

<show-structure for="chapter" depth="2"/>

Quick reference for all Kodio APIs.

This page is a hand-written quick reference. For the full generated API documentation (all classes, functions, and KDoc comments), see the [KDoc API Reference](%api-docs%).

## Kodio {id="kodio"}

```kotlin
// Playback
suspend fun play(recording: AudioRecording, device: Output? = null)
suspend fun <T> play(recording: AudioRecording, device: Output? = null, block: suspend (Player) -> T): T
suspend fun play(audioFlow: AudioFlow, device: Output? = null)
suspend fun player(device: Output? = null): Player

// Devices (suspend)
suspend fun listOutputDevices(): List<AudioDevice.Output>
```

The recording entry points are extension functions in the `space.kodio:recording` artifact (package `space.kodio.core`, so files outside that package import them):

```kotlin
// Recording
suspend fun Kodio.record(duration: Duration, quality: AudioQuality = Default, device: Input? = null, inputProcessing: InputProcessing = PlatformDefault): AudioRecording
suspend fun <T> Kodio.record(quality: AudioQuality = Default, device: Input? = null, inputProcessing: InputProcessing = PlatformDefault, block: suspend (Recorder) -> T): T
suspend fun Kodio.recorder(quality: AudioQuality = Default, device: Input? = null, inputProcessing: InputProcessing = PlatformDefault): Recorder

// Devices
suspend fun Kodio.listInputDevices(): List<AudioDevice.Input>

// Permissions
val Kodio.microphonePermission: MicrophonePermission
```

## Recorder {id="recorder"}

```kotlin
recorder.start()
recorder.stop()
recorder.toggle()
recorder.reset()
recorder.release()
suspend fun getRecording(): AudioRecording?

val isRecording: Boolean
val hasRecording: Boolean
val liveAudioFlow: Flow<ByteArray>?
val audioFlow: AudioFlow?

recorder.use { r -> ... }
```

## Player {id="player"}

```kotlin
suspend fun load(recording: AudioRecording)
suspend fun loadAudioFlow(audioFlow: AudioFlow)
player.start()
player.pause()
player.resume()
player.stop()
player.toggle()
player.release()
suspend fun awaitComplete()

val isPlaying: Boolean
val isPaused: Boolean
val isReady: Boolean
val isFinished: Boolean

player.use { p -> ... }
```

## AudioRecording {id="audio-recording"}

```kotlin
suspend fun play()
suspend fun saveAs(path: Path, fileFormat: AudioFileFormat = Wav)
fun toByteArray(): ByteArray
fun asFlow(defensiveCopy: Boolean = true): Flow<ByteArray>

val format: AudioFormat
val calculatedDuration: Duration
val sizeInBytes: Long

// Raw PCM
fromPcmBytes(format: AudioFormat, data: ByteArray)
fromChunks(format: AudioFormat, chunks: List<ByteArray>, duration: Duration? = null)
fromAudioFlow(audioFlow: AudioFlow, duration: Duration? = null)

// Container files (space.kodio.core.io.files)
fromBytes(bytes: ByteArray, fileName: String? = null)
fromBytes(bytes: ByteArray, fileFormat: AudioFileFormat)
fromSource(source: Source, fileName: String? = null)
fromSource(source: Source, fileFormat: AudioFileFormat)
fromFile(path: Path, fileSystem: FileSystem = SystemFileSystem)
```

## AudioFileFormat / AudioFileReader {id="audio-file"}

```kotlin
sealed class AudioFileFormat(val extension: String) {
    data object Wav
    data object Aiff
    data object Au
    data object Mp3  // decode only
    data object Flac // decode only
    companion object {
        val entries: List<AudioFileFormat>
        fun detect(bytes: ByteArray): AudioFileFormat?
        fun fromExtension(extension: String): AudioFileFormat?
    }
}

class AudioFileReader(path: Path, fileSystem: FileSystem = SystemFileSystem) {
    fun read(): AudioRecording
    fun stream(): AudioFlow          // decodes while collected (all formats); cold, reopens the file
    fun readMetadata(): AudioFileMetadata
    companion object {
        fun read(bytes: ByteArray, fileName: String? = null): AudioRecording
        fun stream(bytes: ByteArray, fileName: String? = null): AudioFlow  // cold
        fun stream(source: Source, fileName: String? = null): AudioFlow    // single collection; closes source
        fun readMetadata(bytes: ByteArray, fileName: String? = null): AudioFileMetadata
    }
}
```

## AudioFileMetadata {id="audio-file-metadata"}

```kotlin
data class AudioFileMetadata(
    val container: AudioFileFormat,
    val sampleRate: Int,
    val channels: Channels,
    val encoding: AudioEncodingInfo,
    val duration: Duration?,
    val tags: AudioTags,
)

sealed interface AudioEncodingInfo {
    data class Pcm(val encoding: SampleEncoding) : AudioEncodingInfo
    sealed interface Compressed : AudioEncodingInfo {
        val bitrate: Int?
        val vbr: Boolean
        data class Mp3(...) : Compressed
        data class Flac(...) : Compressed
    }
}

data class AudioTags(
    val title: String? = null,
    val artist: String? = null,
    val album: String? = null,
    // ...
    val raw: Map<String, String> = emptyMap(),
)
```

## AudioQuality {id="audio-quality"}

```kotlin
AudioQuality.Voice      // 16kHz, Mono
AudioQuality.Standard   // 44.1kHz, Mono (default)
AudioQuality.High       // 48kHz, Stereo
AudioQuality.Lossless   // 96kHz, Stereo, 24-bit
```

## AudioError {id="audio-error"}

```kotlin
AudioError.PermissionDenied
AudioError.DeviceNotFound(deviceId?)
AudioError.FormatNotSupported(format?)
AudioError.DeviceError(errorMessage, errorCause?)
AudioError.NotInitialized
AudioError.AlreadyRecording
AudioError.AlreadyPlaying
AudioError.NoRecordingData
AudioError.DeviceSelectionUnsupported(kind)
AudioError.Unknown(originalCause)
```

## Compose {id="compose"}

```kotlin
// compose
rememberPlayerState(device?, onPlaybackComplete?)
rememberPlayerState(recording, device?, onPlaybackComplete?)

AudioWaveform(amplitudes, modifier?, style?, colors?, progress?, onProgressChange?, animate?, animationSpec?)

// compose-recording
rememberRecorderState(quality?, device?, liveWaveformGain?, inputProcessing?, onRecordingComplete?)
```

## Material 3 {id="material3"}

```kotlin
// compose-material3
PlayAudioButton(recording, modifier?, state?, showWaveform?)
ErrorDialog(error, onDismiss)

// compose-material3-recording
RecordAudioButton(modifier?, state?, showWaveform?)
AudioPermissionButton(state, modifier?)
```

## Transcription {id="transcription"}

```kotlin
OpenAIWhisperEngine(apiKey, model?, httpClient?, chunkDurationSeconds?, endpointUrl?, additionalHeaders?)
audioFlow.transcribe(engine, config = TranscriptionConfig.Default)
recorder.transcribe(engine, config = TranscriptionConfig.Default)

TranscriptionConfig(language = "en-US")
TranscriptionConfig.Default
```

<seealso style="cards">
    <category ref="external">
        <a href="%api-docs%">KDoc API Reference</a>
    </category>
</seealso>
