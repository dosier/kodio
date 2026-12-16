package space.kodio.core.io.files

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.runBlocking

/**
 * MP3 files joined with `cat` keep the first file's Xing/LAME header, which then announces only
 * the first part. A streamed flow must not publish that as its length and then emit more.
 */
class Mp3StreamLengthTest {

    private fun lameCbr(): ByteArray =
        javaClass.classLoader.getResourceAsStream("mp3-vectors/lame-tone128-cbr.mp3")!!.use { it.readBytes() }

    private fun joined(copies: Int): ByteArray {
        val one = lameCbr()
        return ByteArray(one.size * copies).also { out -> repeat(copies) { one.copyInto(out, it * one.size) } }
    }

    private fun collect(flow: space.kodio.core.AudioFlow): Pair<ByteArray, Throwable?> = runBlocking {
        val out = java.io.ByteArrayOutputStream()
        val failure = runCatching { flow.collect { out.write(it) } }.exceptionOrNull()
        out.toByteArray() to failure
    }

    @Test
    fun staleHeaderOfAJoinedFileIsIgnored() {
        // The stream is far longer than the header's byte count says, so the header is not used
        // and the file is decoded whole, like an MP3 without one.
        val bytes = joined(10)
        val expected = AudioFileReader.read(bytes, "joined.mp3")
        val flow = AudioFileReader.stream(bytes, "joined.mp3")
        assertEquals(expected.sizeInBytes, flow.knownByteCount)
        val (pcm, failure) = collect(flow)
        assertEquals(null, failure)
        assertContentEquals(expected.toByteArray(), pcm)
    }

    @Test
    fun staleHeaderOfASourceOfUnknownSizeStopsTheFlowAtTheAnnouncedLength() {
        // A Source has no known size to check the header against: the flow streams with the first
        // copy's length, emits exactly that much, then fails.
        val bytes = joined(10)
        val one = AudioFileReader.read(lameCbr(), "one.mp3").sizeInBytes
        val flow = AudioFileReader.stream(kotlinx.io.Buffer().apply { write(bytes) }, "joined.mp3")
        assertEquals(one, flow.knownByteCount)
        val (pcm, failure) = collect(flow)
        assertEquals(one, pcm.size.toLong())
        assertTrue(failure is AudioFileReadError.InvalidFile, "failure: $failure")
    }

    @Test
    fun singleFileStreamsWithItsExactLength() {
        val bytes = lameCbr()
        val expected = AudioFileReader.read(bytes, "one.mp3")
        val flow = AudioFileReader.stream(bytes, "one.mp3")
        assertEquals(expected.sizeInBytes, flow.knownByteCount)
        val (pcm, failure) = collect(flow)
        assertEquals(null, failure)
        assertContentEquals(expected.toByteArray(), pcm)
    }
}
