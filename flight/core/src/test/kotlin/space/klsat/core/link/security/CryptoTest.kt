package space.klsat.core.link.security

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull

class CryptoTest {
    private val key = hex("603deb1015ca71be2b73aef0857d77811f352c073b6108d72d9810a30914dff4")
    private val message = hex(
        "6bc1bee22e409f96e93d7e117393172aae2d8a571e03ac9c9eb76fac45af8e51" +
            "30c81c46a35ce411e5fbc1191a0a52eff69f2445df4f9b17ad2b417be66c3710",
    )

    /** NIST SP 800-38B appendix D.3, AES-256: message lengths 0, 16, 40 and 64 octets. */
    @Test
    fun cmacExamples() {
        for ((length, tag) in listOf(
            0 to "028962f61b7bf89efc6b551f4667d983",
            16 to "28a7023f452e8f82bd4bf28d8c37c35c",
            40 to "aaf3d8f1de5640c232f5b169b9c911e6",
            64 to "e1992190549f6ed5696a2c056c315410",
        )) {
            assertEquals(tag, Crypto.cmac(key, message.copyOf(length)).toHex(), "length $length")
        }
    }

    /** Test cases 13 and 14 of the GCM specification (McGrew and Viega): zero key and IV. */
    @Test
    fun gcmExamples() {
        val zero = ByteArray(32)
        val iv = ByteArray(12)
        assertEquals("530f8afbc74536b9a963b4f1c4cb738b", Crypto.gcmSeal(zero, iv, ByteArray(0)).toHex())
        val sealed = Crypto.gcmSeal(zero, iv, ByteArray(16))
        assertEquals("cea7403d4d606b6e074ec5d3baf39d18d0d1c8a799996bf0265b98b5d48ab919", sealed.toHex())
        assertContentEquals(ByteArray(16), Crypto.gcmOpen(zero, iv, sealed))
        sealed[0] = (sealed[0].toInt() xor 1).toByte()
        assertNull(Crypto.gcmOpen(zero, iv, sealed))
    }
}
