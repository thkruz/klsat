package space.klsat.craft

import java.io.ByteArrayOutputStream

/** What a camera sees behind a closed cover: an evenly black grayscale JPEG of the camera's own size. */
object DarkPicture {
    fun jpeg(widthPx: Int, heightPx: Int): ByteArray {
        require(widthPx in 1..65535 && heightPx in 1..65535) { "impossible picture size" }
        val out = ByteArrayOutputStream()
        fun put(vararg b: Int) = b.forEach { out.write(it) }
        fun size(v: Int) = put(v shr 8, v and 0xFF)
        put(0xFF, 0xD8)
        // One quantization table, 16 everywhere.
        put(0xFF, 0xDB, 0, 67, 0); repeat(64) { put(16) }
        put(0xFF, 0xC0, 0, 11, 8); size(heightPx); size(widthPx); put(1, 1, 0x11, 0)
        // DC table: '0' = no change, '10' = a 7 bit change. AC table: '0' = end of block.
        put(0xFF, 0xC4, 0, 21, 0x00, 1, 1); repeat(14) { put(0) }; put(0, 7)
        put(0xFF, 0xC4, 0, 20, 0x10, 1); repeat(15) { put(0) }; put(0)
        put(0xFF, 0xDA, 0, 8, 1, 1, 0x00, 0, 63, 0)
        // The first block goes from middle gray to black (-64 x 16 / 8 = -128); every later one is the same, two zero bits.
        val blocks = ((widthPx + 7) / 8).toLong() * ((heightPx + 7) / 8)
        val bits = 10 + 2 * (blocks - 1)
        val data = ByteArray(((bits + 7) / 8).toInt()); data[0] = 0b10011111.toByte(); data[1] = 0b10000000.toByte()
        val spare = (data.size * 8L - bits).toInt()
        data[data.size - 1] = (data[data.size - 1].toInt() or ((1 shl spare) - 1)).toByte()
        out.write(data)
        put(0xFF, 0xD9)
        return out.toByteArray()
    }
}
