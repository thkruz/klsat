package space.klsat.core.link.security

import java.security.GeneralSecurityException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** AES-256 as used by the SDLS baseline modes (355.0 annex E). */
object Crypto {
    const val KEY_BYTES = 32
    const val MAC_BYTES = 16
    const val IV_BYTES = 12

    private fun key(k: ByteArray): SecretKeySpec {
        require(k.size == KEY_BYTES) { "AES-256 key length" }
        return SecretKeySpec(k, "AES")
    }

    /** CMAC, NIST SP 800-38B section 6. */
    fun cmac(k: ByteArray, message: ByteArray): ByteArray {
        val aes = Cipher.getInstance("AES/ECB/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key(k)) }
        val k1 = double(aes.doFinal(ByteArray(16)))
        val full = message.isNotEmpty() && message.size % 16 == 0
        val blocks = if (message.isEmpty()) 1 else (message.size + 15) / 16
        val last = ByteArray(16)
        val tail = message.size - (blocks - 1) * 16
        message.copyInto(last, 0, (blocks - 1) * 16, message.size)
        if (!full) last[tail] = 0x80.toByte()
        val sub = if (full) k1 else double(k1)
        for (i in 0 until 16) last[i] = (last[i].toInt() xor sub[i].toInt()).toByte()
        var x = ByteArray(16)
        for (b in 0 until blocks) {
            for (i in 0 until 16) {
                val m = if (b == blocks - 1) last[i] else message[b * 16 + i]
                x[i] = (x[i].toInt() xor m.toInt()).toByte()
            }
            x = aes.doFinal(x)
        }
        return x
    }

    /** Multiplication by x in GF(2^128), the subkey step of SP 800-38B section 6.1. */
    private fun double(v: ByteArray): ByteArray {
        val out = ByteArray(16)
        for (i in 0 until 16) {
            val carry = if (i < 15) (v[i + 1].toInt() and 0x80) ushr 7 else 0
            out[i] = ((v[i].toInt() shl 1) or carry).toByte()
        }
        if (v[0].toInt() and 0x80 != 0) out[15] = (out[15].toInt() xor 0x87).toByte()
        return out
    }

    private fun gcm(mode: Int, k: ByteArray, iv: ByteArray, aad: ByteArray): Cipher {
        require(iv.size == IV_BYTES) { "IV length" }
        return Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, key(k), GCMParameterSpec(MAC_BYTES * 8, iv))
            if (aad.isNotEmpty()) updateAAD(aad)
        }
    }

    /** Ciphertext followed by the 128-bit tag. */
    fun gcmSeal(k: ByteArray, iv: ByteArray, plain: ByteArray, aad: ByteArray = ByteArray(0)): ByteArray =
        gcm(Cipher.ENCRYPT_MODE, k, iv, aad).doFinal(plain)

    /** Null if the tag does not verify. */
    fun gcmOpen(k: ByteArray, iv: ByteArray, sealed: ByteArray, aad: ByteArray = ByteArray(0)): ByteArray? =
        try {
            gcm(Cipher.DECRYPT_MODE, k, iv, aad).doFinal(sealed)
        } catch (e: GeneralSecurityException) {
            null
        }
}
