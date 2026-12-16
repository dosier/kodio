package space.kodio.core.io.files.mp3

import kotlinx.io.Sink
import kotlinx.io.Source
import space.kodio.core.AudioFormat
import space.kodio.core.io.AudioSource
import space.kodio.core.io.files.AudioFileCodec
import space.kodio.core.io.files.AudioFileFormat
import space.kodio.core.io.files.AudioFileWriteError
import space.kodio.core.io.files.DecodedPcm
import space.kodio.core.io.files.StreamingPcmDecoder
import space.kodio.core.io.files.metadata.AudioFileMetadata
import space.kodio.core.io.files.mp3.Mp3Constants.FRAME_HEADER_BYTES
import space.kodio.core.io.files.mp3.Mp3Constants.MAGIC_PROBE_SCAN_BYTES

/**
 * MP3 codec entry for [AudioFileCodecs]: decode + metadata only (no encode).
 */
internal object Mp3Codec : AudioFileCodec {
    override val format: AudioFileFormat = AudioFileFormat.Mp3
    override val extensions: Set<String> = setOf("mp3")
    override val canEncode: Boolean = false

    /** The frame-sync scan can match random bytes inside WAV/FLAC/... headers, so exact signatures win. */
    override val hasExactMagic: Boolean = false

    override fun matchesMagic(prefix: ByteArray): Boolean {
        if (startsWithId3(prefix)) return true
        // Scan prefix for a validated MPEG frame header (not bare 0xFFE sync).
        val limit = minOf(prefix.size - FRAME_HEADER_BYTES, MAGIC_PROBE_SCAN_BYTES)
        for (i in 0..limit) {
            if (Mp3FrameHeader.tryParse(prefix, i) != null) return true
        }
        return false
    }

    override fun readMetadata(source: Source): AudioFileMetadata = readMp3Metadata(source)

    override fun readMetadataBytes(bytes: ByteArray): AudioFileMetadata = readMp3MetadataBytes(bytes)

    override fun decode(source: Source): AudioSource = readMp3(source)

    override fun decodeBytes(bytes: ByteArray): DecodedPcm = decodeMp3ToPcm(bytes)

    /** Streams files whose Xing/VBRI header gives the length; see [openMp3Stream]. */
    override fun openStream(source: Source, chunkBytes: (AudioFormat) -> Int, inputBytes: Long?): StreamingPcmDecoder? =
        openMp3Stream(source, inputBytes, chunkBytes)

    override fun encode(from: AudioSource, to: Sink) {
        throw AudioFileWriteError.UnsupportedFormat("MP3 encoding is not supported")
    }
}

/** Whether [bytes] start with an ID3v2 tag. */
internal fun startsWithId3(bytes: ByteArray): Boolean =
    bytes.size >= 3 &&
        bytes[0] == 'I'.code.toByte() &&
        bytes[1] == 'D'.code.toByte() &&
        bytes[2] == '3'.code.toByte()
