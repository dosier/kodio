[//]: # (title: Installation)

<show-structure for="chapter" depth="2"/>

<tldr>
<p><b>Requirements</b>: Kotlin %kotlin-version%+, Gradle 8.0+</p>
</tldr>

This guide covers adding Kodio to your Kotlin Multiplatform project.

## Requirements {id="requirements"}

<deflist type="narrow">
<def title="Kotlin">%kotlin-version% or later</def>
<def title="Gradle">8.0 or later</def>
<def title="Android">minSdk 24 (Android 7.0)</def>
<def title="iOS">13.0 or later</def>
</deflist>

## Add the dependency {id="gradle-setup"}

<tabs>
<tab title="Version Catalog" group-key="catalog">

<procedure title="Using Gradle Version Catalog" id="version-catalog-setup">
<step>

Add the version and library to your `gradle/libs.versions.toml`:

```toml
[versions]
kodio = "%kodio-version%"

[libraries]
kodio-core = { module = "space.kodio:core", version.ref = "kodio" }
kodio-recording = { module = "space.kodio:recording", version.ref = "kodio" }
kodio-compose = { module = "space.kodio.extensions:compose", version.ref = "kodio" }
kodio-compose-material3 = { module = "space.kodio.extensions:compose-material3", version.ref = "kodio" }
kodio-compose-recording = { module = "space.kodio.extensions:compose-recording", version.ref = "kodio" }
kodio-compose-material3-recording = { module = "space.kodio.extensions:compose-material3-recording", version.ref = "kodio" }
kodio-transcription = { module = "space.kodio.extensions:transcription", version.ref = "kodio" }
kodio-ktor = { module = "space.kodio.extensions:ktor", version.ref = "kodio" }
```

</step>
<step>

Add the dependency to your `build.gradle.kts`:

```kotlin
kotlin {
    sourceSets {
        commonMain.dependencies {
            implementation(libs.kodio.core)
            // Only if your app records audio
            implementation(libs.kodio.recording)
        }
    }
}
```

</step>
</procedure>

</tab>
<tab title="Direct" group-key="direct">

Add directly to your `build.gradle.kts`:

```kotlin
kotlin {
    sourceSets {
        commonMain.dependencies {
            implementation("space.kodio:core:%kodio-version%")
            // Only if your app records audio
            implementation("space.kodio:recording:%kodio-version%")
        }
    }
}
```

</tab>
</tabs>

## Optional modules {id="optional-modules"}

Kodio provides additional modules for recording and Compose integration:

<tabs>
<tab title="Version Catalog" group-key="catalog">

```kotlin
commonMain.dependencies {
    // Core (required)
    implementation(libs.kodio.core)
    
    // Microphone recording
    implementation(libs.kodio.recording)
    
    // Compose PlayerState + AudioWaveform
    implementation(libs.kodio.compose)
    
    // Compose RecorderState
    implementation(libs.kodio.compose.recording)
    
    // Material 3 PlayAudioButton + ErrorDialog
    implementation(libs.kodio.compose.material3)
    
    // Material 3 RecordAudioButton + AudioPermissionButton
    implementation(libs.kodio.compose.material3.recording)
    
    // Audio transcription (OpenAI Whisper)
    implementation(libs.kodio.transcription)
    
    // Ktor WebSocket streaming for AudioFlow
    implementation(libs.kodio.ktor)
}
```

</tab>
<tab title="Direct" group-key="direct">

```kotlin
commonMain.dependencies {
    // Core (required)
    implementation("space.kodio:core:%kodio-version%")
    
    // Microphone recording
    implementation("space.kodio:recording:%kodio-version%")
    
    // Compose PlayerState + AudioWaveform
    implementation("space.kodio.extensions:compose:%kodio-version%")
    
    // Compose RecorderState
    implementation("space.kodio.extensions:compose-recording:%kodio-version%")
    
    // Material 3 PlayAudioButton + ErrorDialog
    implementation("space.kodio.extensions:compose-material3:%kodio-version%")
    
    // Material 3 RecordAudioButton + AudioPermissionButton
    implementation("space.kodio.extensions:compose-material3-recording:%kodio-version%")
    
    // Audio transcription (OpenAI Whisper)
    implementation("space.kodio.extensions:transcription:%kodio-version%")
    
    // Ktor WebSocket streaming for AudioFlow
    implementation("space.kodio.extensions:ktor:%kodio-version%")
}
```

</tab>
</tabs>

### Module overview {id="module-overview"}

| Module | Contents | When to use |
|--------|----------|-------------|
| `core` | Playback, file I/O | Always required |
| `recording` | `Kodio.record`, `Kodio.recorder`, `Kodio.listInputDevices`, `Kodio.microphonePermission` | Apps that record audio |
| `compose` | `rememberPlayerState`, `AudioWaveform` | Compose Multiplatform apps |
| `compose-recording` | `rememberRecorderState` | Compose apps that record |
| `compose-material3` | `PlayAudioButton`, `ErrorDialog` | Quick Material 3 UIs |
| `compose-material3-recording` | `RecordAudioButton`, `AudioPermissionButton` | Quick Material 3 UIs that record |
| `transcription` | `OpenAIWhisperEngine`, `AudioFlow.transcribe()` | Speech-to-text transcription |
| `ktor` | `sendOverWebSocket`, `receiveAudioFlowFromWebSocket` | Stream `AudioFlow` over WebSockets |

The `compose-recording`, `compose-material3-recording` and `transcription` modules bring `recording` with them. `compose`, `compose-material3` and `ktor` do not, so a playback-only app that uses them links no microphone API on iOS.

## Verify installation {id="verify"}

After syncing Gradle, verify the installation by importing Kodio. This check records, so it needs the `recording` module:

```kotlin
import space.kodio.core.Kodio
import space.kodio.core.AudioQuality
import space.kodio.core.record
import kotlin.time.Duration.Companion.seconds

suspend fun test() {
    // If this compiles, you're good!
    val recording = Kodio.record(duration = 1.seconds)
}
```

## Next steps {id="next"}

<seealso style="cards">
    <category ref="getting-started">
        <a href="Platform-Setup.md" summary="Configure permissions and entitlements">Platform Setup</a>
        <a href="Quick-Start.md" summary="Common code patterns">Quick Start</a>
    </category>
</seealso>
