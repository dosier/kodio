[//]: # (title: Getting Started)

<show-structure for="chapter" depth="2"/>

<tldr>
<p><b>Minimum setup</b>: Add the dependency and start recording in 3 lines of code.</p>
</tldr>

Kodio is a Kotlin Multiplatform library for audio recording and playback. It provides a simple, coroutine-based API that works identically across all supported platforms.

<img src="kodio-architecture.svg" alt="Kodio architecture: your app uses the required core module, which wraps the audio API of each platform, the recording module that apps need only to capture audio, plus the optional Compose extensions (compose and compose-material3 for playback, compose-recording and compose-material3-recording for recording) and the experimental ktor and transcription extensions" width="706" border-effect="rounded"/>

## Add the dependency {id="add-dependency"}

Add Kodio to your `commonMain` source set in your Gradle build file. `core` handles playback and file I/O; `recording` adds microphone capture. Leave out `recording` if your app only plays audio.

<tabs>
<tab title="Version Catalog" group-key="catalog">

First, add to your `libs.versions.toml`:

```toml
[versions]
kodio = "%kodio-version%"

[libraries]
kodio-core = { module = "space.kodio:core", version.ref = "kodio" }
kodio-recording = { module = "space.kodio:recording", version.ref = "kodio" }
```

Then in your `build.gradle.kts`:

```kotlin
kotlin {
    sourceSets {
        commonMain.dependencies {
            implementation(libs.kodio.core)
            implementation(libs.kodio.recording)
        }
    }
}
```

</tab>
<tab title="Direct" group-key="direct">

```kotlin
kotlin {
    sourceSets {
        commonMain.dependencies {
            implementation("space.kodio:core:%kodio-version%")
            implementation("space.kodio:recording:%kodio-version%")
        }
    }
}
```

</tab>
</tabs>

## Record and play audio {id="record-and-play"}

With Kodio, you can record audio and play it back in a few lines of code. The API follows Kotlin idioms like coroutines and extension functions.

```kotlin
// Record 5 seconds of audio
val recording = Kodio.record(duration = 5.seconds)

// Play it back
recording.play()

// Save to a file
recording.saveAs(Path("audio.wav"))
```

The `record` function is a suspend function that captures audio for the specified duration and returns an `AudioRecording` object. You can then play it, save it, or process it further.

## Supported platforms {id="platforms"}

Kodio supports all major Kotlin Multiplatform targets:

| Platform | Status | Notes |
|----------|--------|-------|
| Android | Stable | Requires `Kodio.initialize()` |
| iOS | Stable | Requires Info.plist entry |
| macOS | Stable | Requires entitlements |
| JVM | Stable | No setup required |
| JS | Stable | HTTPS required |
| Wasm | Stable | HTTPS required |

> For platform-specific setup instructions, see [Platform Setup](Platform-Setup.md).
> 
{style="tip"}

## Available modules {id="modules"}

Kodio is split into modules so you can include only what you need:

<deflist type="medium">
<def title="space.kodio:core">
The foundation module providing playback and file I/O. This is the only required module.
</def>
<def title="space.kodio:recording">
Microphone recording: <code>Kodio.record</code>, <code>Kodio.recorder</code>, <code>Kodio.listInputDevices</code> and <code>Kodio.microphonePermission</code>. The <code>compose-recording</code>, <code>compose-material3-recording</code> and <code>transcription</code> extensions include it.
</def>
<def title="space.kodio.extensions:compose">
Compose Multiplatform playback state holder (<code>rememberPlayerState</code>) and the <code>AudioWaveform</code> component. Does not include <code>recording</code>.
</def>
<def title="space.kodio.extensions:compose-recording">
The Compose recording state holder <code>rememberRecorderState</code>. Includes <code>compose</code> and <code>recording</code>.
</def>
<def title="space.kodio.extensions:compose-material3">
Pre-built Material 3 playback UI: <code>PlayAudioButton</code> and <code>ErrorDialog</code>. Does not include <code>recording</code>.
</def>
<def title="space.kodio.extensions:compose-material3-recording">
Pre-built Material 3 recording UI: <code>RecordAudioButton</code> and <code>AudioPermissionButton</code>. Includes <code>compose-material3</code>, <code>compose-recording</code> and <code>recording</code>.
</def>
<def title="space.kodio.extensions:transcription">
Experimental. Audio transcription using OpenAI Whisper API. Provides <code>OpenAIWhisperEngine</code> and the <code>AudioFlow.transcribe()</code> extension.
</def>
<def title="space.kodio.extensions:ktor">
Experimental. Adapters for streaming an <code>AudioFlow</code> over Ktor WebSockets. See <a href="Ktor-Extension.md"/>.
</def>
</deflist>

## What's next {id="next"}

<tabs>
<tab title="Quick patterns">

Jump to [Quick Start](Quick-Start.md) for common recording and playback patterns.

</tab>
<tab title="Full setup">

See [Installation](Installation.md) for detailed dependency configuration and [Platform Setup](Platform-Setup.md) for platform-specific requirements.

</tab>
<tab title="Compose UI">

If you're building with Compose, check out [RecorderState](Recorder-State.md) for reactive recording UI.

</tab>
</tabs>
