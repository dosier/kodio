package space.kodio.core.io.files.flac

import kotlinx.io.Buffer
import kotlinx.io.EOFException
import kotlinx.io.Source
import kotlinx.io.readByteArray

/**
 * Parsed FLAC STREAMINFO block (RFC 9639 §8.2).
 *
 * [totalSamples] is the number of inter-channel samples (per channel); 0 means unknown.
 * [md5] is the MD5 of the unencoded audio, or null when the encoder left it zeroed.
 */
internal class FlacStreamInfo(
    val minBlockSize: Int,
    val maxBlockSize: Int,
    val minFrameSize: Int,
    val maxFrameSize: Int,
    val sampleRate: Int,
    val channels: Int,
    val bitsPerSample: Int,
    val totalSamples: Long,
    val md5: ByteArray?,
)

/**
 * Everything in a FLAC file before the first audio frame.
 *
 * [comments] holds Vorbis comment `KEY=value` pairs in file order (keys kept as written).
 */
internal class FlacStreamHeader(
    val streamInfo: FlacStreamInfo,
    val comments: List<Pair<String, String>>,
    val firstFrameOffset: Int,
)

private const val BLOCK_STREAMINFO = 0
private const val BLOCK_VORBIS_COMMENT = 4
private const val STREAMINFO_LENGTH = 34

internal val FLAC_MAGIC = byteArrayOf(0x66, 0x4C, 0x61, 0x43) // "fLaC"

internal fun isFlacMagic(bytes: ByteArray, offset: Int = 0): Boolean {
    if (offset < 0 || bytes.size - offset < FLAC_MAGIC.size) return false
    for (i in FLAC_MAGIC.indices) {
        if (bytes[offset + i] != FLAC_MAGIC[i]) return false
    }
    return true
}

/**
 * Finds the `fLaC` marker, skipping a leading ID3v2 tag if present
 * (some taggers prepend one even though FLAC does not define it).
 */
internal fun findFlacMarker(bytes: ByteArray): Int {
    var offset = 0
    if (bytes.size >= 10 &&
        bytes[0] == 'I'.code.toByte() && bytes[1] == 'D'.code.toByte() && bytes[2] == '3'.code.toByte()
    ) {
        val flags = bytes[5].toInt() and 0xFF
        val size = ((bytes[6].toInt() and 0x7F) shl 21) or
            ((bytes[7].toInt() and 0x7F) shl 14) or
            ((bytes[8].toInt() and 0x7F) shl 7) or
            (bytes[9].toInt() and 0x7F)
        offset = 10 + size + if (flags and 0x10 != 0) 10 else 0
    }
    if (!isFlacMagic(bytes, offset)) {
        throw FlacFormatException("Missing fLaC stream marker")
    }
    return offset
}

internal fun parseFlacStreamHeader(bytes: ByteArray): FlacStreamHeader {
    var pos = findFlacMarker(bytes) + FLAC_MAGIC.size
    var streamInfo: FlacStreamInfo? = null
    var comments: List<Pair<String, String>> = emptyList()

    var isLast = false
    while (!isLast) {
        if (pos + 4 > bytes.size) throw FlacFormatException("Truncated FLAC metadata block header")
        val header = bytes[pos].toInt() and 0xFF
        isLast = header and 0x80 != 0
        val type = header and 0x7F
        val length = ((bytes[pos + 1].toInt() and 0xFF) shl 16) or
            ((bytes[pos + 2].toInt() and 0xFF) shl 8) or
            (bytes[pos + 3].toInt() and 0xFF)
        pos += 4
        if (pos + length > bytes.size) throw FlacFormatException("Truncated FLAC metadata block (type $type)")

        when (type) {
            BLOCK_STREAMINFO -> {
                if (streamInfo != null) throw FlacFormatException("Duplicate STREAMINFO block")
                if (length < STREAMINFO_LENGTH) throw FlacFormatException("STREAMINFO block too short")
                streamInfo = parseStreamInfo(bytes, pos)
            }
            BLOCK_VORBIS_COMMENT -> comments = parseVorbisCommentBlock(bytes, pos, length)
            127 -> throw FlacFormatException("Invalid FLAC metadata block type 127")
            else -> Unit // PADDING, APPLICATION, SEEKTABLE, CUESHEET, PICTURE: not needed
        }
        if (streamInfo == null) throw FlacFormatException("First FLAC metadata block must be STREAMINFO")
        pos += length
    }

    return FlacStreamHeader(
        streamInfo = streamInfo ?: throw FlacFormatException("Missing STREAMINFO block"),
        comments = comments,
        firstFrameOffset = pos,
    )
}

/**
 * Reads everything before the first audio frame from [source] (positioned at the start of the
 * file) and parses it with [parseFlacStreamHeader], so both entry points accept and reject the
 * same files. Afterwards [source] is positioned at the first frame.
 *
 * Only STREAMINFO and the last Vorbis comment block (the one the parser keeps) are held in
 * memory: a leading ID3v2 tag and every other metadata block (pictures, padding, ...; up to
 * 16 MiB each) are skipped. The parser is given those two blocks, then the block that ends the
 * walk: an empty last block, or the first block it would reject, which no skipped block can be
 * before. [FlacStreamHeader.firstFrameOffset] is the real offset.
 *
 * @throws FlacFormatException as soon as the metadata passes 2 GiB, so a [source] that never
 *   ends cannot keep the walk going.
 */
internal fun readFlacStreamHeader(source: Source): FlacStreamHeader {
    var offset = 0L // bytes consumed from source

    /** Skips [n] bytes of [source] without holding them; false if it ends first. */
    fun skip(n: Long): Boolean = try {
        source.skip(n)
        offset += n
        true
    } catch (_: EOFException) {
        false
    }

    /** Reads [n] bytes into [to]; false if [source] ends first. */
    fun read(to: Buffer, n: Long): Boolean {
        if (!source.request(n)) return false
        source.readTo(to, n)
        offset += n
        return true
    }

    if (source.request(10) && source.peek().readByteArray(3).contentEquals(ID3_MAGIC)) {
        val tag = source.readByteArray(10)
        offset = 10
        val size = ((tag[6].toInt() and 0x7F) shl 21) or ((tag[7].toInt() and 0x7F) shl 14) or
            ((tag[8].toInt() and 0x7F) shl 7) or (tag[9].toInt() and 0x7F)
        if (!skip(size + if (tag[5].toInt() and 0x10 != 0) 10L else 0L)) {
            throw FlacFormatException("Missing fLaC stream marker") // as findFlacMarker
        }
    }

    val head = Buffer() // "fLaC" and STREAMINFO
    var comments: Buffer? = null // the last Vorbis comment block
    val end = Buffer() // the block that ends the walk
    if (read(head, FLAC_MAGIC.size.toLong()) && isFlacMagic(head.peek().readByteArray())) {
        var first = true
        while (true) {
            if (offset > Int.MAX_VALUE) throw metadataTooLarge()
            if (!source.request(4)) {
                end.transferFrom(source) // a cut-off block header
                break
            }
            val blockHeader = source.readByteArray(4)
            offset += 4
            val isLast = blockHeader[0].toInt() and 0x80 != 0
            val type = blockHeader[0].toInt() and 0x7F
            val length = ((blockHeader[1].toInt() and 0xFF) shl 16) or
                ((blockHeader[2].toInt() and 0xFF) shl 8) or (blockHeader[3].toInt() and 0xFF)
            val isStreamInfo = type == BLOCK_STREAMINFO
            // The same checks as the parser, in its order: a cut-off body first, then the type.
            val rejected = type == 127 || first != isStreamInfo || (isStreamInfo && length < STREAMINFO_LENGTH)
            val kept = when {
                isStreamInfo -> minOf(length, STREAMINFO_LENGTH) // all the parser reads of it
                type == BLOCK_VORBIS_COMMENT -> length
                else -> 0
            }
            val body = Buffer()
            if (!read(body, kept.toLong()) || !skip((length - kept).toLong())) {
                end.write(blockHeader) // the parser finds the body cut off
                break
            }
            // Kept blocks are not last (an empty last block ends the walk) and hold only [kept].
            val keptHeader = byteArrayOf(type.toByte(), (kept ushr 16).toByte(), (kept ushr 8).toByte(), kept.toByte())
            if (rejected) {
                end.write(keptHeader)
                end.transferFrom(body)
                break
            }
            when (type) {
                BLOCK_STREAMINFO -> head.apply { write(keptHeader); transferFrom(body) }
                BLOCK_VORBIS_COMMENT -> comments = Buffer().apply { write(keptHeader); transferFrom(body) }
            }
            if (isLast) {
                end.write(byteArrayOf(0x81.toByte(), 0, 0, 0)) // empty last PADDING block
                break
            }
            first = false
        }
    }
    comments?.transferTo(head)
    end.transferTo(head)
    val parsed = parseFlacStreamHeader(head.readByteArray())
    if (offset > Int.MAX_VALUE) throw metadataTooLarge()
    return FlacStreamHeader(parsed.streamInfo, parsed.comments, firstFrameOffset = offset.toInt())
}

private fun metadataTooLarge() = FlacFormatException("FLAC metadata is larger than 2 GiB")

private val ID3_MAGIC = byteArrayOf(0x49, 0x44, 0x33) // "ID3"

private fun parseStreamInfo(bytes: ByteArray, offset: Int): FlacStreamInfo {
    val reader = FlacBitReader(bytes, offset, offset + STREAMINFO_LENGTH)
    val minBlock = reader.readInt(16)
    val maxBlock = reader.readInt(16)
    val minFrame = reader.readInt(24)
    val maxFrame = reader.readInt(24)
    val sampleRate = reader.readInt(20)
    val channels = reader.readInt(3) + 1
    val bps = reader.readInt(5) + 1
    val totalSamples = reader.readUInt(36)
    val md5 = bytes.copyOfRange(offset + 18, offset + 34)

    if (sampleRate == 0) throw FlacFormatException("STREAMINFO sample rate is 0")
    if (bps < 4) throw FlacFormatException("Unsupported FLAC bit depth: $bps")
    if (minBlock < 16 || maxBlock < minBlock) {
        throw FlacFormatException("Invalid STREAMINFO block sizes: min=$minBlock max=$maxBlock")
    }

    return FlacStreamInfo(
        minBlockSize = minBlock,
        maxBlockSize = maxBlock,
        minFrameSize = minFrame,
        maxFrameSize = maxFrame,
        sampleRate = sampleRate,
        channels = channels,
        bitsPerSample = bps,
        totalSamples = totalSamples,
        md5 = md5.takeIf { digest -> digest.any { it != 0.toByte() } },
    )
}

/** Vorbis comment block: little-endian lengths, UTF-8 `KEY=value` entries. */
private fun parseVorbisCommentBlock(
    bytes: ByteArray,
    offset: Int,
    length: Int,
): List<Pair<String, String>> {
    val end = offset + length
    var pos = offset

    fun readLength(): Int? {
        if (pos + 4 > end) return null
        val value = (bytes[pos].toLong() and 0xFF) or
            ((bytes[pos + 1].toLong() and 0xFF) shl 8) or
            ((bytes[pos + 2].toLong() and 0xFF) shl 16) or
            ((bytes[pos + 3].toLong() and 0xFF) shl 24)
        pos += 4
        return if (value > end - pos) null else value.toInt()
    }

    val vendorLength = readLength() ?: return emptyList()
    pos += vendorLength // the encoder name: not needed

    val count = readLength() ?: return emptyList()
    val comments = ArrayList<Pair<String, String>>(minOf(count, 256))
    repeat(count) {
        val entryLength = readLength() ?: return comments
        val entry = bytes.decodeToString(pos, pos + entryLength)
        pos += entryLength
        val eq = entry.indexOf('=')
        if (eq > 0) comments += entry.substring(0, eq) to entry.substring(eq + 1)
    }
    return comments
}
