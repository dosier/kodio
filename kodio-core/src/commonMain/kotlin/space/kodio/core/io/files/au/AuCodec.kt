package space.kodio.core.io.files.au

import kotlinx.io.Source
import kotlinx.io.Sink
import space.kodio.core.AudioFormat
import space.kodio.core.io.AudioSource
import space.kodio.core.io.files.AudioFileCodec
import space.kodio.core.io.files.AudioFileFormat
import space.kodio.core.io.files.ChunkedPcmWriter
import space.kodio.core.io.files.DecodedPcm
import space.kodio.core.io.files.StreamingPcmDecoder
import space.kodio.core.io.files.asUncopiedSource
import space.kodio.core.io.files.readAllToDecodedPcm
import space.kodio.core.io.files.metadata.AudioFileMetadata

internal object AuCodec : AudioFileCodec {
    override val format: AudioFileFormat = AudioFileFormat.Au
    override val extensions: Set<String> = setOf("au", "snd")
    override val canEncode: Boolean = true

    override fun matchesMagic(prefix: ByteArray): Boolean =
        prefix.size >= 4 &&
            prefix[0] == 0x2E.toByte() &&
            prefix[1] == 's'.code.toByte() &&
            prefix[2] == 'n'.code.toByte() &&
            prefix[3] == 'd'.code.toByte()

    override fun readMetadata(source: Source): AudioFileMetadata = readAuMetadata(source)

    override fun decode(source: Source): AudioSource = readAu(source)

    override fun decodeBytes(bytes: ByteArray): DecodedPcm =
        openAuStream(bytes.asUncopiedSource(), { ChunkedPcmWriter.WHOLE_FILE_CHUNK_BYTES }, bytes.size.toLong())
            .readAllToDecodedPcm()

    /** Streams the samples straight from the file; see [openAuStream]. */
    override fun openStream(source: Source, chunkBytes: (AudioFormat) -> Int, inputBytes: Long?): StreamingPcmDecoder =
        openAuStream(source, chunkBytes, inputBytes)

    override fun encode(from: AudioSource, to: Sink) = writeAu(from, to)
}
