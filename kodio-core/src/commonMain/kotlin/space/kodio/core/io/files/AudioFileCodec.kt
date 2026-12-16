package space.kodio.core.io.files

import kotlinx.io.Buffer
import kotlinx.io.Source
import kotlinx.io.Sink
import kotlinx.io.readByteArray
import space.kodio.core.AudioFormat
import space.kodio.core.io.AudioSource
import space.kodio.core.io.files.aiff.AiffCodec
import space.kodio.core.io.files.au.AuCodec
import space.kodio.core.io.files.flac.FlacCodec
import space.kodio.core.io.files.metadata.AudioFileMetadata
import space.kodio.core.io.files.mp3.Mp3Codec
import space.kodio.core.io.files.mp3.startsWithId3
import space.kodio.core.io.files.wav.WavCodec

internal interface AudioFileCodec {
    val format: AudioFileFormat
    val extensions: Set<String>
    val canEncode: Boolean

    fun matchesMagic(prefix: ByteArray): Boolean

    /**
     * `true` when [matchesMagic] checks a fixed signature (`RIFF`, `fLaC`, ...). `false` for a heuristic
     * scan (MP3 frame sync) that can also match random bytes inside other formats; heuristic codecs are
     * only consulted when no exact signature matches.
     */
    val hasExactMagic: Boolean get() = true
    fun readMetadata(source: Source): AudioFileMetadata
    fun decode(source: Source): AudioSource

    /**
     * Decodes a whole in-memory file to PCM. The default goes through [decode]; codecs that
     * decode from a [ByteArray] anyway override it to skip the [Source] round trips.
     */
    fun decodeBytes(bytes: ByteArray): DecodedPcm {
        val decoded = decode(Buffer().apply { write(bytes) })
        return DecodedPcm(decoded.format, listOf(decoded.source.readByteArray()))
    }

    /**
     * Reads the metadata of a whole in-memory file. The default goes through [readMetadata];
     * codecs that parse a [ByteArray] anyway override it to skip copying the file twice.
     */
    fun readMetadataBytes(bytes: ByteArray): AudioFileMetadata = readMetadata(Buffer().apply { write(bytes) })
    fun encode(from: AudioSource, to: Sink)
}

/** Decoded PCM in [format], split into [chunks] that the receiver takes ownership of. */
internal class DecodedPcm(val format: AudioFormat, val chunks: List<ByteArray>)

internal object AudioFileCodecs {
    val all: List<AudioFileCodec> = listOf(WavCodec, AiffCodec, AuCodec, Mp3Codec, FlacCodec)

    fun of(format: AudioFileFormat): AudioFileCodec =
        all.firstOrNull { it.format == format }
            ?: throw AudioFileReadError.UnsupportedFormat("Unsupported audio file format: $format")

    fun probe(prefix: ByteArray): AudioFileCodec? {
        val (exact, heuristic) = all.partition { it.hasExactMagic }
        return single(exact, prefix) ?: single(heuristic, prefix)
    }

    private fun single(codecs: List<AudioFileCodec>, prefix: ByteArray): AudioFileCodec? {
        val matches = codecs.filter { it.matchesMagic(prefix) }
        return when (matches.size) {
            0 -> null
            1 -> matches[0]
            else -> throw AudioFileReadError.UnsupportedFormat("Ambiguous format magic")
        }
    }

    fun fromExtension(extension: String): AudioFileCodec? {
        val ext = extension.removePrefix(".").lowercase()
        return all.firstOrNull { ext in it.extensions }
    }
}

private const val MIN_PROBE_PREFIX = 4

/**
 * Resolves the codec to use for reading/decoding: [explicit], else the magic match, else the
 * [fileName] extension. A `.flac` name wins over an `ID3` prefix (a FLAC file with a prepended tag).
 *
 * @throws AudioFileReadError.UnsupportedFormat if format cannot be determined
 * @throws AudioFileReadError.InvalidFile if bytes are empty / too short
 */
internal fun resolveCodec(
    prefix: ByteArray,
    fileName: String? = null,
    explicit: AudioFileFormat? = null,
): AudioFileCodec {
    if (prefix.isEmpty()) {
        throw AudioFileReadError.InvalidFile("Empty audio data.")
    }

    if (explicit != null) {
        return AudioFileCodecs.of(explicit)
    }

    val magicCodec = AudioFileCodecs.probe(prefix)
    val extensionCodec = fileName?.let(::extensionFromFileName)?.let(AudioFileCodecs::fromExtension)

    // Some taggers prepend an ID3v2 tag to FLAC files. FLAC's reader skips it, but MP3 claims the
    // `ID3` prefix, and the probe prefix rarely reaches past the tag: there a .flac name decides.
    if (magicCodec === Mp3Codec && extensionCodec === FlacCodec && startsWithId3(prefix)) {
        return FlacCodec
    }
    if (magicCodec != null) {
        return magicCodec
    }
    if (extensionCodec != null) {
        return extensionCodec
    }

    if (prefix.size < MIN_PROBE_PREFIX) {
        throw AudioFileReadError.InvalidFile(
            "Audio data too short to detect format (${prefix.size} bytes)."
        )
    }

    val nameHint = fileName?.let { "fileName='$it'" } ?: "no fileName"
    throw AudioFileReadError.UnsupportedFormat(
        "Could not detect audio format (no magic match; $nameHint)"
    )
}

internal fun extensionFromFileName(fileName: String): String? =
    fileName.substringAfterLast('.', "").takeIf { it.isNotEmpty() }?.lowercase()

internal fun probePrefix(bytes: ByteArray, maxLength: Int = 64): ByteArray =
    bytes.copyOfRange(0, minOf(bytes.size, maxLength))
