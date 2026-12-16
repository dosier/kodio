package space.kodio.core.io.files

import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import space.kodio.core.AudioRecording
import space.kodio.core.io.files.flac.FlacFixtures

/**
 * Decoded recordings keep their PCM in chunks; a chunk of half a G1 region or more is a
 * "humongous" object, which wastes up to a region per chunk (JVM only).
 */
class WholeFileChunkTest {

    /** Smallest G1 region: 1 MB. Arrays from half a region (minus the 16-byte header) are humongous. */
    private val humongousBytes = (1 shl 20) / 2 - 16

    private fun chunkSizes(recording: AudioRecording): List<Int> =
        runBlocking { recording.asFlow(defensiveCopy = false).toList().map { it.size } }

    private fun assertNoHumongousChunks(recording: AudioRecording, what: String) {
        val sizes = chunkSizes(recording)
        assertTrue(sizes.size > 1, "$what: expected several chunks, got $sizes")
        assertTrue(sizes.all { it < humongousBytes }, "$what: chunk sizes ${sizes.distinct()}")
    }

    /** About [frames] x 16 KB of PCM in 4096-sample stereo 16-bit VERBATIM frames. */
    private fun verbatimFlac(frames: Int): ByteArray = FlacFixtures.verbatimStream(frames)

    private fun mp3Vector(): ByteArray =
        javaClass.classLoader.getResourceAsStream("mp3-vectors/l3-he_44khz.bit")!!.use { it.readBytes() }

    @Test
    fun flacReadKeepsChunksBelowHumongousSize() {
        assertNoHumongousChunks(AudioFileReader.read(verbatimFlac(128), "a.flac"), "FLAC")
    }

    @Test
    fun mp3ReadKeepsChunksBelowHumongousSize() {
        // Two joined copies: about 1.8 MB of PCM.
        val vector = mp3Vector()
        assertNoHumongousChunks(AudioFileReader.read(vector + vector, "a.mp3"), "MP3")
    }

    @Test
    fun decodedRecordingRetainsAboutItsPcmSize() {
        val bytes = verbatimFlac(1024) // 16 MB of PCM
        val memory = ManagementFactory.getMemoryMXBean()
        fun usedAfterGc(): Long {
            repeat(3) { System.gc() }
            return memory.heapMemoryUsage.used
        }
        AudioFileReader.read(bytes, "a.flac") // warm up
        val before = usedAfterGc()
        val recording = AudioFileReader.read(bytes, "a.flac")
        val retained = usedAfterGc() - before
        val pcm = recording.sizeInBytes
        println("Decoded recording: $pcm bytes of PCM retain $retained bytes of heap")
        assertTrue(retained < pcm * 13 / 10, "$pcm bytes of PCM retain $retained bytes of heap")
        assertTrue(recording.sizeInBytes == pcm) // keeps the recording reachable until here
    }
}
