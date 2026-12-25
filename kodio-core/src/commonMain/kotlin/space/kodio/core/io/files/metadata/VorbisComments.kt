package space.kodio.core.io.files.metadata

import space.kodio.core.io.files.mp3.id3.parseTrackNumber
import space.kodio.core.io.files.mp3.id3.parseYear

/**
 * Maps Vorbis comment `KEY=value` pairs (used by FLAC, and by Ogg Vorbis/Opus) to [AudioTags].
 *
 * Keys are case-insensitive and normalized to upper case in [AudioTags.raw].
 * Repeated keys (for example several `ARTIST` entries) are joined with `"; "`.
 */
internal fun vorbisCommentsToTags(comments: List<Pair<String, String>>): AudioTags {
    if (comments.isEmpty()) return AudioTags.Empty
    // Joined once at the end: appending to the joined string per entry would copy it every time,
    // quadratic in the entries of one key (a 16 MiB comment block holds millions).
    val values = LinkedHashMap<String, MutableList<String>>()
    for ((key, value) in comments) {
        val text = value.trim()
        if (text.isEmpty()) continue
        values.getOrPut(key.uppercase()) { ArrayList(1) } += text
    }
    if (values.isEmpty()) return AudioTags.Empty
    val raw = values.mapValuesTo(LinkedHashMap(values.size)) { it.value.joinToString("; ") }
    return AudioTags(
        title = raw["TITLE"],
        artist = raw["ARTIST"] ?: raw["ALBUMARTIST"],
        album = raw["ALBUM"],
        trackNumber = raw["TRACKNUMBER"]?.let(::parseTrackNumber),
        year = (raw["DATE"] ?: raw["YEAR"])?.let(::parseYear),
        genre = raw["GENRE"],
        comment = raw["COMMENT"] ?: raw["DESCRIPTION"],
        raw = raw,
    )
}
