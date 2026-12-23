package space.klsat.core.files

/** Checksum type identifiers (727.0 4.2.2). Only these two are available here. */
object ChecksumType { const val MODULAR = 0; const val NONE = 15 }

/**
 * The modular checksum (727.0 4.2.5): the sum, modulo 2^32, of the file's 4-octet words, aligned from the start of
 * the file. Pieces may be added in any order, each at its own offset; a short last word counts as zero filled.
 */
class ModularChecksum {
    private var sum = 0

    val value: Long get() = sum.toLong() and 0xFFFFFFFFL

    fun add(offset: Long, data: ByteArray, from: Int = 0, length: Int = data.size - from) {
        for (i in 0 until length) {
            val shift = 24 - 8 * ((offset + i).toInt() and 3)
            sum += (data[from + i].toInt() and 0xFF) shl shift
        }
    }
}
