package space.kodio.core.io.files

/**
 * Speaker bitmasks shared by WAV (`dwChannelMask`) and Apple's `CHAN` chunk channel bitmap,
 * which use the same bit per speaker. Kodio's multichannel order is the WAV/FLAC order, i.e.
 * channels appear in ascending bit order of the standard mask for their count.
 */
internal object SpeakerMask {
    private const val BACK_LEFT = 0x10
    private const val BACK_RIGHT = 0x20
    private const val SIDE_LEFT = 0x200
    private const val SIDE_RIGHT = 0x400

    /** Standard mask for [channels] in Kodio's order (0 = no standard layout, e.g. above 7.1). */
    fun standard(channels: Int): Int = when (channels) {
        1 -> 0x4    // FC
        2 -> 0x3    // FL FR
        3 -> 0x7    // FL FR FC
        4 -> 0x33   // FL FR BL BR
        5 -> 0x37   // FL FR FC BL BR
        6 -> 0x3F   // FL FR FC LFE BL BR (5.1)
        7 -> 0x70F  // FL FR FC LFE BC SL SR (6.1)
        8 -> 0x63F  // FL FR FC LFE BL BR SL SR (7.1)
        else -> 0
    }

    /**
     * `true` if a file's [mask] lays its channels out the way Kodio assumes for [channels]:
     * unspecified (0), the standard mask, or the standard mask with side and back surrounds swapped
     * (for example 5.1 "side", 0x60F), which mixes identically.
     */
    fun matchesStandard(mask: Int, channels: Int): Boolean {
        if (mask == 0) return true
        val standard = standard(channels)
        return mask == standard || swapSideAndBack(mask) == standard
    }

    private fun swapSideAndBack(mask: Int): Int {
        var out = mask and (BACK_LEFT or BACK_RIGHT or SIDE_LEFT or SIDE_RIGHT).inv()
        if (mask and SIDE_LEFT != 0) out = out or BACK_LEFT
        if (mask and SIDE_RIGHT != 0) out = out or BACK_RIGHT
        if (mask and BACK_LEFT != 0) out = out or SIDE_LEFT
        if (mask and BACK_RIGHT != 0) out = out or SIDE_RIGHT
        return out
    }
}
