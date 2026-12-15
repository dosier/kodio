[//]: # (title: Platform Setup)

<show-structure for="chapter" depth="2"/>

<tldr>
<p><b>Platform requirements</b>: Android needs initialization, Apple platforms need Info.plist entries, Web needs HTTPS.</p>
</tldr>

Each platform has specific requirements for audio recording. This guide walks you through the setup for each supported platform.

Recording lives in the `space.kodio:recording` artifact. Add it next to `core` (see [Installation](Installation.md)) before following the steps below. Apps that only play audio skip the microphone steps: on Android they still call `Kodio.initialize(context)`, and on iOS they need no microphone usage description.

## Android {id="android"}

Android requires both a manifest permission and runtime initialization.

Add the microphone permission to your `AndroidManifest.xml`:

```xml
<uses-permission android:name="android.permission.RECORD_AUDIO" />
```

Initialize Kodio before recording. The recommended approach is to call `Kodio.initialize()` from your main Activity, which wires up both the application context and permission handling in one step:

```kotlin
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Kodio.initialize(this) // sets context + permission activity
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String?>,
        grantResults: IntArray, deviceId: Int
    ) {
        Kodio.onRequestPermissionsResult(requestCode, grantResults)
    }
}
```

`Kodio.initialize(activity)` and `Kodio.onRequestPermissionsResult` come from the `recording` artifact, so the module containing your Activity must depend on it. With only `core` on its classpath, `Kodio.initialize(this)` resolves to the `Context` overload and does not set up the permission request.

If you prefer initializing in your `Application` class, note that this only sets the application context. Permission handling must be wired separately from an Activity.

```kotlin
class MyApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Kodio.initialize(this) // context only
    }
}
```

Register it in your manifest:

```xml
<application
    android:name=".MyApp"
    ...>
```

> **Important**: You must call `Kodio.initialize()` before any recording operations. If you forget, Kodio will throw an `AudioError.NotInitialized` error.

{style="warning"}

### Runtime permissions {id="android-runtime-permissions" collapsible="true"}

On Android 6.0+, you also need to request the permission at runtime. If you're using Compose, `RecorderState` from the [compose-recording](Recorder-State.md#dependency) artifact handles this automatically:

```kotlin
val recorderState = rememberRecorderState()

if (recorderState.needsPermission) {
    Button(onClick = { recorderState.requestPermission() }) {
        Text("Grant Microphone Access")
    }
}
```

### Recording in the Android emulator {id="android-emulator" collapsible="true"}

Recording on the Android emulator routes audio through QEMU's audio bridge,
which resamples and re-quantises the host microphone signal before handing it
to the guest's `AudioRecord`. On macOS/Apple-silicon hosts this commonly
produces audibly noisy or grainy playback even when the host mic is clean
(GitHub issue #1).

Mitigations that help in practice:

1. **Match the host's preferred format.** Request `AudioQuality.High`
   (48 kHz / Int16 / mono) or `AudioQuality.Standard` so the emulator's
   audio bridge does not need to resample.
2. **Configure the AVD to use the host audio backend directly.** From the
   command line, start the emulator with explicit audio settings for your AVD
   (for example `-qemu -audiodev coreaudio` on macOS hosts).
3. **Test on a physical device** for production audio quality validation.
   The emulator bridge is a known weak link and is not representative of
   on-device capture.

If the noise persists after the steps above, please open a
[new GitHub issue](https://github.com/dosier/kodio/issues/new) and attach a
host-mic recording plus the emulator-recorded version so we can compare.

## iOS {id="ios"}

Apps that record need a usage description in Info.plist explaining why they need microphone access. An app that depends only on `core` references no microphone API on iOS, so it does not need this key.

Open your Xcode project and locate `Info.plist` (or your app's info dictionary).

Add the microphone usage description key:

```xml
<key>NSMicrophoneUsageDescription</key>
<string>This app needs microphone access to record audio.</string>
```

> Customize the description string to match your app's use case. Apple reviews these descriptions during app review.

{style="tip"}

## macOS {id="macos"}

macOS requires both an Info.plist entry and a sandbox entitlement for production apps.

Add the microphone usage description to `Info.plist`:

```xml
<key>NSMicrophoneUsageDescription</key>
<string>This app needs microphone access to record audio.</string>
```

Add the audio input entitlement to your `.entitlements` file:

```xml
<key>com.apple.security.device.audio-input</key>
<true/>
```

### Native audio backend {id="macos-native-audio"}

On macOS JVM, Kodio uses native CoreAudio via Panama FFI for optimal audio quality and device support. This requires **JDK 22 or later** (Panama FFI was finalized in JDK 22). Kodio's JVM toolchain targets JDK 22.

If the native library isn't available, Kodio automatically falls back to JavaSound.

### JVM native access flag {id="jvm-native-access"}

On **JDK 24 and later**, the JVM may warn about restricted native access when Kodio loads the CoreAudio library. Pass this flag to silence the warnings:

```bash
java --enable-native-access=ALL-UNNAMED -jar your-app.jar
```

For Gradle run tasks:

```kotlin
tasks.withType<JavaExec> {
    jvmArgs("--enable-native-access=ALL-UNNAMED")
}
```

### Development troubleshooting {id="macos-dev-troubleshooting" collapsible="true"}

When running from an IDE or Terminal during development, you may encounter silent audio (all zeros). This happens because macOS grants microphone permissions **per-app**, not per-process.

**Solution**: Go to **System Settings → Privacy & Security → Microphone** and enable access for:

- Your IDE (IntelliJ IDEA, Android Studio, Cursor, and so on)
- Terminal.app (if running from command line)

> The Kodio permission check may report "Granted" while audio is silent. This is because the permission API checks AVFoundation permissions, but audio capture uses CoreAudio which has a separate permission scope tied to the parent app.

{style="warning"}

## JVM (Desktop) {id="jvm"}

No setup required for basic usage.

Kodio uses the Java Sound API which is available on all JVM platforms. Recording and playback work without extra setup.

```kotlin
fun main() = runBlocking {
    val recording = Kodio.record(duration = 5.seconds)
    recording.play()
}
```

On macOS JVM, native CoreAudio is used when available (see [macOS native audio backend](#macos-native-audio)).

### System properties {id="jvm-system-properties" collapsible="true"}

Kodio supports the following system properties for JVM configuration:

| Property                           | Default | Description                                                                                                                                                              |
| ---------------------------------- | ------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| `kodio.useJavaSound`               | `false` | Force using JavaSound (javax.sound.sampled) instead of native CoreAudio on macOS.                                                                                        |
| `kodio.jvm.recording.warmupMillis` | `200`   | Number of milliseconds of audio read-and-discarded after the JavaSound `TargetDataLine` starts, to swallow the priming silence (GitHub issue #5). Set to `0` to disable. |

**When to use `kodio.useJavaSound`:**

- Debugging audio issues on macOS
- If the native CoreAudio library fails to load
- When you need guaranteed cross-platform behavior

**When to tune `kodio.jvm.recording.warmupMillis`:**

- Lower it (for example `50`) if you're capturing extremely short snippets and the
warmup is eating real audio
- Raise it (for example `400`) if your JDK / OS combination has a slower priming
ramp than 200 ms. Symptoms are silence at the start of recordings on JVM
- Set it to `0` to disable the drain entirely (useful when measuring raw
JavaSound latency)

Set it in code before any Kodio calls:

```kotlin
fun main() {
    System.setProperty("kodio.useJavaSound", "true")
    
    runBlocking {
        val recording = Kodio.record(duration = 5.seconds)
        recording.play()
    }
}
```

Or via command line:

```bash
java -Dkodio.useJavaSound=true -jar your-app.jar
```

For the desktop sample, any of these reach the application JVM (the sample forwards them onto both Compose `run` and KMP `desktopRun`):

```bash
./gradlew :kodio-sample-app:desktopRun -Pkodio.useJavaSound=true
# or
KODIO_USE_JAVA_SOUND=true ./gradlew :kodio-sample-app:desktopRun
# or (Gradle VM -D is forwarded into desktopRun by build.gradle.kts)
./gradlew :kodio-sample-app:desktopRun -Dkodio.useJavaSound=true
```

You can also set `kodio.useJavaSound=true` in the project `gradle.properties`.

**IDE (`desktopRun`):** the IDE launches the KMP `desktopRun` task (not Compose `run`). Use any of:

- Gradle **VM options**: `-Dkodio.useJavaSound=true` (forwarded into the app JVM)
- Gradle **script parameters** / arguments: `-Pkodio.useJavaSound=true`
- Environment variable: `KODIO_USE_JAVA_SOUND=true`

Confirm in logs: `Using JavaSound audio system (forced via kodio.useJavaSound / KODIO_USE_JAVA_SOUND)` rather than `Using native macOS audio system`.

The library also honors `KODIO_USE_JAVA_SOUND=true` directly on the application process via [System.getenv].

## Web (JS / Wasm) {id="web"}

Web platforms require HTTPS and browser permission prompts.

Ensure your site is served over **HTTPS** (or localhost for development). Browsers block microphone access on insecure origins.

The browser will automatically prompt the user for microphone permission when you call `Kodio.record()`.

### Browser compatibility {id="browser-compat" collapsible="true"}

| Browser | Support        |
| ------- | -------------- |
| Chrome  | Full support |
| Firefox | Full support |
| Safari  | Full support |
| Edge    | Full support |

> Users must grant permission through the browser's native dialog. There's no way to bypass this.

{style="note"}

## Quick reference {id="quick-reference"}

| Platform   | Permission         | Initialization               | Extra                       |
| ---------- | ------------------ | ---------------------------- | --------------------------- |
| Android    | Manifest + Runtime | `Kodio.initialize(activity)` | None                        |
| iOS        | Info.plist         | None                         | None                        |
| macOS      | Info.plist         | None                         | Entitlement, JDK 22+ (JVM native path) |
| JVM        | None               | None                         | `kodio.useJavaSound` option, `--enable-native-access=ALL-UNNAMED` on JDK 24+ |
| Web        | Browser prompt     | None                         | HTTPS                       |
