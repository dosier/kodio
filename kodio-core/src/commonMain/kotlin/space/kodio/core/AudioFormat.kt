package space.kodio.core

/**
 * Number of interleaved audio channels.
 *
 * [Mono] and [Stereo] are the common cases; use [of] for multichannel audio such as 5.1 (6 channels).
 * Instances compare by [count], so `Channels.of(2) == Channels.Stereo`.
 *
 * For more than two channels, Kodio assumes the WAV/FLAC (SMPTE) speaker order:
 * front left, front right, front center, LFE, back left, back right, side left, side right.
 * Playback downmixes anything above stereo to stereo.
 */
class Channels private constructor(val count: Int) {

    val isMono: Boolean get() = count == 1
    val isStereo: Boolean get() = count == 2

    override fun equals(other: Any?): Boolean = other is Channels && other.count == count
    override fun hashCode(): Int = count
    override fun toString(): String = when (count) {
        1 -> "Mono"
        2 -> "Stereo"
        else -> "Channels($count)"
    }

    companion object {
        /** Largest supported channel count (it is serialized as one unsigned byte). */
        const val MAX_COUNT: Int = 255

        val Mono: Channels = Channels(1)
        val Stereo: Channels = Channels(2)

        /**
         * Returns the [Channels] for [count] (1..[MAX_COUNT]); 1 and 2 return [Mono] and [Stereo].
         *
         * @throws IllegalArgumentException if [count] is out of range.
         */
        fun of(count: Int): Channels = when (count) {
            1 -> Mono
            2 -> Stereo
            in 3..MAX_COUNT -> Channels(count)
            else -> throw IllegalArgumentException("Channel count must be between 1 and $MAX_COUNT, was $count")
        }

        @Deprecated("Use Channels.of(count)", ReplaceWith("Channels.of(count)"))
        fun fromInt(count: Int): Channels = of(count)
    }
}

enum class Endianness { Little, Big }
enum class IntBitDepth(val bits: Int) { Eight(8), Sixteen(16), TwentyFour(24), ThirtyTwo(32) }
enum class FloatPrecision { F32, F64 }

/** How samples are laid out in memory. */
enum class SampleLayout { Interleaved, Planar }

/** Audio sample encoding. No “signed/unsigned” for floats anymore. */
sealed interface SampleEncoding {
    data class PcmInt(
        val bitDepth: IntBitDepth,
        val endianness: Endianness = Endianness.Little,
        val layout: SampleLayout = SampleLayout.Interleaved,
        val signed: Boolean = true,           // true for standard PCM; keep in case you ever need u8
        val packed: Boolean = true            // matches kAudioFormatFlagIsPacked (no padding)
    ) : SampleEncoding

    data class PcmFloat(
        val precision: FloatPrecision = FloatPrecision.F32,
        val layout: SampleLayout = SampleLayout.Interleaved
    ) : SampleEncoding

    // Room for compressed / encoded streams, if you ever add them:
    // data class Compressed(val codec: Codec, val profile: String?, val bitrate: Int?) : SampleEncoding
}

/**
 * The format playback sessions ask the device for: audio with more than two channels is
 * downmixed to stereo (see [space.kodio.core.io.convertAudio]); mono and stereo are unchanged.
 */
internal fun AudioFormat.downmixedForPlayback(): AudioFormat =
    if (channels.count > 2) copy(channels = Channels.Stereo) else this

/**
 * Recording is mono or stereo on every platform.
 *
 * @throws AudioError.FormatNotSupported if [format] has more than two channels.
 */
internal fun requireRecordableFormat(format: AudioFormat?) {
    if (format != null && format.channels.count > 2) throw AudioError.FormatNotSupported(format)
}

/** Canonical audio format */
data class AudioFormat(
    val sampleRate: Int,
    val channels: Channels,
    val encoding: SampleEncoding
) {
    /** Bytes per (single-channel) sample. */
    val bytesPerSample: Int = when (val e = encoding) {
        is SampleEncoding.PcmInt   -> e.bitDepth.bits / 8
        is SampleEncoding.PcmFloat -> when (e.precision) {
            FloatPrecision.F32 -> 4
            FloatPrecision.F64 -> 8
        }
    }

    /** Bytes per frame = per-sample * channels (for interleaved); planar uses per-plane frame size. */
    val bytesPerFrame: Int = when (val e = encoding) {
        is SampleEncoding.PcmInt   ->
            if (e.layout == SampleLayout.Interleaved) bytesPerSample * channels.count else bytesPerSample
        is SampleEncoding.PcmFloat ->
            if (e.layout == SampleLayout.Interleaved) bytesPerSample * channels.count else bytesPerSample
    }
}

/** Sensible defaults you can swap depending on your pipeline */

/**
 * Default recording format: 48 kHz, mono, signed 16-bit little-endian
 * interleaved PCM.
 *
 * Used as the common fallback and as the platform default on Android and
 * Apple (via [DefaultAndroidRecordingAudioFormat] and
 * [DefaultAppleRecordingAudioFormat]).
 */
val DefaultRecordingInt16 = AudioFormat(
    sampleRate = 48000,
    channels = Channels.Mono,
    encoding = SampleEncoding.PcmInt(IntBitDepth.Sixteen, Endianness.Little, SampleLayout.Interleaved, signed = true)
)

/**
 * Default float recording format: 48 kHz, mono, 32-bit float interleaved PCM.
 *
 * Used as the platform default for web recording
 * ([DefaultWebRecordingAudioFormat]).
 */
val DefaultRecordingFloat32 = AudioFormat(
    sampleRate = 48000,
    channels = Channels.Mono,
    encoding = SampleEncoding.PcmFloat(FloatPrecision.F32, SampleLayout.Interleaved)
)