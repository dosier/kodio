package space.kodio.core.io.files.flac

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

/**
 * FLAC codec entry for [space.kodio.core.io.files.AudioFileCodecs]: decode + metadata only.
 *
 * Magic detection only matches a file that starts with `fLaC`. A FLAC file with a
 * prepended ID3v2 tag sniffs as MP3 (the `ID3` prefix is claimed by MP3); it is
 * read as FLAC when its file name ends in `.flac` (see
 * [space.kodio.core.io.files.resolveCodec]) or [AudioFileFormat.Flac] is passed.
 */
internal object FlacCodec : AudioFileCodec {
    override val format: AudioFileFormat = AudioFileFormat.Flac
    override val extensions: Set<String> = setOf("flac")
    override val canEncode: Boolean = false

    override fun matchesMagic(prefix: ByteArray): Boolean = isFlacMagic(prefix)

    override fun readMetadata(source: Source): AudioFileMetadata = readFlacMetadata(source)

    override fun readMetadataBytes(bytes: ByteArray): AudioFileMetadata = readFlacMetadataBytes(bytes)

    override fun decode(source: Source): AudioSource = readFlac(source)

    override fun decodeBytes(bytes: ByteArray): DecodedPcm = decodeFlacToPcm(bytes)

    override fun openStream(source: Source, chunkBytes: (AudioFormat) -> Int, inputBytes: Long?): StreamingPcmDecoder =
        openFlacStream(source, chunkBytes, inputBytes = inputBytes)

    override fun encode(from: AudioSource, to: Sink) {
        throw AudioFileWriteError.UnsupportedFormat("FLAC encoding is not supported")
    }
}
