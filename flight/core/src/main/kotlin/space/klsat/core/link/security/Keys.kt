package space.klsat.core.link.security

import java.security.MessageDigest
import space.klsat.core.Json

/** Key lifecycle of 355.1 section 5.4.1.2 (no suspended or compromised state). */
enum class KeyState(val wire: String) {
    PRE_ACTIVE("pre-active"), ACTIVE("active"), DEACTIVATED("deactivated"), DESTROYED("destroyed");

    companion object {
        fun of(wire: String): KeyState? = entries.firstOrNull { it.wire == wire }
    }
}

/** Design: IDs 0 to 127 are master keys, from 128 session keys. */
const val FIRST_SESSION_KEY = 128

/** Deliberately not a data class: nothing generated may print the bytes. */
class Key(val id: Int, var state: KeyState, bytes: ByteArray) {
    internal var bytes: ByteArray = bytes.copyOf()
        private set

    val master: Boolean get() = id < FIRST_SESSION_KEY

    /** One way, and never in telemetry or a log. Identifies the key material, so IV use follows the bytes and not the ID. */
    internal val fingerprint: String = if (bytes.isEmpty()) "" else
        MessageDigest.getInstance("SHA-256").digest(bytes).toHex()

    internal fun sameBytes(other: Key) = MessageDigest.isEqual(bytes, other.bytes)

    internal fun destroy() {
        bytes.fill(0)
        bytes = ByteArray(0)
        state = KeyState.DESTROYED
    }

    override fun toString() = "Key(id=$id, state=${state.wire})"
}

class KeyStore {
    private val keys = sortedMapOf<Int, Key>()

    operator fun get(id: Int): Key? = keys[id]
    fun all(): List<Key> = keys.values.toList()
    internal fun put(key: Key) { keys[key.id] = key }
    internal fun clear() = keys.clear()

    fun isActive(id: Int?): Boolean = id != null && keys[id]?.state == KeyState.ACTIVE

    fun activate(id: Int): Boolean = move(id, KeyState.PRE_ACTIVE, KeyState.ACTIVE)
    fun deactivate(id: Int): Boolean = move(id, KeyState.ACTIVE, KeyState.DEACTIVATED)

    /** Not reachable by PDU: the baseline mode has no Key Destruction (355.1 D4.1). */
    fun destroy(id: Int): Boolean {
        val k = keys[id]?.takeIf { it.state == KeyState.DEACTIVATED } ?: return false
        k.destroy()
        return true
    }

    private fun move(id: Int, from: KeyState, to: KeyState): Boolean {
        val k = keys[id]?.takeIf { it.state == from } ?: return false
        k.state = to
        return true
    }
}

/** The first keys, from the training key file. */
class KeyFile(val keys: List<Key>, val publicTraining: Boolean) {
    /** The public training keys of one craft, so that no two craft start with the same key and IV. */
    fun forCraft(scid: Int) = KeyFile(keys.map {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update("KLGS-PUBLIC-TRAINING-KEY".toByteArray(Charsets.US_ASCII))
        digest.update(bytesOf(scid.toLong(), 2) + bytesOf(it.id.toLong(), 2))
        Key(it.id, it.state, digest.digest(it.bytes))
    }, publicTraining)

    override fun toString() = "KeyFile(ids=${keys.map { it.id }}, publicTraining=$publicTraining)"

    companion object {
        private val REQUIRED = listOf(1) + (128..133)

        /** Error messages never quote the text, which holds key bytes. */
        fun parse(text: String): KeyFile {
            fun bad(what: String): Nothing = throw IllegalArgumentException("key file: $what")
            val root = try {
                Json.parse(text) as? Map<*, *>
            } catch (e: Exception) {
                null
            } ?: bad("not a JSON object")
            if (root["format"] != "klgs-link-keys") bad("unknown format")
            if ((root["version"] as? Number)?.toInt() != 1) bad("unknown version")
            val keys = (root["keys"] as? List<*> ?: bad("no key list")).map { entry ->
                val m = entry as? Map<*, *> ?: bad("key entry")
                val id = (m["id"] as? Number)?.toInt()?.takeIf { it in 0..0xFFFF } ?: bad("key id")
                val state = (m["state"] as? String)?.let { KeyState.of(it) }
                    ?.takeIf { it != KeyState.DESTROYED } ?: bad("state of key $id")
                val kind = if (id < FIRST_SESSION_KEY) "master" else "session"
                if (m["kind"] != kind) bad("kind of key $id")
                if (id in REQUIRED && kind == "session" && state != KeyState.ACTIVE) bad("key $id is not active")
                val bytes = (m["hex"] as? String)?.let { hexOrNull(it) }
                    ?.takeIf { it.size == Crypto.KEY_BYTES } ?: bad("value of key $id")
                Key(id, state, bytes)
            }
            if (keys.map { it.id }.toSet().size != keys.size) bad("repeated key id")
            if (keys.indices.any { i -> (0 until i).any { keys[i].sameBytes(keys[it]) } }) bad("repeated key")
            val missing = REQUIRED - keys.map { it.id }.toSet()
            if (missing.isNotEmpty()) bad("missing keys $missing")
            return KeyFile(keys, root["publicTraining"] == true)
        }
    }
}

internal fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xFF) }

internal fun hexOrNull(s: String): ByteArray? {
    if (s.length % 2 != 0 || !s.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) return null
    return ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}

/** Big-endian unsigned field of up to 8 octets. */
internal fun ByteArray.uint(at: Int, octets: Int): Long {
    var v = 0L
    for (i in at until at + octets) v = (v shl 8) or (this[i].toLong() and 0xFF)
    return v
}

internal fun bytesOf(v: Long, octets: Int): ByteArray =
    ByteArray(octets) { val shift = 8 * (octets - 1 - it); if (shift > 56) 0 else (v ushr shift).toByte() }
