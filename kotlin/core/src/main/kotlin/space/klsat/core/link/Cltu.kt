package space.klsat.core.link

/** The frame octets of one CLTU, fill included, and how many bits the BCH code corrected. */
class DecodedCltu(val data: ByteArray, val correctedBits: Int)

/** Receiving end of the CLTU with BCH(63,56) in single error correcting mode (231.0 sections 3, 5 and 6). */
object Cltu {
    private const val START = 0xEB90
    private const val INFO = 7
    private const val BLOCK = 8

    /** Remainder of information(x) * x^7 by g(x) = x^7+x^6+x^2+1 (3.3). */
    private fun parity(b: ByteArray, off: Int): Int {
        var r = 0
        for (i in off until off + INFO) for (bit in 7 downTo 0) {
            val feedback = ((b[i].toInt() ushr bit) xor (r ushr 6)) and 1
            r = (r shl 1) and 0x7F
            if (feedback != 0) r = r xor 0x45
        }
        return r
    }

    /** Syndrome of an error in each of the 63 code bits: 56 information bits, then 7 parity bits. */
    private val syndromes: Map<Int, Int> = (0 until 63).associate { bit ->
        val s = if (bit < 56) {
            parity(ByteArray(INFO).also { it[bit / 8] = (0x80 ushr (bit % 8)).toByte() }, 0)
        } else 0x40 ushr (bit - 56)
        s to bit
    }

    /** The Bit Transition Generator, h(x) = x^8+x^6+x^4+x^3+x^2+x+1, from all ones (6.2). */
    private fun derandomize(data: ByteArray) {
        var reg = 0xFF // bit 0 is the next output
        for (i in data.indices) {
            var v = 0
            repeat(8) {
                v = (v shl 1) or (reg and 1)
                val next = Integer.bitCount(reg and 0x5F) and 1
                reg = (reg ushr 1) or (next shl 7)
            }
            data[i] = (data[i].toInt() xor v).toByte()
        }
    }

    /** Null when there is no start sequence, or not one codeword after it decodes. */
    fun decode(bytes: ByteArray): DecodedCltu? {
        // One wrong bit in the start sequence is allowed in error correcting mode (table 5-2, note 1).
        var at = (0..bytes.size - 2).firstOrNull {
            val word = ((bytes[it].toInt() and 0xFF) shl 8) or (bytes[it + 1].toInt() and 0xFF)
            Integer.bitCount(word xor START) <= 1
        } ?: return null
        at += 2
        val out = ByteArray((bytes.size - at) / BLOCK * INFO)
        var length = 0
        var corrected = 0
        while (at + BLOCK <= bytes.size) {
            // Parity is sent complemented; the last bit is filler and carries nothing (3.2).
            val syndrome = parity(bytes, at) xor ((bytes[at + INFO].toInt().inv() ushr 1) and 0x7F)
            // The tail sequence is made to be uncorrectable, so it ends the loop here (5.2.4.1).
            val bad = if (syndrome == 0) -1 else syndromes[syndrome] ?: break
            bytes.copyInto(out, length, at, at + INFO)
            if (bad >= 0) {
                corrected++
                if (bad < 56) out[length + bad / 8] = (out[length + bad / 8].toInt() xor (0x80 ushr (bad % 8))).toByte()
            }
            length += INFO
            at += BLOCK
        }
        if (length == 0) return null
        val data = out.copyOf(length)
        derandomize(data) // after decoding, across the whole CLTU (6.3.3)
        return DecodedCltu(data, corrected)
    }
}
