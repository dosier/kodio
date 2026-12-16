package space.kodio.core.io.files

import kotlinx.coroutines.flow.toList
import kotlinx.io.Buffer
import kotlinx.io.RawSource
import kotlinx.io.buffered
import kotlinx.io.readByteArray
import kotlinx.io.writeIntLe
import kotlinx.io.writeShortLe
import kotlinx.io.writeString
import space.kodio.core.AudioFlow
import space.kodio.core.AudioFormat
import space.kodio.core.Channels
import space.kodio.core.FloatPrecision
import space.kodio.core.IntBitDepth
import space.kodio.core.SampleEncoding
import space.kodio.core.fmtFloat
import space.kodio.core.fmtInt
import space.kodio.core.io.AudioSource
import space.kodio.core.io.files.aiff.writeAiff
import space.kodio.core.io.files.au.writeAu
import space.kodio.core.io.files.wav.writeWav
import space.kodio.core.rampBytes
import space.kodio.core.runRealTimeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** [AudioFileReader.stream] of the uncompressed formats (WAV, AIFF, AU) matches [AudioFileReader.read]. */
class PcmFileStreamTest {

    /** 1.5 s of 8 kHz stereo 16-bit: three chunks of at most 16 KiB (the minimum chunk). */
    private val stereo16 = fmtInt(8000, Channels.Stereo, IntBitDepth.Sixteen)
    private val pcm = rampBytes(48000)

    private fun encode(format: AudioFormat, pcm: ByteArray, writer: (AudioSource, Buffer) -> Unit): ByteArray =
        Buffer().also { writer(AudioSource.of(format, *pcm), it) }.readByteArray()

    private suspend fun AudioFlow.pcm(): ByteArray {
        val chunks = toList()
        assertTrue(chunks.all { it.isNotEmpty() && it.size % format.bytesPerFrame == 0 }, "chunks must hold whole sample frames")
        return chunks.fold(ByteArray(0)) { acc, c -> acc + c }
    }

    /** Streams [bytes] as bytes and as a [kotlinx.io.Source]; both must equal [AudioFileReader.read]. */
    private suspend fun assertStreamsLikeRead(bytes: ByteArray, fileName: String, expectedPcm: ByteArray? = null): AudioFlow {
        val read = AudioFileReader.read(bytes, fileName)
        if (expectedPcm != null) assertContentEquals(expectedPcm, read.toByteArray())
        val flow = AudioFileReader.stream(bytes, fileName)
        assertEquals(read.format, flow.format)
        assertContentEquals(read.toByteArray(), flow.pcm())
        val fromSource = AudioFileReader.stream(Buffer().apply { write(bytes) }, fileName)
        assertContentEquals(read.toByteArray(), fromSource.pcm())
        assertContentEquals(read.toByteArray(), AudioFileReader.decodeSource(Buffer().apply { write(bytes) }, fileName, null).toByteArray())
        return flow
    }

    @Test
    fun writtenFilesStreamInChunksWithTheirLength() = runRealTimeTest {
        val writers = mapOf<String, (AudioSource, Buffer) -> Unit>(
            "a.wav" to ::writeWav,
            "a.aiff" to ::writeAiff,
            "a.au" to ::writeAu,
        )
        for ((name, writer) in writers) {
            val bytes = encode(stereo16, pcm, writer)
            val flow = assertStreamsLikeRead(bytes, name, expectedPcm = pcm)
            assertEquals(pcm.size.toLong(), flow.knownByteCount, name)
            assertEquals(listOf(16384, 16384, 15232), flow.toList().map { it.size }, name)
        }
    }

    @Test
    fun everySampleEncodingConvertsAsRead() = runRealTimeTest {
        val formats = listOf(
            fmtInt(8000, Channels.Mono, IntBitDepth.Sixteen),
            fmtInt(8000, Channels.Stereo, IntBitDepth.TwentyFour),
            fmtInt(8000, Channels.Stereo, IntBitDepth.ThirtyTwo),
            fmtInt(8000, Channels.Mono, IntBitDepth.Eight, signed = false),
            fmtInt(8000, Channels.Mono, IntBitDepth.Eight),
            fmtFloat(8000, Channels.Stereo, FloatPrecision.F32),
            fmtFloat(8000, Channels.Mono, FloatPrecision.F64),
        )
        val data = rampBytes(48 * 1024)
        for (format in formats) {
            // 8-bit WAV is unsigned; AIFF and AU are signed.
            val eightBit = (format.encoding as? SampleEncoding.PcmInt)?.takeIf { it.bitDepth == IntBitDepth.Eight }
            val writers = buildMap<String, (AudioSource, Buffer) -> Unit> {
                if (eightBit == null || !eightBit.signed) put("a.wav", ::writeWav)
                if (eightBit == null || eightBit.signed) {
                    put("a.aiff", ::writeAiff)
                    put("a.au", ::writeAu)
                }
            }
            for ((name, writer) in writers) {
                val flow = assertStreamsLikeRead(encode(format, data, writer), name, expectedPcm = data)
                assertEquals(format, flow.format, "$name $format")
                assertEquals(data.size.toLong(), flow.knownByteCount, "$name $format")
            }
        }
    }

    // --- WAV -----------------------------------------------------------------------

    private fun Buffer.chunk(id: String, body: ByteArray, padded: Boolean = true) {
        writeString(id)
        writeIntLe(body.size)
        write(body)
        if (padded && body.size % 2 == 1) writeByte(0)
    }

    private fun fmt16(code: Int = 1, channels: Int = 2, rate: Int = 8000, bits: Int = 16): ByteArray = Buffer().apply {
        writeShortLe(code.toShort())
        writeShortLe(channels.toShort())
        writeIntLe(rate)
        writeIntLe(rate * channels * bits / 8)
        writeShortLe((channels * bits / 8).toShort())
        writeShortLe(bits.toShort())
    }.readByteArray()

    private fun wav(riffSize: Int? = null, body: Buffer.() -> Unit): ByteArray {
        val chunks = Buffer().apply(body).readByteArray()
        return Buffer().apply {
            writeString("RIFF")
            writeIntLe(riffSize ?: (4 + chunks.size))
            writeString("WAVE")
            write(chunks)
        }.readByteArray()
    }

    @Test
    fun wavChunksBeforeAndAfterDataAreSkippedWithTheirPadding() = runRealTimeTest {
        val bytes = wav {
            chunk("fmt ", fmt16())
            chunk("JUNK", byteArrayOf(1, 2, 3)) // odd: one pad byte follows
            chunk("LIST", "INFOINAM".encodeToByteArray() + byteArrayOf(5, 0, 0, 0) + "Tune".encodeToByteArray() + byteArrayOf(0, 0))
            chunk("data", pcm)
            chunk("LIST", "INFO".encodeToByteArray())
            chunk("id3 ", ByteArray(5))
        }
        val flow = assertStreamsLikeRead(bytes, "a.wav", expectedPcm = pcm)
        assertEquals(pcm.size.toLong(), flow.knownByteCount)
    }

    @Test
    fun wavDataOfOddSizeDropsTheTrailingPartialFrame() = runRealTimeTest {
        val bytes = wav {
            chunk("fmt ", fmt16())
            chunk("data", pcm.copyOf(4001))
            chunk("JUNK", ByteArray(4))
        }
        val flow = assertStreamsLikeRead(bytes, "a.wav", expectedPcm = pcm.copyOf(4000))
        assertEquals(4000L, flow.knownByteCount)
    }

    @Test
    fun wavExtensibleFormatUsesItsSubFormat() = runRealTimeTest {
        val guidTail = byteArrayOf(0, 0, 0, 0, 0x10, 0, 0x80.toByte(), 0, 0, 0xAA.toByte(), 0, 0x38, 0x9B.toByte(), 0x71)
        fun extensible(subFormat: Int, bits: Int, validBits: Int, tail: ByteArray = guidTail) = Buffer().apply {
            write(fmt16(code = 0xFFFE, bits = bits))
            writeShortLe(22)
            writeShortLe(validBits.toShort())
            writeIntLe(3)
            writeShortLe(subFormat.toShort())
            write(tail)
        }.readByteArray()

        val pcm24 = pcm.copyOf(47994)
        val int24 = assertStreamsLikeRead(wav { chunk("fmt ", extensible(1, 24, 20)); chunk("data", pcm24) }, "a.wav", pcm24)
        assertEquals(fmtInt(8000, Channels.Stereo, IntBitDepth.TwentyFour), int24.format)
        val float = assertStreamsLikeRead(wav { chunk("fmt ", extensible(3, 32, 32)); chunk("data", pcm) }, "a.wav", pcm)
        assertEquals(fmtFloat(8000, Channels.Stereo, FloatPrecision.F32), float.format)

        val unknown = wav { chunk("fmt ", extensible(1, 16, 16, ByteArray(14) { 0x11 })); chunk("data", pcm) }
        assertFailsWith<AudioFileReadError.UnsupportedFormat> { AudioFileReader.stream(unknown, "a.wav") }
        assertFailsWith<AudioFileReadError.UnsupportedFormat> { AudioFileReader.read(unknown, "a.wav") }
    }

    @Test
    fun wavOfUnknownLengthStreamsToTheEnd() = runRealTimeTest {
        // Written to a pipe: RIFF and data sizes are 0xFFFFFFFF (or left at 0).
        for (size in listOf(-1, 0)) {
            val bytes = wav(riffSize = size) {
                chunk("fmt ", fmt16())
                writeString("data")
                writeIntLe(size)
                write(pcm)
                writeByte(7) // a partial frame at the end is dropped
            }
            val flow = assertStreamsLikeRead(bytes, "a.wav", expectedPcm = pcm)
            // The input size gives the exact length, so players can hold the whole file.
            assertEquals(pcm.size.toLong(), flow.knownByteCount, "data size $size")
            // A Source has no known size, and neither has the header.
            assertNull(AudioFileReader.stream(Buffer().apply { write(bytes) }, "a.wav").knownByteCount, "data size $size")
        }
        // A completed header that says 0 bytes means no audio.
        val empty = wav { chunk("fmt ", fmt16()); chunk("data", ByteArray(0)); chunk("JUNK", pcm) }
        val flow = assertStreamsLikeRead(empty, "a.wav", expectedPcm = ByteArray(0))
        assertEquals(0L, flow.knownByteCount)
    }

    @Test
    fun cutFilesStreamTheWholeFramesTheyHold() = runRealTimeTest {
        val files = mapOf(
            "a.wav" to encode(stereo16, pcm, ::writeWav),
            "a.aiff" to encode(stereo16, pcm, ::writeAiff),
            "a.au" to encode(stereo16, pcm, ::writeAu),
        )
        for ((name, whole) in files) {
            val headerBytes = whole.size - pcm.size
            val cut = whole.copyOf(headerBytes + 1001)
            val read = AudioFileReader.read(cut, name)
            assertEquals(1000, read.sizeInBytes.toInt(), name)
            // With the input size known, the length published is what the cut file holds.
            val flow = assertStreamsLikeRead(cut, name)
            assertEquals(1000L, flow.knownByteCount, name)
            // A Source has no known size: the header's length is published, and the flow ends short of it.
            val fromSource = AudioFileReader.stream(Buffer().apply { write(cut) }, name)
            assertEquals(pcm.size.toLong(), fromSource.knownByteCount, name)
            assertEquals(1000, fromSource.pcm().size, name)
        }
    }

    // --- AIFF ----------------------------------------------------------------------

    /** A big-endian 16-bit stereo AIFF or AIFF-C file holding [pcmBe]. */
    private fun aiff(formType: String, compression: ByteArray, pcmBe: ByteArray, frames: Int = pcmBe.size / 4): ByteArray {
        val classic = encode(stereo16, ByteArray(4), ::writeAiff)
        val rate = classic.copyOfRange(28, 38) // the COMM sample rate of the classic writer
        val chunks = Buffer().apply {
            writeString("COMM")
            writeInt(18 + compression.size)
            writeShort(2)
            writeInt(frames)
            writeShort(16)
            write(rate)
            write(compression)
            if (compression.size % 2 == 1) writeByte(0)
            writeString("ANNO")
            writeInt(3)
            write(byteArrayOf(0x61, 0x62, 0x63, 0))
            writeString("SSND")
            writeInt(8 + 2 + pcmBe.size)
            writeInt(2) // offset
            writeInt(0)
            write(byteArrayOf(9, 9))
            write(pcmBe)
            writeString("MARK")
            writeInt(2)
            writeShort(0)
        }.readByteArray()
        return Buffer().apply {
            writeString("FORM")
            writeInt(4 + chunks.size)
            writeString(formType)
            write(chunks)
        }.readByteArray()
    }

    private fun ByteArray.swapped16() = ByteArray(size) { this[it xor 1] }

    @Test
    fun aiffAndAifcConvertTheirSamplesToLittleEndian() = runRealTimeTest {
        val pcmBe = pcm.swapped16()
        val notCompressed = "NONE".encodeToByteArray() + byteArrayOf(14) + "not compressed".encodeToByteArray()
        assertStreamsLikeRead(aiff("AIFF", ByteArray(0), pcmBe), "a.aiff", expectedPcm = pcm)
        assertStreamsLikeRead(aiff("AIFC", notCompressed, pcmBe), "a.aiff", expectedPcm = pcm)
        assertStreamsLikeRead(aiff("AIFC", "twos".encodeToByteArray() + byteArrayOf(0, 0), pcmBe), "a.aiff", expectedPcm = pcm)
        // sowt: already little-endian.
        val sowt = assertStreamsLikeRead(aiff("AIFC", "sowt".encodeToByteArray() + byteArrayOf(0, 0), pcm), "a.aiff", expectedPcm = pcm)
        assertEquals(pcm.size.toLong(), sowt.knownByteCount)
    }

    @Test
    fun aiffFrameCountThatContradictsTheSampleDataFailsAtOnce() {
        val bytes = aiff("AIFF", ByteArray(0), pcm.swapped16(), frames = pcm.size / 4 + 1)
        assertFailsWith<AudioFileReadError.InvalidFile> { AudioFileReader.stream(bytes, "a.aiff") }
        assertFailsWith<AudioFileReadError.InvalidFile> { AudioFileReader.read(bytes, "a.aiff") }
    }

    // --- AU ------------------------------------------------------------------------

    @Test
    fun auOfUnknownLengthStreamsToTheEnd() = runRealTimeTest {
        val bytes = encode(stereo16, pcm, ::writeAu)
        // Data size field: 0xFFFFFFFF.
        for (i in 8 until 12) bytes[i] = -1
        val flow = assertStreamsLikeRead(bytes + byteArrayOf(1), "a.au", expectedPcm = pcm)
        assertEquals(pcm.size.toLong(), flow.knownByteCount)
        assertNull(AudioFileReader.stream(Buffer().apply { write(bytes) }, "a.au").knownByteCount)
    }

    /** A source that records whether it was closed. */
    private class TrackingSource(private val bytes: ByteArray) : RawSource {
        private var pos = 0
        var closed = false
            private set

        override fun readAtMostTo(sink: Buffer, byteCount: Long): Long {
            if (pos == bytes.size) return -1
            val n = minOf(byteCount, (bytes.size - pos).toLong(), 1000L).toInt()
            sink.write(bytes, pos, pos + n)
            pos += n
            return n.toLong()
        }

        override fun close() {
            closed = true
        }
    }

    @Test
    fun streamedSourceIsReadInPiecesAndClosed() = runRealTimeTest {
        for ((name, writer) in listOf<Pair<String, (AudioSource, Buffer) -> Unit>>("a.wav" to ::writeWav, "a.aiff" to ::writeAiff, "a.au" to ::writeAu)) {
            val source = TrackingSource(encode(stereo16, pcm, writer))
            val flow = AudioFileReader.stream(source.buffered(), name)
            assertEquals(false, source.closed, name)
            assertContentEquals(pcm, flow.pcm(), name)
            assertTrue(source.closed, name)
        }
    }

    /** A source over [bytes] that fails with an [kotlinx.io.IOException] once [failAt] bytes were read. */
    private class FailingSource(private val bytes: ByteArray, private val failAt: Int) : RawSource {
        private var pos = 0

        override fun readAtMostTo(sink: Buffer, byteCount: Long): Long {
            if (pos == failAt) throw kotlinx.io.IOException("connection lost")
            val n = minOf(byteCount, (failAt - pos).toLong(), 1000L).toInt()
            sink.write(bytes, pos, pos + n)
            pos += n
            return n.toLong()
        }

        override fun close() = Unit
    }

    @Test
    fun sourceErrorComesAfterTheFramesReadBeforeIt() = runRealTimeTest {
        // The error hits while the second 16 KiB chunk is being read: its first 3616 bytes are
        // emitted before the flow fails, as FLAC and MP3 do.
        for ((name, writer) in listOf<Pair<String, (AudioSource, Buffer) -> Unit>>("a.wav" to ::writeWav, "a.aiff" to ::writeAiff, "a.au" to ::writeAu)) {
            val bytes = encode(stereo16, pcm, writer)
            val headerBytes = bytes.size - pcm.size
            val flow = AudioFileReader.stream(FailingSource(bytes, headerBytes + 20000).buffered(), name)
            var got = ByteArray(0)
            val failure = runCatching { flow.collect { got += it } }.exceptionOrNull()
            assertTrue(failure is AudioFileReadError.IO, "$name: $failure")
            assertContentEquals(pcm.copyOf(20000), got, name)
        }
    }
}
