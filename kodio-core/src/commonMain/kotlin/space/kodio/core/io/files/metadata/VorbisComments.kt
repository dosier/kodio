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
    val raw = LinkedHashMap<String, String>()
    for ((key, value) in comments) {
        val text = value.trim()
        if (text.isEmpty()) continue
        val normalized = key.uppercase()
        raw[normalized] = raw[normalized]?.let { "$it; $text" } ?: text
    }
    if (raw.isEmpty()) return AudioTags.Empty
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
