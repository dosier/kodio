[//]: # (title: Audio File I/O)

<show-structure for="chapter" depth="2"/>
<primary-label ref="core"/>

<tldr>
<p><b>Save and load audio files</b> with <code>recording.saveAs()</code> and <code>AudioRecording.fromFile()</code> / <code>fromBytes()</code> / <code>fromSource()</code>. Play long files without decoding them first with <code>AudioFileReader.stream()</code>. Read tags with <code>AudioFileReader.readMetadata()</code>.</p>
</tldr>

Kodio supports reading and writing audio files in common container formats. The API works across all Kotlin Multiplatform targets, including platforms without filesystem access.

## Supported formats {id="formats"}

| Format | Read | Write | Extensions |
|--------|------|-------|------------|
| WAV    | PCM int (8/16/24/32-bit), IEEE float (32/64-bit), also as `WAVE_FORMAT_EXTENSIBLE` | PCM int, IEEE float | `.wav`, `.wave` |
| AIFF / AIFF-C | PCM int (8/16/24/32-bit; AIFF-C `NONE`, `twos`, `sowt`), IEEE float (`fl32`/`fl64`) | PCM int, IEEE float | `.aiff`, `.aif` |
| AU     | PCM int (8/16/24/32-bit), IEEE float (32/64-bit) | PCM int, IEEE float | `.au`, `.snd` |
| MP3    | MPEG-1 Layer III to PCM (decode only) | Not supported | `.mp3` |
| FLAC   | Lossless, 4 to 32-bit, mono/stereo, to PCM (decode only) | Not supported | `.flac` |

Specify the format with `AudioFileFormat.Wav`, `AudioFileFormat.Aiff`, `AudioFileFormat.Au`, `AudioFileFormat.Mp3`, or `AudioFileFormat.Flac`.

FLAC decodes to signed little-endian PCM: 16-bit for sources up to 16 bits, 24-bit up to 24 bits, and 32-bit above that. Odd depths such as 12 or 20 bits are scaled up to the next container. FLAC files with more than two channels are rejected with `UnsupportedFormat`, and so are streams whose sample rate, channel count or bit depth changes between frames.

WAV, AIFF and AU files with more than two channels are rejected with `UnsupportedFormat`. A WAV whose `data` size is 0xFFFFFFFF, or 0 in a header that was never completed (as when written to a pipe), and an AU whose data size is 0xFFFFFFFF, are read to the end of the file. A WAV, AIFF or AU file that ends before the length its header gives (a partial download) is read up to its last whole sample frame, and a warning is logged; a partial sample frame at the end of the data is dropped.

Damaged FLAC frames are decoded as silence of the same length, so the rest of the audio keeps its timing, and a warning is logged. This includes a damaged last frame when the file's own sample count shows exactly one frame missing; a file that simply stops early, such as a partial download, is not padded past the last frame it contains. A file where more than half of the audio is damaged, or where no frame decodes at all, is rejected with `InvalidFile`; decoding stops early once the damaged part clearly outweighs the rest, so a broken file cannot inflate into a huge recording.

## Format detection {id="detection"}

Loaders probe **magic bytes** first, then fall back to the file name extension. There is no silent default to WAV.

1. Explicit `fileFormat` argument wins.
2. Otherwise magic-byte sniff: the fixed signatures `RIFF`/`WAVE`, `FORM`/`AIFF`/`AIFC`, `.snd`, `fLaC` and `ID3`, then a validated MPEG frame header. A fixed signature wins over the MPEG frame-header scan, which can also match bytes inside other formats.
3. Otherwise known extension from `fileName` / path.
4. Magic wins if it disagrees with the extension, with one exception: some taggers prepend an ID3v2 tag to FLAC files, so a file that starts with `ID3` but is named `.flac` is read as FLAC. Without a `.flac` name (for example `AudioFileFormat.detect(bytes)`), such a file is detected as MP3; pass `AudioFileFormat.Flac` to read it.
5. If still unknown, loaders throw `AudioFileReadError.UnsupportedFormat`. Empty input throws `InvalidFile`.

```kotlin
val format = AudioFileFormat.detect(bytes)           // nullable
    ?: AudioFileFormat.fromExtension("mp3")

val recording = AudioRecording.fromBytes(bytes, fileName = "song.mp3")
val forced = AudioRecording.fromBytes(bytes, AudioFileFormat.Mp3)
```

## Saving recordings {id="saving"}

Save a recording to disk. The default format is WAV:

```kotlin
recording.saveAs(Path("my-recording.wav"))
```

Save as AIFF or AU:

```kotlin
recording.saveAs(Path("my-recording.aiff"), fileFormat = AudioFileFormat.Aiff)
recording.saveAs(Path("my-recording.au"), fileFormat = AudioFileFormat.Au)
```

MP3 and FLAC encode are not supported and throw `AudioFileWriteError.UnsupportedFormat`.

For more control over the output, use the `AudioFlow` extensions:

```kotlin
audioFlow.writeToFile(AudioFileFormat.Wav, Path("output.wav"))
audioFlow.writeToSink(AudioFileFormat.Au, sink)
val buffer = audioFlow.collectAsBuffer(AudioFileFormat.Wav)
```

## Loading audio files {id="loading"}

### From Compose resources or byte arrays {id="from-bytes"}

```kotlin
// Auto-detect from magic bytes (optional fileName helps when magic is weak)
val recording = AudioRecording.fromBytes(
    Res.readBytes("files/notification.wav"),
    fileName = "notification.wav",
)

// Explicit container
val aiffRecording = AudioRecording.fromBytes(
    bytes = aiffData,
    fileFormat = AudioFileFormat.Aiff,
)

// MP3 decode to PCM AudioRecording
val mp3Recording = AudioRecording.fromBytes(mp3Bytes, fileName = "clip.mp3")
```

Raw PCM (no container) uses a separate API:

```kotlin
val recording = AudioRecording.fromPcmBytes(format, pcmData)
```

### From a file path {id="from-file"}

```kotlin
val wavRecording = AudioRecording.fromFile(Path("recording.wav"))
val mp3Recording = AudioRecording.fromFile(Path("song.mp3"))
```

> Filesystem access is available on JVM, macOS, and iOS native targets. For Android and web, prefer `fromBytes()` or `fromSource()`.
>
{style="note"}

### From a stream {id="from-source"}

```kotlin
val source = contentResolver.openInputStream(uri)!!
    .asSource()
    .buffered()
val recording = AudioRecording.fromSource(source, fileName = "upload.mp3")
// or: AudioRecording.fromSource(source, AudioFileFormat.Wav)
```

## Streaming for playback {id="streaming"}

`fromFile()` and the other loaders decode the whole file into memory before you can play it: about 10 MB per minute of CD-quality audio, and some seconds of decoding for an album-length FLAC. To play a long file, stream it instead. `AudioFileReader.stream()` returns an `AudioFlow` that decodes the file chunk by chunk (about 100 ms each, at least 16 KiB) while the player consumes it:

```kotlin
// From a file (JVM, macOS, iOS)
val audio = AudioFileReader(Path("album.flac")).stream()
Kodio.play(audio)

// From bytes, e.g. Compose resources: the PCM is never held whole
val player = Kodio.player()
player.loadAudioFlow(AudioFileReader.stream(Res.readBytes("files/song.flac"), fileName = "song.flac"))
player.start()

// From a Source (e.g. Android ContentResolver): can be collected once
val source = contentResolver.openInputStream(uri)!!.asSource().buffered()
val once = AudioFileReader.stream(source, fileName = "upload.flac")
```

- `stream()` reads only the header, so `audio.format` is known at once and a file that is not valid audio fails right there with an `AudioFileReadError`. Like `read()`, it blocks while doing so; call it off the main thread.
- Decoding runs on a background dispatcher as the flow is collected. The path and byte-array flows are cold: each collection (for example play again after stop) decodes from the start, and the path flow reopens the file and closes it when the collection ends, fails or is cancelled. The `Source` flow owns its source, closes it the same way, and throws `IllegalStateException` if collected a second time (except for an MP3 without a Xing/LAME or VBRI header, which `stream(source)` decodes whole). If you never collect it, close the source yourself.
- `audio.knownByteCount` is the PCM length the header announces (the WAV `data`, AIFF `SSND` or AU data size, FLAC STREAMINFO, or the frame count of an MP3 Xing/LAME or VBRI header), or `null` if the header does not say. When the input size is known (a path or bytes), a WAV, AIFF or AU stream publishes exactly the whole frames it will emit, also when the header gives no length or one that runs past the end of the input (a cut file). The flow never emits more than that, because the player sizes its buffer by it: a file that decodes to more fails with `InvalidFile` after the announced part (an excess of at most one second, such as a stray extra frame, is dropped instead), and, again only when the input size is known, an MP3 whose header is clearly stale, such as files joined with `cat`, is decoded whole like one without a header, and a FLAC whose STREAMINFO total is too small for its frames gets `null`. From a `Source`, such files stream their announced part and then fail with `InvalidFile` (unless the excess is at most one second); use `read()` for them. A damaged or cut file can decode to less.
- Damaged frames are concealed exactly as in `read()`. Errors (a format change mid-stream, a file that is mostly damaged) are thrown from the flow after the audio before them; a player then plays that audio and ends in `State.Error`, and `Kodio.play(audio)` throws an `AudioError` (with the decode error as its cause) once that audio has played.
- Every supported format streams natively: WAV, AIFF and AU pass their samples through chunk by chunk, FLAC decodes frame by frame, and so does MP3 with a Xing/LAME or VBRI header (most encoders write one). Only an MP3 without such a header is decoded whole by `stream()`, and the flow then emits the result.

> **Long files and the player buffer:** a player keeps at most `PlaybackBufferConfig.maxBytes` (64 MB) or `maxDuration` (60 s) of PCM by default, and does not yet make the decoder wait while that buffer is full. Until this is fixed in the playback transport, a streamed file whose PCM exceeds 64 MB in the player's output format (or, when no length is known, 60 s) plays only its last part.
>
{style="warning"}

`AudioFileReader(path).read()` also decodes every format except MP3 without a Xing/LAME or VBRI header straight from the file, so it holds only the decoded PCM in memory, not the file as well.

## Metadata {id="metadata"}

See [Audio File Metadata](Metadata.md) for `AudioFileReader.readMetadata()` and `AudioTags`.

## Error handling {id="errors"}

### Read errors {id="read-errors"}

`AudioFileReadError.InvalidFile`
: The data is not a valid audio file (for example missing header or corrupt structure).

`AudioFileReadError.UnsupportedFormat`
: The format could not be detected, or the encoding is not supported (for example ADPCM, or FLAC with more than two channels).

`AudioFileReadError.IO`
: A filesystem-level error occurred while reading.

```kotlin
try {
    val recording = AudioRecording.fromFile(Path("audio.wav"))
} catch (e: AudioFileReadError.InvalidFile) {
    println("Not a valid audio file: ${e.message}")
} catch (e: AudioFileReadError.UnsupportedFormat) {
    println("Format not supported: ${e.message}")
} catch (e: AudioFileReadError.IO) {
    println("Could not read file: ${e.cause}")
}
```

### Write errors {id="write-errors"}

`AudioFileWriteError.UnsupportedFormat`
: The audio format cannot be written to the target container (for example planar layout to WAV, or any MP3 or FLAC encode).

`AudioFileWriteError.IO`
: A filesystem-level error occurred while writing.

## Platform guide {id="platforms"}

| Platform | Recommended method | Notes |
|----------|-------------------|-------|
| Compose Multiplatform | `fromBytes(Res.readBytes(...), fileName = ...)` | Works everywhere; `AudioFileReader.stream(bytes)` to play long files |
| JVM / Desktop | `fromFile(Path(...))` | Direct filesystem access; `AudioFileReader(path).stream()` to play long files |
| Android | `fromSource(...)` or `fromBytes(...)` | Use ContentResolver for user-selected files |
| iOS / macOS | `fromFile(Path(...))` or `fromBytes(...)` | Filesystem or bundled resources |
| Web (JS / Wasm) | `fromBytes(...)` | No filesystem; use fetch or bundled assets |

<seealso style="cards">
    <category ref="core-api">
        <a href="Metadata.md" summary="Read tags and technical info">Audio File Metadata</a>
        <a href="Recording.md" summary="Record audio from microphone">Recording</a>
        <a href="Playback.md" summary="Play back recordings">Playback</a>
        <a href="Audio-Format.md" summary="Audio format specifications">Audio Format</a>
        <a href="Migration.md" summary="Breaking API changes">Migration</a>
        <a href="Error-Handling.md" summary="Handle audio errors">Error Handling</a>
    </category>
</seealso>
