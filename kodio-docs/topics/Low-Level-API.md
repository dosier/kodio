[//]: # (title: Low-Level API)

<show-structure for="chapter" depth="2"/>

Direct session access for advanced use cases like custom audio processing pipelines.

> For most use cases, prefer the high-level [Recorder](Recording.md) and [Player](Playback.md) APIs.
>
{style="warning"}

## Recording session {id="recording-session"}

Recording sessions come from `SystemAudioRecordingSystem`, which is in the `space.kodio:recording` artifact.

```kotlin
val session = SystemAudioRecordingSystem.createRecordingSession()

session.start()
delay(5.seconds)
session.stop()

val audioFlow = session.audioFlow.value
val recording = AudioRecording.fromAudioFlow(audioFlow!!)
```

You can request a specific audio format. The platform will try to honor it, falling back to a supported format if necessary:

```kotlin
val session = SystemAudioRecordingSystem.createRecordingSession(
    requestedFormat = AudioFormat(
        sampleRate = 16000,
        channels = Channels.Mono,
        encoding = SampleEncoding.PcmInt(IntBitDepth.Sixteen)
    )
)
```

## Playback session {id="playback-session"}

```kotlin
val session = SystemAudioSystem.createPlaybackSession()

session.load(audioFlow)
session.play()
session.state.first { it is AudioPlaybackSession.State.Finished }
session.stop()
```

## Live processing {id="live-processing"}

Process audio in real-time while recording:

```kotlin
val session = SystemAudioRecordingSystem.createRecordingSession()
session.start()

session.audioFlow.value?.collect { chunk ->
    val amplitude = calculateRMS(chunk)
    updateWaveform(amplitude)
}
```

## AudioFlow {id="audio-flow"}

```kotlin
val audioFlow = AudioFlow(
    format = AudioFormat(
        sampleRate = 44100,
        channels = Channels.Mono,
        encoding = SampleEncoding.PcmInt(IntBitDepth.Sixteen)
    ),
    data = flow { emit(chunk) }
)
```

## SystemAudioSystem {id="system-audio"}

`SystemAudioSystem` (in `core`) handles output devices and playback. `SystemAudioRecordingSystem` (in `recording`) handles input devices, the microphone permission and recording.

```kotlin
val outputs = SystemAudioSystem.listOutputDevices()
val playbackSession = SystemAudioSystem.createPlaybackSession(outputs.first())

val inputs = SystemAudioRecordingSystem.listInputDevices()
val permission = SystemAudioRecordingSystem.permissionManager
val recordingSession = SystemAudioRecordingSystem.createRecordingSession(
    requestedDevice = inputs.first(),
    requestedFormat = AudioQuality.Voice.format
)
```

<seealso style="cards">
    <category ref="core-api">
        <a href="Recording.md"/>
        <a href="Playback.md"/>
    </category>
</seealso>
