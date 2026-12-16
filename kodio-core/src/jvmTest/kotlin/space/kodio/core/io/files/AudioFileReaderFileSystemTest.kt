package space.kodio.core.io.files

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.io.buffered
import kotlinx.io.readByteArray
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.files.SystemTemporaryDirectory
import space.kodio.core.*
import space.kodio.core.fmtInt
import space.kodio.core.rampBytes
import space.kodio.core.io.AudioSource
import kotlin.test.*

class AudioFileReaderFileSystemTest {

    private lateinit var tempDir: Path

    @BeforeTest
    fun setup() {
        tempDir = Path(SystemTemporaryDirectory, "kodio-reader-test")
        SystemFileSystem.createDirectories(tempDir)
    }

    @Test
    fun `fromFile round-trip via filesystem`() {
        val format = fmtInt(44100, Channels.Stereo, IntBitDepth.Sixteen)
        val pcm = rampBytes(512)
        val testPath = Path(tempDir.toString(), "roundtrip_file.wav")

        val writer = AudioFileWriter(AudioFileFormat.Wav, testPath, SystemFileSystem)
        writer.write(AudioSource.of(format, *pcm))

        val recording = AudioRecording.fromFile(testPath, SystemFileSystem)

        assertEquals(format.sampleRate, recording.format.sampleRate)
        assertEquals(format.channels, recording.format.channels)
        assertEquals(format.encoding, recording.format.encoding)
        assertTrue(pcm.contentEquals(recording.toByteArray()))
    }

    @Test
    fun `AudioFileReader read round-trip via filesystem`() {
        val format = fmtInt(22050, Channels.Mono, IntBitDepth.Eight, signed = false)
        val pcm = rampBytes(256)
        val testPath = Path(tempDir.toString(), "reader_roundtrip.wav")

        val writer = AudioFileWriter(AudioFileFormat.Wav, testPath, SystemFileSystem)
        writer.write(AudioSource.of(format, *pcm))

        val reader = AudioFileReader(testPath, SystemFileSystem)
        val recording = reader.read()

        assertEquals(format.sampleRate, recording.format.sampleRate)
        assertEquals(format.channels, recording.format.channels)
        assertEquals(format.encoding, recording.format.encoding)
        assertTrue(pcm.contentEquals(recording.toByteArray()))
    }

    @Test
    fun `unsupported file extension throws UnsupportedFormat`() {
        val testPath = Path(tempDir.toString(), "audio.ogg")
        assertFailsWith<AudioFileReadError.UnsupportedFormat> {
            AudioFileReader(testPath, SystemFileSystem).read()
        }
    }

    @Test
    fun `streamed file of unknown or cut length announces the length it emits`() = runBlocking {
        // An unknown size (written to a pipe) or a cut file must not make the flow look live:
        // the file size gives the exact length, and players size their buffer by it.
        val format = fmtInt(8000, Channels.Stereo, IntBitDepth.Sixteen)
        val pcm = rampBytes(8000)
        for (writer in listOf("wav", "aiff", "au")) {
            val whole = kotlinx.io.Buffer().also {
                val source = AudioSource.of(format, *pcm)
                when (writer) {
                    "wav" -> space.kodio.core.io.files.wav.writeWav(source, it)
                    "aiff" -> space.kodio.core.io.files.aiff.writeAiff(source, it)
                    else -> space.kodio.core.io.files.au.writeAu(source, it)
                }
            }.readByteArray()
            val cut = whole.copyOf(whole.size - 3)
            val variants = mutableMapOf("cut" to cut)
            if (writer == "wav") variants["unknown size"] = whole.copyOf().also { setUnknownWavSizes(it) }
            if (writer == "au") variants["unknown size"] = whole.copyOf().also { for (i in 8 until 12) it[i] = -1 }
            for ((variant, bytes) in variants) {
                val path = Path(tempDir.toString(), "length.$writer")
                SystemFileSystem.sink(path).buffered().use { it.write(bytes) }
                val flow = AudioFileReader(path, SystemFileSystem).stream()
                val emitted = flow.toList().sumOf { it.size.toLong() }
                assertEquals(emitted, flow.knownByteCount, "$writer $variant")
                val fromBytes = AudioFileReader.stream(bytes, "length.$writer")
                assertEquals(emitted, fromBytes.knownByteCount, "$writer $variant from bytes")
            }
        }
    }

    /** Sets the RIFF and data chunk sizes of a canonical 44-byte-header WAV to 0xFFFFFFFF. */
    private fun setUnknownWavSizes(bytes: ByteArray) {
        for (i in 4 until 8) bytes[i] = -1
        val data = (12 until bytes.size - 4).first {
            bytes[it] == 'd'.code.toByte() && bytes[it + 1] == 'a'.code.toByte() &&
                bytes[it + 2] == 't'.code.toByte() && bytes[it + 3] == 'a'.code.toByte()
        }
        for (i in data + 4 until data + 8) bytes[i] = -1
    }
}
