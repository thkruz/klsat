package space.klsat.core.link

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull

internal fun hex(s: String) = s.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()

class CodingTest {
    @Test fun crcCheckValue() {
        assertEquals(0x29B1, Crc16.compute("123456789".toByteArray()))
        assertEquals(0x29B1, Crc16.compute("x123456789y".toByteArray(), 1, 9))
    }

    /** The first 40 bits printed in 131.0 10.4.3. */
    @Test fun tmRandomizerStartsAsTheBookPrintsIt() {
        assertContentEquals(hex("1C 71 B9 1B A9"), TmRandomizer.apply(ByteArray(5)))
        val data = Random(1).nextBytes(1275)
        assertContentEquals(data, TmRandomizer.apply(TmRandomizer.apply(data)))
    }

    /** Rows of the inverse matrix of 131.0 annex F, dual symbol z0..z7 to conventional u7..u0. */
    private val inverse = intArrayOf(0xC5, 0x42, 0x2E, 0xFD, 0xF0, 0x79, 0xAC, 0xCC)

    private fun conventional(z: Int) = (0 until 8).fold(0) { v, i -> if (z and (0x80 shr i) != 0) v xor inverse[i] else v }

    private fun times(a: Int, b: Int): Int {
        var x = a
        var r = 0
        for (i in 0 until 8) {
            if (b and (1 shl i) != 0) r = r xor x
            x = x shl 1
            if (x and 0x100 != 0) x = x xor 0x187
        }
        return r
    }

    private fun power(a: Int, n: Int) = (0 until n).fold(1) { v, _ -> times(v, a) }

    @Test fun annexFExamples() {
        assertEquals(0b00101010, conventional(0b10111001))
        assertEquals(0b01011001, conventional(0b11101000))
    }

    @Test fun reedSolomonCodewordsHaveZeroSyndromes() {
        val info = Random(2).nextBytes(1115)
        val block = ReedSolomon.encode(info)
        assertEquals(1275, block.size)
        assertContentEquals(info, block.copyOf(1115))
        val roots = (112..143).map { power(2, 11 * it % 255) }
        for (c in 0 until 5) for (root in roots) {
            var s = 0
            for (i in 0 until 255) s = times(s, root) xor conventional(block[i * 5 + c].toInt() and 0xFF)
            assertEquals(0, s, "codeword $c")
        }
    }

    @Test fun caduIsMarkerThenRandomizedCodeblock() {
        val frame = Random(3).nextBytes(1115)
        val cadu = Cadu.encode(frame)
        assertEquals(1279, cadu.size)
        assertContentEquals(hex("1ACFFC1D"), cadu.copyOf(4))
        assertContentEquals(ReedSolomon.encode(frame), TmRandomizer.apply(cadu.copyOfRange(4, cadu.size)))
    }

    /** Long division of the information bits, shifted by 7, by x^7+x^6+x^2+1. */
    private fun codeword(info: ByteArray): ByteArray {
        var r = java.math.BigInteger(1, info).shiftLeft(7)
        val g = java.math.BigInteger.valueOf(0b11000101)
        while (r.bitLength() > 7) r = r.xor(g.shiftLeft(r.bitLength() - 8))
        return info + (((r.toInt() xor 0x7F) shl 1).toByte())
    }

    /** The first octets of the Bit Transition Generator, from the 40 bits printed in 231.0 6.2. */
    private val btg = hex("FF 39 9E 5A 68")
    private val tail = hex("C5C5C5C5C5C5C579")
    private val plain = hex("01 23 45 67 89")
    private val sent = ByteArray(7) { if (it < 5) (plain[it].toInt() xor btg[it].toInt()).toByte() else 0x55 }
    private fun cltu(vararg words: ByteArray) = words.fold(hex("EB90")) { a, w -> a + w } + tail

    private fun flip(b: ByteArray, bit: Int) =
        b.copyOf().also { it[bit / 8] = (it[bit / 8].toInt() xor (0x80 ushr (bit % 8))).toByte() }

    @Test fun cltuDecodesAndDerandomizes() {
        val decoded = Cltu.decode(cltu(codeword(sent)))!!
        assertEquals(7, decoded.data.size)
        assertContentEquals(plain, decoded.data.copyOf(5))
        assertEquals(0, decoded.correctedBits)
    }

    @Test fun cltuCorrectsAnySingleBitOfACodeword() {
        val clean = cltu(codeword(sent))
        val expected = Cltu.decode(clean)!!.data
        for (bit in 0 until 63) {
            val d = Cltu.decode(flip(clean, 16 + bit))!!
            assertContentEquals(expected, d.data, "bit $bit")
            assertEquals(1, d.correctedBits)
        }
        assertEquals(0, Cltu.decode(flip(clean, 16 + 63))!!.correctedBits) // filler bit
        assertContentEquals(expected, Cltu.decode(flip(clean, 3))!!.data) // start sequence
        assertNull(Cltu.decode(flip(flip(clean, 3), 5)))
    }

    @Test fun cltuStopsAtTheFirstUncorrectableCodeword() {
        val word = codeword(sent)
        assertEquals(14, Cltu.decode(cltu(word, word))!!.data.size)
        assertEquals(7, Cltu.decode(cltu(word, flip(flip(word, 1), 9), word))!!.data.size)
        assertNull(Cltu.decode(cltu(flip(flip(word, 1), 9))))
        assertNull(Cltu.decode(cltu()))
        assertNull(Cltu.decode(ByteArray(0)))
        assertNull(Cltu.decode(hex("EB90 0102030405")))
        for (n in 0 until 10) assertNull(Cltu.decode(cltu(word).copyOf(n)))
    }
}
