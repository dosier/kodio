package space.kodio.core.io.files.flac

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import space.kodio.core.Channels
import space.kodio.core.IntBitDepth
import space.kodio.core.SampleEncoding
import space.kodio.core.io.files.AudioFileFormat
import space.kodio.core.io.files.AudioFileReadError
import space.kodio.core.io.files.AudioFileReader
import space.kodio.core.io.files.flac.FlacFixtures.pcmBytes
import space.kodio.core.io.files.metadata.AudioEncodingInfo

/** Cross-platform FLAC smoke tests. Bit-exact conformance runs on JVM (FlacConformanceTest). */
class FlacCodecTest {

    private fun tinyFlac(): ByteArray = FlacFixtures.tinyFlac()

    @Test
    fun detectsFlacByMagicAndExtension() {
        assertEquals(AudioFileFormat.Flac, AudioFileFormat.detect(tinyFlac()))
        assertEquals(AudioFileFormat.Flac, AudioFileFormat.fromExtension("flac"))
        assertEquals(AudioFileFormat.Flac, AudioFileFormat.fromExtension(".FLAC"))
    }

    @Test
    fun decodesToReferencePcm() {
        val recording = AudioFileReader.read(tinyFlac())
        assertEquals(8000, recording.format.sampleRate)
        assertEquals(Channels.Stereo, recording.format.channels)
        assertEquals(IntBitDepth.Sixteen, (recording.format.encoding as SampleEncoding.PcmInt).bitDepth)

        val pcm = recording.toByteArray()
        assertEquals(640, pcm.size)
        val samples = IntArray(pcm.size / 2) { i ->
            ((pcm[2 * i + 1].toInt() shl 8) or (pcm[2 * i].toInt() and 0xFF)).toShort().toInt()
        }
        assertEquals(listOf(0, 0, 5550, 6266, 10444, 9656, 14102, 8614), samples.take(8))
        assertEquals(67_813L, samples.sumOf { it.toLong() })
        assertEquals(2_661_425L, samples.sumOf { kotlin.math.abs(it).toLong() })
    }

    @Test
    fun readsMetadataAndTags() {
        val meta = AudioFileReader.readMetadata(tinyFlac())
        assertEquals(AudioFileFormat.Flac, meta.container)
        assertEquals(8000, meta.sampleRate)
        assertEquals(20L, meta.duration?.inWholeMilliseconds)
        val encoding = meta.encoding as AudioEncodingInfo.Compressed.Flac
        assertEquals(16, encoding.bitsPerSample)
        assertEquals(160L, encoding.totalSamples)
        assertEquals("45cd81932bb8290529c59b7b30d61a71", encoding.md5)
        assertEquals("Tiny", meta.tags.title)
        assertEquals("Kodio", meta.tags.artist)
        assertEquals("Tiny", meta.tags.raw["TITLE"])
    }

    @Test
    fun id3TaggedFlacIsReadAsFlacByItsName() {
        // ID3v2.3 header with a 10-byte (syncsafe) body of padding, then the FLAC file.
        val tag = byteArrayOf(0x49, 0x44, 0x33, 3, 0, 0, 0, 0, 0, 10) + ByteArray(10)
        val bytes = tag + tinyFlac()
        assertEquals(640L, AudioFileReader.read(bytes, "a.flac").sizeInBytes)
        assertEquals(AudioFileFormat.Flac, AudioFileReader.readMetadata(bytes, "a.FLAC").container)
        // Without the name, the ID3 prefix still says MP3.
        assertFailsWith<AudioFileReadError> { AudioFileReader.read(bytes) }
    }

    @Test
    fun bitrateBeyondIntRangeIsDropped() {
        // STREAMINFO under-reports the length (1 sample for 40 KB of audio): 2.6 Gbit/s does not fit an Int.
        val bytes = tinyFlac() + ByteArray(40_000)
        FlacFixtures.setTotalSamples(bytes, 1)
        val encoding = AudioFileReader.readMetadata(bytes).encoding as AudioEncodingInfo.Compressed.Flac
        assertEquals(null, encoding.bitrate)
    }

    @Test
    fun corruptFrameCrcIsRejected() {
        val bytes = tinyFlac()
        bytes[bytes.size - 20] = (bytes[bytes.size - 20].toInt() xor 0x55).toByte()
        val error = assertFailsWith<AudioFileReadError.InvalidFile> { AudioFileReader.read(bytes) }
        assertTrue(error.message!!.contains("FLAC"))
    }

    @Test
    fun truncatedHeaderIsRejected() {
        assertFailsWith<AudioFileReadError.InvalidFile> {
            AudioFileReader.read(tinyFlac().copyOf(20), fileName = "x.flac")
        }
    }

    @Test
    fun mpegLikeBytesInStreamInfoDoNotMakeDetectionAmbiguous() {
        // The STREAMINFO MD5 (bytes 26..41) is random; here it contains a valid MPEG-1 Layer III header.
        val bytes = tinyFlac()
        bytes[30] = 0xFF.toByte(); bytes[31] = 0xFB.toByte(); bytes[32] = 0x90.toByte(); bytes[33] = 0x64
        assertEquals(AudioFileFormat.Flac, AudioFileFormat.detect(bytes))
        assertEquals(640L, AudioFileReader.read(bytes).sizeInBytes)
    }

    @Test
    fun inflatedTotalSamplesDoesNotDriveAllocation() {
        // Claim 400M samples (1.6 GB of PCM) in a 396-byte file; decode must size by real frames.
        val bytes = tinyFlac()
        val total = 400_000_000L
        val body = 8 // STREAMINFO body offset: "fLaC" + block header
        bytes[body + 13] = ((bytes[body + 13].toInt() and 0xF0) or ((total ushr 32).toInt() and 0x0F)).toByte()
        for (i in 0 until 4) bytes[body + 14 + i] = (total ushr (24 - 8 * i)).toByte()
        val result = FlacDecoder.decode(bytes)
        assertEquals(total, result.header.streamInfo.totalSamples)
        assertEquals(640, result.pcmBytes().size)
    }

    @Test
    fun blocksLargerThanStreamInfoMaximumDecode() {
        // IETF faulty/01: STREAMINFO under-reports the block size. STREAMINFO is outside every
        // frame CRC, so the frame stays valid and must decode exactly as before.
        val patched = tinyFlac()
        FlacFixtures.setBlockSizes(patched, min = 16, max = 16)
        assertContentEquals(FlacDecoder.decode(tinyFlac()).pcmBytes(), FlacDecoder.decode(patched).pcmBytes())
    }

    @Test
    fun falseSyncBetweenFramesIsSkippedWithoutCountingCorruption() {
        val clean = FlacDecoder.decode(FlacFixtures.multiFrameTiny(2))
        // A frame-sync pattern and a tiny-like header with a wrong CRC-8, then junk.
        val junk = byteArrayOf(0xFF.toByte(), 0xF8.toByte(), 0x64, 0x18, 0x01, 0x9F.toByte(), 0x00, 0x12, 0x34, 0x56)
        val stream = FlacFixtures.stream(
            listOf(FlacFixtures.tinyFrame(0), junk, FlacFixtures.tinyFrame(1)),
            totalSamples = 2L * FlacFixtures.TINY_BLOCK,
        )
        val result = FlacDecoder.decode(stream)
        assertContentEquals(clean.pcmBytes(), result.pcmBytes())
        assertTrue(result.damage.concealedRanges.isEmpty())
        assertEquals(junk.size.toLong(), result.damage.lostSyncBytes)
    }

    @Test
    fun blockSize65536IsRejected() {
        // The 16-bit block size field can say 65536; RFC 9639 caps it at 65535 (IETF faulty/08).
        val tooLarge = FlacFixtures.stream(
            listOf(FlacFixtures.constantFrame(0, blockSize = 65536, channels = 2)),
            totalSamples = 65536,
        )
        assertFailsWith<AudioFileReadError.InvalidFile> { AudioFileReader.read(tooLarge) }

        val largest = FlacFixtures.stream(
            listOf(FlacFixtures.constantFrame(0, blockSize = 65535, channels = 2, value = 7)),
            totalSamples = 65535,
        )
        val pcm = FlacDecoder.decode(largest).pcmBytes()
        assertEquals(65535 * 4, pcm.size)
        assertEquals(7, pcm[pcm.size - 2].toInt())
    }

    @Test
    fun corruptedSubframeIsConcealedWithSilence() {
        val clean = FlacDecoder.decode(FlacFixtures.multiFrameTiny(3)).pcmBytes()
        val frames = List(3) { FlacFixtures.tinyFrame(it) }
        frames[1][100] = (frames[1][100].toInt() xor 0x55).toByte() // subframe data: CRC-8 still passes
        val result = FlacDecoder.decode(FlacFixtures.stream(frames, totalSamples = 3L * FlacFixtures.TINY_BLOCK))
        val pcm = result.pcmBytes()

        val block = FlacFixtures.TINY_BLOCK
        val frameRange = block * FlacFixtures.TINY_FRAME_BYTES until 2 * block * FlacFixtures.TINY_FRAME_BYTES
        assertEquals(clean.size, pcm.size)
        for (i in pcm.indices) {
            if (i in frameRange) assertEquals(0, pcm[i].toInt(), "byte $i") else assertEquals(clean[i], pcm[i], "byte $i")
        }
        assertEquals(listOf(block.toLong() until 2L * block), result.damage.concealedRanges)
    }

    @Test
    fun frameWithDamagedHeaderLeavesSilenceInItsPlace() {
        // Frame 1's CRC-8 fails, so its header and body are skipped; frame 2's number shows the gap.
        val clean = FlacDecoder.decode(FlacFixtures.multiFrameTiny(3)).pcmBytes()
        val frames = List(3) { FlacFixtures.tinyFrame(it) }
        frames[1][6] = (frames[1][6].toInt() xor 0x01).toByte()
        val result = FlacDecoder.decode(FlacFixtures.stream(frames, totalSamples = 3L * FlacFixtures.TINY_BLOCK))
        val pcm = result.pcmBytes()

        val bytesPerBlock = FlacFixtures.TINY_BLOCK * FlacFixtures.TINY_FRAME_BYTES
        assertEquals(clean.size, pcm.size)
        assertTrue(pcm.copyOfRange(bytesPerBlock, 2 * bytesPerBlock).all { it == 0.toByte() })
        assertContentEquals(clean.copyOfRange(2 * bytesPerBlock, clean.size), pcm.copyOfRange(2 * bytesPerBlock, pcm.size))
        assertEquals(frames[1].size.toLong(), result.damage.lostSyncBytes)
    }

    @Test
    fun gapAfterConcealedFirstFrameIsFilled() {
        // Frame 0 is concealed (header fine, body broken) and frame 1's header is destroyed. The
        // block size for the gap must come from frame 0's header, the only one seen so far.
        val clean = FlacDecoder.decode(FlacFixtures.multiFrameTiny(5)).pcmBytes()
        val frames = List(5) { FlacFixtures.tinyFrame(it) }
        frames[0][100] = (frames[0][100].toInt() xor 0x55).toByte()
        frames[1][6] = (frames[1][6].toInt() xor 0x01).toByte()
        val result = FlacDecoder.decode(FlacFixtures.stream(frames, totalSamples = 5L * FlacFixtures.TINY_BLOCK))
        val pcm = result.pcmBytes()

        val block = FlacFixtures.TINY_BLOCK.toLong()
        val bytesPerBlock = FlacFixtures.TINY_BLOCK * FlacFixtures.TINY_FRAME_BYTES
        assertEquals(clean.size, pcm.size)
        assertTrue(pcm.copyOfRange(0, 2 * bytesPerBlock).all { it == 0.toByte() })
        assertContentEquals(clean.copyOfRange(2 * bytesPerBlock, clean.size), pcm.copyOfRange(2 * bytesPerBlock, pcm.size))
        assertEquals(listOf(0L until block, block until 2 * block), result.damage.concealedRanges)
    }

    @Test
    fun falseSyncWithValidCrc8ButWrongFrameNumberAddsNoSilence() {
        // A copy of a real header (CRC-8 valid, frame number 5) followed by junk between frames 0 and 1.
        val clean = FlacDecoder.decode(FlacFixtures.multiFrameTiny(2)).pcmBytes()
        val fake = FlacFixtures.tinyFrame(5).copyOf(20)
        val stream = FlacFixtures.stream(
            listOf(FlacFixtures.tinyFrame(0), fake, FlacFixtures.tinyFrame(1)),
            totalSamples = 2L * FlacFixtures.TINY_BLOCK,
        )
        val result = FlacDecoder.decode(stream)
        assertContentEquals(clean, result.pcmBytes())
        assertTrue(result.damage.concealedRanges.isEmpty())
    }

    @Test
    fun underReportedTotalSamplesDoesNotTruncate() {
        // IETF faulty/05: STREAMINFO says fewer samples than the frames hold.
        val bytes = tinyFlac()
        FlacFixtures.setTotalSamples(bytes, 100)
        val result = FlacDecoder.decode(bytes)
        assertEquals(640, result.pcmBytes().size)
        assertEquals(100L, result.damage.streamInfoMismatch)
    }

    @Test
    fun mostlyDamagedStreamIsRejected() {
        val frames = List(3) { FlacFixtures.tinyFrame(it) }
        for (i in 0..1) frames[i][100] = (frames[i][100].toInt() xor 0x55).toByte()
        val error = assertFailsWith<AudioFileReadError.InvalidFile> {
            AudioFileReader.read(FlacFixtures.stream(frames, totalSamples = 3L * FlacFixtures.TINY_BLOCK))
        }
        assertTrue(error.message!!.contains("damaged"), error.message)
    }

    @Test
    fun brokenHeadersCannotInflateConcealment() {
        // One real 65535-sample frame, then 2000 in-sequence headers (CRC-8 valid, 65535 samples
        // each) whose body fails at once. Concealing all of them would need 524 MB; decoding must
        // stop once the silence runs MAX_CONCEALED_LEAD samples ahead of the real audio.
        val block = 65535
        val parts = ArrayList<ByteArray>()
        parts += FlacFixtures.constantFrame(0, blockSize = block, channels = 2, value = 1)
        for (n in 1 until 2000) {
            val frame = FlacFixtures.constantFrame(n, blockSize = block, channels = 2)
            val headerLength = 4 + FlacFixtures.codedNumber(n).size + 3
            parts += frame.copyOf(headerLength) + byteArrayOf(0x80.toByte()) // padding bit set
        }
        val bytes = FlacFixtures.stream(parts, totalSamples = 2000L * block)
        val error = assertFailsWith<FlacFormatException> { FlacDecoder.decode(bytes) }
        assertTrue(error.message!!.contains("concealed but only $block decoded"), error.message)
        assertFailsWith<AudioFileReadError.InvalidFile> { AudioFileReader.read(bytes) }
    }

    @Test
    fun frameNumberJumpsCannotInflateConcealment() {
        // Fixed-blocksize 65535-sample frames numbered 0, 65, 130, ...: each claims 64 lost frames
        // (4M samples of silence). 50 of them would need 838 MB of output.
        val block = 65535
        val frames = List(50) { FlacFixtures.constantFrame(it * 65, blockSize = block, channels = 2) }
        val bytes = FlacFixtures.stream(frames, totalSamples = 50L * block)
        val error = assertFailsWith<FlacFormatException> { FlacDecoder.decode(bytes) }
        assertTrue(error.message!!.contains("concealed but only ${2 * block} decoded"), error.message)
        assertFailsWith<AudioFileReadError.InvalidFile> { AudioFileReader.read(bytes) }
    }

    @Test
    fun variableBlockSizeGapIsBoundedByRealBlockSizes() {
        // Variable-blocksize 16-sample frames whose sample numbers each jump by 16 + 64 * 65535.
        // Such a jump is far more than 64 frames of the stream's real block size: treat it as a
        // renumbering, not as millions of lost samples.
        val step = 16 + 64 * 65535
        val frames = List(50) { FlacFixtures.constantFrame(it * step, blockSize = 16, channels = 2, value = 5, variable = true) }
        val result = FlacDecoder.decode(FlacFixtures.stream(frames, totalSamples = 50L * 16))
        assertEquals(50L * 16 * FlacFixtures.TINY_FRAME_BYTES, result.sizeInBytes)
        assertTrue(result.damage.concealedRanges.isEmpty())
    }

    @Test
    fun variableBlockSizeGapIsConcealed() {
        // A destroyed header in a variable-blocksize stream: the next sample number shows the gap.
        val sizes = listOf(16, 32, 16, 48)
        val starts = sizes.runningFold(0) { acc, n -> acc + n }
        val frames = sizes.indices.map {
            FlacFixtures.constantFrame(starts[it], blockSize = sizes[it], channels = 2, value = 5, variable = true)
        }
        val damaged = frames.toMutableList().also { it.removeAt(1) }
        val result = FlacDecoder.decode(FlacFixtures.stream(damaged, totalSamples = 112))
        assertEquals(112L * FlacFixtures.TINY_FRAME_BYTES, result.sizeInBytes)
        assertEquals(listOf(16L until 48L), result.damage.concealedRanges)
    }

    /** Frames of an old Flake stream: fixed-blocksize bit set, but numbered by first sample. */
    private fun oldFlakeFrames(sizes: List<Int>): List<ByteArray> {
        val starts = sizes.runningFold(0) { acc, n -> acc + n }
        return sizes.indices.map { FlacFixtures.constantFrame(starts[it], blockSize = sizes[it], channels = 2, value = 5) }
    }

    @Test
    fun oldFlakeStreamsCountGapsInSamples() {
        // IETF subset/27: the frame numbers are sample numbers although the fixed-blocksize bit
        // is set. A destroyed header (frame 2, samples 480..639) and a broken body (frame 4,
        // samples 1120..1279) must both keep timing, as in a variable-blocksize stream.
        // STREAMINFO says 160/160, so the numbering is learned from the frames. Blocks are larger
        // than MAX_CONCEALED_FRAMES + 1, so one step of a whole block is proof.
        val frames = oldFlakeFrames(listOf(160, 320, 160, 480, 160, 320)).toMutableList()
        val clean = FlacDecoder.decode(FlacFixtures.stream(frames, totalSamples = 1600))
        assertEquals(1600L * FlacFixtures.TINY_FRAME_BYTES, clean.sizeInBytes)
        assertTrue(clean.damage.concealedRanges.isEmpty())

        // codes, 2-byte coded number (1120), 16-bit block size, CRC-8
        val headerLength = 4 + FlacFixtures.codedNumber(1120).size + 2 + 1
        frames[4] = frames[4].copyOf().also { it[headerLength] = 0x80.toByte() } // padding bit set
        frames.removeAt(2)
        val result = FlacDecoder.decode(FlacFixtures.stream(frames, totalSamples = 1600))
        assertEquals(1600L * FlacFixtures.TINY_FRAME_BYTES, result.sizeInBytes)
        assertEquals(listOf(480L until 640L, 1120L until 1280L), result.damage.concealedRanges)
    }

    @Test
    fun oldFlakeStreamDamagedBeforeTwoFramesVerifyUsesStreamInfoBlockSizes() {
        // Frame 1 is lost before two verified frames show how the stream counts. STREAMINFO's
        // differing minimum and maximum block sizes say it is not really fixed-blocksize.
        val frames = oldFlakeFrames(listOf(16, 32, 16, 48)).toMutableList().also { it.removeAt(1) }
        val header = FlacFixtures.tinyHeader().also { FlacFixtures.setBlockSizes(it, min = 16, max = 48) }
        val result = FlacDecoder.decode(FlacFixtures.stream(frames, totalSamples = 112, header = header))
        assertEquals(112L * FlacFixtures.TINY_FRAME_BYTES, result.sizeInBytes)
        assertEquals(listOf(16L until 48L), result.damage.concealedRanges)
    }

    /** Frame-numbered constant frames 0 until [count] of [blockSize] samples, stereo 16-bit. */
    private fun frameNumberedFrames(count: Int, blockSize: Int): List<ByteArray> =
        List(count) { FlacFixtures.constantFrame(it, blockSize = blockSize, channels = 2, value = 5) }

    @Test
    fun frameNumberedStreamWithUnequalStreamInfoBlockSizesConcealsLostHeaders() {
        // STREAMINFO min != max makes the decoder first guess sample numbers (as in old Flake
        // files), but the stream counts frames. Frames 1 and 2 are lost before a second frame
        // verifies: frame 3's number, less than a block after frame 0's, shows frame numbering.
        val block = 160
        val header = FlacFixtures.tinyHeader().also { FlacFixtures.setBlockSizes(it, min = 100, max = block) }
        val total = 8L * block
        val lostHeaders = frameNumberedFrames(8, block).toMutableList().also { it.removeAt(2); it.removeAt(1) }
        val result = FlacDecoder.decode(FlacFixtures.stream(lostHeaders, totalSamples = total, header = header))
        assertEquals(total * FlacFixtures.TINY_FRAME_BYTES, result.sizeInBytes)
        assertEquals(listOf(160L until 480L), result.damage.concealedRanges)

        // The same with frame 1's body broken (its header passes CRC-8 but its number did not fit
        // the guess): the gap before frame 3 conceals it too.
        val brokenBody = frameNumberedFrames(8, block).toMutableList()
        brokenBody[1] = brokenBody[1].copyOf().also { it[it.size - 3] = (it[it.size - 3].toInt() xor 0x01).toByte() }
        brokenBody.removeAt(2)
        val damaged = FlacDecoder.decode(FlacFixtures.stream(brokenBody, totalSamples = total, header = header))
        assertEquals(total * FlacFixtures.TINY_FRAME_BYTES, damaged.sizeInBytes)
        assertEquals(listOf(160L until 480L), damaged.damage.concealedRanges)
    }

    @Test
    fun frameNumberedStreamWithUnequalStreamInfoBlockSizesConcealsDamageFromTheFirstFrame() {
        // The numbering guess (sample numbers, from STREAMINFO min != max) is wrong and the damage
        // starts at frame 0, so no two frames in a row verify before the next good frame. Frame 0
        // is concealed through its header; the next good frame's number, counted from that
        // concealed frame, must still show frame numbering and conceal the broken frames in
        // between, instead of dropping them and moving the audio after them earlier.
        val block = 160
        val header = FlacFixtures.tinyHeader().also { FlacFixtures.setBlockSizes(it, min = 100, max = block) }
        val total = 8L * block
        for (broken in listOf(2, 3)) {
            val frames = frameNumberedFrames(8, block).mapIndexed { i, f ->
                if (i < broken) f.copyOf().also { it[it.size - 3] = (it[it.size - 3].toInt() xor 0x01).toByte() } else f
            }
            val result = FlacDecoder.decode(FlacFixtures.stream(frames, totalSamples = total, header = header))
            assertEquals(total * FlacFixtures.TINY_FRAME_BYTES, result.sizeInBytes, "$broken frames broken")
            assertEquals(broken * block.toLong(), result.damage.concealedSamples, "$broken frames broken")
            assertEquals(0L, result.damage.concealedRanges.first().first, "$broken frames broken")
        }
    }

    @Test
    fun smallBlockFrameNumberedStreamConcealsAGapOfOneBlockMinusOneFrames() {
        // IETF subset/03 shape: 16-sample blocks, numbered by frame. Losing exactly 15 headers
        // makes frame 16 look one block (16 sample numbers) after frame 0; with blocks this
        // small that is no proof of sample numbering, and the 15 frames are concealed.
        val block = 16
        val header = FlacFixtures.tinyHeader().also { FlacFixtures.setBlockSizes(it, min = block, max = block) }
        val total = 40L * block
        for (lost in listOf(14, 15)) {
            val frames = frameNumberedFrames(40, block).filterIndexed { i, _ -> i == 0 || i > lost }
            val result = FlacDecoder.decode(FlacFixtures.stream(frames, totalSamples = total, header = header))
            assertEquals(total * FlacFixtures.TINY_FRAME_BYTES, result.sizeInBytes, "$lost frames lost")
            assertEquals(listOf(16L until 16L + lost * block), result.damage.concealedRanges, "$lost frames lost")
        }
    }

    @Test
    fun lostFinalFrameIsPaddedWhenItsBytesRemain() {
        // The last frame's header is destroyed, so no later frame number reveals the loss. Its
        // bytes are still there and STREAMINFO is short by less than one block: pad with silence.
        val clean = FlacDecoder.decode(FlacFixtures.multiFrameTiny(3)).pcmBytes()
        val frames = List(3) { FlacFixtures.tinyFrame(it) }
        frames[2][6] = (frames[2][6].toInt() xor 0x01).toByte()
        val result = FlacDecoder.decode(FlacFixtures.stream(frames, totalSamples = 3L * FlacFixtures.TINY_BLOCK))
        val pcm = result.pcmBytes()

        val block = FlacFixtures.TINY_BLOCK.toLong()
        val bytesPerBlock = FlacFixtures.TINY_BLOCK * FlacFixtures.TINY_FRAME_BYTES
        assertEquals(clean.size, pcm.size)
        assertContentEquals(clean.copyOf(2 * bytesPerBlock), pcm.copyOf(2 * bytesPerBlock))
        assertTrue(pcm.copyOfRange(2 * bytesPerBlock, pcm.size).all { it == 0.toByte() })
        assertEquals(listOf(2 * block until 3 * block), result.damage.concealedRanges)
        assertEquals(null, result.damage.streamInfoMismatch)
    }

    @Test
    fun lostFinalFrameAfterConcealedFrameIsPadded() {
        val frames = List(4) { FlacFixtures.tinyFrame(it) }
        frames[2][100] = (frames[2][100].toInt() xor 0x55).toByte() // body: concealed via its header
        frames[3][6] = (frames[3][6].toInt() xor 0x01).toByte() // header destroyed
        val result = FlacDecoder.decode(FlacFixtures.stream(frames, totalSamples = 4L * FlacFixtures.TINY_BLOCK))
        val block = FlacFixtures.TINY_BLOCK.toLong()
        assertEquals(4 * block * FlacFixtures.TINY_FRAME_BYTES, result.sizeInBytes)
        assertEquals(listOf(2 * block until 3 * block, 3 * block until 4 * block), result.damage.concealedRanges)
    }

    @Test
    fun truncatedDownloadIsNotPadded() {
        // Partial downloads: STREAMINFO promises 4 frames, the file stops early. Nothing there was
        // lost to damage, so no silence is added beyond what the bytes describe.
        val block = FlacFixtures.TINY_BLOCK.toLong()
        val frames = List(4) { FlacFixtures.tinyFrame(it) }
        fun decodeCut(lastFrameBytes: Int) = FlacDecoder.decode(
            FlacFixtures.stream(frames.take(3) + frames[3].copyOf(lastFrameBytes), totalSamples = 4 * block)
        )

        val atBoundary = decodeCut(0)
        assertEquals(3 * block * FlacFixtures.TINY_FRAME_BYTES, atBoundary.sizeInBytes)
        assertTrue(atBoundary.damage.concealedRanges.isEmpty())

        val insideHeader = decodeCut(5) // the 7-byte header is incomplete
        assertEquals(3 * block * FlacFixtures.TINY_FRAME_BYTES, insideHeader.sizeInBytes)
        assertTrue(insideHeader.damage.concealedRanges.isEmpty())

        // An intact header with a partial body is concealed through that header, as before.
        val insideBody = decodeCut(40)
        assertEquals(listOf(3 * block until 4 * block), insideBody.damage.concealedRanges)
        assertEquals(4 * block * FlacFixtures.TINY_FRAME_BYTES, insideBody.sizeInBytes)
    }

    @Test
    fun lostFinalFrameIsNotPaddedBeyondOneBlock() {
        // STREAMINFO is short by two blocks: that is no longer one lost final frame, and cannot be
        // told apart from a wrong total, so nothing is padded.
        val frames = List(3) { FlacFixtures.tinyFrame(it) }
        frames[2][6] = (frames[2][6].toInt() xor 0x01).toByte()
        val result = FlacDecoder.decode(FlacFixtures.stream(frames, totalSamples = 4L * FlacFixtures.TINY_BLOCK))
        assertEquals(2L * FlacFixtures.TINY_BLOCK * FlacFixtures.TINY_FRAME_BYTES, result.sizeInBytes)
        assertTrue(result.damage.concealedRanges.isEmpty())
    }

    private fun assertUnsupported(bytes: ByteArray, vararg fragments: String) {
        val error = assertFailsWith<AudioFileReadError.UnsupportedFormat> { AudioFileReader.read(bytes) }
        for (f in fragments) assertTrue(error.message!!.contains(f), error.message)
    }

    @Test
    fun midStreamSampleRateChangeIsUnsupported() {
        val second = FlacFixtures.tinyFrame(1)
        second[2] = ((second[2].toInt() and 0xF0) or 5).toByte() // sample rate code 4 (8 kHz) -> 5 (16 kHz)
        FlacFixtures.fixCrcs(second, headerLength = 6)
        val stream = FlacFixtures.stream(listOf(FlacFixtures.tinyFrame(0), second), totalSamples = 320)
        assertUnsupported(stream, "sample rate", "8000 Hz -> 16000 Hz", "sample 160")
    }

    @Test
    fun frameSampleRateDisagreeingWithStreamInfoIsUnsupported() {
        val frame = FlacFixtures.tinyFrame(0)
        frame[2] = ((frame[2].toInt() and 0xF0) or 10).toByte() // 48 kHz; STREAMINFO says 8 kHz
        FlacFixtures.fixCrcs(frame, headerLength = 6)
        assertUnsupported(FlacFixtures.stream(listOf(frame), totalSamples = 160), "sample rate", "STREAMINFO")
    }

    @Test
    fun explicitFrameSampleRatesAreMapped() {
        // Code 12 (kHz in one byte) and 13 (Hz in two bytes) both say 8 kHz here: no format change.
        fun frameWithRate(number: Int, code: Int, extra: ByteArray): ByteArray {
            val base = FlacFixtures.constantFrame(number, blockSize = 16, channels = 2, sampleRateCode = code, value = 3)
            val frame = base.copyOfRange(0, 7) + extra + base.copyOfRange(7, base.size)
            FlacFixtures.fixCrcs(frame, headerLength = 7 + extra.size)
            return frame
        }
        val stream = FlacFixtures.stream(
            listOf(
                frameWithRate(0, 12, byteArrayOf(8)),
                frameWithRate(1, 13, byteArrayOf(0x1F, 0x40)),
                frameWithRate(2, 14, byteArrayOf(0x03, 0x20)),
            ),
            totalSamples = 48,
        )
        assertEquals(48L * 4, FlacDecoder.decode(stream).pcmBytes().size.toLong())

        val other = FlacFixtures.stream(
            listOf(frameWithRate(0, 12, byteArrayOf(8)), frameWithRate(1, 12, byteArrayOf(44))),
            totalSamples = 32,
        )
        assertUnsupported(other, "8000 Hz -> 44000 Hz")
    }

    @Test
    fun midStreamChannelChangeIsUnsupported() {
        val stream = FlacFixtures.stream(
            listOf(FlacFixtures.tinyFrame(0), FlacFixtures.constantFrame(1, blockSize = 160, channels = 1)),
            totalSamples = 320,
        )
        assertUnsupported(stream, "channel count", "2 -> 1")
    }

    @Test
    fun midStreamBitDepthChangeIsUnsupported() {
        val stream = FlacFixtures.stream(
            listOf(FlacFixtures.tinyFrame(0), FlacFixtures.constantFrame(1, blockSize = 160, channels = 2, bits = 8)),
            totalSamples = 320,
        )
        assertUnsupported(stream, "bit depth", "16 bits -> 8 bits")
    }

    @Test
    fun chunkedOutputConcatenatesToSingleChunkDecode() {
        val bytes = FlacFixtures.multiFrameTiny(5)
        val whole = FlacDecoder.decode(bytes, chunkBytes = Int.MAX_VALUE)
        assertEquals(1, whole.chunks.size)
        // 150 sample frames per chunk: FLAC blocks of 160 straddle chunk boundaries.
        for (chunkBytes in listOf(600, 601, 640, 4)) {
            val chunked = FlacDecoder.decode(bytes, chunkBytes = chunkBytes)
            assertContentEquals(whole.pcmBytes(), chunked.pcmBytes(), "chunkBytes=$chunkBytes")
            assertEquals(whole.sizeInBytes, chunked.sizeInBytes)
            assertTrue(chunked.chunks.size > 1)
            assertTrue(chunked.chunks.all { it.isNotEmpty() && it.size % FlacFixtures.TINY_FRAME_BYTES == 0 })
        }
    }

    @Test
    fun concealedSilenceSpansChunks() {
        val frames = List(4) { FlacFixtures.tinyFrame(it) }
        frames[2][100] = (frames[2][100].toInt() xor 0x55).toByte()
        val bytes = FlacFixtures.stream(frames, totalSamples = 4L * FlacFixtures.TINY_BLOCK)
        val whole = FlacDecoder.decode(bytes, chunkBytes = Int.MAX_VALUE).pcmBytes()
        val chunked = FlacDecoder.decode(bytes, chunkBytes = 3 * 4 * 50)
        assertContentEquals(whole, chunked.pcmBytes())
        assertTrue(chunked.chunks.all { it.size % FlacFixtures.TINY_FRAME_BYTES == 0 })
    }

    @Test
    fun encodeIsUnsupported() {
        assertTrue(!FlacCodec.canEncode)
    }

    @Test
    fun vorbisCommentsJoinRepeatedKeysCaseInsensitively() {
        val tags = space.kodio.core.io.files.metadata.vorbisCommentsToTags(
            listOf("artist" to "A", "ARTIST" to "B", "TrackNumber" to "7/9", "DATE" to "1999-01-01")
        )
        assertEquals("A; B", tags.artist)
        assertEquals(7, tags.trackNumber)
        assertEquals(1999, tags.year)
    }
}
