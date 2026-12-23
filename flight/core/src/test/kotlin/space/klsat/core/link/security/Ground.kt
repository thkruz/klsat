package space.klsat.core.link.security

import space.klsat.core.KeyValueStore

fun hex(s: String): ByteArray = hexOrNull(s.replace(" ", ""))!!

const val SCID = 0x0A1

class MemoryStore : KeyValueStore {
    val map = mutableMapOf<String, String>()
    var writes = 0
    var fails = false
    override fun getString(key: String): String? = map[key]
    override fun putString(key: String, value: String) { writes++; if (fails) error("disk"); map[key] = value }
}

/** Keys made for these tests: every octet of a key is its ID. */
fun testKey(id: Int): ByteArray = ByteArray(32) { id.toByte() }

fun testKeyText(ids: List<Int> = listOf(1) + (128..133), octet: (Int) -> Int = { it }): String {
    val keys = ids.joinToString(",") {
        val kind = if (it < 128) "master" else "session"
        """{"id":$it,"kind":"$kind","state":"active","hex":"${testKey(octet(it)).toHex()}"}"""
    }
    return """{"format":"klgs-link-keys","version":1,"publicTraining":true,"keys":[$keys]}"""
}

val testKeys: KeyFile get() = KeyFile.parse(testKeyText())

/** A TC frame as the ground would protect it, built by hand (355.0 sections 4.1 and 4.2.2.6.2). */
fun tcFrame(spi: Int, key: ByteArray, number: Long, data: ByteArray = byteArrayOf(1, 2, 3), vcid: Int = 0, mapId: Int = 0): ByteArray {
    val length = 5 + 1 + 6 + data.size + 16 + 2 - 1
    val primary = byteArrayOf(0, SCID.toByte(), ((vcid shl 2) or (length ushr 8)).toByte(), length.toByte(), 9)
    val rest = byteArrayOf((0xC0 or mapId).toByte()) + bytesOf(spi.toLong(), 2) + bytesOf(number, 4) + data
    val masked = byteArrayOf(0, 0, (vcid shl 2).toByte(), 0, 0) + rest
    return primary + rest + Crypto.cmac(key, masked)
}

fun tmHeader(vcid: Int): ByteArray = byteArrayOf(0x0A, (0x11 or (vcid shl 1)).toByte(), 7, 7, 0x18, 0)

/** A command PDU: tag, length in bits, data. */
fun pdu(tag: Int, data: ByteArray = ByteArray(0)): ByteArray =
    byteArrayOf(tag.toByte()) + bytesOf(data.size * 8L, 2) + data

fun u16(v: Int): ByteArray = bytesOf(v.toLong(), 2)

/** 355.1 figure D-1: master key ID, IV, encrypted (key ID, key) pairs, MAC. */
fun otar(vararg ids: Int, material: Int = 40, master: Int = 1): ByteArray {
    var block = ByteArray(0)
    for (id in ids) block += u16(id) + testKey(material + id - 134)
    val iv = ByteArray(12) { 3 }
    return pdu(0x01, u16(master) + iv + Crypto.gcmSeal(testKey(1), iv, block))
}
