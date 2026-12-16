package space.kodio.core.io.files.aiff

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

internal object AiffCodec : AudioFileCodec {
    override val format: AudioFileFormat = AudioFileFormat.Aiff
    override val extensions: Set<String> = setOf("aiff", "aif", "aifc")
    override val canEncode: Boolean = true

    override fun matchesMagic(prefix: ByteArray): Boolean {
        if (prefix.size < 12) return false
        if (prefix[0] != 'F'.code.toByte() || prefix[1] != 'O'.code.toByte() ||
            prefix[2] != 'R'.code.toByte() || prefix[3] != 'M'.code.toByte()
        ) return false
        val formType = prefix.copyOfRange(8, 12).decodeToString()
        return formType == "AIFF" || formType == "AIFC"
    }

    override fun readMetadata(source: Source): AudioFileMetadata = readAiffMetadata(source)

    override fun decode(source: Source): AudioSource = readAiff(source)

    override fun decodeBytes(bytes: ByteArray): DecodedPcm =
        openAiffStream(bytes.asUncopiedSource(), { ChunkedPcmWriter.WHOLE_FILE_CHUNK_BYTES }, bytes.size.toLong())
            .readAllToDecodedPcm()

    /** Streams the samples straight from the file; see [openAiffStream]. */
    override fun openStream(source: Source, chunkBytes: (AudioFormat) -> Int, inputBytes: Long?): StreamingPcmDecoder =
        openAiffStream(source, chunkBytes, inputBytes)

    override fun encode(from: AudioSource, to: Sink) = writeAiff(from, to)
}
