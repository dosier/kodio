[//]: # (title: Playback)

<show-structure for="chapter" depth="2"/>
<primary-label ref="core"/>

<tldr>
<p><b>Play audio</b> with <code>recording.play()</code> for simple playback or <code>Kodio.player()</code> for full control.</p>
</tldr>

Kodio provides several playback APIs, from `recording.play()` to a `Player` class with pause, resume, and device selection.

## Simple playback {id="simple"}

To play audio, call `play()` on a recording. This suspends until playback completes:

```kotlin
recording.play()
```

If playback fails, for example because the output device goes away, `play()` throws an `AudioError`. `Kodio.play(recording)` and `Kodio.play(audioFlow)` do the same.

## Playback with controls {id="with-controls"}

When you need to pause, resume, or monitor playback, use `Kodio.play()` with a lambda:

```kotlin
Kodio.play(recording) { player ->
    player.start()
    
    // Pause after 2 seconds
    delay(2.seconds)
    player.pause()
    
    // Resume after 1 second
    delay(1.seconds)
    player.resume()
    
    // Wait for playback to finish
    player.awaitComplete()
}
```

The lambda receives a `Player` instance that gives you full control over playback. `awaitComplete()` returns when playback ends, also when it ends in an error; check `player.stateFlow.value` for `AudioPlaybackSession.State.Error` if you need to know.

## Using Player directly {id="player"}

For more control, create a `Player` instance directly. This is useful for:
- Loading different recordings into the same player
- Managing the player's lifecycle explicitly
- Building custom playback UIs

```kotlin
val player = Kodio.player()

player.use { p ->
    p.load(recording)
    p.start()
    p.awaitComplete()
}
```

## Playing long files {id="long-files"}

To play a file without decoding all of it first, stream it: `AudioFileReader.stream()` returns an `AudioFlow` that `Kodio.play()` and `Player.loadAudioFlow()` accept.

```kotlin
Kodio.play(AudioFileReader(Path("album.flac")).stream())
```

A file that turns out to be damaged while it plays is played up to the damage, then `Kodio.play()` throws an `AudioError`. See [Streaming for playback](File-IO.md#streaming) for the details, and [Seeking and long audio](#seeking) for how much of the file the player keeps.

A player may collect the flow again, for example to play a long file again from the start. A flow from `AudioFileReader.stream(source)` reads a one-shot `Source` and can be collected only once, so playing it again fails with `State.Error` (an MP3 without a Xing/LAME or VBRI header is the exception: `stream(source)` decodes it whole, and it can be replayed). For audio you may replay, stream a path (`AudioFileReader(path).stream()`) or bytes (`AudioFileReader.stream(bytes)`).

## Seeking and long audio {id="seeking"}

`player.seekTo(position)` moves playback and returns `SeekResult.Applied` or
`SeekResult.Unsupported`. On `Unsupported` the position does not change.
`player.bufferedRange` shows the part of the audio you can seek into right now.

```kotlin
when (player.seekTo(30.seconds)) {
    SeekResult.Applied -> Unit
    SeekResult.Unsupported -> println("30 s is outside ${player.bufferedRange.value}")
}
```

How much audio the player keeps depends on its size after conversion to the
playback format. That is uncompressed PCM, so it is much larger than an MP3 or
FLAC file:

- Up to 64 MB (about 3 minutes of 48 kHz stereo float): the player keeps all
  of it. You can seek anywhere, also ahead of what was decoded so far.
- Longer recordings and files, and streamed files of unknown length: the player
  keeps a sliding window of 60 seconds (at most 64 MB) around the play
  position: up to 30 seconds already played and up to 30 seconds ahead.
  Decoding pauses when the window is full and continues as playback frees
  space, so the whole file still plays from the start. You can seek inside the
  window (for example, back 10 seconds) and, if the length is known, ahead of
  it. Seeking back past the start of the window returns `Unsupported` and
  playback continues where it was.
- Live audio (any other `AudioFlow` without a `knownByteCount`): the player keeps
  the most recent 60 seconds and drops older audio. Seeking ahead of the live
  edge returns `Unsupported`.

To start long audio over, call `start()` once playback has finished, or load it
again. Its beginning has left the window by then, so the player collects the
`AudioFlow` again from the start. A flow that can be collected only once cannot
do that: playback ends at once, in `State.Error` if the flow throws (as one from
`AudioFileReader.stream(source)` does), else in `State.Finished` with no audio.
Shorter audio replays from the buffer.

## Output device selection {id="device"}

Play audio to a specific output device (headphones, speakers, etc.):

```kotlin
// List available output devices
val outputs = Kodio.listOutputDevices()
println(outputs.map { it.name })  // ["Built-in Speakers", "AirPods Pro", ...]

// Play to a specific device
val headphones = outputs.find { it.name.contains("AirPods") }
Kodio.play(recording, device = headphones)
```

> Device selection is fully supported on JVM, iOS, and macOS. On Android, the system manages audio routing. On Web, it depends on browser support.
>
{style="note"}

## Player API reference {id="api-reference"}

### Properties {id="properties" collapsible="true"}

<deflist type="medium">
<def title="isPlaying: Boolean">
<code>true</code> while audio is actively playing.
</def>
<def title="isPaused: Boolean">
<code>true</code> if playback was started and then paused.
</def>
<def title="isReady: Boolean">
<code>true</code> when audio is loaded and ready to play.
</def>
<def title="isFinished: Boolean">
<code>true</code> after playback has completed.
</def>
<def title="stateFlow: StateFlow<State>">
Observable state changes for reactive UIs.
</def>
</deflist>

### Methods {id="methods" collapsible="true"}

<deflist type="medium">
<def title="load(recording)">
Load an <code>AudioRecording</code> for playback.
</def>
<def title="start()">
Begin or resume playback.
</def>
<def title="pause()">
Pause playback. Use <code>resume()</code> to continue.
</def>
<def title="resume()">
Continue playback after pausing.
</def>
<def title="stop()">
Stop playback and reset to the beginning.
</def>
<def title="toggle()">
Play if stopped/paused, pause if playing. Useful for single-button UIs.
</def>
<def title="release()">
Release all resources. Called automatically when using <code>use {}</code>.
</def>
<def title="awaitComplete()">
Suspend until playback finishes or fails. Does not throw: check <code>stateFlow</code> for <code>State.Error</code>.
</def>
</deflist>

<seealso style="cards">
    <category ref="core-api">
        <a href="Recording.md" summary="Record audio">Recording</a>
        <a href="File-IO.md" summary="Save and load audio files">Audio File I/O</a>
        <a href="Device-Selection.md" summary="Choose input/output devices">Device Selection</a>
        <a href="Error-Handling.md" summary="Handle playback errors">Error Handling</a>
    </category>
</seealso>
