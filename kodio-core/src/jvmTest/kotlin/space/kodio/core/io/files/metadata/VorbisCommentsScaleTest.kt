package space.kodio.core.io.files.metadata

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTimedValue

/** Repeated Vorbis comment keys must join in linear time (JVM only: a wall-clock bound). */
class VorbisCommentsScaleTest {

    @Test
    fun manyRepeatsOfOneKeyJoinInLinearTime() {
        // About 3.2 MB of comment block (8 bytes per entry); a 16 MiB block holds 2M entries.
        val entries = 400_000
        val (tags, took) = measureTimedValue { vorbisCommentsToTags(List(entries) { "A" to "xy" }) }
        assertEquals(entries * 4 - 2, tags.raw.getValue("A").length)
        assertTrue(took < 3.seconds, "vorbisCommentsToTags took $took")
    }
}
