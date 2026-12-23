package space.klsat.core.link.security

import java.security.MessageDigest
import java.security.SecureRandom
import space.klsat.core.Json
import space.klsat.core.KeyValueStore
import space.klsat.core.link.LINK_STATE

enum class FrameStatus { OK, BAD_SPI, BAD_MAC, BAD_SEQUENCE }

/**
 * [data] is the frame data field, only when [status] is OK. [stored] false: the sequence number is not on disk, so after
 * a restart the craft would take the same frame again.
 */
class TcResult(val status: FrameStatus, val spi: Int, val sequence: Long, val data: ByteArray?, val stored: Boolean = true)

class SecurityEvent(val code: Int, val spi: Int, val number: Long) {
    companion object {
        const val BAD_SPI = 1
        const val BAD_MAC = 2
        const val BAD_SEQUENCE = 3
        const val PROCEDURE_REFUSED = 4
    }
}

/** TM counters are saved this far ahead (design section 4). */
const val TM_SAVE_AHEAD = 4096L
internal const val MAX_TC_NUMBER = 0xFFFF_FFFFL

/** A number may be set only in the lower half of its range, so that an association never runs out at once. */
internal const val MAX_TC_SET = MAX_TC_NUMBER / 2
internal const val MAX_TM_SET = (1L shl 61) - 1
internal const val LOG_CAPACITY = 64
private const val STORE_KEY = LINK_STATE
private const val STATE_VERSION = 2

private val UPLINK_SPIS = setOf(1, 2, 4)
private val UPLINK_KEYS = 128..130
private val DOWNLINK_KEYS = 131..133

private const val TC_PRIMARY = 5
private const val TC_SECURITY_HEADER = 6 // SPI 2, sequence number 4 (355.0 E2.2)
private const val TC_DATA_AT = TC_PRIMARY + 1 + TC_SECURITY_HEADER
private const val TM_PRIMARY = 6
private const val TM_SECURITY_HEADER = 14 // SPI 2, IV 12 (355.0 E1.2)

/**
 * The craft's side of SDLS (355.0 baseline modes) and its extended procedures (355.1).
 * Not thread safe: call it from the core's own thread.
 */
class LinkSecurity(
    val scid: Int,
    private val store: KeyValueStore,
    private val firstKeys: KeyFile,
    internal val random: (Int) -> ByteArray = { n -> ByteArray(n).also { SecureRandom().nextBytes(it) } },
) {
    val keys = KeyStore()
    internal val table = sortedMapOf<Int, SecurityAssociation>()
    internal val log = ArrayDeque<SecurityEvent>()

    /** So that SA status can still report the delete. */
    internal val deletedSpis = mutableSetOf<Int>()

    /** Highest IV counter that may have been used, per key material. Kept across resets. */
    private val ivBounds = mutableMapOf<String, Long>()
    private val ivUsed = mutableMapOf<String, Long>()
    internal var startCounter = 0L

    /** Highest TC number ever taken with each key, by fingerprint. Kept across resets. */
    private val tcPeaks = sortedMapOf<String, Long>()

    /** Fingerprints of all keys ever held, also of replaced and destroyed ones. */
    private val held = sortedSetOf<String>()

    /** The saved numbers belong to other key bytes than the saved keys: nothing is protected or accepted until [reset]. */
    var blocked = false
        private set

    var trainingKeys = false
        private set
    var alarm = false
        internal set
    private var badSequence = false
    private var badMac = false
    private var badSa = false
    private var lastSpi = 0
    private var lastNumber = 0L

    /** Why the last extended procedure PDU was refused, or null. */
    /** The saved state could not be read; [blocked] is set too. */
    var damaged = false
        private set

    private var unsaved = false

    /** The store holds a state, be it an old one. */
    internal var stored = false
        private set

    var lastRefusal: String? = null
        internal set

    init {
        val saved = store.getString(STORE_KEY)
        if (saved == null) {
            install(firstKeys, emptyMap())
            save()
        } else {
            stored = true
            restore(saved)
        }
    }

    fun associations(): List<SecurityAssociation> = table.values.toList()
    fun association(spi: Int): SecurityAssociation? = table[spi]
    fun events(): List<SecurityEvent> = log.toList()

    /** The next TC number of each uplink SA. */
    fun nextTcNumbers(): Map<Int, Long> = table.values.filter { it.uplink }.associate { it.spi to it.sequence + 1 }

    internal fun wasHeld(key: Key) = key.fingerprint in held
    internal fun hold(key: Key) { keys.put(key); held.add(key.fingerprint) }

    /** Highest IV number that this key may have been used with. */
    internal fun lastIv(key: Key?): Long = key?.let { ivUsed[it.fingerprint] } ?: 0L

    /**
     * First keys and SAs again. [tcNumbersFrom] has the first number that each uplink SPI takes. With a new key that
     * number counts; with one that the craft had before, a number that is not past the old ones is raised to that.
     * TM keys must be new, because the IVs of an old one may be used up. A refused reset throws
     * [IllegalArgumentException], one that could not be stored [IllegalStateException], and both change nothing.
     */
    fun reset(freshKeys: KeyFile, tcNumbersFrom: Map<Int, Long>) {
        val missing = UPLINK_SPIS - tcNumbersFrom.keys
        require(missing.isEmpty()) { "no TC number for SPI $missing" }
        require(tcNumbersFrom.values.all { it in 1..MAX_TC_SET }) { "TC number range" }
        for (key in freshKeys.keys) when (key.id) {
            in DOWNLINK_KEYS -> require(!wasHeld(key)) { "TM key ${key.id} is not new" }
            in UPLINK_KEYS -> {
                // With a damaged state nobody knows what was taken with an old key.
                require(!damaged || !wasHeld(key)) { "TC key ${key.id} is not new, and the saved numbers are damaged" }
                require((tcPeaks[key.fingerprint] ?: 0L) < MAX_TC_SET) { "TC key ${key.id} is used up, it needs a new one" }
            }
        }
        val undo = snapshot()
        install(freshKeys, tcNumbersFrom)
        blocked = false
        damaged = false
        alarm = false
        badSequence = false
        badMac = false
        badSa = false
        lastSpi = 0
        lastNumber = 0
        lastRefusal = null
        if (!save()) {
            undo()
            throw IllegalStateException("the new state could not be stored")
        }
    }

    /** What a reset replaces. The keys and SAs of [install] are new objects, so the old ones are still whole. */
    private fun snapshot(): () -> Unit {
        val oldKeys = keys.all(); val oldTable = table.toMap(); val oldDeleted = deletedSpis.toSet(); val oldHeld = held.toSet()
        val oldPeaks = tcPeaks.toMap(); val numbers = listOf(startCounter, lastNumber); val spi = lastSpi
        val flags = listOf(trainingKeys, blocked, damaged, alarm, badSequence, badMac, badSa)
        return {
            keys.clear(); oldKeys.forEach(keys::put)
            table.clear(); table.putAll(oldTable)
            deletedSpis.clear(); deletedSpis.addAll(oldDeleted)
            held.clear(); held.addAll(oldHeld)
            tcPeaks.clear(); tcPeaks.putAll(oldPeaks)
            startCounter = numbers[0]; lastNumber = numbers[1]; lastSpi = spi
            trainingKeys = flags[0]; blocked = flags[1]; damaged = flags[2]; alarm = flags[3]
            badSequence = flags[4]; badMac = flags[5]; badSa = flags[6]
        }
    }

    private fun install(file: KeyFile, tcFrom: Map<Int, Long>) {
        keys.clear()
        for (k in file.keys) hold(Key(k.id, k.state, k.bytes))
        trainingKeys = file.publicTraining
        table.clear()
        deletedSpis.clear()
        startCounter = 0
        fun add(spi: Int, uplink: Boolean, keyId: Int?, vcid: Int, mapId: Int) {
            val sa = SecurityAssociation(spi, uplink)
            if (keyId != null) {
                if (uplink) sa.sequence = maxOf((tcFrom[spi] ?: 1L) - 1, tcPeaks[keys[keyId]!!.fingerprint] ?: 0L)
                sa.keyId = keyId
                sa.keyPrint = keys[keyId]!!.fingerprint
                sa.state = SaState.OPERATIONAL
                sa.channels = listOf(channelId(scid, vcid, mapId))
                sa.startOrder = ++startCounter
            }
            table[spi] = sa
        }
        add(1, true, 128, 0, 0)
        add(2, true, 129, 0, 1)
        add(4, true, 130, 1, 0)
        for (spi in listOf(11, 12, 14)) add(spi, true, null, 0, 0)
        add(17, false, 131, 0, 0)
        add(18, false, 132, 1, 0)
        add(19, false, 133, 2, 0)
        for (spi in listOf(27, 28, 29)) add(spi, false, null, 0, 0)
    }

    /**
     * ProcessSecurity for a TC frame: primary header, segment header, security header, data and MAC,
     * without the frame error control field.
     */
    fun processTc(frame: ByteArray): TcResult {
        val hasSpi = frame.size >= TC_PRIMARY + 3
        val spi = if (hasSpi) frame.uint(TC_PRIMARY + 1, 2).toInt() else 0
        val number = if (frame.size >= TC_DATA_AT) frame.uint(TC_PRIMARY + 3, 4) else 0L
        val sa = table[spi]
        // 355.0 section 4.2.4.3, and the conditions of the bad SA flag in 355.1 section 4.2.2.5.4.
        val channel = if (hasSpi) {
            channelId(scid, (frame[2].toInt() and 0xFF) ushr 2, frame[TC_PRIMARY].toInt() and 0x3F)
        } else -1L
        val status = when {
            blocked || sa == null || !sa.uplink || sa.state != SaState.OPERATIONAL ||
                channel !in sa.channels || !keys.isActive(sa.keyId) -> FrameStatus.BAD_SPI
            frame.size < TC_DATA_AT + Crypto.MAC_BYTES || !macMatches(sa, frame) -> FrameStatus.BAD_MAC
            // 355.0 section 4.2.4.4 h) and i).
            number <= sa.sequence || number - sa.sequence > sa.window -> FrameStatus.BAD_SEQUENCE
            else -> FrameStatus.OK
        }
        lastSpi = spi
        lastNumber = number
        badSa = status == FrameStatus.BAD_SPI
        badMac = status == FrameStatus.BAD_MAC
        badSequence = status == FrameStatus.BAD_SEQUENCE
        if (status == FrameStatus.OK) {
            sa!!.sequence = number
            val stored = save()
            return TcResult(status, spi, number, frame.copyOfRange(TC_DATA_AT, frame.size - Crypto.MAC_BYTES), stored)
        }
        // Anybody can send such a frame, so it causes no write. The alarm goes to the disk with the next one.
        if (!alarm) unsaved = true
        alarm = true
        record(status.ordinal, spi, number)
        return TcResult(status, spi, number, null)
    }

    private fun macMatches(sa: SecurityAssociation, frame: ByteArray): Boolean {
        val payload = frame.copyOf(frame.size - Crypto.MAC_BYTES)
        // 355.0 section 4.2.2.6.2: of the primary header only the VCID is authenticated.
        for (i in 0 until TC_PRIMARY) payload[i] = if (i == 2) (payload[i].toInt() and 0xFC).toByte() else 0
        val mac = Crypto.cmac(keys[sa.keyId!!]!!.bytes, payload)
        return MessageDigest.isEqual(mac, frame.copyOfRange(frame.size - Crypto.MAC_BYTES, frame.size))
    }

    /**
     * ApplySecurity for a TM frame: returns primary header, security header, encrypted data and MAC.
     * Virtual channel 7 carries only idle data and comes back in the clear (355.0 section 4.2.2.2.3).
     * Null means the channel has no working SA, so nothing may be sent on it.
     */
    fun applyTm(header: ByteArray, data: ByteArray): ByteArray? {
        require(header.size == TM_PRIMARY) { "TM primary header length" }
        val vcid = (header[1].toInt() ushr 1) and 0x07
        if (vcid == 7) return header + data
        val sa = sender(vcid) ?: return null
        val key = keys[sa.keyId!!]!!
        val n = maxOf(sa.sequence, ivUsed[key.fingerprint] ?: 0L) + 1
        if (!reserve(key, n)) return null // before the frame leaves
        sa.sequence = n
        ivUsed[key.fingerprint] = n
        val securityHeader = bytesOf(sa.spi.toLong(), 2) + bytesOf(n, Crypto.IV_BYTES)
        // Masked header (VCID only), SPI, and zeros where the IV is (355.0 section 4.2.2.6.2 h).
        val aad = ByteArray(TM_PRIMARY + TM_SECURITY_HEADER)
        aad[1] = (header[1].toInt() and 0x0E).toByte()
        securityHeader.copyInto(aad, TM_PRIMARY, 0, 2)
        val sealed = Crypto.gcmSeal(key.bytes, securityHeader.copyOfRange(2, TM_SECURITY_HEADER), data, aad)
        return header + securityHeader + sealed
    }

    /** The SA for telemetry on [vcid]: the newest started one. */
    private fun sender(vcid: Int): SecurityAssociation? {
        if (blocked) return null
        val channel = channelId(scid, vcid)
        return table.values
            .filter { !it.uplink && it.state == SaState.OPERATIONAL && channel in it.channels && keys.isActive(it.keyId) }
            .maxByOrNull { it.startOrder }
    }

    /** Whether an association serves [vcid], whatever its numbers. */
    internal fun hasSender(vcid: Int) = sender(vcid) != null

    /**
     * Stores numbers for the next [frames] frames on each of [vcids], with a write even when enough are stored already.
     * Counted from the last number used, so doing it again without frames between takes no more of them.
     */
    internal fun reserveNow(vcids: List<Int>, frames: Int): Boolean {
        val before = ivBounds.toMap()
        for (sa in vcids.mapNotNull(::sender)) {
            val key = keys[sa.keyId!!]!!
            val bound = maxOf(sa.sequence, lastIv(key)) + frames + TM_SAVE_AHEAD
            ivBounds[key.fingerprint] = maxOf(bound, ivBounds[key.fingerprint] ?: 0L)
        }
        if (save()) return true
        ivBounds.clear(); ivBounds.putAll(before)
        return false
    }

    /** Whether the next [frames] frames on [vcid] can be protected, with their numbers covered by what is on disk. */
    fun canSend(vcid: Int, frames: Int = 1): Boolean {
        val sa = sender(vcid) ?: return false
        val key = keys[sa.keyId!!]!!
        return reserve(key, maxOf(sa.sequence, lastIv(key)) + frames)
    }

    /**
     * A number is used only when a bound at or above it has been written. The next bound is written when half is used up,
     * so a store that fails for a while stops nothing. The bound never goes back.
     */
    private fun reserve(key: Key, n: Long): Boolean {
        val bound = ivBounds[key.fingerprint]
        if (bound != null && n <= bound - TM_SAVE_AHEAD / 2) return true
        ivBounds[key.fingerprint] = n + TM_SAVE_AHEAD
        if (save()) return true
        if (bound == null) ivBounds.remove(key.fingerprint) else ivBounds[key.fingerprint] = bound
        return bound != null && n <= bound
    }

    /** The frame security report as an OCF type 2 word (355.1 section 4.2.2.1.4). */
    fun fsr(): ByteArray {
        var first = 0xC0 // control word type 1, version '100'
        if (alarm) first = first or 0x08
        if (badSequence) first = first or 0x04
        if (badMac) first = first or 0x02
        if (badSa) first = first or 0x01
        return byteArrayOf(first.toByte(), (lastSpi ushr 8).toByte(), lastSpi.toByte(), lastNumber.toByte())
    }

    /** One extended procedure command PDU; returns the reply PDUs. A refused PDU changes no key or SA. */
    fun handle(pdu: ByteArray): List<ByteArray> = Procedures(this).handle(pdu)

    /** A procedure that is not carried out because the number of its frame is not on disk. */
    internal fun refused(frame: TcResult) = record(SecurityEvent.PROCEDURE_REFUSED, frame.spi, frame.sequence)

    internal fun record(code: Int, spi: Int, number: Long) {
        if (log.size == LOG_CAPACITY) log.removeFirst()
        log.addLast(SecurityEvent(code, spi, number))
    }

    /** Whether a working association serves uplink VC 1, on which SAFE comes. */
    internal fun safeChannelWorks(): Boolean {
        val channel = channelId(scid, SAFE_VCID)
        return !blocked && table.values.any {
            // Too small a window, or hardly any numbers left, and the SA works only in name.
            it.uplink && it.state == SaState.OPERATIONAL && channel in it.channels && keys.isActive(it.keyId) &&
                it.window >= TC_WINDOW && it.sequence <= MAX_TC_NUMBER - TC_WINDOW
        }
    }

    /** Stores an alarm that is not on disk yet. */
    fun close() { if (unsaved && !blocked) save() }

    /** False when the store could not write. */
    internal fun save(): Boolean {
        for (sa in table.values) if (sa.uplink && sa.keyId != null) {
            val print = sa.keyPrint ?: continue
            tcPeaks[print] = maxOf(sa.sequence, tcPeaks[print] ?: 0L)
        }
        val text = Json.write(
                mapOf(
                    "version" to STATE_VERSION,
                    "training" to trainingKeys,
                    "alarm" to alarm,
                    "startCounter" to startCounter,
                    "iv" to ivBounds.toMap(),
                    "tcPeaks" to tcPeaks.toMap(),
                    "held" to held.toList(),
                    "deleted" to deletedSpis.toList(),
                    "keys" to keys.all().map { mapOf("id" to it.id, "state" to it.state.wire, "hex" to it.bytes.toHex()) },
                    "sas" to table.values.map {
                        mapOf(
                            "spi" to it.spi, "uplink" to it.uplink, "state" to it.state.name, "key" to it.keyId,
                            "seq" to it.sequence, "window" to it.window, "channels" to it.channels,
                            "last" to it.lastDirective, "order" to it.startOrder, "print" to it.keyPrint,
                        )
                    },
                ),
        )
        return try { store.putString(STORE_KEY, text); unsaved = false; stored = true; true } catch (_: Exception) { false }
    }

    private fun restore(text: String) {
        // Starting over from the first keys would reopen replay and reuse IVs, so a damaged state blocks the link.
        try {
            val root = Json.parse(text) as Map<*, *>
            fun Any?.long() = (this as Number).toLong()
            val version = root["version"].long()
            check(version in 1..STATE_VERSION)
            trainingKeys = root["training"] as Boolean
            alarm = root["alarm"] as Boolean
            startCounter = root["startCounter"].long()
            for (e in root["deleted"] as List<*>) deletedSpis.add(e.long().toInt())
            for ((k, v) in root["iv"] as Map<*, *>) {
                ivBounds[k as String] = v.long()
                ivUsed[k] = v.long()
            }
            for (e in root["held"] as List<*>) held.add(e as String)
            // Version 1 began with keys that all craft shared and counted by SPI. New first keys replace the shared ones.
            if (version == 1L && firstKeys.keys.none { it.id in DOWNLINK_KEYS && wasHeld(it) }) {
                install(firstKeys, emptyMap())
                save()
                return
            }
            val peaks = root["tcPeaks"] as Map<*, *>
            if (version > 1L) for ((k, v) in peaks) tcPeaks[k as String] = v.long()
            for (e in root["keys"] as List<*>) {
                val m = e as Map<*, *>
                val state = KeyState.of(m["state"] as String)!!
                keys.put(Key(m["id"].long().toInt(), state, hexOrNull(m["hex"] as String)!!))
            }
            for (e in root["sas"] as List<*>) {
                val m = e as Map<*, *>
                val sa = SecurityAssociation(m["spi"].long().toInt(), m["uplink"] as Boolean)
                sa.state = SaState.valueOf(m["state"] as String)
                sa.keyId = (m["key"] as Number?)?.toInt()
                sa.sequence = m["seq"].long()
                sa.window = m["window"].long()
                sa.channels = (m["channels"] as List<*>).map { it.long() }
                sa.lastDirective = (m["last"] as Number?)?.toInt()
                sa.startOrder = m["order"].long()
                sa.keyPrint = m["print"] as String?
                if (version == 1L && sa.uplink) sa.keyPrint?.let { tcPeaks[it] = maxOf(sa.sequence, peaks["${sa.spi}"].long()) }
                val key = sa.keyId?.let { keys[it] }
                if (sa.keyId != null && key?.state != KeyState.DESTROYED && key?.fingerprint != sa.keyPrint) blocked = true
                // A downlink SA goes on from the saved bound of its key, past anything it may have sent.
                if (!sa.uplink) sa.keyId?.let { keys[it] }?.let { sa.sequence = maxOf(sa.sequence, ivBounds[it.fingerprint] ?: 0L) }
                table[sa.spi] = sa
            }
        } catch (e: Exception) {
            // What could be read of used keys and numbers stays, for the checks of a reset. Without them no numbers are known.
            keys.clear()
            table.clear()
            for (k in firstKeys.keys) held.add(k.fingerprint)
            damaged = true
            blocked = true
        }
    }
}
