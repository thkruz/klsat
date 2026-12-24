package space.klsat.core.link

/** Frame Error Control Field of TM and TC frames (132.0 4.1.6, 232.0 4.1.4): x^16+x^12+x^5+1, preset to all ones. */
object Crc16 {
    fun compute(data: ByteArray, off: Int = 0, len: Int = data.size - off): Int {
        var crc = 0xFFFF
        for (i in off until off + len) {
            crc = crc xor ((data[i].toInt() and 0xFF) shl 8)
            repeat(8) { crc = if (crc and 0x8000 != 0) (crc shl 1) xor 0x1021 else crc shl 1 }
            crc = crc and 0xFFFF
        }
        return crc
    }
}
