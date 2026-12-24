package space.klsat.core.link

/**
 * Systematic (255,223) Reed-Solomon encoder, E = 16, interleaving depth 5, symbols in the dual basis (131.0 section 5).
 * The craft only sends, so there is no decoder.
 */
object ReedSolomon {
    const val N = 255
    const val K = 223
    const val PARITY = N - K
    const val DEPTH = 5

    /** F(x) = x^8+x^7+x^2+x+1 (131.0 5.3.3). */
    private const val FIELD = 0x187
    private val exp = IntArray(510)
    private val log = IntArray(256)

    /** Rows of the matrix of 131.0 annex F, for conventional bits u7 down to u0. */
    private val ROWS = intArrayOf(0x8D, 0xEF, 0xEC, 0x86, 0xFA, 0x99, 0xAF, 0x7B)
    private val toDual = IntArray(256) { u ->
        (0 until 8).fold(0) { v, i -> if (u and (0x80 shr i) != 0) v xor ROWS[i] else v }
    }
    private val fromDual = IntArray(256).also { t -> for (u in 0 until 256) t[toDual[u]] = u }

    /** Coefficients of g(x), lowest degree first (131.0 5.3.4). */
    private val generator: IntArray

    init {
        var x = 1
        for (i in 0 until 255) {
            exp[i] = x; exp[i + 255] = x; log[x] = i
            x = x shl 1
            if (x and 0x100 != 0) x = x xor FIELD
        }
        var g = intArrayOf(1)
        for (j in 128 - PARITY / 2..127 + PARITY / 2) {
            val root = exp[11 * j % 255]
            val next = IntArray(g.size + 1)
            for (i in g.indices) {
                next[i] = next[i] xor mul(g[i], root)
                next[i + 1] = next[i + 1] xor g[i]
            }
            g = next
        }
        generator = g
    }

    private fun mul(a: Int, b: Int) = if (a == 0 || b == 0) 0 else exp[log[a] + log[b]]

    /** The codeblock: [info] (5 x 223 octets) followed by the 160 interleaved check symbols. */
    fun encode(info: ByteArray): ByteArray {
        require(info.size == K * DEPTH) { "Reed-Solomon needs ${K * DEPTH} octets, not ${info.size}" }
        val out = info.copyOf(N * DEPTH)
        for (c in 0 until DEPTH) {
            val rem = IntArray(PARITY) // highest degree first
            for (i in 0 until K) {
                val feedback = fromDual[info[i * DEPTH + c].toInt() and 0xFF] xor rem[0]
                for (j in 0 until PARITY - 1) rem[j] = rem[j + 1] xor mul(feedback, generator[PARITY - 1 - j])
                rem[PARITY - 1] = mul(feedback, generator[0])
            }
            for (j in 0 until PARITY) out[(K + j) * DEPTH + c] = toDual[rem[j]].toByte()
        }
        return out
    }
}
