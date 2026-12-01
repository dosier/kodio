[//]: # (title: Audio Format)

<show-structure for="chapter" depth="2"/>

The `AudioFormat` class defines technical specifications for audio data.

## AudioFormat {id="audio-format"}

```kotlin
data class AudioFormat(
    val sampleRate: Int,       // Hz
    val channels: Channels,    // Mono, Stereo or Channels.of(n)
    val encoding: SampleEncoding
)
```

## Creating custom formats {id="custom"}

```kotlin
val format = AudioFormat(
    sampleRate = 48000,
    channels = Channels.Stereo,
    encoding = SampleEncoding.PcmInt(IntBitDepth.Sixteen)
)
```

## Channels {id="channels"}

`Channels` is a class holding a channel `count`. Instances compare by count, so `Channels.of(2) == Channels.Stereo`.

`Channels.Mono`
: Single channel (1)

`Channels.Stereo`
: Left and right (2)

`Channels.of(count)`
: Any count from 1 to `Channels.MAX_COUNT` (255), for example `Channels.of(6)` for 5.1

Multichannel audio is assumed to use the WAV/FLAC speaker order: front left, front right, front center, LFE, back left, back right, side left, side right. Kodio has no channel-layout model yet and does not reorder channels: files are read in stored order, and a WAV whose speaker mask differs from the standard layout for its channel count is read as standard order with a logged warning.

### Multichannel support {id="multichannel"}

- **Files:** WAV, AIFF, AU and FLAC read and write (FLAC: read) any channel count. WAV files with more than two channels are written as `WAVE_FORMAT_EXTENSIBLE` with the standard speaker mask, and AIFF files get an Apple `CHAN` chunk with the same layout. AU has no way to store a layout.
- **Conversion:** `convertAudio` downmixes to stereo with the usual -3 dB center and surround gains, dropping LFE. Downmix to mono averages that stereo mix. Upmixing from mono or stereo fills the front left/right pair and leaves the rest silent.
- **Playback:** audio with more than two channels is downmixed to stereo before it reaches the device.
- **Recording:** mono and stereo only. Requesting more channels throws `AudioError.FormatNotSupported`.

## Bit depths {id="bit-depths"}

`Eight`
: 8-bit (48 dB range)

`Sixteen`
: 16-bit (96 dB range) - standard

`TwentyFour`
: 24-bit (144 dB range) - professional

`ThirtyTwo`
: 32-bit (192 dB range)

## Computed properties {id="computed" collapsible="true"}

`bytesPerSample`
: Bytes for one sample

`bytesPerFrame`
: Bytes for one frame (all channels)

<seealso style="cards">
    <category ref="core-api">
        <a href="Audio-Quality.md"/>
    </category>
</seealso>
