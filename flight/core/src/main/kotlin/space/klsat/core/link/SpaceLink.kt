package space.klsat.core.link

import space.klsat.core.Apid
import space.klsat.core.KeyValueStore
import space.klsat.core.link.security.Crypto
import space.klsat.core.link.security.FrameStatus
import space.klsat.core.link.security.KeyFile
import space.klsat.core.link.security.LinkSecurity

/** Makes a craft offer the framed link in its hello. */
class SpaceLinkConfig(
    val scid: Int,
    /** Used only while no saved state exists. */
    val firstKeys: KeyFile = trainingKeys(),
    /** Take `link_reset` from the ground. For simulators: it stands outside the space link and has no protection. */
    val allowReset: Boolean = false,
) {
    init { require(scid in 0..1023) { "spacecraft ID $scid" } }

    fun withScid(scid: Int) = SpaceLinkConfig(scid, firstKeys, allowReset)

    companion object {
        const val VERSION = 1
        const val KLSAT_1 = 0x0A1

        /** The IDs are for simulation and not assigned by SANA. */
        fun scidOf(craftId: String) = when (craftId) { "klsat-2" -> 0x0A2; "klsat-1" -> KLSAT_1; else -> 0x0A0 }

        /** The bundled public keys. */
        fun trainingKeys(): KeyFile = KeyFile.parse(
            SpaceLinkConfig::class.java.getResourceAsStream("link-keys.training.json")!!.use { it.readBytes().decodeToString() },
        )
    }
}

/** What one CLTU held for the craft: whole space packets with commands, and replies of the security layer. */
class Uplinked(val packets: List<ByteArray> = emptyList(), val securityReplies: List<ByteArray> = emptyList())

/**
 * The craft's end of the space link: space packets into CADUs, and CLTUs into commands. FARM-1, frame counts, keys and
 * security counters outlive a connection and, through [kv], a restart. Not thread safe: the core calls it under its lock.
 */
class SpaceLink(
    private val config: SpaceLinkConfig,
    kv: KeyValueStore,
    private val nowMs: () -> Long,
    private val log: (String) -> Unit,
    private val sendCadu: (ByteArray) -> Unit,
) {
    /** One store can serve several craft, and security associations name their spacecraft. */
    private val store = object : KeyValueStore {
        private val prefix = "link.%03x.".format(config.scid)
        override fun getString(key: String) = kv.getString(prefix + key)
        private var failing = false
        override fun putString(key: String, value: String) = try {
            kv.putString(prefix + key, value); failing = false
        } catch (e: Exception) {
            if (!failing) log("space link state not saved: ${e.javaClass.simpleName}")
            failing = true
            throw e
        }
    }
    private val security = LinkSecurity(config.scid, store, config.firstKeys)
    init { if (security.blocked) log("link security: the saved numbers belong to other keys, nothing is sent or accepted until link_reset") }
    private val farm = store.getString(KEY_FARM)?.split(':')?.let { Farm1(vr = it[0].toInt(), lockout = it[1] == "1", farmB = it[2].toInt()) } ?: Farm1()
    private val segments = TcReassembler()

    /** VC of the frame being built, for the choice of its control word. */
    private var building = IDLE
    private var lastWasFsr = true
    private var reportedClcw: List<Byte>? = null
    private var reportedFsr: List<Byte>? = null
    private var lastFrameAt = 0L
    private var savedAt = 0L
    private var transmitting = true
    /** Channels whose silence is already in the log. */
    private val silent = HashSet<Int>()

    /** Counts frames of all channels. */
    var framesSent = 0L
        private set
    private var framesSaved = 0L

    private val channel = TmChannel(config.scid, ::controlWord, object : TmSecurity {
        override fun headerLength(vc: Int) = TM_SECURITY_HEADER
        override fun trailerLength(vc: Int) = Crypto.MAC_BYTES
        override fun protect(vc: Int, primaryHeader: ByteArray, data: ByteArray): Protected {
            val f = checkNotNull(security.applyTm(primaryHeader, data)) { "no security association for virtual channel $vc" }
            val from = primaryHeader.size + TM_SECURITY_HEADER
            return Protected(f.copyOfRange(primaryHeader.size, from), f.copyOfRange(from, from + data.size), f.copyOfRange(from + data.size, f.size))
        }
    }).also { c ->
        store.getString(KEY_TM)?.split(':')?.map { it.toInt() }?.let { n ->
            c.restore(TmCounts(n[0], mapOf(LIVE to n[1], PLAYBACK to n[2], IMAGES to n[3], IDLE to n[4]), n[5]))
        }
    }

    // ---------------- downlink ----------------

    /** Queues a packet; frames that are full go out. Without a working security association nothing may be sent. */
    fun send(vc: Int, packet: ByteArray) {
        if (usable(vc)) { silent.remove(vc); emit(vc) { channel.send(vc, packet) } }
        else if (silent.add(vc)) log("virtual channel $vc has no working security association, or its numbers cannot be stored: its packets are dropped")
    }

    fun flush(vc: Int) { if (usable(vc)) emit(vc) { channel.flush(vc) } }

    /** Call when it is known whether the transmitter is on, before the packets of a tick. */
    fun transmitter(on: Boolean) {
        if (transmitting == on) return
        transmitting = on
        if (on) reportAgain() else channel.drop()
    }

    /** Images are flushed by whoever sends them. */
    fun endOfTick() {
        for (vc in listOf(LIVE, PLAYBACK)) flush(vc)
        if (transmitting) {
            if (clcw() != reportedClcw) idle()
            if (fsr() != reportedFsr) { if (usable(LIVE)) emit(LIVE) { channel.flush(LIVE, force = true) } else idle() }
            if (nowMs() - lastFrameAt >= IDLE_PERIOD_MS) idle()
        }
        // Each write rewrites the whole store, so the counts are not saved at every frame.
        if (nowMs() - savedAt >= SAVE_PERIOD_MS) saveCounts()
    }

    /** A connection begins to use frames. */
    fun open() { transmitting = true; reportAgain() }

    /** The connection is gone and parts of packets with it. All states and numbers stay. */
    fun close() { channel.drop(); segments.clear(); saveCounts() }

    private fun reportAgain() { reportedClcw = null; reportedFsr = null }

    private fun idle() = emit(IDLE) { listOf(channel.idle()) }

    private fun emit(vc: Int, frames: () -> List<ByteArray>) {
        building = vc
        for (f in frames()) { framesSent++; lastFrameAt = nowMs(); sendCadu(Cadu.encode(f)) }
    }

    /** A working association, and frame numbers on disk for the longest packet. */
    private fun usable(vc: Int) = security.canSend(vc, FRAMES_AHEAD)

    private fun clcw() = farm.report(LIVE).encode().asList()
    private fun fsr() = security.fsr().asList()

    /** CLCW and frame security report by turns on VC 0, whichever is new first. Other channels carry the CLCW. */
    private fun controlWord(): ByteArray {
        val clcw = clcw(); val fsr = fsr()
        val newClcw = clcw != reportedClcw; val newFsr = fsr != reportedFsr
        val sendFsr = when {
            building != LIVE && (building != IDLE || usable(LIVE)) -> false
            newClcw != newFsr -> newFsr
            else -> !lastWasFsr
        }
        if (building == LIVE || sendFsr || !usable(LIVE)) lastWasFsr = sendFsr
        if (sendFsr) reportedFsr = fsr else reportedClcw = clcw
        return (if (sendFsr) fsr else clcw).toByteArray()
    }

    private fun saveCounts() {
        savedAt = nowMs()
        if (framesSaved == framesSent) return
        framesSaved = framesSent
        val n = channel.snapshot()
        save(KEY_TM, (listOf(n.master) + listOf(LIVE, PLAYBACK, IMAGES, IDLE).map { n.virtual.getValue(it) } + n.idlePackets).joinToString(":"))
    }

    /** The store logs a failure; frame counts and FARM-1 go on without it, because the ground can set them right. */
    private fun save(key: String, value: String) { try { store.putString(key, value) } catch (_: Exception) {} }

    // ---------------- uplink ----------------

    /** [inContact] false: security procedures are not carried out, because their replies could not be sent. */
    fun receive(cltu: ByteArray, inContact: Boolean): Uplinked {
        val decoded = Cltu.decode(cltu) ?: return ignored("no CLTU")
        val frame = try {
            TcFrame.decode(decoded.data, config.scid, setOf(COMMANDS, EXPEDITED)) { SecurityLengths(TC_SECURITY_HEADER, Crypto.MAC_BYTES) }
        } catch (e: TcRejected) { return ignored("TC frame invalid: ${e.reason}") }
        if (!passes(frame)) return Uplinked()
        // FARM-1 comes first (232.0 6.5.1): a forged frame can move it, but its data stops here.
        val map = frame.mapId!!
        val checked = security.processTc(frame.octets)
        if (checked.status != FrameStatus.OK) {
            // A frame in sequence is lost for good, so what it was a part of cannot be completed.
            if (!frame.bypass) segments.discard(frame.vcid, map)
            return ignored("TC frame refused by link security: ${checked.status}, SPI ${checked.spi}")
        }
        val unit = segments.accept(frame.vcid, map, frame.segmentFlags!!, checked.data!!) ?: return Uplinked()
        if (map == COMMAND_MAP) return Uplinked(packets = split(unit))
        if (frame.vcid != COMMANDS || map != SECURITY_MAP) return ignored("nothing listens on VC ${frame.vcid} MAP $map")
        if (!inContact) return ignored("security procedure out of contact")
        // Each PDU is the data of one space packet on this MAP (355.1 section 4.2.1.1).
        val replies = split(unit).flatMap { packet ->
            val pdu = securityPdu(packet)
            if (pdu == null) {
                log("no command packet with APID ${Apid.SECURITY_REPLY} on MAP $SECURITY_MAP")
                emptyList()
            } else {
                security.handle(pdu).also { security.lastRefusal?.let { log("security procedure refused: $it") } }
            }
        }
        return Uplinked(securityReplies = replies)
    }

    /** The PDU of a whole, unsegmented command packet without a secondary header. */
    private fun securityPdu(p: ByteArray): ByteArray? {
        if (p.size < 7) return null
        fun u16(i: Int) = ((p[i].toInt() and 0xFF) shl 8) or (p[i + 1].toInt() and 0xFF)
        val whole = u16(0) == (1 shl 12 or Apid.SECURITY_REPLY) && u16(2) ushr 14 == 3 && u16(4) + 7 == p.size
        return if (whole) p.copyOfRange(6, p.size) else null
    }

    private fun ignored(why: String): Uplinked { log(why); return Uplinked() }

    /** FARM-1 on VC 0; VC 1 has no COP and takes only Type-BD. True when the frame data goes on to security. */
    private fun passes(frame: TcFrame): Boolean {
        if (frame.vcid == EXPEDITED) {
            if (frame.bypass && !frame.control) return true
            log("VC $EXPEDITED takes only Type-BD frames")
            return false
        }
        val command = if (frame.control) ControlCommand.decode(frame.data) else null
        if (frame.control && command == null) { log("unknown control command"); return false } // event E9
        val wasLocked = farm.lockout
        val accepted = when {
            command != null -> { farm.control(command); false }
            frame.bypass -> farm.typeBd()
            else -> farm.typeAd(frame.sequence)
        }
        if (farm.lockout != wasLocked) log(if (wasLocked) "FARM-1 unlocked" else "FARM-1 lockout")
        save(KEY_FARM, "${farm.vr}:${if (farm.lockout) 1 else 0}:${farm.farmB}")
        return accepted
    }

    /** A segment data unit may hold several whole packets (232.0 4.3.1). The packet decoder refuses what is left of a bad one. */
    private fun split(unit: ByteArray): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        var at = 0
        while (at < unit.size) {
            val length = if (unit.size - at < 6) Int.MAX_VALUE else 7 + (((unit[at + 4].toInt() and 0xFF) shl 8) or (unit[at + 5].toInt() and 0xFF))
            val end = if (length > unit.size - at) unit.size else at + length
            out.add(unit.copyOfRange(at, end))
            at = end
        }
        return out
    }

    // ---------------- simulator only ----------------

    /**
     * First associations again, with new telemetry keys, for when one side lost its state. Returns the first TC number
     * that the craft now takes on each uplink SPI, or null when this craft does not allow it.
     */
    fun reset(keys: KeyFile, tcNumbersFrom: Map<Int, Long>): Map<Int, Long>? {
        if (!config.allowReset) return null
        security.reset(keys, tcNumbersFrom)
        return security.nextTcNumbers()
    }

    companion object {
        /** Downlink virtual channels. */
        const val LIVE = 0
        const val PLAYBACK = 1
        const val IMAGES = 2
        const val IDLE = TmChannel.IDLE_VC
        /** Uplink virtual channels and MAPs. */
        const val COMMANDS = 0
        const val EXPEDITED = 1
        const val COMMAND_MAP = 0
        const val SECURITY_MAP = 1
        /** What a bit rate counts: the bits of the transfer frame, without the coding around it. */
        const val FRAME_BITS = TmChannel.LENGTH * 8
        /** Less than the second that the ground expects, because a tick can come late. */
        private const val IDLE_PERIOD_MS = 900L
        private const val SAVE_PERIOD_MS = 1000L
        /** More than the frames of the longest space packet, 65542 octets, and what was queued before it. */
        private const val FRAMES_AHEAD = 64
        private const val TM_SECURITY_HEADER = 14
        private const val TC_SECURITY_HEADER = 6
        private const val KEY_FARM = "farm"
        private const val KEY_TM = "tmCounts"
    }
}
