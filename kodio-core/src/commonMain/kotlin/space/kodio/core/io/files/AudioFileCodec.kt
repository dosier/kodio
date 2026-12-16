package space.kodio.core.io.files

import kotlinx.io.Buffer
import kotlinx.io.Source
import kotlinx.io.Sink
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

    /**
     * Decodes a whole in-memory file to PCM. The default reads [bytes] through [openStream];
     * codecs that decode only whole, or from a [ByteArray] anyway, override it.
     */
    fun decodeBytes(bytes: ByteArray): DecodedPcm =
        checkNotNull(openStream(bytes.asUncopiedSource(), { ChunkedPcmWriter.WHOLE_FILE_CHUNK_BYTES }, bytes.size.toLong())) {
            "$format does not stream: override decodeBytes"
        }.readAllToDecodedPcm()

    /**
     * Reads the metadata of a whole in-memory file. The default goes through [readMetadata];
     * codecs that parse a [ByteArray] anyway override it to skip copying the file twice.
     */
    fun readMetadataBytes(bytes: ByteArray): AudioFileMetadata = readMetadata(Buffer().apply { write(bytes) })
    fun encode(from: AudioSource, to: Sink)

    /**
     * Reads the header from [source] (positioned at the start of the file) and returns a decoder
     * that reads the rest chunk by chunk, or null if this codec decodes this file only whole
     * (callers then fall back to [decodeBytes]); null leaves [source] unread. [chunkBytes] picks
     * the target chunk size for the decoded format. [inputBytes] is the size of the whole input
     * when known, to recognise a length header that cannot be right; null skips that check.
     * The decoder reads [source] but never closes it.
     *
     * @throws AudioFileReadError if the header is invalid or unsupported.
     */
    fun openStream(source: Source, chunkBytes: (AudioFormat) -> Int, inputBytes: Long? = null): StreamingPcmDecoder? = null
}

/** Decoded PCM in [format], split into [chunks] that the receiver takes ownership of. */
internal class DecodedPcm(val format: AudioFormat, val chunks: List<ByteArray>)

/** Decodes a file chunk by chunk; see [AudioFileCodec.openStream]. Not thread-safe. */
internal interface StreamingPcmDecoder {
    /** PCM layout of every chunk. */
    val format: AudioFormat

    /**
     * PCM bytes the header announces, or null if unknown. Untrusted: the decoded length may differ,
     * and the streaming reader holds its output to this count.
     */
    val expectedByteCount: Long?

    /**
     * Returns the next chunk of PCM in [format] (whole sample frames; the caller owns the array),
     * or null at the end. Blocks while reading the source. On an error, the PCM decoded before it
     * is returned first (the last chunk may be short), and the error is thrown by the next call.
     *
     * @throws AudioFileReadError if the data is invalid or unsupported. Errors of the source
     *   propagate as they are.
     */
    fun nextChunk(): ByteArray?
}

/** Decodes the rest of this stream into one [AudioSource]. */
internal fun StreamingPcmDecoder.readAllToAudioSource(): AudioSource {
    val pcm = Buffer()
    while (true) pcm.write(nextChunk() ?: break)
    return AudioSource.of(format, pcm)
}

/** Decodes the rest of this stream into the chunks it produces. */
internal fun StreamingPcmDecoder.readAllToDecodedPcm(): DecodedPcm {
    val chunks = ArrayList<ByteArray>()
    while (true) chunks += nextChunk() ?: break
    return DecodedPcm(format, chunks)
}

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
