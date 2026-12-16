/*
 * Pure-Kotlin port of lieff/minimp3 (https://github.com/lieff/minimp3).
 * Original work is dedicated to the public domain under CC0 1.0 Universal.
 */
package space.kodio.core.io.files.mp3.minimp3

/**
 * Frame decoder API mirroring minimp3's `mp3dec_decode_frame`.
 *
 * Hot path operates on [ByteArray] with integer offsets (frame scan, bit reservoir,
 * Huffman). kotlinx-io Source is used only at the file/codec boundary
 * ([space.kodio.core.io.files.mp3.Mp3StreamDecoder] reads it into a window, `readMp3Metadata`
 * into an array); wrapping every bit read in a Source would add sequential/copy overhead for
 * random-access Layer III decode.
 */
internal object MiniMp3 {
    fun init(dec: Mp3dec) {
        dec.header[0] = 0
    }

    /**
     * Decode one frame from [mp3] starting at [mp3Off] (caller advances by info.frameBytes).
     * @return number of PCM samples per channel produced (0 if sync-only / failure).
     */
    fun decodeFrame(
        dec: Mp3dec,
        mp3: ByteArray,
        mp3Off: Int,
        mp3Bytes: Int,
        pcm: ShortArray?,
        pcmOff: Int,
        info: Mp3decFrameInfo,
    ): Int {
        var i = 0
        var frameSize = 0
        val scratch = dec.scratch
        val bsFrame = dec.bsFrame

        if (mp3Bytes > HDR_SIZE && (dec.header[0].toInt() and 0xFF) == 0xff &&
            MiniMp3Header.hdrCompare(dec.header, 0, mp3, mp3Off)
        ) {
            frameSize = MiniMp3Header.hdrFrameBytes(mp3, mp3Off, dec.freeFormatBytes) +
                MiniMp3Header.hdrPadding(mp3, mp3Off)
            if (frameSize != mp3Bytes &&
                (frameSize + HDR_SIZE > mp3Bytes ||
                    !MiniMp3Header.hdrCompare(mp3, mp3Off, mp3, mp3Off + frameSize))
            ) {
                frameSize = 0
            }
        }
        if (frameSize == 0) {
            dec.clear()
            dec.freeFormatScratch[0] = dec.freeFormatBytes
            dec.frameBytesScratch[0] = 0
            i = MiniMp3Header.findFrame(
                mp3, mp3Off, mp3Bytes, dec.freeFormatScratch, dec.frameBytesScratch,
            )
            dec.freeFormatBytes = dec.freeFormatScratch[0]
            frameSize = dec.frameBytesScratch[0]
            if (frameSize == 0 || i + frameSize > mp3Bytes) {
                info.frameBytes = i
                return 0
            }
        }

        val hdrOff = mp3Off + i
        mp3.copyInto(dec.header, 0, hdrOff, hdrOff + HDR_SIZE)
        info.frameBytes = i + frameSize
        info.frameOffset = i
        val hdr = Mp3Hdr.from(mp3, hdrOff)
        info.channels = if (hdr.isMono()) 1 else 2
        info.hz = MiniMp3Header.hdrSampleRateHz(mp3, hdrOff)
        info.layer = 4 - hdr.layerBits()
        info.bitrateKbps = MiniMp3Header.hdrBitrateKbps(mp3, hdrOff)

        if (pcm == null) {
            return MiniMp3Header.hdrFrameSamples(mp3, hdrOff)
        }

        bsFrame.init(mp3, hdrOff + HDR_SIZE, frameSize - HDR_SIZE)
        if (hdr.isCrc()) {
            bsFrame.getBits(16)
        }

        if (info.layer != 3) return 0

        val mainDataBegin = MiniMp3Layer3.readSideInfo(bsFrame, scratch.grInfo, 0, mp3, hdrOff)
        if (mainDataBegin < 0 || bsFrame.pos > bsFrame.limit) {
            init(dec)
            return 0
        }
        val success = MiniMp3Layer3.restoreReservoir(dec, bsFrame, scratch, mainDataBegin)
        if (success) {
            val granules = if (hdr.testMpeg1()) 2 else 1
            var pcmI = pcmOff
            for (igr in 0 until granules) {
                scratch.grbuf.fill(0f)
                MiniMp3Layer3.decode(dec, scratch, scratch.grInfo, igr * info.channels, info.channels)
                MiniMp3Synth.synthGranule(
                    dec.qmfState,
                    scratch.grbuf,
                    18,
                    info.channels,
                    pcm,
                    pcmI,
                    scratch,
                )
                pcmI += SAMPLES_PER_GRANULE * info.channels
            }
        }
        MiniMp3Layer3.saveReservoir(dec, scratch)
        return if (success) MiniMp3Header.hdrFrameSamples(dec.header, 0) else 0
    }

    /**
     * Returns where [decodeFrame] with the same arguments would find its frame, relative to
     * [mp3Off] ([mp3Bytes] if it finds none), without changing [dec]. Callers that decode from a
     * window of a longer stream use it to check that the window holds enough data (see
     * [space.kodio.core.io.files.mp3.Mp3StreamDecoder]).
     */
    fun locateFrame(dec: Mp3dec, mp3: ByteArray, mp3Off: Int, mp3Bytes: Int): Int {
        if (mp3Bytes > HDR_SIZE && (dec.header[0].toInt() and 0xFF) == 0xff &&
            MiniMp3Header.hdrCompare(dec.header, 0, mp3, mp3Off)
        ) {
            val frameSize = MiniMp3Header.hdrFrameBytes(mp3, mp3Off, dec.freeFormatBytes) +
                MiniMp3Header.hdrPadding(mp3, mp3Off)
            // A zero size (free format not yet measured) falls through to the scan, as in decodeFrame.
            if (frameSize != 0 && (frameSize == mp3Bytes ||
                    (frameSize + HDR_SIZE <= mp3Bytes && MiniMp3Header.hdrCompare(mp3, mp3Off, mp3, mp3Off + frameSize)))
            ) {
                return 0
            }
        }
        // decodeFrame clears the decoder, free-format size included, before it scans.
        return MiniMp3Header.findFrame(mp3, mp3Off, mp3Bytes, intArrayOf(0), IntArray(1))
    }
}
