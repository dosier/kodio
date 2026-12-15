package space.kodio.core.io.files.flac

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * Small synthetic FLAC streams for decoder tests, built from [tinyFlac] (one real frame made by
 * ffmpeg) or from hand-assembled CONSTANT-subframe frames. CRCs are recomputed, so edited
 * frames stay valid unless a test corrupts them on purpose.
 */
@OptIn(ExperimentalEncodingApi::class)
internal object FlacFixtures {

    /** Samples per channel in the single frame of [tinyFlac]. */
    const val TINY_BLOCK = 160

    /** Stereo 16-bit: 4 bytes per sample frame. */
    const val TINY_FRAME_BYTES = 4

    /** Offset of the STREAMINFO body: "fLaC" + metadata block header. */
    private const val STREAMINFO_BODY = 8

    /**
     * 20 ms stereo 16-bit 8 kHz tone (160 samples) with TITLE/ARTIST comments, made with ffmpeg.
     * Its one frame header is `FF F8 64 18 00 9F` + CRC-8: block size code 6 (8-bit size - 1),
     * sample rate code 4 (8 kHz), independent stereo, 16-bit, frame number 0.
     */
    fun tinyFlac(): ByteArray = Base64.decode(
        "ZkxhQwAAACIAoACgAAEyAAEyAfQC8AAAAKBFzYGTK7gpBSnFm3sw1hpxhAAALAYAAABmZm1wZWcCAAAA" +
            "CgAAAHRpdGxlPVRpbnkMAAAAYXJ0aXN0PUtvZGlv//hkGACflU4AABWuKMw3Fj7ePzY4FSpT5ZltvFRr" +
            "c2pY2n7P4W9/AgCEXSPe0844aeKJJVqu+6VbT/axJY4QINcplVcu2TT/DDTRggUYSlFdUq6RZ3fDCxpw" +
            "4oxS+23yJNdWMGlCxQo01SiK7Zdl/94LJFihAoghHbLJdsj/+MNEiBh5ZKc30zLrq+Y8YaNPFlkpVXXK" +
            "ukVfwonAAAMPRLcENMHEfoRb8ps8/LLYN2zP9+agJK3M8C/f37ARZw81BM2yqk8aekmXfT88ca0qRL/s" +
            "QNOeXbN/o4ccSVdMpyaOPKJsm15LHnGPtl24LGiS22zK92ChpKbpdnbTx5KLJln7BA4tBcy2is4eagmb" +
            "ZVSeNPSTLvp+eONaVIl/2IGnPLtm/0cOOJKumU5NHHlE2bA2"
    )

    /** Metadata of [tinyFlac] (everything before its frame). */
    fun tinyHeader(): ByteArray {
        val bytes = tinyFlac()
        return bytes.copyOf(parseFlacStreamHeader(bytes).firstFrameOffset)
    }

    /** The frame of [tinyFlac], renumbered to [number] (0..127) with CRCs fixed. */
    fun tinyFrame(number: Int = 0): ByteArray {
        val bytes = tinyFlac()
        val frame = bytes.copyOfRange(parseFlacStreamHeader(bytes).firstFrameOffset, bytes.size)
        require(number in 0..127)
        frame[4] = number.toByte()
        fixCrcs(frame, headerLength = 6)
        return frame
    }

    /** [tinyHeader] followed by [frames], with STREAMINFO total samples set and the MD5 cleared. */
    fun stream(frames: List<ByteArray>, totalSamples: Long, header: ByteArray = tinyHeader()): ByteArray {
        val out = header.copyOf(header.size + frames.sumOf { it.size })
        var p = header.size
        for (f in frames) {
            f.copyInto(out, p)
            p += f.size
        }
        setTotalSamples(out, totalSamples)
        for (i in 0 until 16) out[STREAMINFO_BODY + 18 + i] = 0
        return out
    }

    /** [count] consecutive copies of the tiny frame, numbered 0 until [count]. */
    fun multiFrameTiny(count: Int): ByteArray =
        stream(List(count) { tinyFrame(it) }, totalSamples = TINY_BLOCK.toLong() * count)

    fun setTotalSamples(bytes: ByteArray, total: Long) {
        val b = STREAMINFO_BODY
        bytes[b + 13] = ((bytes[b + 13].toInt() and 0xF0) or ((total ushr 32).toInt() and 0x0F)).toByte()
        for (i in 0 until 4) bytes[b + 14 + i] = (total ushr (24 - 8 * i)).toByte()
    }

    fun setBlockSizes(bytes: ByteArray, min: Int, max: Int) {
        val b = STREAMINFO_BODY
        bytes[b] = (min ushr 8).toByte(); bytes[b + 1] = min.toByte()
        bytes[b + 2] = (max ushr 8).toByte(); bytes[b + 3] = max.toByte()
    }

    /** Rewrites the CRC-8 after a [headerLength]-byte header and the trailing CRC-16. */
    fun fixCrcs(frame: ByteArray, headerLength: Int) {
        frame[headerLength] = crc8(frame, 0, headerLength).toByte()
        val crc = crc16(frame, 0, frame.size - 2)
        frame[frame.size - 2] = (crc ushr 8).toByte()
        frame[frame.size - 1] = crc.toByte()
    }

    /**
     * A frame of [channels] independent CONSTANT subframes holding [value] at [bits] (8, 16 or 24).
     * Uses block size code 7 (16-bit size field); [sampleRateCode] goes into the header as is.
     */
    fun constantFrame(
        number: Int,
        blockSize: Int,
        channels: Int,
        sampleRateCode: Int = 0,
        value: Int = 0,
        bits: Int = 16,
    ): ByteArray {
        require(number in 0..127 && channels in 1..8 && blockSize in 1..65536)
        val sampleSizeCode = when (bits) { 8 -> 1; 16 -> 4; 24 -> 6; else -> error("bits $bits") }
        val header = byteArrayOf(
            0xFF.toByte(), 0xF8.toByte(),
            ((7 shl 4) or sampleRateCode).toByte(),
            (((channels - 1) shl 4) or (sampleSizeCode shl 1)).toByte(), // independent channels
            number.toByte(),
            ((blockSize - 1) ushr 8).toByte(), (blockSize - 1).toByte(),
            0, // CRC-8
        )
        val valueBytes = bits / 8
        val frame = ByteArray(header.size + channels * (1 + valueBytes) + 2)
        header.copyInto(frame)
        var p = header.size
        repeat(channels) {
            frame[p++] = 0 // padding bit, type CONSTANT, no wasted bits
            for (b in valueBytes - 1 downTo 0) frame[p++] = (value ushr (8 * b)).toByte()
        }
        fixCrcs(frame, headerLength = header.size - 1)
        return frame
    }

    /** Concatenation of chunked decoder output. */
    fun FlacDecoder.Result.pcmBytes(): ByteArray {
        val out = ByteArray(sizeInBytes.toInt())
        var p = 0
        for (chunk in chunks) {
            chunk.copyInto(out, p)
            p += chunk.size
        }
        return out
    }
}
