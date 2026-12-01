package space.kodio.core.io.files.metadata

import space.kodio.core.SampleEncoding

/**
 * Describes how audio samples are encoded inside a container.
 */
sealed interface AudioEncodingInfo {
    data class Pcm(val encoding: SampleEncoding) : AudioEncodingInfo

    sealed interface Compressed : AudioEncodingInfo {
        val bitrate: Int?
        val vbr: Boolean

        data class Mp3(
            override val bitrate: Int?,
            override val vbr: Boolean,
            val mpegVersion: Int,
            val layer: Int,
            val encoderDelay: Int? = null,
            val encoderPadding: Int? = null,
        ) : Compressed

        /**
         * Lossless FLAC. [bitsPerSample] is the source depth (decoded PCM is widened to
         * 16, 24 or 32 bits). [md5] is the hex MD5 of the unencoded audio, if the encoder stored one.
         */
        data class Flac(
            override val bitrate: Int?,
            val bitsPerSample: Int,
            val totalSamples: Long?,
            val minBlockSize: Int,
            val maxBlockSize: Int,
            val md5: String?,
        ) : Compressed {
            override val vbr: Boolean get() = true
        }
    }
}
