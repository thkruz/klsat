package space.klsat.core.link

/** The 131071-bit pseudo-randomizer, h(x) = x^17+x^14+1 (131.0 10.4.1), restarted at every codeblock. */
object TmRandomizer {
    /** The register preset 11000111000111000 of 10.4.3, in the order its bits leave the register. */
    private const val SEED = "00011100011100011"

    private var sequence = ByteArray(0)

    @Synchronized
    private fun sequence(octets: Int): ByteArray {
        if (sequence.size >= octets) return sequence
        val bits = IntArray(octets * 8)
        for (i in bits.indices) bits[i] = if (i < SEED.length) SEED[i] - '0' else bits[i - 3] xor bits[i - 17]
        sequence = ByteArray(octets) { o -> (0 until 8).fold(0) { v, b -> (v shl 1) or bits[o * 8 + b] }.toByte() }
        return sequence
    }

    /** Randomizes, or derandomizes, [data]; the input is not changed. */
    fun apply(data: ByteArray): ByteArray {
        val s = sequence(data.size)
        return ByteArray(data.size) { (data[it].toInt() xor s[it].toInt()).toByte() }
    }
}
