package space.klsat.core.link.security

private const val KEY_MANAGEMENT = 0
private const val SA_UPLINK = 1
private const val SA_DOWNLINK = 2
private const val MONITORING = 3

// Procedure identifications, 355.1 table 5-1.
private const val OTAR = 0x1
private const val ACTIVATE = 0x2
private const val DEACTIVATE = 0x3
private const val VERIFY = 0x4
private const val CREATE = 0x1
private const val REKEY = 0x6
private const val START = 0xB
private const val STOP = 0xE
private const val EXPIRE = 0x9
private const val DELETE = 0x4
private const val SET_ARSN = 0xA
private const val SET_WINDOW = 0x5
private const val READ_ARSN = 0x0
private const val STATUS = 0xF
private const val PING = 0x1
private const val LOG_STATUS = 0x2
private const val DUMP_LOG = 0x3
private const val ERASE_LOG = 0x4
private const val SELF_TEST = 0x5
private const val RESET_ALARM = 0x7

private const val SAFE_VCID = 1
private val SAFE_SPIS = setOf(4, 14)

// Create SA up to and after the first number. Service types and field lengths (EST 1, AST 1, IV 6, SN 6, PL 2, MAC 8 bits),
// then counted fields: encryption suite, IV, authentication suite, mask, ARSN, window. The suite numbers are our own:
// 1 is GCM, 2 is CMAC. The mask has ones for the VCID, and further for what 355.0 section 4.2.2.6.2 authenticates.
private val CREATE_TC = hexOrNull("401010" + "00" + "00" + "0102" + "0c0000fc0000ffffffffffffff" + "04")!!
private val CREATE_TM_IV = hexOrNull("cc0010" + "0101" + "0c")!!
private val CREATE_TM_REST = hexOrNull("0101" + "14000e00000000ffff000000000000000000000000" + "00" + "04")!!
private const val KEY_AT_OTAR = 2 + Crypto.KEY_BYTES

private class Refused(val why: String) : Exception(why)

private fun refuse(why: String): Nothing = throw Refused(why)
private fun need(ok: Boolean, why: String) { if (!ok) refuse(why) }

/** Recipient side of the extended procedures, in the baseline layouts of 355.1 annex D. */
internal class Procedures(private val ls: LinkSecurity) {
    fun handle(pdu: ByteArray): List<ByteArray> {
        ls.lastRefusal = null
        return try {
            run(pdu)
        } catch (e: Refused) {
            ls.lastRefusal = e.why
            ls.record(SecurityEvent.PROCEDURE_REFUSED, 0, if (pdu.isEmpty()) 0L else pdu.uint(0, 1))
            emptyList()
        }
    }

    private fun run(pdu: ByteArray): List<ByteArray> {
        // Tag 8 bits, then the data field length in bits (355.1 sections 5.3.2.2 and 5.3.2.3).
        need(pdu.size >= 3, "short PDU")
        val bits = pdu.uint(1, 2)
        need(bits % 8 == 0L && bits / 8 == (pdu.size - 3).toLong(), "length field does not match")
        need(!ls.blocked, "the saved numbers belong to other keys")
        val tag = pdu[0].toInt() and 0xFF
        need(tag and 0xC0 == 0, "not a command of a CCSDS procedure")
        val group = (tag ushr 4) and 3
        val id = tag and 0x0F
        val data = pdu.copyOfRange(3, pdu.size)
        val reply = when (group) {
            KEY_MANAGEMENT -> keyManagement(id, data)
            SA_UPLINK, SA_DOWNLINK -> saManagement(group == SA_UPLINK, id, data)
            else -> monitoring(id, data)
        }
        return if (reply == null) emptyList() else listOf(replyPdu(tag, reply))
    }

    private fun replyPdu(tag: Int, data: ByteArray) =
        byteArrayOf((tag or 0x80).toByte()) + bytesOf(data.size * 8L, 2) + data

    private fun keyManagement(id: Int, data: ByteArray): ByteArray? = when (id) {
        OTAR -> otar(data)
        ACTIVATE -> transition(data, KeyState.PRE_ACTIVE, ls.keys::activate).also { ls.save() }
        DEACTIVATE -> safely { transition(data, KeyState.ACTIVE, ls.keys::deactivate) }
        VERIFY -> verify(data)
        else -> refuse("procedure not supported")
    }

    private fun otar(data: ByteArray): ByteArray? {
        // Master key ID 2, IV 12, N encrypted (key ID 2, key 32), MAC 16; N up to 28 (D4.3.1).
        val block = data.size - 2 - Crypto.IV_BYTES - Crypto.MAC_BYTES
        need(block > 0 && block % KEY_AT_OTAR == 0 && block / KEY_AT_OTAR <= 28, "OTAR length")
        val masterId = data.uint(0, 2).toInt()
        val master = ls.keys[masterId]
        need(
            master != null && master.master &&
                (master.state == KeyState.PRE_ACTIVE || master.state == KeyState.ACTIVE),
            "no usable master key $masterId",
        )
        val plain = Crypto.gcmOpen(master!!.bytes, data.copyOfRange(2, 14), data.copyOfRange(14, data.size))
            ?: refuse("OTAR key block does not authenticate")
        try {
            val uploads = (0 until plain.size / KEY_AT_OTAR).map {
                val at = it * KEY_AT_OTAR
                Key(plain.uint(at, 2).toInt(), KeyState.PRE_ACTIVE, plain.copyOfRange(at + 2, at + KEY_AT_OTAR))
            }
            need(uploads.map { it.id }.toSet().size == uploads.size, "repeated key ID")
            for (k in uploads) {
                need(!k.master, "key ${k.id} is not a session key ID")
                need(!ls.keys.isActive(k.id), "key ${k.id} is active")
                need(ls.table.values.none { it.keyId == k.id }, "key ${k.id} is held by an SA")
                // Also of keys that were replaced or destroyed: under any ID they could repeat a GCM IV.
                need(!ls.wasHeld(k) && uploads.none { it !== k && it.sameBytes(k) }, "key ${k.id} repeats a key")
            }
            // The first use makes a master key active (355.1 section 3.2.3.1).
            ls.keys.activate(masterId)
            uploads.forEach(ls::hold)
        } finally {
            plain.fill(0)
        }
        ls.save()
        return null
    }

    private fun keyIds(data: ByteArray, max: Int): List<Int> {
        need(data.isNotEmpty() && data.size % 2 == 0 && data.size / 2 <= max, "key ID list length")
        val ids = (data.indices step 2).map { data.uint(it, 2).toInt() }
        need(ids.toSet().size == ids.size, "repeated key ID")
        return ids
    }

    private fun transition(data: ByteArray, from: KeyState, move: (Int) -> Boolean): ByteArray? {
        val ids = keyIds(data, 16)
        for (i in ids) need(ls.keys[i]?.state == from, "key $i is not ${from.wire}")
        ids.forEach { move(it) }
        return null
    }

    private fun verify(data: ByteArray): ByteArray {
        // N of (key ID 2, challenge 16); reply N of (key ID 2, IV 12, encrypted challenge 16, MAC 16) (D4.3.4).
        need(data.isNotEmpty() && data.size % 18 == 0 && data.size / 18 <= 21, "verification length")
        val ids = data.indices.step(18).map { data.uint(it, 2).toInt() }
        need(ids.toSet().size == ids.size, "repeated key ID")
        for (id in ids) need(ls.keys[id]?.master == false && ls.keys.isActive(id), "no active session key $id")
        var out = ByteArray(0)
        for (at in data.indices step 18) {
            val key = ls.keys[data.uint(at, 2).toInt()]
            // Frame numbers never reach this bit, so an answer cannot repeat the IV of a frame under the same key.
            val iv = ls.random(Crypto.IV_BYTES).also { it[0] = (it[0].toInt() or 0x80).toByte() }
            out += data.copyOfRange(at, at + 2) + iv + Crypto.gcmSeal(key!!.bytes, iv, data.copyOfRange(at + 2, at + 18))
        }
        return out
    }

    private fun safeChannelWorks(): Boolean {
        val channel = channelId(ls.scid, SAFE_VCID)
        return ls.table.values.any {
            // Too small a window, or hardly any numbers left, and the SA works only in name.
            it.uplink && it.state == SaState.OPERATIONAL && channel in it.channels && ls.keys.isActive(it.keyId) &&
                it.window >= TC_WINDOW && it.sequence <= MAX_TC_NUMBER - TC_WINDOW
        }
    }

    /** Wrong numbers or windows here would shut SAFE out, so only a resynchronization changes them. */
    private fun notForSafe(sa: SecurityAssociation) = need(
        !sa.uplink || (sa.spi !in SAFE_SPIS && sa.channels.none { ((it ushr 6) and 0x3F).toInt() == SAFE_VCID }),
        "SA ${sa.spi} is for uplink VC 1",
    )

    /** Refuses, and undoes, an action that would leave SAFE without an SA (design section 4). */
    private fun safely(action: () -> ByteArray?): ByteArray? {
        val worked = safeChannelWorks()
        val keyStates = ls.keys.all().map { it to it.state }
        val sas = ls.table.values.map { Triple(it, it.state to it.lastDirective, it.channels) }
        val reply = action()
        if (worked && !safeChannelWorks()) {
            keyStates.forEach { (k, s) -> k.state = s }
            sas.forEach { (sa, state, channels) ->
                sa.state = state.first
                sa.lastDirective = state.second
                sa.channels = channels
            }
            refuse("would leave uplink VC 1 without a working SA")
        }
        ls.save()
        return reply
    }

    private fun saManagement(uplink: Boolean, id: Int, data: ByteArray): ByteArray? {
        need(data.size >= 2, "no SPI")
        val spi = data.uint(0, 2).toInt()
        val rest = data.copyOfRange(2, data.size)
        if (id == CREATE) return create(uplink, spi, rest)
        val sa = ls.table[spi]
        if (sa != null) need(sa.uplink == uplink, "SPI $spi is in the other direction")
        if (id == STATUS) {
            need(rest.isEmpty(), "SA status length")
            // Last directive, else the current state (355.1 section 5.5.1.10.3.4).
            return data + byteArrayOf((sa?.let { it.lastDirective ?: it.state.code } ?: if (spi in ls.deletedSpis) DELETE else 0).toByte())
        }
        if (sa == null) refuse("no SA $spi")
        return when (id) {
            START -> start(sa, rest)
            STOP -> safely {
                state(sa, rest, SaState.OPERATIONAL, SaState.KEYED, STOP)
                sa.channels = emptyList()
                null
            }
            EXPIRE -> safely {
                state(sa, rest, SaState.KEYED, SaState.UNKEYED, EXPIRE)
                sa.keyId = null
                null
            }
            DELETE -> {
                need(rest.isEmpty(), "delete length")
                need(sa.state == SaState.UNKEYED, "SA $spi is not unkeyed")
                ls.table.remove(spi)
                ls.deletedSpis.add(spi)
                ls.save()
                null
            }
            REKEY -> rekey(sa, rest)
            SET_ARSN -> {
                need(rest.size == 12, "sequence number length")
                notForSafe(sa)
                val n = number(sa.uplink, rest, 0)
                notReused(sa, ls.keys[sa.keyId ?: -1], n)
                sa.sequence = n
                ls.save()
                null
            }
            SET_WINDOW -> {
                need(rest.size == 4, "window length")
                notForSafe(sa)
                val window = rest.uint(0, 4)
                need(window > 0, "window of zero")
                sa.window = window
                ls.save()
                null
            }
            READ_ARSN -> {
                need(rest.isEmpty(), "read length")
                // 4 octets for TC, 12 for TM (D5.7).
                data + bytesOf(sa.sequence, if (sa.uplink) 4 else Crypto.IV_BYTES)
            }
            else -> refuse("procedure not supported")
        }
    }

    /** A TM number is the GCM IV, so it only goes forward. For TC the book lets it go back (355.1 section 3.3.3.7). */
    private fun notReused(sa: SecurityAssociation, key: Key?, n: Long) =
        need(sa.uplink || (n >= sa.sequence && n >= ls.lastIv(key)), "SA ${sa.spi}: a TM number only goes forward")

    /** A 96-bit right-justified field (D5.4, D5.6). Numbers in the upper half of 32 bits (TC) or 62 bits (TM) are refused. */
    private fun number(uplink: Boolean, field: ByteArray, at: Int): Long {
        need(field.uint(at, 4) == 0L, "sequence number too large")
        val v = field.uint(at + 4, 8)
        need(v >= 0 && v <= (if (uplink) MAX_TC_SET else MAX_TM_SET), "sequence number too large")
        return v
    }

    private fun state(sa: SecurityAssociation, rest: ByteArray, from: SaState, to: SaState, directive: Int) {
        need(rest.isEmpty(), "PDU length")
        need(sa.state == from, "SA ${sa.spi} is not ${from.name.lowercase()}")
        sa.state = to
        sa.lastDirective = directive
    }

    private fun start(sa: SecurityAssociation, rest: ByteArray): ByteArray? {
        need(rest.isNotEmpty() && rest.size % 4 == 0, "start length")
        need(sa.state == SaState.KEYED, "SA ${sa.spi} is not keyed")
        val channels = (rest.indices step 4).map { rest.uint(it, 4) }
        need(channels.toSet().size == channels.size, "repeated channel")
        // 355.0 section 5.2 c).
        need(!sa.uplink || channels.map { it ushr 6 }.toSet().size == 1, "a TC SA serves one virtual channel")
        for (c in channels) {
            val vcid = ((c ushr 6) and 0x3F).toInt()
            val mapId = (c and 0x3F).toInt()
            need(c == channelId(ls.scid, vcid, mapId), "channel of another spacecraft or frame version")
            need(if (sa.uplink) vcid <= 1 else vcid <= 2 && mapId == 0, "channel does not exist")
        }
        sa.channels = channels
        sa.state = SaState.OPERATIONAL
        sa.lastDirective = START
        sa.startOrder = ++ls.startCounter
        ls.save()
        return null
    }

    private fun rekey(sa: SecurityAssociation, rest: ByteArray): ByteArray? {
        // Key ID 2, then the ARSN (TC) or IV (TM) in 96 bits (figure D-8).
        need(rest.size == 14, "rekey length")
        need(sa.state == SaState.UNKEYED, "SA ${sa.spi} is not unkeyed")
        val keyId = rest.uint(0, 2).toInt()
        val key = ls.keys[keyId]
        need(
            key != null && !key.master && key.state == KeyState.ACTIVE,
            "no active session key $keyId",
        )
        need(ls.table.values.none { it.keyId == keyId }, "key $keyId belongs to another SA")
        // The number of the SA itself does not count here: another key has its own IVs.
        val n = number(sa.uplink, rest, 2)
        need(sa.uplink || n >= ls.lastIv(key), "key $keyId was used up to a higher number")
        sa.sequence = n
        sa.keyId = keyId
        sa.keyPrint = key?.fingerprint
        sa.state = SaState.KEYED
        sa.lastDirective = REKEY
        ls.save()
        return null
    }

    /**
     * Create SA in the fields of 355.1 section 5.5.1.6.2. Only the two baseline configurations of 355.0 annex E can be
     * created, so apart from the first number and the window every octet has one right value.
     */
    private fun create(uplink: Boolean, spi: Int, rest: ByteArray): ByteArray? {
        need(spi in 1..0xFFFE, "reserved SPI")
        need(spi !in ls.table, "SA $spi exists")
        val before = if (uplink) CREATE_TC else CREATE_TM_IV
        val between = if (uplink) byteArrayOf(4) else CREATE_TM_REST
        val numberSize = if (uplink) 4 else Crypto.IV_BYTES
        val windowAt = before.size + numberSize + between.size
        need(rest.size == windowAt + 4, "create length")
        need(
            rest.copyOf(before.size).contentEquals(before) &&
                rest.copyOfRange(before.size + numberSize, windowAt).contentEquals(between),
            "not the baseline service of this direction",
        )
        val window = rest.uint(windowAt, 4)
        need(window > 0, "window of zero")
        val sa = SecurityAssociation(spi, uplink)
        sa.sequence = if (uplink) rest.uint(before.size, 4) else number(false, rest, before.size)
        need(sa.sequence <= if (uplink) MAX_TC_SET else MAX_TM_SET, "sequence number too large")
        sa.window = window
        sa.lastDirective = CREATE
        ls.table[spi] = sa
        ls.deletedSpis.remove(spi)
        ls.save()
        return null
    }

    private fun monitoring(id: Int, data: ByteArray): ByteArray? {
        need(data.isEmpty(), "data field must be empty")
        return when (id) {
            PING -> ByteArray(0)
            LOG_STATUS -> logStatus()
            DUMP_LOG -> ls.log.fold(ByteArray(0)) { out, e ->
                // TLV per event: code, length in bits, SPI, sequence number or command tag.
                out + byteArrayOf(e.code.toByte(), 0, 48) + bytesOf(e.spi.toLong(), 2) + bytesOf(e.number, 4)
            }
            ERASE_LOG -> {
                ls.log.clear()
                logStatus()
            }
            SELF_TEST -> byteArrayOf(if (selfTest()) 0 else 0x80.toByte())
            RESET_ALARM -> {
                ls.alarm = false
                ls.save()
                null
            }
            else -> refuse("procedure not supported")
        }
    }

    /** Events held and room left, 16 bits each (the sizes are managed parameters). */
    private fun logStatus() = bytesOf(ls.log.size.toLong(), 2) + bytesOf((LOG_CAPACITY - ls.log.size).toLong(), 2)

    /** AES-256-CMAC of the empty message (SP 800-38B) and a GCM round trip. */
    private fun selfTest(): Boolean {
        val key = hexOrNull("603deb1015ca71be2b73aef0857d77811f352c073b6108d72d9810a30914dff4")!!
        val cmacOk = Crypto.cmac(key, ByteArray(0)).toHex() == "028962f61b7bf89efc6b551f4667d983"
        val iv = ByteArray(Crypto.IV_BYTES)
        val gcmOk = Crypto.gcmOpen(key, iv, Crypto.gcmSeal(key, iv, key))?.contentEquals(key) == true
        return cmacOk && gcmOk
    }
}
