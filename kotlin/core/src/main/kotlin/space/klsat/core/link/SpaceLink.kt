package space.klsat.core.link

import space.klsat.core.Apid
import space.klsat.core.KeyValueStore
import space.klsat.core.link.security.Crypto
import space.klsat.core.link.security.FrameStatus
import space.klsat.core.link.security.KeyFile
import space.klsat.core.link.security.LinkSecurity
import space.klsat.core.link.security.TcResult

/** Makes a craft offer the framed link in its hello. */
class SpaceLinkConfig(
    val scid: Int,
    /** Used as it is. Null for the public training keys of this spacecraft ID. */
    private val keyFile: KeyFile? = null,
    /** Take `link_reset` from the ground. For simulators: it stands outside the space link and has no protection. */
    val allowReset: Boolean = false,
) {
    init { require(scid in 0..1023) { "spacecraft ID $scid" } }

    /** Used only while no saved state exists. */
    val firstKeys: KeyFile by lazy { keyFile ?: trainingKeys(scid) }

    fun withScid(scid: Int) = SpaceLinkConfig(scid, keyFile, allowReset)

    companion object {
        const val VERSION = 1
        const val KLSAT_1 = 0x0A1

        /** The IDs are for simulation and not assigned by SANA. */
        fun scidOf(craftId: String) = when (craftId) { "klsat-2" -> 0x0A2; "klsat-1" -> KLSAT_1; else -> 0x0A0 }

        /** The public keys of one craft, made from the bundled file. */
        fun trainingKeys(scid: Int): KeyFile = KeyFile.parse(
            SpaceLinkConfig::class.java.getResourceAsStream("link-keys.training.json")!!.use { it.readBytes().decodeToString() },
        ).forCraft(scid)
    }
}

/** What a craft does with the space link at the moment. */
enum class SpaceLinkUse {
    /** The host did not ask for it. */
    OFF,
    /** Not offered: the stored state is damaged, or SAFE could not come through. */
    DAMAGED,
    /** Not offered: keys and numbers cannot be stored. */
    NOT_STORED,
    /** Offered, and no ground has answered on this connection. */
    WAITING,
    IN_USE,
    /** The ground answered without it, so all packets are plain. */
    DECLINED,
}

/** What one CLTU held for the craft: whole space packets with commands, and replies of the security layer. */
class Uplinked(
    val packets: List<ByteArray> = emptyList(), val securityReplies: List<ByteArray> = emptyList(),
    /** The number of the frame is not on disk, so only SAFE may be carried out. */
    val safeOnly: Boolean = false,
    /** The packets came on VC 1, past COP-1. */
    val expedited: Boolean = false,
    /** Link security accepted the frame, whatever it held. */
    val authenticated: Boolean = false,
)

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
    private var storeFails = false
    private val store = object : KeyValueStore {
        private val prefix = linkPrefix(config.scid)
        /** What cannot be read counts as damaged and not as missing. */
        override fun getString(key: String) = try { kv.getString(prefix + key) } catch (e: Exception) {
            log("space link state not read: ${e.javaClass.simpleName}")
            ""
        }
        override fun putString(key: String, value: String) = try {
            kv.putString(prefix + key, value); storeFails = false
        } catch (e: Exception) {
            if (!storeFails) log("space link state not saved: ${e.javaClass.simpleName}")
            storeFails = true
            throw e
        }
    }
    private val security = LinkSecurity(config.scid, store, config.firstKeys)
    init {
        val why = if (security.damaged) "the saved state is damaged" else "the saved numbers belong to other keys"
        val so = if (config.allowReset) "nothing is sent or accepted until link_reset" else "the space link is not offered and packets are plain"
        if (security.blocked) log("link security: $why, $so")
    }

    /**
     * Why the craft must not offer the link in its next hello, or null when it may. SAFE has to come through, so a craft
     * that nobody can reset over the connection asks for plain packets as soon as its state is damaged or not stored. To
     * find out it stores the numbers of the first frames now: a store can be full although it could be read.
     */
    fun withheld(): SpaceLinkUse? = when {
        config.allowReset -> null
        !security.safeChannelWorks() -> SpaceLinkUse.DAMAGED
        !security.reserveNow(listOf(LIVE, PLAYBACK, IMAGES), CLOSE_AHEAD) -> SpaceLinkUse.NOT_STORED
        else -> null
    }
    private val farm = saved(KEY_FARM, 3)?.takeIf { it[1] < 2 }?.let { Farm1(vr = it[0], lockout = it[1] == 1, farmB = it[2]) } ?: Farm1()
    private var farmSaved = farmState()
    private val segments = TcReassembler()

    /** VC of the frame being built, for the choice of its control word. */
    private var building = IDLE
    private var lastWasFsr = true
    private var reportedClcw: List<Byte>? = null
    private var reportedFsr: List<Byte>? = null
    private var lastFrameAt = 0L
    private var transmitting = true
    /** Channels whose silence is already in the log. */
    private val silent = HashSet<Int>()

    /** Counts frames of all channels. */
    var framesSent = 0L
        private set
    /**
     * Numbers cannot be stored and those of a channel run out, on a craft without `link_reset`. The connection has to end
     * while the rest still lasts for answers, so that the next one uses plain packets.
     */
    var runningOut = false
        private set
    /** Until [framesSent] gets here, the stored counts are ahead of the used ones. */
    private var countsReach = 0L
    private var countsFailedAt: Long? = null
    /** Time that one frame takes at a slow rate, or null when frames leave as soon as they are full. */
    private var frameMs: Double? = null
    /** When a slow transmitter has sent its frame. */
    private var lineFreeAt = 0.0
    /** Channels that a slow transmitter serves before their next frame is full. */
    private val due = HashSet<Int>()
    /** Whether the recorder or pictures went last. */
    private var lastBulk = IMAGES

    private val channel = TmChannel(config.scid, ::controlWord, object : TmSecurity {
        override fun headerLength(vc: Int) = TM_SECURITY_HEADER
        override fun trailerLength(vc: Int) = Crypto.MAC_BYTES
        override fun protect(vc: Int, primaryHeader: ByteArray, data: ByteArray): Protected {
            val f = checkNotNull(security.applyTm(primaryHeader, data)) { "no security association for virtual channel $vc" }
            val from = primaryHeader.size + TM_SECURITY_HEADER
            return Protected(f.copyOfRange(primaryHeader.size, from), f.copyOfRange(from, from + data.size), f.copyOfRange(from + data.size, f.size))
        }
    }).also { c ->
        saved(KEY_TM, 6)?.let { n ->
            c.restore(TmCounts(n[0], mapOf(LIVE to n[1], PLAYBACK to n[2], IMAGES to n[3], IDLE to n[4]), n[5]))
        }
    }

    // ---------------- downlink ----------------

    /**
     * Queues a packet; frames that are full go out, at a slow rate by turns. [urgent] matters at a slow rate only: the
     * packet does not wait for its frame to be full. Without a working security association nothing may be sent.
     */
    fun send(vc: Int, packet: ByteArray, urgent: Boolean = false) {
        val atMost = packet.size / 1000 + 2
        if (usable(vc, atMost)) {
            silent.remove(vc)
            if (slow) { channel.queue(vc, packet); if (urgent) due.add(vc) } else emit(vc, atMost) { channel.send(vc, packet) }
        } else if (silent.add(vc)) log("virtual channel $vc has no working security association, or its numbers cannot be stored: its packets are dropped")
    }

    /** Whether packets on [vc] can leave now. */
    fun ready(vc: Int) = usable(vc)

    /** Sends the frame that is not full yet. At a slow rate it goes when it is its turn. */
    fun flush(vc: Int) {
        if (!usable(vc)) return
        if (!slow) emit(vc) { channel.flush(vc) } else if (waiting(vc)) due.add(vc)
    }

    /**
     * [bps] for a transmitter so slow that a frame takes longer than a tick: frames then leave one at a time and back to
     * back, each when the one before it is through. With null they leave as soon as they are full.
     */
    fun setSlowRate(bps: Double?) {
        val ms = bps?.let { FRAME_BITS * 1000.0 / it }
        if (ms == frameMs) return
        frameMs = ms
        if (ms == null) release() else if (waiting(LIVE)) due.add(LIVE) // the answer to the command that chose the rate
    }
    /** Whether frames wait for their turn. Out of contact there is no transmission to wait for. */
    val slow: Boolean get() = frameMs != null && transmitting
    fun waiting(vc: Int) = channel.waiting(vc) > 0
    fun hasFrame(vc: Int) = channel.hasFrame(vc)

    /** What waited for a slow transmitter. */
    private fun release() {
        due.clear()
        for (vc in TmChannel.PACKET_VCS) {
            val atMost = channel.waiting(vc) / 1000 + 2
            if (waiting(vc) && usable(vc, atMost)) emit(vc, atMost) { channel.flush(vc) }
        }
    }

    private fun sendInTurn(frameMs: Double) {
        val now = nowMs()
        if (lineFreeAt < now - frameMs) lineFreeAt = now.toDouble() // a gap gives no transmit credit
        while (lineFreeAt <= now) {
            lineFreeAt += frameMs
            val vc = nextInTurn()
            if (vc == null) { idle(); continue }
            emit(vc) { listOf(channel.take(vc)) }
            if (vc != LIVE) lastBulk = vc
            if (!waiting(vc)) due.remove(vc)
        }
    }

    /**
     * Full frames and those that are due go first: live telemetry, then the recorder and pictures by turns. Otherwise a
     * live frame goes with what there is, so that telemetry is not older than it has to be. Null is an idle frame.
     */
    private fun nextInTurn(): Int? {
        val bulk = if (lastBulk == PLAYBACK) listOf(IMAGES, PLAYBACK) else listOf(PLAYBACK, IMAGES)
        val usable = (listOf(LIVE) + bulk).filter { usable(it) }; val newFsr = fsr() != reportedFsr
        if (newFsr && LIVE !in usable) return null // only an idle frame can carry the report then
        usable.firstOrNull { hasFrame(it) || (it in due && waiting(it)) }?.let { return it }
        if (LIVE in usable && (waiting(LIVE) || newFsr)) return LIVE
        return usable.firstOrNull { waiting(it) }
    }

    /** Call when it is known whether the transmitter is on, before the packets of a tick. */
    fun transmitter(on: Boolean) {
        if (transmitting == on) return
        transmitting = on
        due.clear()
        lineFreeAt = nowMs().toDouble()
        if (on) reportAgain() else channel.drop()
    }

    /** Images are flushed by whoever sends them. */
    fun endOfTick() {
        if (slow) return sendInTurn(frameMs!!)
        for (vc in listOf(LIVE, PLAYBACK)) flush(vc)
        if (transmitting) {
            if (clcw() != reportedClcw) idle()
            if (fsr() != reportedFsr) { if (usable(LIVE)) emit(LIVE) { channel.flush(LIVE, force = true) } else idle() }
            if (nowMs() - lastFrameAt >= IDLE_PERIOD_MS) idle()
        }
    }

    /** A connection begins to use frames. */
    fun open() { transmitting = true; runningOut = false; reportAgain() }

    /** The connection is gone and parts of packets with it. All states and numbers stay. */
    fun close() {
        channel.drop(); due.clear(); segments.clear(); runningOut = false
        if (countsReach > framesSent) saveCounts(0)
        saveFarm()
        security.close()
    }

    private fun reportAgain() { reportedClcw = null; reportedFsr = null }

    private fun idle() = emit(IDLE) { listOf(channel.idle()) }

    /** [atMost]: no more frames than this come out. */
    private fun emit(vc: Int, atMost: Int = 2, frames: () -> List<ByteArray>) {
        building = vc
        if (framesSent + atMost > countsReach) saveCounts(COUNTS_AHEAD)
        for (f in frames()) { framesSent++; lastFrameAt = nowMs(); sendCadu(Cadu.encode(f)) }
    }

    /** A working association, and frame numbers on disk: for the longest packet, or while [runningOut] for [atMost] frames. */
    private fun usable(vc: Int, atMost: Int = 2): Boolean {
        if (config.allowReset) return security.canSend(vc, FRAMES_AHEAD)
        if (security.canSend(vc, CLOSE_AHEAD)) return true
        if (security.hasSender(vc)) runningOut = true
        return security.canSend(vc, atMost)
    }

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

    /**
     * Each write goes through to the disk, so the counts are stored [ahead] frames before they are used. After a restart
     * without [close] they jump, and never repeat what was just sent.
     */
    private fun saveCounts(ahead: Int) {
        val now = nowMs()
        if (countsFailedAt?.let { now - it < RETRY_MS } == true) return
        val n = channel.snapshot()
        val counts = (listOf(n.master) + listOf(LIVE, PLAYBACK, IMAGES, IDLE).map { n.virtual.getValue(it) }).map { (it + ahead) and 0xFF }
        if (save(KEY_TM, (counts + ((n.idlePackets + ahead) and 0x3FFF)).joinToString(":"))) { countsReach = framesSent + ahead; countsFailedAt = null }
        else countsFailedAt = now
    }

    private fun farmState() = "${farm.vr}:${if (farm.lockout) 1 else 0}:${farm.farmB}"

    /** FARM-1 also moves for frames that anybody can send, so it is stored with authentic ones and at the end of a connection. */
    private fun saveFarm() { val now = farmState(); if (now != farmSaved && save(KEY_FARM, now)) farmSaved = now }

    /** The store logs a failure; frame counts and FARM-1 go on without it, because the ground can set them right. */
    private fun save(key: String, value: String): Boolean {
        // Without the state of link security beside them these values look like a damaged state after a restart.
        if (!security.stored && !security.save()) return false
        return try { store.putString(key, value); true } catch (_: Exception) { false }
    }

    /** [size] numbers of a stored list. A damaged one is as good as none: the ground sets both right. */
    private fun saved(key: String, size: Int): List<Int>? {
        val text = store.getString(key) ?: return null
        val n = text.split(':').mapNotNull { it.toIntOrNull()?.takeIf { v -> v in 0..0x3FFF } }
        if (n.size == size && n.take(5).all { it <= 0xFF }) return n
        log("space link: the saved $key is damaged, starting from zero")
        return null
    }

    // ---------------- uplink ----------------

    fun receive(cltu: ByteArray): Uplinked {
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
        if (frame.vcid == COMMANDS) saveFarm()
        return deliver(frame, map, checked).let { Uplinked(it.packets, it.securityReplies, it.safeOnly, it.expedited, authenticated = true) }
    }

    /** The data of a frame that link security accepted. */
    private fun deliver(frame: TcFrame, map: Int, checked: TcResult): Uplinked {
        val unit = segments.accept(frame.vcid, map, frame.segmentFlags!!, checked.data!!) ?: return Uplinked()
        if (!checked.stored) log("the number of a TC frame could not be stored: only SAFE is carried out")
        if (map == COMMAND_MAP) return Uplinked(packets = split(unit), safeOnly = !checked.stored, expedited = frame.vcid == EXPEDITED)
        if (!checked.stored) { security.refused(checked); return Uplinked() }
        if (frame.vcid != COMMANDS || map != SECURITY_MAP) return ignored("nothing listens on VC ${frame.vcid} MAP $map")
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
     * First associations again, with new keys, for when one side lost its state. Returns the first TC number that the
     * craft now takes on each uplink SPI. Throws [IllegalArgumentException] or [IllegalStateException] with the reason
     * when nothing was changed.
     */
    fun reset(keys: () -> KeyFile, tcNumbersFrom: Map<Int, Long>): Map<Int, Long> {
        require(config.allowReset) { "not allowed on this craft" }
        security.reset(keys(), tcNumbersFrom)
        segments.clear()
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
        private const val RETRY_MS = 1000L
        /** Half of what an 8-bit count can show. */
        private const val COUNTS_AHEAD = 128
        /** More than the frames of the longest space packet, 65542 octets, and what was queued before it. */
        private const val FRAMES_AHEAD = 64
        /** More than a whole recorder takes, which goes out in one tick, and enough for answers until the connection is closed. */
        private const val CLOSE_AHEAD = 256
        private const val TM_SECURITY_HEADER = 14
        private const val TC_SECURITY_HEADER = 6
        private const val KEY_FARM = "farm"
        private const val KEY_TM = "tmCounts"
    }
}
