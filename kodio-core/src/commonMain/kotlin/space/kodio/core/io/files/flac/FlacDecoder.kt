package space.kodio.core.io.files.flac

/**
 * Pure-Kotlin FLAC decoder, written from RFC 9639.
 *
 * Output is interleaved signed little-endian PCM at [Result.bitsPerSample] bits:
 * 16 for sources up to 16 bits, 24 up to 24 bits, otherwise 32. Sources with an
 * uncommon depth (for example 12 or 20 bits) are shifted left into the larger
 * container, so values stay full-scale.
 *
 * **I/O strategy:** frames are parsed with bit-level random access over a [ByteArray].
 * [FlacStreamDecoder] holds the stream state and a sliding window over the input (the whole
 * array when decoding from memory); this object holds the stateless frame and output code.
 */
internal object FlacDecoder {

    /** Largest block size RFC 9639 allows (the frame header could encode 65536). */
    const val MAX_BLOCK_SIZE = 65535

    private const val MAX_LPC_ORDER = 32

    /** Deepest source decoded with 32-bit samples; see [SampleBuffers]. */
    const val MAX_INT_SAMPLE_BITS = 24

    /** Longest frame header: sync and codes (4), coded number (7), block size (2), sample rate (2), CRC-8 (1). */
    const val MAX_FRAME_HEADER_BYTES = 16

    /**
     * Largest gap in the frame numbering that is filled with silence (frames whose headers were
     * damaged), in frames. In samples the gap may be at most this many of the largest block seen
     * so far. A larger jump is taken as a renumbered stream.
     */
    const val MAX_CONCEALED_FRAMES = 64L

    /** Frame header sample rate codes 1..11 (RFC 9639 §9.1.2); index 0 is unused. */
    private val FRAME_SAMPLE_RATES = intArrayOf(
        0, 88_200, 176_400, 192_000, 8_000, 16_000, 22_050, 24_000, 32_000, 44_100, 48_000, 96_000,
    )

    /**
     * How far concealed silence may run ahead of really decoded audio, in samples per channel,
     * before decoding stops. The "more than half damaged" rule is checked again at the end; this
     * bound applies while decoding, so a small crafted file cannot make the decoder allocate
     * huge amounts of silence before that check.
     */
    const val MAX_CONCEALED_LEAD = MAX_CONCEALED_FRAMES * MAX_BLOCK_SIZE

    /**
     * Target size of one output chunk (the chunks an [space.kodio.core.AudioRecording] keeps); see
     * [ChunkedPcmWriter]. Well under half of the smallest G1 heap region (1 MB), so no chunk is a
     * JVM "humongous" object: a 1 MiB chunk took two 1 MB regions, or a 2 MB region of its own,
     * which doubled the heap a decoded recording keeps.
     */
    const val DEFAULT_CHUNK_BYTES = 256 shl 10

    /**
     * Decoded audio as interleaved PCM split into [chunks] of whole sample frames (about
     * [DEFAULT_CHUNK_BYTES] each), so no single array has to hold the whole file.
     */
    class Result(
        val chunks: List<ByteArray>,
        val sizeInBytes: Long,
        val sampleRate: Int,
        val channels: Int,
        val bitsPerSample: Int,
        val header: FlacStreamHeader,
        val damage: FlacDamage,
    )

    /** What the decoder had to repair or skip; internal, for logging and tests. */
    class FlacDamage(
        /**
         * Output sample ranges (per channel, 0-based) filled with silence: frames whose header
         * passed CRC-8 but whose body failed to decode, and gaps in the frame numbering.
         */
        val concealedRanges: List<LongRange>,
        /** Bytes scanned past while looking for the next valid frame header (false syncs included). */
        val lostSyncBytes: Long,
        /** STREAMINFO total samples when it is known and differs from the decoded count, else null. */
        val streamInfoMismatch: Long?,
    ) {
        val concealedSamples: Long get() = concealedRanges.sumOf { it.last - it.first + 1 }
    }

    /**
     * Decodes every frame of [bytes].
     *
     * Damage policy (like libFLAC's decode-through-errors): a frame whose header passes CRC-8 but
     * whose subframes or CRC-16 fail is replaced by silence of the same length, so timing is kept.
     * Bytes that are not a valid frame header are skipped. STREAMINFO's total sample count is not
     * trusted: every frame is decoded and a mismatch is only logged.
     *
     * @throws FlacFormatException if no frame decodes, or more than half of the output is concealed.
     *   Decoding also stops as soon as concealed silence exceeds the decoded audio by more than
     *   [MAX_CONCEALED_LEAD] samples, so damage cannot inflate the output without bound.
     * @throws FlacFormatChangeException if a frame's sample rate, channel count or bit depth differs
     *   from STREAMINFO (a mid-stream change, or STREAMINFO disagreeing with the frames).
     */
    fun decode(
        bytes: ByteArray,
        header: FlacStreamHeader = parseFlacStreamHeader(bytes),
        chunkBytes: Int = DEFAULT_CHUNK_BYTES,
    ): Result {
        // The streaming engine is the only decode path; over a whole array its window is the array.
        val decoder = FlacStreamDecoder.of(bytes, header, chunkBytes)
        val chunks = ArrayList<ByteArray>()
        while (true) chunks += decoder.nextChunk() ?: break
        return Result(
            chunks = chunks,
            sizeInBytes = decoder.sizeInBytes,
            sampleRate = decoder.sampleRate,
            channels = decoder.channels,
            bitsPerSample = decoder.bitsPerSample,
            header = header,
            damage = decoder.damage(),
        )
    }

    /**
     * Samples of a final frame whose header was destroyed, or 0. No later frame number can reveal
     * such a frame, so this relies on STREAMINFO's total, which is untrusted (inflated totals and
     * partial downloads are common). Padding needs all of:
     * - a known [totalSamples] exceeding [decodedSamples] by at most [largestBlockSize] (one frame);
     * - more than [MAX_FRAME_HEADER_BYTES] [unexplainedBytes] after the last decoded or concealed
     *   frame. A frame header is at most that long, so these bytes held a whole header that failed
     *   to parse, which is damage. A download cut inside the last header leaves fewer bytes and is
     *   not padded; one cut after an intact header is concealed through that header, and its body
     *   then runs to the end of the data, leaving nothing unexplained.
     */
    fun lostFinalFrame(totalSamples: Long, decodedSamples: Long, largestBlockSize: Int, unexplainedBytes: Long): Long {
        if (totalSamples <= 0 || unexplainedBytes <= MAX_FRAME_HEADER_BYTES) return 0
        val shortfall = totalSamples - decodedSamples
        return if (shortfall in 1..largestBlockSize.toLong()) shortfall else 0
    }

    fun describeFormatChange(
        frame: FrameHeader,
        info: FlacStreamInfo,
        atSample: Long,
        firstFrame: Boolean,
    ): String {
        val (what, from, to) = when {
            frame.sampleRate != info.sampleRate -> Triple("sample rate", "${info.sampleRate} Hz", "${frame.sampleRate} Hz")
            frame.channelCount != info.channels -> Triple("channel count", "${info.channels}", "${frame.channelCount}")
            else -> Triple("bit depth", "${info.bitsPerSample} bits", "${frame.bitsPerSample} bits")
        }
        return if (firstFrame) {
            "FLAC frames use $what $to but STREAMINFO says $from"
        } else {
            "FLAC $what changes mid-stream ($from -> $to at sample $atSample)"
        }
    }

    fun outputBitsFor(sourceBits: Int): Int = when {
        sourceBits <= 16 -> 16
        sourceBits <= 24 -> 24
        else -> 32
    }

    // --- Frames ------------------------------------------------------------------

    /**
     * Per-channel sample buffers, reused across frames. Sources of up to [MAX_INT_SAMPLE_BITS] bits
     * decode into [ints] (a side channel then needs at most 25 bits, and residuals are 32-bit as in
     * libFLAC); deeper ones into [longs]. Kotlin/JS emulates Long, which made 64-bit samples about
     * 60 times slower to decode there. Each set is allocated when a frame first needs it, and grows as needed.
     */
    class SampleBuffers(private val channels: Int, private val initialSize: Int) {
        var ints: Array<IntArray> = emptyArray()
            private set
        var longs: Array<LongArray> = emptyArray()
            private set
        val intCoefficients = IntArray(MAX_LPC_ORDER)
        val longCoefficients = LongArray(MAX_LPC_ORDER)

        /** Offset up to which the last [decodeFrame] read, whether it succeeded or failed. */
        var readEnd = 0

        fun ints(channelCount: Int, blockSize: Int): Array<IntArray> {
            val current = ints
            if (current.size < channelCount || current.isEmpty() || current[0].size < blockSize) {
                val size = maxOf(blockSize, if (current.isEmpty()) initialSize else current[0].size)
                ints = Array(maxOf(channelCount, channels)) { IntArray(size) }
            }
            return ints
        }

        fun longs(channelCount: Int, blockSize: Int): Array<LongArray> {
            val current = longs
            if (current.size < channelCount || current.isEmpty() || current[0].size < blockSize) {
                val size = maxOf(blockSize, if (current.isEmpty()) initialSize else current[0].size)
                longs = Array(maxOf(channelCount, channels)) { LongArray(size) }
            }
            return longs
        }
    }

    fun isFrameSync(bytes: ByteArray, pos: Int): Boolean =
        bytes[pos] == 0xFF.toByte() && (bytes[pos + 1].toInt() and 0xFE) == 0xF8

    /** A frame header whose CRC-8 matched. */
    class FrameHeader(
        val start: Int,
        /** First byte after the header (and its CRC-8). */
        val bodyOffset: Int,
        val blockSize: Int,
        /** Variable-blocksize stream: [number] is a sample number, else a frame number. */
        val variableBlockSize: Boolean,
        val number: Long,
        val channelCode: Int,
        val channelCount: Int,
        val bitsPerSample: Int,
        val sampleRate: Int,
    ) {
        /**
         * Size of this frame with every subframe VERBATIM, the most a real frame needs (encoders
         * fall back to VERBATIM when compression does not pay): the header, then per channel a
         * subframe header, a wasted-bits count and [blockSize] samples of up to [bitsPerSample] + 1
         * bits (a side channel), then CRC-16.
         */
        val verbatimBytes: Int
            get() {
                val bitsPerChannel = 8 + bitsPerSample + (bitsPerSample + 1).toLong() * blockSize
                return (bodyOffset - start) + ((channelCount * bitsPerChannel + 7) / 8).toInt() + 2
            }
    }

    /**
     * Parses the frame header at [start] in `bytes[start until end]`, or returns null if it is not a
     * valid header: truncated, CRC-8 mismatch, or reserved/invalid codes. A null result is the normal outcome for a false
     * sync inside frame data, so it must stay cheap (no exception).
     */
    fun parseFrameHeader(bytes: ByteArray, start: Int, end: Int, info: FlacStreamInfo): FrameHeader? {
        // Fixed part: sync (2 bytes) + 2 bytes of codes, then the coded number, optional
        // block size / sample rate bytes, and CRC-8. Read raw fields first and check the CRC
        // before trusting any of them.
        var p = start + 4
        if (p >= end) return null
        val b2 = bytes[start + 2].toInt() and 0xFF
        val b3 = bytes[start + 3].toInt() and 0xFF
        val blockSizeCode = b2 ushr 4
        val sampleRateCode = b2 and 0x0F
        val channelCode = b3 ushr 4
        val sampleSizeCode = (b3 ushr 1) and 0x07

        // Coded frame/sample number: UTF-8-like, 1..7 bytes.
        val first = bytes[p].toInt() and 0xFF
        val extraBytes = when {
            first and 0x80 == 0 -> 0
            first and 0xE0 == 0xC0 -> 1
            first and 0xF0 == 0xE0 -> 2
            first and 0xF8 == 0xF0 -> 3
            first and 0xFC == 0xF8 -> 4
            first and 0xFE == 0xFC -> 5
            first == 0xFE -> 6
            else -> return null
        }
        // Value bits of the first byte; the mask may keep the length prefix's terminating 0 bit.
        var number = (first and (0x7F ushr extraBytes)).toLong()
        p++
        if (p + extraBytes > end) return null
        repeat(extraBytes) {
            val b = bytes[p].toInt() and 0xFF
            if (b and 0xC0 != 0x80) return null
            number = (number shl 6) or (b and 0x3F).toLong()
            p++
        }

        val blockSizeBytes = when (blockSizeCode) { 6 -> 1; 7 -> 2; else -> 0 }
        val sampleRateBytes = when (sampleRateCode) { 12 -> 1; 13, 14 -> 2; else -> 0 }
        val crcPos = p + blockSizeBytes + sampleRateBytes
        if (crcPos >= end) return null
        if (crc8(bytes, start, crcPos) != (bytes[crcPos].toInt() and 0xFF)) return null

        // CRC-8 matched: now map and validate the codes.
        if (b3 and 0x01 != 0) return null // reserved bit
        val blockSize = when (blockSizeCode) {
            0 -> return null
            1 -> 192
            in 2..5 -> 576 shl (blockSizeCode - 2)
            6 -> (bytes[p].toInt() and 0xFF) + 1
            7 -> (((bytes[p].toInt() and 0xFF) shl 8) or (bytes[p + 1].toInt() and 0xFF)) + 1
            else -> 256 shl (blockSizeCode - 8)
        }
        // A 16-bit field can say 65536, but RFC 9639 caps block size at 65535 (IETF faulty/08).
        if (blockSize > MAX_BLOCK_SIZE) return null
        val sampleRate = when (sampleRateCode) {
            0 -> info.sampleRate
            in 1..11 -> FRAME_SAMPLE_RATES[sampleRateCode]
            12 -> (bytes[p + blockSizeBytes].toInt() and 0xFF) * 1000
            13, 14 -> {
                val value = ((bytes[p + blockSizeBytes].toInt() and 0xFF) shl 8) or
                    (bytes[p + blockSizeBytes + 1].toInt() and 0xFF)
                if (sampleRateCode == 13) value else value * 10
            }
            else -> return null
        }
        val bitsPerSample = when (sampleSizeCode) {
            0 -> info.bitsPerSample
            1 -> 8
            2 -> 12
            4 -> 16
            5 -> 20
            6 -> 24
            7 -> 32
            else -> return null
        }
        val channelCount = when {
            channelCode < 8 -> channelCode + 1
            channelCode <= 10 -> 2
            else -> return null
        }
        val variableBlockSize = (bytes[start + 1].toInt() and 0x01) != 0
        return FrameHeader(
            start, crcPos + 1, blockSize, variableBlockSize, number, channelCode, channelCount, bitsPerSample, sampleRate,
        )
    }

    /**
     * Decodes the frame body into [buffers] and returns the offset just past the frame. Reads stop
     * at [end] with [FlacEndOfDataException].
     */
    fun decodeFrame(bytes: ByteArray, end: Int, header: FrameHeader, buffers: SampleBuffers): Int {
        val bitsPerSample = header.bitsPerSample
        val channelCode = header.channelCode
        val blockSize = header.blockSize
        // Chosen by the frame's own depth: a frame that disagrees with STREAMINFO is never output
        // (it fails as a format change), but must decode, or fail, exactly as before.
        val wide = bitsPerSample > MAX_INT_SAMPLE_BITS
        val ints = if (wide) null else buffers.ints(header.channelCount, blockSize)
        val longs = if (wide) buffers.longs(header.channelCount, blockSize) else null

        val reader = FlacBitReader(bytes, header.bodyOffset, end)
        try {
            for (ch in 0 until header.channelCount) {
                val sideChannel = (channelCode == 8 && ch == 1) ||
                    (channelCode == 9 && ch == 0) ||
                    (channelCode == 10 && ch == 1)
                val depth = bitsPerSample + if (sideChannel) 1 else 0
                if (ints != null) {
                    decodeSubframe(reader, ints[ch], blockSize, depth, buffers.intCoefficients)
                } else {
                    decodeSubframe(reader, longs!![ch], blockSize, depth, buffers.longCoefficients)
                }
            }
            reader.alignToByte()

            val crcEnd = reader.bytePos
            val frameCrc = reader.readInt(16)
            if (crc16(bytes, header.start, crcEnd) != frameCrc) {
                throw FlacFormatException("Frame CRC-16 mismatch")
            }
        } finally {
            buffers.readEnd = minOf(reader.bytePos, end)
        }

        if (ints != null) {
            undoChannelDecorrelation(channelCode, ints, blockSize)
        } else {
            undoChannelDecorrelation(channelCode, longs!!, blockSize)
        }
        return reader.bytePos
    }

    // --- 32-bit path (sources of up to 24 bits) -------------------------------------
    //
    // Exact for every valid stream: decorrelation, fixed prediction and residuals stay within
    // 32 bits, and LPC sums that might not are computed wider (see restoreLpc).

    private fun undoChannelDecorrelation(channelCode: Int, ch: Array<IntArray>, n: Int) {
        when (channelCode) {
            8 -> { // left / side
                val left = ch[0]; val side = ch[1]
                for (i in 0 until n) side[i] = left[i] - side[i]
            }
            9 -> { // side / right
                val side = ch[0]; val right = ch[1]
                for (i in 0 until n) side[i] = side[i] + right[i]
            }
            10 -> { // mid / side
                val mid = ch[0]; val side = ch[1]
                for (i in 0 until n) {
                    val s = side[i]
                    val m = (mid[i] shl 1) or (s and 1)
                    mid[i] = (m + s) shr 1
                    side[i] = (m - s) shr 1
                }
            }
        }
    }

    private fun decodeSubframe(reader: FlacBitReader, out: IntArray, blockSize: Int, depth: Int, coefs: IntArray) {
        if (reader.readInt(1) != 0) throw FlacFormatException("Subframe padding bit set")
        val type = reader.readInt(6)
        var wasted = 0
        if (reader.readInt(1) == 1) {
            wasted = reader.readUnary() + 1
        }
        val bits = depth - wasted
        if (bits <= 0) throw FlacFormatException("Wasted bits ($wasted) exceed sample depth ($depth)")

        when {
            type == 0 -> {
                val value = reader.readSignedInt(bits)
                out.fill(value, 0, blockSize)
            }
            type == 1 -> for (i in 0 until blockSize) out[i] = reader.readSignedInt(bits)
            type in 8..12 -> decodeFixed(reader, out, blockSize, bits, order = type - 8)
            type >= 32 -> decodeLpc(reader, out, blockSize, bits, order = type - 31, coefs)
            else -> throw FlacFormatException("Reserved subframe type $type")
        }

        if (wasted > 0) {
            for (i in 0 until blockSize) out[i] = out[i] shl wasted
        }
    }

    private fun decodeFixed(reader: FlacBitReader, out: IntArray, blockSize: Int, bits: Int, order: Int) {
        if (order > blockSize) throw FlacFormatException("Predictor order $order exceeds block size $blockSize")
        for (i in 0 until order) out[i] = reader.readSignedInt(bits)
        decodeResidual(reader, out, blockSize, order)
        when (order) {
            0 -> Unit
            1 -> for (i in 1 until blockSize) out[i] += out[i - 1]
            2 -> for (i in 2 until blockSize) out[i] += 2 * out[i - 1] - out[i - 2]
            3 -> for (i in 3 until blockSize) out[i] += 3 * out[i - 1] - 3 * out[i - 2] + out[i - 3]
            4 -> for (i in 4 until blockSize) {
                out[i] += 4 * out[i - 1] - 6 * out[i - 2] + 4 * out[i - 3] - out[i - 4]
            }
        }
    }

    /** [coefs] is scratch space for up to 32 coefficients, reused across subframes. */
    private fun decodeLpc(reader: FlacBitReader, out: IntArray, blockSize: Int, bits: Int, order: Int, coefs: IntArray) {
        if (order > blockSize) throw FlacFormatException("Predictor order $order exceeds block size $blockSize")
        for (i in 0 until order) out[i] = reader.readSignedInt(bits)
        val precision = reader.readInt(4) + 1
        if (precision == 16) throw FlacFormatException("Invalid LPC coefficient precision")
        val shift = reader.readSignedInt(5)
        if (shift < 0) throw FlacFormatException("Negative LPC shift is not supported")
        for (j in 0 until order) coefs[j] = reader.readSignedInt(precision)

        decodeResidual(reader, out, blockSize, order)
        restoreLpc(out, coefs, order, shift, blockSize, bits, precision)
    }

    /** Decodes the residual into `out[order until blockSize]`. */
    private fun decodeResidual(reader: FlacBitReader, out: IntArray, blockSize: Int, order: Int) {
        val method = reader.readInt(2)
        val paramBits = when (method) {
            0 -> 4
            1 -> 5
            else -> throw FlacFormatException("Reserved residual coding method $method")
        }
        val escape = (1 shl paramBits) - 1
        val partitionOrder = reader.readInt(4)
        val partitions = 1 shl partitionOrder
        val partitionSize = blockSize shr partitionOrder
        if (partitionSize shl partitionOrder != blockSize || partitionSize < order) {
            throw FlacFormatException("Invalid residual partition order $partitionOrder for block size $blockSize")
        }

        var index = order
        for (p in 0 until partitions) {
            val count = if (p == 0) partitionSize - order else partitionSize
            val param = reader.readInt(paramBits)
            if (param == escape) {
                val rawBits = reader.readInt(5)
                for (i in 0 until count) out[index++] = reader.readSignedInt(rawBits)
            } else {
                reader.readRiceBlock(out, index, count, param)
                index += count
            }
        }
    }

    // --- 64-bit path (sources of 25 to 32 bits) ------------------------------------

    private fun undoChannelDecorrelation(channelCode: Int, ch: Array<LongArray>, n: Int) {
        when (channelCode) {
            8 -> { // left / side
                val left = ch[0]; val side = ch[1]
                for (i in 0 until n) side[i] = left[i] - side[i]
            }
            9 -> { // side / right
                val side = ch[0]; val right = ch[1]
                for (i in 0 until n) side[i] = side[i] + right[i]
            }
            10 -> { // mid / side
                val mid = ch[0]; val side = ch[1]
                for (i in 0 until n) {
                    val s = side[i]
                    val m = (mid[i] shl 1) or (s and 1L)
                    mid[i] = (m + s) shr 1
                    side[i] = (m - s) shr 1
                }
            }
        }
    }

    private fun decodeSubframe(reader: FlacBitReader, out: LongArray, blockSize: Int, depth: Int, coefs: LongArray) {
        if (reader.readInt(1) != 0) throw FlacFormatException("Subframe padding bit set")
        val type = reader.readInt(6)
        var wasted = 0
        if (reader.readInt(1) == 1) {
            wasted = reader.readUnary() + 1
        }
        val bits = depth - wasted
        if (bits <= 0) throw FlacFormatException("Wasted bits ($wasted) exceed sample depth ($depth)")

        when {
            type == 0 -> {
                val value = reader.readSigned(bits)
                out.fill(value, 0, blockSize)
            }
            type == 1 -> for (i in 0 until blockSize) out[i] = reader.readSigned(bits)
            type in 8..12 -> decodeFixed(reader, out, blockSize, bits, order = type - 8)
            type >= 32 -> decodeLpc(reader, out, blockSize, bits, order = type - 31, coefs)
            else -> throw FlacFormatException("Reserved subframe type $type")
        }

        if (wasted > 0) {
            for (i in 0 until blockSize) out[i] = out[i] shl wasted
        }
    }

    private fun decodeFixed(reader: FlacBitReader, out: LongArray, blockSize: Int, bits: Int, order: Int) {
        if (order > blockSize) throw FlacFormatException("Predictor order $order exceeds block size $blockSize")
        for (i in 0 until order) out[i] = reader.readSigned(bits)
        decodeResidual(reader, out, blockSize, order)
        when (order) {
            0 -> Unit
            1 -> for (i in 1 until blockSize) out[i] += out[i - 1]
            2 -> for (i in 2 until blockSize) out[i] += 2 * out[i - 1] - out[i - 2]
            3 -> for (i in 3 until blockSize) out[i] += 3 * out[i - 1] - 3 * out[i - 2] + out[i - 3]
            4 -> for (i in 4 until blockSize) {
                out[i] += 4 * out[i - 1] - 6 * out[i - 2] + 4 * out[i - 3] - out[i - 4]
            }
        }
    }

    /** [coefs] is scratch space for up to 32 coefficients, reused across subframes. */
    private fun decodeLpc(reader: FlacBitReader, out: LongArray, blockSize: Int, bits: Int, order: Int, coefs: LongArray) {
        if (order > blockSize) throw FlacFormatException("Predictor order $order exceeds block size $blockSize")
        for (i in 0 until order) out[i] = reader.readSigned(bits)
        val precision = reader.readInt(4) + 1
        if (precision == 16) throw FlacFormatException("Invalid LPC coefficient precision")
        val shift = reader.readSignedInt(5)
        if (shift < 0) throw FlacFormatException("Negative LPC shift is not supported")
        for (j in 0 until order) coefs[j] = reader.readSigned(precision)

        decodeResidual(reader, out, blockSize, order)
        for (i in order until blockSize) {
            var sum = 0L
            for (j in 0 until order) sum += coefs[j] * out[i - 1 - j]
            out[i] += sum shr shift
        }
    }

    /** Decodes the residual into `out[order until blockSize]`. */
    private fun decodeResidual(reader: FlacBitReader, out: LongArray, blockSize: Int, order: Int) {
        val method = reader.readInt(2)
        val paramBits = when (method) {
            0 -> 4
            1 -> 5
            else -> throw FlacFormatException("Reserved residual coding method $method")
        }
        val escape = (1 shl paramBits) - 1
        val partitionOrder = reader.readInt(4)
        val partitions = 1 shl partitionOrder
        val partitionSize = blockSize shr partitionOrder
        if (partitionSize shl partitionOrder != blockSize || partitionSize < order) {
            throw FlacFormatException("Invalid residual partition order $partitionOrder for block size $blockSize")
        }

        var index = order
        for (p in 0 until partitions) {
            val count = if (p == 0) partitionSize - order else partitionSize
            val param = reader.readInt(paramBits)
            if (param == escape) {
                val rawBits = reader.readInt(5)
                for (i in 0 until count) out[index++] = reader.readSigned(rawBits)
            } else {
                for (i in 0 until count) out[index++] = reader.readRice(param)
            }
        }
    }

    // --- Output ------------------------------------------------------------------

    /**
     * Collects interleaved little-endian PCM into chunks of whole sample frames.
     *
     * Each chunk holds `chunkBytes` rounded down to a multiple of [frameBytes]; a FLAC block that
     * does not fit continues in the next chunk. Only the last chunk is trimmed. A chunk is ready
     * for [poll] as soon as it is full, so a streaming reader can hand it on before the next frame. [expectedBytes]
     * (from STREAMINFO, untrusted) only caps the size of a chunk near the expected end, so an
     * exact STREAMINFO avoids that trim and a wrong one costs at most an extra chunk.
     */
    internal class ChunkedPcmWriter(
        private val frameBytes: Int,
        chunkBytes: Int,
        private val expectedBytes: Long = 0L,
    ) {
        private val chunkCapacity = maxOf(chunkBytes / frameBytes, 1) * frameBytes
        private val ready = ArrayDeque<ByteArray>()
        private var current = EMPTY
        private var used = 0

        var sizeInBytes = 0L
            private set

        /** Returns how many whole sample frames fit in the current chunk, starting a new one if it is full. */
        private fun framesAvailable(): Int {
            if (used == current.size) {
                seal()
                val remainingExpected = expectedBytes - sizeInBytes
                val capacity = if (remainingExpected in frameBytes until chunkCapacity) {
                    (remainingExpected / frameBytes * frameBytes).toInt()
                } else {
                    chunkCapacity
                }
                current = ByteArray(capacity)
                used = 0
            }
            return (current.size - used) / frameBytes
        }

        private fun seal() {
            if (used == 0) return
            ready += if (used == current.size) current else current.copyOf(used)
        }

        /** Hands a full chunk on at once; the next write then starts a new one. */
        private fun sealIfFull() {
            if (used != 0 && used == current.size) {
                seal()
                current = EMPTY
                used = 0
            }
        }

        /** Removes and returns the oldest completed chunk, or null if none is complete yet. */
        fun poll(): ByteArray? = ready.removeFirstOrNull()

        fun writeInterleaved(channels: Array<IntArray>, blockSize: Int, channelCount: Int, bytesPerSample: Int, shift: Int) {
            var i = 0
            while (i < blockSize) {
                val n = minOf(blockSize - i, framesAvailable())
                val data = current
                var p = used
                val end = i + n
                while (i < end) {
                    for (ch in 0 until channelCount) {
                        val v = channels[ch][i] shl shift
                        data[p] = v.toByte()
                        data[p + 1] = (v shr 8).toByte()
                        if (bytesPerSample > 2) data[p + 2] = (v shr 16).toByte()
                        if (bytesPerSample > 3) data[p + 3] = (v shr 24).toByte()
                        p += bytesPerSample
                    }
                    i++
                }
                sizeInBytes += p - used
                used = p
            }
            sealIfFull()
        }

        fun writeInterleaved(channels: Array<LongArray>, blockSize: Int, channelCount: Int, bytesPerSample: Int, shift: Int) {
            var i = 0
            while (i < blockSize) {
                val n = minOf(blockSize - i, framesAvailable())
                val data = current
                var p = used
                val end = i + n
                while (i < end) {
                    for (ch in 0 until channelCount) {
                        val v = channels[ch][i] shl shift
                        data[p] = v.toByte()
                        data[p + 1] = (v shr 8).toByte()
                        if (bytesPerSample > 2) data[p + 2] = (v shr 16).toByte()
                        if (bytesPerSample > 3) data[p + 3] = (v shr 24).toByte()
                        p += bytesPerSample
                    }
                    i++
                }
                sizeInBytes += p - used
                used = p
            }
            sealIfFull()
        }

        fun writeSilence(samples: Long) {
            var remaining = samples
            while (remaining > 0) {
                val n = minOf(remaining, framesAvailable().toLong()).toInt()
                // Chunks are fresh arrays and nothing is written past [used]: already silence.
                used += n * frameBytes
                sizeInBytes += n.toLong() * frameBytes
                remaining -= n
            }
            sealIfFull()
        }

        /** Completes the last, possibly partial, chunk; [poll] then returns it. */
        fun finish() {
            seal()
            current = EMPTY
            used = 0
        }

        private companion object {
            val EMPTY = ByteArray(0)
        }
    }
}

// --- CRCs ----------------------------------------------------------------------

private val CRC8_TABLE = IntArray(256) { i ->
    var crc = i
    repeat(8) { crc = if (crc and 0x80 != 0) ((crc shl 1) xor 0x07) and 0xFF else (crc shl 1) and 0xFF }
    crc
}

/**
 * Slice-by-4 tables for CRC-16 (poly 0x8005, MSB first), stored back to back: entry
 * `k * 256 + b` is the CRC of byte `b` followed by `k` zero bytes. Slice 0 is the classic table.
 */
private val CRC16_TABLES: IntArray = IntArray(4 * 256).also { t ->
    for (i in 0 until 256) {
        var crc = i shl 8
        repeat(8) { crc = if (crc and 0x8000 != 0) ((crc shl 1) xor 0x8005) and 0xFFFF else (crc shl 1) and 0xFFFF }
        t[i] = crc
    }
    for (k in 1 until 4) {
        for (i in 0 until 256) {
            val prev = t[(k - 1) * 256 + i]
            t[k * 256 + i] = ((prev shl 8) and 0xFFFF) xor t[prev ushr 8]
        }
    }
}

/** CRC-8 (poly 0x07) over `bytes[from until to]`. */
internal fun crc8(bytes: ByteArray, from: Int, to: Int): Int {
    val table = CRC8_TABLE
    var crc = 0
    for (i in from until to) crc = table[crc xor (bytes[i].toInt() and 0xFF)]
    return crc
}

/** CRC-16 (poly 0x8005) over `bytes[from until to]`, four bytes per step. */
internal fun crc16(bytes: ByteArray, from: Int, to: Int): Int {
    val t = CRC16_TABLES
    var crc = 0
    var i = from
    // The 16-bit register only overlaps the first two of each four bytes.
    while (i + 4 <= to) {
        val x0 = ((crc ushr 8) xor bytes[i].toInt()) and 0xFF
        val x1 = (crc xor bytes[i + 1].toInt()) and 0xFF
        crc = t[3 * 256 + x0] xor t[2 * 256 + x1] xor
            t[256 + (bytes[i + 2].toInt() and 0xFF)] xor t[bytes[i + 3].toInt() and 0xFF]
        i += 4
    }
    while (i < to) {
        crc = ((crc shl 8) and 0xFFFF) xor t[(crc ushr 8) xor (bytes[i].toInt() and 0xFF)]
        i++
    }
    return crc
}
