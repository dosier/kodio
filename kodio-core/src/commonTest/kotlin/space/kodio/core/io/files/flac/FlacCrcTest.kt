package space.kodio.core.io.files.flac

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

class FlacCrcTest {

    /** Bit-at-a-time CRC-16 (poly 0x8005, MSB first, init 0) straight from RFC 9639. */
    private fun referenceCrc16(bytes: ByteArray, from: Int, to: Int): Int {
        var crc = 0
        for (i in from until to) {
            crc = crc xor ((bytes[i].toInt() and 0xFF) shl 8)
            repeat(8) { crc = if (crc and 0x8000 != 0) ((crc shl 1) xor 0x8005) and 0xFFFF else (crc shl 1) and 0xFFFF }
        }
        return crc
    }

    private fun referenceCrc8(bytes: ByteArray, from: Int, to: Int): Int {
        var crc = 0
        for (i in from until to) {
            crc = crc xor (bytes[i].toInt() and 0xFF)
            repeat(8) { crc = if (crc and 0x80 != 0) ((crc shl 1) xor 0x07) and 0xFF else (crc shl 1) and 0xFF }
        }
        return crc
    }

    @Test
    fun tableCrcsMatchBitwiseReference() {
        val random = Random(9639)
        val bytes = random.nextBytes(1100)
        for (length in 0..1000) {
            val from = random.nextInt(0, 8) // unaligned starts
            assertEquals(referenceCrc16(bytes, from, from + length), crc16(bytes, from, from + length), "crc16 len=$length from=$from")
            assertEquals(referenceCrc8(bytes, from, from + length), crc8(bytes, from, from + length), "crc8 len=$length from=$from")
        }
    }

    @Test
    fun knownCheckValues() {
        // CRC catalogue check values for "123456789": CRC-16/UMTS (FLAC) 0xFEE8, CRC-8/SMBUS 0xF4.
        val check = "123456789".encodeToByteArray()
        assertEquals(0xFEE8, crc16(check, 0, check.size))
        assertEquals(0xF4, crc8(check, 0, check.size))
    }
}
