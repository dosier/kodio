[//]: # (title: Recording)

<show-structure for="chapter" depth="2"/>
<primary-label ref="recording"/>

<tldr>
<p><b>Record audio</b> with <code>Kodio.record()</code> for timed recording or <code>Kodio.recorder()</code> for manual control.</p>
</tldr>

Kodio provides two approaches to recording: a simple one-liner for timed recording, and a more flexible `Recorder` class for manual control.

## Setup {id="setup"}

Recording lives in its own artifact, `space.kodio:recording`. Add it next to `core`, at the same version:

```kotlin
implementation("space.kodio:recording:%kodio-version%")
```

The `compose-recording`, `compose-material3-recording` and `transcription` extensions already include it.

`Kodio.record()`, `Kodio.recorder()`, `Kodio.listInputDevices()` and `Kodio.microphonePermission` are extensions in the `space.kodio.core` package. Files outside that package need an import (or `import space.kodio.core.*`):

```kotlin
import space.kodio.core.record
import space.kodio.core.recorder
```

## Timed recording {id="timed"}

The simplest way to record audio is with `Kodio.record()`. Pass a duration and Kodio handles starting, stopping, and packaging the audio into a recording.

```kotlin
val recording = Kodio.record(duration = 5.seconds)
```

You can also specify a quality preset to optimize for your use case:

```kotlin
val recording = Kodio.record(
    duration = 5.seconds,
    quality = AudioQuality.High  // 48 kHz stereo
)
```

> See [Audio Quality](Audio-Quality.md) for all available presets and their specifications.
>
{style="tip"}

## Manual control {id="manual"}

When you need to control when recording starts and stops (for example, based on user interaction), use the callback form of `Kodio.record()`:

```kotlin
val recording = Kodio.record { recorder ->
    recorder.start()
    waitForUserStop()  // Your app logic
    recorder.stop()
    recorder.getRecording()
}
```

The lambda receives a `Recorder` instance and returns whatever the lambda returns, typically the recording itself.

## Using Recorder directly {id="recorder"}

For maximum control, create a `Recorder` instance directly. This is useful when you need to:
- Start and stop recording multiple times
- Access live audio data
- Manage the recorder's lifecycle explicitly

```kotlin
val recorder = Kodio.recorder(quality = AudioQuality.Standard)

recorder.use { r ->
    r.start()
    delay(5.seconds)
    r.stop()
    r.getRecording()?.saveAs(Path("audio.wav"))
}
```

The `use` extension releases resources when the block exits, even if an exception occurs.

## Live audio processing {id="live-audio"}

The `Recorder` provides a `liveAudioFlow` that emits audio chunks in real-time while recording. Use it for visualizations like waveforms or level meters.

```kotlin
recorder.liveAudioFlow?.collect { chunk ->
    val amplitude = calculateAmplitude(chunk)
    updateWaveform(amplitude)
}
```

> In Compose, use `RecorderState.liveAmplitudes` for pre-calculated amplitude values ready for visualization. See [RecorderState](Recorder-State.md).
>
{style="tip"}

## Pause / resume {id="pause-resume"}

Use `recorder.pause()` to halt capture and `recorder.resume()` to continue
appending to the same recording. The data captured before the pause is
preserved as part of one continuous `AudioRecording`:

```kotlin
val recorder = Kodio.recorder(quality = AudioQuality.Standard)

recorder.use { r ->
    r.start()
    waitForUserPause()
    r.pause()              // capture stops; previously captured chunks remain
    waitForUserResume()
    r.resume()             // continues appending to the same buffer
    waitForUserStop()
    r.stop()
    r.getRecording()!!
}
```

Each platform exposes a native pause primitive when available (Android
`AudioRecord.stop()` / `startRecording()`, JVM `TargetDataLine.stop()` /
`start()`, iOS `AVAudioEngine.pause()`, macOS `AudioQueuePause`, Web
`AudioWorklet.disconnect()`), so resume is fast and doesn't re-acquire the
microphone.

> Calling `recorder.start()` after `stop()` is a different operation.
> Kodio treats it as starting a brand-new recording and refuses to silently
> discard the previous one. You must either call `recorder.reset()` first to
> explicitly throw the prior recording away, or stitch multiple recordings
> together with `AudioRecording.concat(...)` (see below).
>
{style="note"}

### Stitching independent recordings {id="concat"}

If you produced separate `AudioRecording` values (e.g. from disjoint
`Recorder.use { … }` blocks), combine them with `AudioRecording.concat`:

```kotlin
val full = AudioRecording.concat(firstRecording, secondRecording)
full.saveAs(Path("voice_note.wav"))
```

`concat` accepts segments with different formats; they are converted to a
common target format (the first segment's format by default) using
[`AudioFlow.convertAudio`](Custom-Formats.md). See
[GitHub issue #24](https://github.com/dosier/kodio/issues/24) for the original
discussion.

## Recorder API reference {id="api-reference"}

### Properties {id="properties" collapsible="true"}

<deflist type="medium">
<def title="isRecording: Boolean">
<code>true</code> while actively recording audio.
</def>
<def title="hasRecording: Boolean">
<code>true</code> if a recording is available via <code>getRecording()</code>.
</def>
<def title="quality: AudioQuality">
The quality preset used for this recorder.
</def>
<def title="format: AudioFormat">
The audio format of this recorder. Before recording starts, returns the requested format from <code>quality</code>. After recording starts, returns the actual negotiated format from the platform (which may differ if the exact format is unsupported).
</def>
<def title="liveAudioFlow: Flow<ByteArray>?">
Real-time audio data while recording. May be <code>null</code> on some platforms.
</def>
<def title="stateFlow: StateFlow<State>">
Observable state changes for reactive UIs.
</def>
</deflist>

### Methods {id="methods" collapsible="true"}

<deflist type="medium">
<def title="start()">
Begin recording audio. Throws <code>IllegalStateException</code> if the recorder is already in the <code>Stopped</code> state. Call <code>reset()</code> first or stitch segments via <code>AudioRecording.concat()</code>.
</def>
<def title="pause()">
Pause capture without losing audio captured so far. Use <code>resume()</code> to continue.
</def>
<def title="resume()">
Resume a previously paused recording, appending to the same audio buffer.
</def>
<def title="stop()">
Stop recording. The recording becomes available via <code>getRecording()</code>.
</def>
<def title="toggle()">
Start if stopped, stop if recording. Convenient for single-button UIs.
</def>
<def title="reset()">
Discard the current recording and prepare for a new one. Required before calling <code>start()</code> a second time on the same recorder.
</def>
<def title="release()">
Release all resources. Called automatically when using <code>use {}</code>.
</def>
<def title="getRecording(): AudioRecording?">
Get the completed recording, or <code>null</code> if none available.
</def>
</deflist>

<seealso style="cards">
    <category ref="core-api">
        <a href="Playback.md" summary="Play back recorded audio">Playback</a>
        <a href="File-IO.md" summary="Save and load audio files">Audio File I/O</a>
        <a href="Audio-Quality.md" summary="Quality presets explained">Audio Quality</a>
        <a href="Error-Handling.md" summary="Handle recording errors">Error Handling</a>
    </category>
</seealso>
