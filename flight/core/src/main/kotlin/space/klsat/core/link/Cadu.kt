package space.klsat.core.link

/** Channel access data unit: sync marker, then the randomized Reed-Solomon codeblock (131.0 sections 9 and 10). */
object Cadu {
    private val ASM = byteArrayOf(0x1A, 0xCF.toByte(), 0xFC.toByte(), 0x1D)
    const val LENGTH = 4 + ReedSolomon.N * ReedSolomon.DEPTH

    fun encode(frame: ByteArray): ByteArray = ASM + TmRandomizer.apply(ReedSolomon.encode(frame))
}
