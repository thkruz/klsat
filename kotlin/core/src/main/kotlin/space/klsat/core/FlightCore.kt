package space.klsat.core

import java.nio.ByteBuffer
import java.nio.ByteOrder
import space.klsat.core.files.BytesSource
import space.klsat.core.files.SenderEntity
import space.klsat.core.files.Tlv
import space.klsat.core.files.TlvType
import space.klsat.core.link.SpaceLink
import space.klsat.core.link.SpaceLinkConfig
import space.klsat.core.link.SpaceLinkUse
import space.klsat.core.link.security.KeyFile

/** Assumed: time enough for the answers, and for the ground's next command. */
const val UPLINK_WINDOW_S = 60
/** Assumed: a picture may keep the transmitter on this long after the last authenticated frame. */
const val UPLINK_LIMIT_S = 1800

/** Static description of the platform the core runs on. */
data class FlightConfig(
    /** "sim" or "phone" (sent in hello). */
    val target: String = "sim",
    val build: String = "0.1.0",
    val hasBattery: Boolean = false,
    val hasBatteryCurrent: Boolean = false,
    val hasRotation: Boolean = true,
    val hasCamera: Boolean = true,
    val cameraSizes: List<String> = listOf("1280x720"),
    /** Default policy for BATT_* channels: 0 PHYSICAL (phone) or 1 SIMULATED (sim). */
    val batteryDefaultPolicy: Int = 1,
    /** Attitude packet source code: 1 physical, 2 simulated. */
    val attitudeSource: Int = 2,
    /** Sensors packet source code: 1 physical, 2 simulated. */
    val sensorsSource: Int = 2,
    /** Source per field of the Sensors packet (light, pressure, proximity, accel, gyro, mag); null sends no per-field block. */
    val sensorSources: List<Int>? = null,
    /** GPS receiver source code: 1 physical, 2 simulated. */
    val gpsSource: Int = 1,
    /** Spacecraft named in hello; null leaves it out. */
    val craftId: String? = null, val craftName: String? = null,
    /** Null leaves every mode change to the ground. */
    val lowBattery: LowBatteryRule? = null,
    /** How long an authenticated frame received out of contact keeps the transmitter on, in seconds of craft time. */
    val uplinkWindowS: Int = UPLINK_WINDOW_S,
    val hasLight: Boolean = false, val hasPressure: Boolean = false, val hasProximity: Boolean = false,
    val hasAccel: Boolean = false, val hasGyro: Boolean = false, val hasMag: Boolean = false,
    val hasGps: Boolean = false,
    /** Radio of a simulated craft. With one, the core also sends `sim_state`, from which the ground works out what the link lets through. */
    val radio: RadioSpec? = null,
    /** Phone make and model for hello (android.os.Build.MANUFACTURER and MODEL, nothing else); null reports no device. */
    val deviceManufacturer: String? = null, val deviceModel: String? = null,
    /** Transfer frames, coding, COP-1 and link security towards a ground that wants them; null: plain packets only. */
    val link: SpaceLinkConfig? = null,
)

/** Battery rule of the onboard software, in percent of charge as the craft reports it (BATT_SOC). */
data class LowBatteryRule(val safeBelowPct: Double, val nominalFromPct: Double) {
    init { require(safeBelowPct in 0.0..100.0 && nominalFromPct in safeBelowPct..100.0) { "low battery limits must satisfy 0 <= safeBelowPct <= nominalFromPct <= 100" } }
}

object Policy { const val PHYSICAL = 0; const val SIMULATED = 1; const val AUTO = 2; const val OVERRIDE = 3 }

/** The ground's answer to a contact request (or an unasked renewal or release). [atMono] is the craft's clock at receipt. */
data class ContactInstruction(val hold: Boolean, val holdS: Long, val atMono: Long)

/**
 * The shared flight software. Transport neutral: feed it [onText], [onBinary] and [tick];
 * it writes to [sink]. All public methods are synchronized, so socket threads and the tick thread may share it.
 */
class FlightCore(
    private val config: FlightConfig,
    private val clock: FlightClock,
    private val sink: FlightSink,
    private val kv: KeyValueStore,
    private val images: ImageStore,
    private val camera: CameraProvider?,
    private val battery: BatteryProvider?,
    private val attitude: AttitudeProvider?,
    private val log: (String) -> Unit = {},
    private val sensors: SensorsProvider? = null,
    private val gps: GpsProvider? = null,
    private val netPos: NetPosProvider? = null,
    private val environment: EnvironmentProvider? = null,
    private val vehicle: VehicleModel? = null,
) {
    init { require(vehicle == null || environment != null) { "a vehicle model needs an environment" } }

    companion object {
        const val STALE_MS = 5000L
        /** Frames recorded during loss of signal, for housekeeping and for sensors each. */
        const val RECORDER_MAX = 600
        const val CMD_HISTORY = 256
        /** A capture with no result after this long (core clock) is abandoned and rejected as a hardware failure. */
        const val CAPTURE_TIMEOUT_MS = 10_000L
        /** Most chunk ranges in one GET_IMAGE. */
        const val MAX_IMAGE_RANGES = 32
        /** Pictures that may wait for the transmitter at once. */
        const val MAX_TRANSFERS = 4
        /** 64 KiB, some 60 frames. */
        private const val CHUNKS_AT_ONCE = 16
        /** As much data in PDUs of 1024 octets as [CHUNKS_AT_ONCE] chunks hold. */
        private const val FILE_PDUS_AT_ONCE = CHUNKS_AT_ONCE * 4
        /** CFDP entity ID of the ground; the craft's is its spacecraft ID. */
        const val GROUND_ENTITY = 1L
        const val FILES_VERSION = 1
        private const val KEY_TRANSACTION = "cfdpTransaction"
        private const val KEY_CAPTURE_TIMES = "captureTimes"
        const val HK_PERIOD_MS = 1000L
        const val ATT_PERIOD_MS = 200L
        /** At the relay rate: attitude every second at most, and a recorded frame is repeated when no confirmation can still be on its way. */
        private const val RELAY_ATT_PERIOD_MS = 1000L
        private const val RELAY_RESEND_MS = 8000L
        const val ATT_PERIOD_MIN_MS = 100L
        const val ATT_PERIOD_MAX_MS = 2000L
        private const val KEY_BOOT = "bootCount"
        private const val KEY_CMDS = "commandLog"
        private const val KEY_POWER_SAVE = "powerSave"
        private const val KEY_ENG_INTERVAL = "engineeringIntervalS"
        private const val KEY_GPS_RECEIVER = "gpsReceiver"
        private const val KEY_GPS_REAL = "gpsReal"
        /** GPS packet period (APID 10), real milliseconds. */
        const val GPS_PERIOD_MS = 5000L
        const val SIM_STATE_PERIOD_MS = 500L
        /** Mode values in housekeeping: 0 SAFE, 1 NOMINAL, 2 POWER_SAVE. */
        const val MODE_POWER_SAVE = 2
        const val ENG_INTERVAL_DEFAULT_S = 600
        const val ENG_INTERVAL_MAX_S = 65_535
        val CHANNEL_IDS = listOf("BATT_SOC", "BATT_V", "BATT_I", "BATT_T", "EPS_GEN", "EPS_LOAD", "SUN_ILLUM")
        /** Index of the sun sensor channel in housekeeping. */
        const val SUN_CHANNEL = 6
        const val CHANNEL_COUNT = 7
        /** These act on the simulator and not on the spacecraft, so with frames in use they go outside the link. */
        val SIMULATOR_OPCODES = setOf(Opcode.SET_OVERRIDE, Opcode.CLEAR_OVERRIDE, Opcode.SET_GPS, Opcode.SET_FAULT)
        /** Longest stretch of mission time integrated with one sun state when an [EnvironmentProvider] supplies it. */
        const val ENVIRONMENT_STEP_S = 10.0
    }

    /** A picture on its way down at the radio's bit rate. [next] is the index in [wanted] of the chunk to send next. */
    private class Transfer(val commandId: Long, val imageId: Int, val data: ByteArray, val crc: Long, val chunkCount: Int, val wanted: List<Int>, var next: Int = 0)
    private val transfers = ArrayDeque<Transfer>()
    /** When the transmitter has finished the chunks sent so far, in monotonic ms. */
    private var transmitterFreeAt = 0.0
    /** Pictures sent by CFDP. They outlive a connection and are frozen while nothing can be sent. */
    private val files = config.link?.let { SenderEntity(it.scid.toLong(), ::nextTransactionNumber) }
    /** The ground of this connection answered the hello with `files`. */
    private var filesOn = false
    /** The entity had nothing to send, or could not, at the last look, so the transmitter owes it no time. */
    private var filesIdle = true
    /** An in-flight capture. [commandId] is null for a scheduled on-board capture. */
    private class PendingCapture(val token: Long, val commandId: Long?, val startMono: Long)
    private class Finished(val token: Long, val result: CaptureResult)

    private var pending: PendingCapture? = null
    private var captureToken = 0L
    /** Results handed over by the camera's own thread; drained by tick() so core state stays on one thread. */
    private val finished = java.util.concurrent.ConcurrentLinkedQueue<Finished>()

    private class Final(val stage: Int, val payload: ByteArray)

    private val seq = SequenceCounters()
    private val cmdLog = LinkedHashMap<Long, Final>()
    private val recorder = Recorder(RECORDER_MAX)
    /** The ground said in its last `paired` that it confirms recorded frames. */
    private var playbackAck = false

    private val spaceLink = config.link?.let { SpaceLink(it, kv, clock::monoMs, log, sink::sendBinary) }
    /** The ground of this connection answered the hello with `link`. */
    @Volatile private var framesOn = false
    /** The ground of this connection answered the hello. */
    @Volatile private var answered = false
    /** See [connectionToClose]. */
    private var closing = false
    /** Why the last hello did not offer the space link. */
    @Volatile private var linkWithheld = spaceLink?.withheld()
    /** For the status display of a host, which must not wait for the core. */
    val spaceLinkUse: SpaceLinkUse get() = when {
        spaceLink == null -> SpaceLinkUse.OFF
        framesOn -> SpaceLinkUse.IN_USE
        else -> linkWithheld ?: if (answered) SpaceLinkUse.DECLINED else SpaceLinkUse.WAITING
    }
    private val frames: SpaceLink? get() = spaceLink?.takeIf { framesOn }
    /** The command being handled came as a plain packet beside the frames, and so does its answer go. */
    private var answerPlain = false
    /** The number of the frame with the command being handled is not on disk. */
    private var safeOnly = false
    /** The recorder waits for a security association, and the log says so. */
    private var playbackHeld = false

    // --- contact handshake and power save (decisions live in PowerSaveController) ---
    private var instruction: ContactInstruction? = null
    private var linkToken: Any? = null
    /** Counts link connections, so a request lost with a dropped link can be sent again. */
    var linkCount = 0; private set
    val linkConnected: Boolean @Synchronized get() = linkToken != null
    /** Counts contact passes: every AOS, and the start of a loaded schedule. */
    var passId = 0; private set
    /** When the last command was accepted, or null. */
    var lastCommandMono: Long? = null; private set
    /** An authenticated frame holds the transmitter on until this monotonic time. */
    private var uplinkUntil: Long? = null
    /** A picture on its way keeps the transmitter on up to this monotonic time. */
    private var uplinkLimit = 0L

    /** The link layer reports its connection here; [token] identifies the socket, so a late close of an old one is ignored. */
    @Synchronized fun linkOpened(token: Any) { linkToken = token; linkCount++; transfers.clear(); stopFrames() }
    /** Pictures on their way end without a final answer, so the same command can run again: nobody got the rest. */
    @Synchronized fun linkClosed(token: Any) { if (linkToken === token) { linkToken = null; transfers.clear(); stopFrames() } }
    private fun stopFrames() { files?.freeze(clock.monoMs()); frames?.close(); filesOn = false; filesIdle = true; framesOn = false; answered = false; closing = false }

    /**
     * The connection that the link layer must close, by its token, or null. The numbers of the space link run out and cannot
     * be stored, and only a new hello can go back to plain packets. Asked for after each tick.
     */
    val connectionToClose: Any? @Synchronized get() = linkToken.takeIf { closing }
    @Synchronized fun takeInstruction(): ContactInstruction? = instruction.also { instruction = null }

    @Synchronized fun sendContactRequest() =
        sink.sendText(Json.write(linkedMapOf("type" to "contact_request", "missionId" to (missionId ?: ""))))

    /** Tell the ground the craft is going to sleep; [wakeInS] is the time to the wake before the next contact, when known. */
    @Synchronized fun sendSleepNotice(reason: String, wakeInS: Long?, radioOff: Boolean) =
        sink.sendText(Json.write(linkedMapOf<String, Any?>("type" to "sleep_notice", "reason" to reason, "radioOff" to radioOff) +
            (if (wakeInS == null) emptyMap() else mapOf("wakeInS" to wakeInS))))

    /** True while a capture runs, recorded frames still wait for playback over an open link, or the socket has unsent bytes. */
    @Synchronized fun busy(): Boolean = linkToken != null &&
        (captureState == 1 || (linkUp() && picturesRunning()) || (linkUp() && recorder.isNotEmpty() && !playbackHeld) || sink.backlog() > 0)

    // --- state ---
    var mode = 0; private set
    /** Why the mode last changed, see [ModeReason]. */
    var modeReason = ModeReason.START; private set
    /** Seconds between engineering samples while asleep in power save; 0 = none. Persisted. */
    var engineeringIntervalS = ENG_INTERVAL_DEFAULT_S; private set
    var contact = 1; private set
    var sun = 2; private set
    var linkMode = LinkMode.ENGINEERING; private set
    var captureState = 0; private set
    var bootCount = 0; private set
    var missionId: String? = null; private set
    val recorderDepth: Int @Synchronized get() = recorder.housekeepingDepth

    private var schedule: Schedule? = null
    private var t0Mono = 0L
    private var missionS = 0.0
    private var eventIdx = 0
    private var expired = false
    private var lastTick = -1L
    private var nextHk = -1L
    private var nextAtt = -1L
    private var attPeriodMs = ATT_PERIOD_MS
    private var nextGps = -1L
    private var nextSimState = -1L
    private var simStateLinkUp = true
    /** What the core last told the receiver: true = switched on. */
    private var gpsActive = false
    /** Ground switches, kept across restarts. The receiver is on by default; real coordinates are off by default. */
    var gpsReceiverEnabled = true; private set
    var gpsRealCoordinates = false; private set
    private var power = PowerSpec()
    private var socWh = power.initialSocPct * power.capacityWh / 100.0
    private var genW = 0.0
    private var loadW = 0.0

    private val physVal = FloatArray(4) { Float.NaN }
    private val physTime = LongArray(4)
    private val basePolicy = IntArray(CHANNEL_COUNT) { if (it < 4) config.batteryDefaultPolicy else Policy.SIMULATED }
    private val ovValue = FloatArray(CHANNEL_COUNT)
    private val ovUntil = LongArray(CHANNEL_COUNT) { -1L }

    init {
        bootCount = (((kv.getString(KEY_BOOT)?.toIntOrNull() ?: 0) + 1) and 0xFFFF)
        store(KEY_BOOT, bootCount.toString())
        kv.getString(KEY_CMDS)?.lineSequence()?.forEach { line ->
            val p = line.split(':')
            if (p.size == 3) {
                val id = p[0].toLongOrNull(); val st = p[1].toIntOrNull()
                if (id != null && st != null) cmdLog[id] = Final(st, unhex(p[2]))
            }
        }
        engineeringIntervalS = kv.getString(KEY_ENG_INTERVAL)?.toIntOrNull()?.coerceIn(0, ENG_INTERVAL_MAX_S) ?: ENG_INTERVAL_DEFAULT_S
        if (kv.getString(KEY_POWER_SAVE) == "1") mode = MODE_POWER_SAVE
        gpsReceiverEnabled = kv.getString(KEY_GPS_RECEIVER) != "0"
        gpsRealCoordinates = kv.getString(KEY_GPS_REAL) == "1"
        refreshModel()
    }

    // ---------------- public surface ----------------

    /** The space link for the hello. The host asks for it, and the craft withholds it while SAFE could be lost in it. */
    private fun linkOffer(): Map<String, Any?> {
        val link = config.link ?: return emptyMap()
        val before = linkWithheld
        linkWithheld = spaceLink?.withheld()
        if (linkWithheld != before) log("space link: " + (linkWithheld?.let { "not offered, $it" } ?: "offered again"))
        return if (linkWithheld != null) emptyMap() else mapOf(
            "link" to linkedMapOf("version" to SpaceLinkConfig.VERSION, "scid" to link.scid, "listensAlways" to true),
            "files" to linkedMapOf("version" to FILES_VERSION, "entity" to link.scid),
        )
    }

    /** hello control object for this platform. */
    @Synchronized fun helloJson(): String = Json.write(linkedMapOf(
        "type" to "hello", "protocol" to Build.PROTOCOL_VERSION, "target" to config.target, "build" to config.build,
        "capabilities" to linkedMapOf(
            "battery" to config.hasBattery, "batteryCurrent" to config.hasBatteryCurrent,
            "rotation" to config.hasRotation, "camera" to config.hasCamera, "cameraSizes" to config.cameraSizes,
            "light" to config.hasLight, "pressure" to config.hasPressure, "proximity" to config.hasProximity,
            "accel" to config.hasAccel, "gyro" to config.hasGyro, "mag" to config.hasMag, "gps" to config.hasGps,
            "imageRanges" to true, "pointing" to (vehicle?.canPoint == true),
            "equipment" to vehicle?.equipment.orEmpty().mapIndexedNotNull { i, s -> (i + 1).takeIf { s != Equipment.NOT_FITTED } },
        ) + linkOffer(),
    ) + (if (config.deviceManufacturer != null && config.deviceModel != null)
        mapOf("device" to linkedMapOf("manufacturer" to config.deviceManufacturer, "model" to config.deviceModel)) else emptyMap<String, Any?>()) +
        (if (config.craftId != null) mapOf("craft" to linkedMapOf("id" to config.craftId, "name" to (config.craftName ?: config.craftId), "attitudeReference" to if (config.attitudeSource == 2) "inertial" else "bench") + (config.radio?.let { mapOf("radio" to it.json()) } ?: emptyMap())) else emptyMap<String, Any?>()))

    /** Send hello through the sink. Call after every (re)connect. */
    @Synchronized fun sendHello() { sink.sendText(helloJson()); sendSimState(clock.monoMs()) }

    /**
     * Where the simulated craft really is and how it is turned, for the ground's radio model. It stands in for physics, not
     * for a transmission, so it is sent in and out of contact and the ground must not show it to operators.
     */
    private fun sendSimState(nowMonoMs: Long) {
        nextSimState = nowMonoMs + SIM_STATE_PERIOD_MS
        if (config.radio == null) return
        val utcMs = missionUtcMs(); val state = environment?.simState(utcMs) ?: return
        sink.sendText(Json.write(linkedMapOf("type" to "sim_state", "utcMs" to utcMs, "rate" to (if (schedule == null) 1.0 else schedule!!.rate.toDouble()),
            "linkMode" to (if (linkMode == LinkMode.MISSION) "MISSION" else "ENGINEERING"), "transmitting" to linkUp(),
            "rKm" to state.rKm, "vKmS" to state.vKmS, "q" to state.q) + (chosenBps()?.let { mapOf("downlinkBitRateBps" to it) } ?: emptyMap())))
    }

    /** Set the base policy of a channel (0 PHYSICAL, 1 SIMULATED, 2 AUTO). */
    /** Attitude packet period in ms, clamped to 100..2000; 0 turns the attitude stream off. Default [ATT_PERIOD_MS]. Affects the next emission onward. */
    @Synchronized fun setAttitudePeriodMs(ms: Long) {
        attPeriodMs = if (ms == 0L) 0L else ms.coerceIn(ATT_PERIOD_MIN_MS, ATT_PERIOD_MAX_MS)
        if (attPeriodMs == 0L) return
        // A shorter period takes effect within one new period, not after the old, longer wait.
        if (lastTick >= 0 && nextAtt > lastTick + attPeriodMs) nextAtt = lastTick + attPeriodMs
    }
    val attitudePeriodMs: Long @Synchronized get() = attPeriodMs

    @Synchronized fun setPolicy(channel: Int, policy: Int) {
        require(channel in 0 until CHANNEL_COUNT && policy in 0..2)
        basePolicy[channel] = policy
    }

    /** Mission time in seconds as in housekeeping, 0 without a schedule. */
    val missionElapsedS: Long @Synchronized get() = if (schedule == null) 0 else missionS.toLong()

    /** Modeled state of charge, percent. */
    val modeledSocPct: Double @Synchronized get() = vehicle?.socPct ?: (socWh / power.capacityWh * 100.0)

    @Synchronized fun onText(json: String) {
        try {
            val o = Json.parse(json) as? Map<*, *> ?: return
            @Suppress("UNCHECKED_CAST")
            when (o["type"]) {
                "paired" -> { missionId = o["missionId"] as? String; playbackAck = o["playbackAck"] == true
                    answered = true
                    if (spaceLink != null && linkWithheld == null && !framesOn && (o["link"] as? Number)?.toInt() == SpaceLinkConfig.VERSION) { framesOn = true; spaceLink.open(); log("space link: frames in use") }
                    filesOn = framesOn && (o["files"] as? Number)?.toInt() == FILES_VERSION
                }
                "link_reset" -> spaceLink?.let { resetLink(it, o) } ?: log("ignored control link_reset")
                "playback_ack" -> {
                    val apid = (o["apid"] as? Number)?.toInt()
                    if (apid != Apid.HOUSEKEEPING && apid != Apid.SENSORS) return log("ignored playback_ack for APID $apid")
                    for (c in o["seqs"] as? List<*> ?: return log("ignored playback_ack without seqs")) (c as? Number)?.let { recorder.confirm(apid, it.toInt()) }
                }
                "schedule" -> applySchedule(Schedule.fromJson(o as Map<String, Any?>))
                "contact_instruction" -> {
                    val action = o["action"] as? String
                    if (action != "HOLD" && action != "RELEASE") return log("ignored contact instruction $action")
                    instruction = ContactInstruction(action == "HOLD", (o["holdS"] as? Number)?.toLong() ?: 0L, clock.monoMs())
                }
                else -> log("ignored control ${o["type"]}")
            }
        } catch (e: Exception) { log("bad control message: ${e.message}") }
    }

    @Synchronized fun onBinary(bytes: ByteArray) {
        frames?.let { return onFramedLink(it, bytes) }
        val d = try { PacketCodec.decode(bytes) } catch (e: PacketException) { log("rejected packet: ${e.message}"); return }
        val p = d.packet
        if (p is Packet.Command) handleCommand(p)
    }

    /** A CLTU, or beside the link a plain packet with a command for the simulator. Neither can be taken for the other. */
    private fun onFramedLink(link: SpaceLink, bytes: ByteArray) {
        val plain = try { PacketCodec.decode(bytes).packet as? Packet.Command } catch (_: PacketException) { null }
        if (plain != null) {
            if (plain.opcode !in SIMULATOR_OPCODES) return log("ignored plain command, opcode ${plain.opcode}: frames are in use")
            answerPlain = true
            try { handleCommand(plain) } finally { answerPlain = false }
            return
        }
        val up = link.receive(bytes)
        if (up.authenticated) heard()
        for (raw in up.packets) {
            val c = try { PacketCodec.decode(raw).packet } catch (e: PacketException) { log("rejected packet: ${e.message}"); continue }
            safeOnly = up.safeOnly
            try {
                if (c is Packet.Command) handleCommand(c)
                else if (c is Packet.FilePdu && c.fromGround && !up.safeOnly && !up.expedited) receiveFilePdu(c.pdu)
            } finally { safeOnly = false }
        }
        for (pdu in up.securityReplies) sendPacket(Packet.SecurityReply(clock.utcMs(), false, pdu))
    }

    /** An authenticated frame arrived. Out of contact the transmitter comes on for it, before anything it holds is done. */
    private fun heard() {
        if (linkMode != LinkMode.MISSION || contact == 1) return
        val now = clock.monoMs()
        val was = linkUp()
        uplinkUntil = now + config.uplinkWindowS * 1000L
        uplinkLimit = now + UPLINK_LIMIT_S * 1000L
        frames?.transmitter(true)
        // The ground learns that the transmitter is on before it gets the answers.
        if (!was) { simStateLinkUp = true; sendSimState(now) }
    }

    /** The window starts again while a picture is on its way: the ground has nothing to send until it is there. */
    private fun holdForPicture(now: Long) {
        val until = uplinkUntil ?: return
        if (now >= until || contact == 1 || !picturesRunning()) return
        uplinkUntil = maxOf(until, minOf(now + config.uplinkWindowS * 1000L, uplinkLimit))
    }

    /** Image chunks or files that the ground asked for are not finished. */
    private fun picturesRunning() = transfers.isNotEmpty() || (filesOn && files?.transactions?.isNotEmpty() == true)

    /** The simulator's way out when one side lost its keys or numbers. It is no transmission and works out of contact. */
    private fun resetLink(link: SpaceLink, o: Map<*, *>) {
        fun answer(ok: Boolean, vararg more: Pair<String, Any>) = sink.sendText(Json.write(linkedMapOf("type" to "link_reset_ack", "ok" to ok) + more))
        val next = try {
            val from = (o["tcNumbersFrom"] as? Map<*, *>)?.entries?.associate { (k, v) -> (k as? String)?.toIntOrNull() to (v as? Number)?.toLong() }.orEmpty()
            link.reset({ KeyFile.parse(Json.write(o["keys"])) }, from.entries.mapNotNull { (k, v) -> if (k != null && v != null) k to v else null }.toMap())
        } catch (e: Exception) {
            // The texts of these two are ours and hold no key; that of any other could quote the message.
            val reason = e.message?.takeIf { e.javaClass == IllegalArgumentException::class.java || e.javaClass == IllegalStateException::class.java } ?: "malformed message"
            log("link_reset refused: $reason")
            return answer(false, "reason" to reason)
        }
        log("link security resynchronized, TC numbers from $next")
        answer(true, "tcNumbersFrom" to next.mapKeys { it.key.toString() })
    }

    /** Advance the core to monotonic time [nowMonoMs]. Call at least every ~100 ms. */
    @Synchronized fun tick(nowMonoMs: Long) {
        val now = nowMonoMs
        if (lastTick < 0) { lastTick = now; nextHk = now; nextAtt = now; nextGps = now }
        advanceModel(now)
        lastTick = now
        holdForPicture(now)
        if (uplinkUntil?.let { now >= it } == true) uplinkUntil = null
        frames?.transmitter(linkUp())
        setSlowRate()
        if (now >= nextSimState || linkUp() != simStateLinkUp) { simStateLinkUp = linkUp(); sendSimState(now) }
        updateGps()
        pollCapture(now)
        sendTransfers(now)
        pollBattery()
        checkBattery(now)
        if (linkUp() && recorder.isNotEmpty() && canPlayBack()) {
            // At the relay rate one frame waits and the others stay here, so that little is lost with the contact.
            val room = { frames?.let { it.slow && it.hasFrame(SpaceLink.PLAYBACK) } != true }
            if (playbackAck) recorder.sendWindow(now, ::sendPacket, if (relayRate()) RELAY_RESEND_MS else Recorder.RESEND_MS, room)
            else recorder.dump(::sendPacket, room)
            frames?.let { if (it.slow) it.flush(SpaceLink.PLAYBACK) }
        }
        if (now - nextHk > 5 * HK_PERIOD_MS) nextHk = now
        while (now >= nextHk) { val lag = now - nextHk; emitHousekeeping(now, lag); emitSensors(now, lag); emitCraftStatus(lag); nextHk += HK_PERIOD_MS }
        val period = if (attPeriodMs > 0 && relayRate()) maxOf(attPeriodMs, RELAY_ATT_PERIOD_MS) else attPeriodMs
        if (period == 0L || now - nextAtt > 5 * period) nextAtt = now
        nextAtt = minOf(nextAtt, now + period) // the relay rate has ended
        while (period > 0 && now >= nextAtt) { emitAttitude(now, now - nextAtt); nextAtt += period }
        if (nextGps < 0 || now - nextGps > 5 * GPS_PERIOD_MS) nextGps = now
        while (now >= nextGps) { emitGps(now - nextGps); nextGps += GPS_PERIOD_MS }
        frames?.let {
            it.endOfTick()
            if (it.runningOut && !closing) { closing = true; setSlowRate(); log("space link: numbers run out and cannot be stored, the connection has to close") }
        }
    }

    /** Recorded frames stay in the recorder while the space link cannot carry them. */
    private fun canPlayBack(): Boolean {
        val can = frames?.ready(SpaceLink.PLAYBACK) != false
        if (frames?.runningOut == true) return false // the next connection gets them
        if (!can && !playbackHeld) log("recorder playback failed: no working security association on virtual channel ${SpaceLink.PLAYBACK}, the frames are kept")
        playbackHeld = !can
        return can
    }

    // ---------------- GPS receiver (APID 10) ----------------

    /** The receiver runs only while the craft is awake (this is called from the tick), the link carries live packets, and the ground switch is on. */
    private fun updateGps() {
        val want = gpsReceiverEnabled && linkUp() && !expired
        if (want == gpsActive) return
        gpsActive = want
        try { gps?.setActive(want) } catch (e: Exception) { log("gps provider: ${e.message}") }
        try { netPos?.setActive(want) } catch (e: Exception) { log("network position provider: ${e.message}") }
    }

    /** The craft is going to sleep (power save) or the service is stopping: switch the receiver off now and stop sampling. */
    @Synchronized fun releaseGps() {
        gpsActive = false
        try { gps?.setActive(false) } catch (e: Exception) { log("gps provider: ${e.message}") }
        try { netPos?.setActive(false) } catch (e: Exception) { log("network position provider: ${e.message}") }
    }

    /** Mission time as UTC: the schedule's clock at its rate, or the real clock without a schedule. It keeps running after the schedule expires. */
    @Synchronized fun missionUtcMs(): Long {
        val s = schedule ?: return clock.utcMs()
        return s.startUtcMs + ((clock.monoMs() - t0Mono) * s.rate).toLong()
    }

    /** Simulated orbit position now: from the environment, else from the schedule track (null without one or after the schedule expired). */
    private fun simPosition(): OrbitPosition? {
        if (environment != null) return environment.position(missionUtcMs())
        val s = schedule ?: return null
        if (expired) return null
        return s.track?.at(missionS)
    }

    private fun gpsPacket(lagMs: Long): Packet.Gps {
        val sim = simPosition()
        val phys = if (gpsReceiverEnabled) gps?.sample() else null
        val state = if (phys == null) GpsState.OFF else phys.state
        val fixed = state == GpsState.FIX_2D || state == GpsState.FIX_3D
        val real = gpsRealCoordinates && fixed
        fun f(v: Double?) = v?.toFloat() ?: Float.NaN
        return Packet.Gps(
            clock.utcMs() - lagMs, false,
            f(sim?.latDeg), f(sim?.lonDeg), f(sim?.altKm), f(sim?.speedKmS),
            state, gpsRealCoordinates, gpsReceiverEnabled,
            phys?.satsInView ?: 0, phys?.satsUsed ?: 0, phys?.meanCn0DbHz ?: Float.NaN, phys?.hAccM ?: Float.NaN,
            phys?.fixAgeMs?.let { it / 1000f } ?: Float.NaN,
            if (real) f(phys?.latDeg) else Float.NaN, if (real) f(phys?.lonDeg) else Float.NaN, if (real) f(phys?.altM) else Float.NaN,
            netPosBlock(), config.gpsSource == 2,
        )
    }

    /**
     * Network (Wi-Fi) position block. State, accuracy and age are always sent; the coordinates only while the real-coordinates
     * switch is on and there is a current position. Null without a provider (the packet then stays at the older length).
     */
    private fun netPosBlock(): Packet.NetPos? {
        if (netPos == null) return null
        val n = if (gpsReceiverEnabled) netPos.sample() else null
        val state = n?.state ?: NetPosState.OFF
        val shown = gpsRealCoordinates && state == NetPosState.POSITION
        fun f(v: Double?) = v?.toFloat() ?: Float.NaN
        return Packet.NetPos(
            state, n?.accM ?: Float.NaN, n?.ageMs?.let { it / 1000f } ?: Float.NaN,
            if (shown) f(n?.latDeg) else Float.NaN, if (shown) f(n?.lonDeg) else Float.NaN, if (shown) f(n?.altM) else Float.NaN,
        )
    }

    private fun emitGps(lagMs: Long) {
        if (!linkUp()) return
        sendPacket(gpsPacket(lagMs))
    }

    // ---------------- power save support (decisions live in PowerSaveController) ----------------

    /**
     * True when the craft may sleep now: power save mode, a loaded schedule in MISSION link mode that has not
     * expired, and out of contact. In ENGINEERING link mode or without a schedule there is no contact to wait for.
     */
    fun canSleep(): Boolean = synchronized(this) { sleepAllowed() && !uplinkHeld() && contact == 0 }

    /**
     * [canSleep] without the contact and uplink conditions: the contact handshake goes on.
     */
    @Synchronized fun sleepAllowed(): Boolean =
        mode == MODE_POWER_SAVE && schedule != null && linkMode == LinkMode.MISSION && !expired

    /** An authenticated frame holds the transmitter on: the craft does not sleep until the window ends. */
    @Synchronized fun uplinkHeld(): Boolean = uplinkUntil != null

    /** Milliseconds (real time) from [nowMonoMs] to the next AOS event not yet applied, 0 if due, null if none. */
    @Synchronized fun msToNextAos(nowMonoMs: Long): Long? {
        val s = schedule ?: return null
        if (expired) return null
        val target = minOf((nowMonoMs - t0Mono) / 1000.0 * s.rate, s.validForS)
        for (i in eventIdx until s.events.size) {
            val e = s.events[i]
            if (e.kind == "AOS" && e.tS <= s.validForS) return maxOf(0L, ((e.tS - target) / s.rate * 1000.0).toLong())
        }
        return null
    }

    /**
     * Bring the model up to [nowMonoMs] and record one housekeeping frame in the on-board recorder, whatever the
     * link state. Used for the brief engineering wakes of power save, when no radio link exists.
     */
    @Synchronized fun recordEngineeringSample(nowMonoMs: Long) {
        if (lastTick < 0) { lastTick = nowMonoMs; nextHk = nowMonoMs; nextAtt = nowMonoMs }
        advanceModel(nowMonoMs)
        lastTick = nowMonoMs
        pollBattery()
        recorder.add(housekeeping(nowMonoMs, 0))
    }

    // ---------------- link and model ----------------

    private fun linkUp() = linkMode == LinkMode.ENGINEERING || contact == 1 || (framesOn && uplinkUntil != null)

    private fun applySchedule(s: Schedule) {
        val now = clock.monoMs()
        schedule = s; t0Mono = now; missionS = 0.0; eventIdx = 0; expired = false; passId++
        contact = if (s.initialContact) 1 else 0; sun = s.initialSun; linkMode = s.linkMode
        power = s.power; socWh = power.initialSocPct.coerceIn(0.0, 100.0) * power.capacityWh / 100.0
        lastTick = now
        environment?.let { sun = it.sun(s.startUtcMs) }
        if (s.keepState) vehicle?.moveTo(s.startUtcMs) else vehicle?.reset(s.startUtcMs)
        refreshModel()
        missionId = s.missionId
        sink.sendText(Json.write(linkedMapOf("type" to "schedule_ack", "missionId" to s.missionId)))
        sendSimState(now)
    }

    private fun refreshModel() {
        if (vehicle != null) { genW = vehicle.generationW; loadW = vehicle.loadW; return }
        genW = if (SunModel.lit(sun)) power.generationSunlitW else 0.0
        loadW = if (mode == 1) power.loadNominalW else power.loadSafeW
    }

    private fun integrate(simS: Double) {
        if (simS <= 0) return
        refreshModel()
        socWh = (socWh + (genW - loadW) * simS / 3600.0).coerceIn(0.0, power.capacityWh)
    }

    /** Integrate power over [simS] mission seconds from [fromUtcMs], following the environment's sunlight when there is one. */
    private fun integrateSpan(fromUtcMs: Long, simS: Double) {
        if (environment == null) return integrate(simS)
        if (simS <= 0) return
        if (vehicle != null) {
            val to = fromUtcMs + (simS * 1000).toLong()
            vehicle.advanceTo(to, mode); sun = environment.sun(to)
            return refreshModel()
        }
        val n = Math.ceil(simS / ENVIRONMENT_STEP_S).toInt(); val h = simS / n
        for (i in 0 until n) { sun = environment.sun(fromUtcMs + ((i + 0.5) * h * 1000).toLong()); integrate(h) }
        sun = environment.sun(fromUtcMs + (simS * 1000).toLong())
        refreshModel()
    }

    private fun advanceModel(now: Long) {
        val s = schedule
        if (s == null) { val dt = (now - lastTick) / 1000.0; integrateSpan(clock.utcMs() - (dt * 1000).toLong(), dt); return }
        val target = (now - t0Mono) / 1000.0 * s.rate
        if (expired) {
            // The plan has run out, but a craft that owns its environment stays in orbit.
            if (environment != null) { integrateSpan(s.startUtcMs + (missionS * 1000).toLong(), target - missionS); missionS = target }
            return
        }
        val cap = minOf(target, s.validForS)
        fun advanceTo(tS: Double) = integrateSpan(s.startUtcMs + (missionS * 1000).toLong(), tS - missionS)
        while (eventIdx < s.events.size && s.events[eventIdx].tS <= cap) {
            val e = s.events[eventIdx++]
            advanceTo(e.tS); missionS = maxOf(missionS, e.tS)
            applyEvent(e.kind)
        }
        advanceTo(cap); missionS = cap
        if (target >= s.validForS) { expired = true; contact = 2; if (environment == null) sun = 3; refreshModel() }
    }

    private fun applyEvent(kind: String) {
        if (environment != null && (kind.startsWith("ECLIPSE") || kind.startsWith("PENUMBRA"))) return
        when (kind) {
            "AOS" -> { contact = 1; passId++ }
            "LOS" -> contact = 0
            "ECLIPSE_ENTER" -> sun = 0
            "ECLIPSE_EXIT", "PENUMBRA_EXIT" -> sun = 2
            "PENUMBRA_ENTER" -> sun = 1
            "CAPTURE" -> scheduledCapture()
        }
        refreshModel()
    }

    private fun scheduledCapture() {
        if (mode != 1) { captureState = 3; log("scheduled capture skipped: SAFE"); return }
        if (pending != null) { log("scheduled capture skipped: busy"); return }
        startCapture(null)
    }

    private fun pollBattery() {
        val s = battery?.sample() ?: return
        fun upd(i: Int, v: Float?) { if (v != null) { physVal[i] = v; physTime[i] = s.sampleMonoMs } }
        upd(0, s.levelPct); upd(1, s.volts); upd(2, s.amps); upd(3, s.tempC)
    }

    /** Reported charge in percent, whatever its source, or null while it is stale or unavailable. */
    private fun chargePct(now: Long): Double? = resolve(0, now).takeIf { it.quality == 0 && !it.effective.isNaN() }?.effective?.toDouble()

    /** Below the charge that a return to NOMINAL needs. */
    private fun batteryTooLow() = config.lowBattery?.let { r -> chargePct(clock.monoMs())?.let { it < r.nominalFromPct } } ?: false

    /** The charge fell below the lower limit and has not reached the upper one since. */
    private var batteryLow = false
    /** Commands that would drain the battery are refused, in every mode. */
    private fun savingBattery() = batteryLow && batteryTooLow()

    /** Save the battery without waiting for the ground. The way back to NOMINAL is always a command. */
    private fun checkBattery(now: Long) {
        val rule = config.lowBattery ?: return
        val pct = chargePct(now) ?: return
        if (pct >= rule.nominalFromPct) batteryLow = false
        if (pct >= rule.safeBelowPct) return
        val isNew = !batteryLow; batteryLow = true
        // The panels are what fills it again. Doing this at every check also catches what was set while the charge was unknown.
        if (vehicle?.canPoint == true) vehicle.setPointing(Pointing.SUN)
        // A heater left on drains the battery; one left off lets it freeze, and a frozen battery takes no charge.
        if (isNew || vehicle?.equipment?.get(Equipment.HEATER - 1) == Equipment.HEATER_ON) vehicle?.setEquipment(Equipment.HEATER, Equipment.HEATER_AUTO)
        if (mode != 1) return
        mode = 0; modeReason = ModeReason.LOW_BATTERY; refreshModel()
        log("low battery: NOMINAL to SAFE")
    }

    private fun simValue(i: Int): Float {
        if (vehicle != null) return when (i) {
            0 -> vehicle.socPct; 1 -> vehicle.volts; 2 -> vehicle.amps; 3 -> vehicle.batteryC; 4 -> vehicle.generationW; 5 -> vehicle.loadW; else -> vehicle.sunSensorLux
        }.toFloat()
        val soc = modeledSocPct
        val volts = 3.4 + 0.8 * soc / 100.0
        return when (i) {
            0 -> soc; 1 -> volts; 2 -> (genW - loadW) / volts; 3 -> 25.0; 4 -> genW; 5 -> loadW; else -> SunModel.illuminanceLx(sun).toDouble()
        }.toFloat()
    }

    /** Measured ambient light in lux from the phone, or NaN: absent on the desktop simulator, whose sensors are simulated. */
    private fun physicalLight(): Float {
        if ((config.sensorSources?.get(0) ?: config.sensorsSource) != 1) return Float.NaN
        return sensors?.sample()?.lightLux ?: Float.NaN
    }

    private fun resolve(i: Int, now: Long): ChannelReading {
        val phys = when { i < 4 -> physVal[i]; i == SUN_CHANNEL -> physicalLight(); else -> Float.NaN }
        val havePhys = !phys.isNaN()
        // The light sensor reports on change only, so a held value counts as current while it is registered.
        val age = if (havePhys && i < 4) maxOf(0L, now - physTime[i]) else 0L
        val sim = simValue(i)
        var policy = basePolicy[i]
        if (ovUntil[i] >= 0 && now < ovUntil[i]) {
            return ChannelReading(phys, sim, ovValue[i], 2, Policy.OVERRIDE, 0, 0)
        }
        if (ovUntil[i] >= 0) ovUntil[i] = -1
        val physQuality = if (age > STALE_MS) 1 else 0
        return when (policy) {
            Policy.PHYSICAL ->
                if (havePhys) ChannelReading(phys, sim, phys, 1, policy, physQuality, age)
                else ChannelReading(phys, sim, Float.NaN, 0, policy, 2, 0)
            Policy.AUTO ->
                if (havePhys && age <= STALE_MS) ChannelReading(phys, sim, phys, 1, policy, 0, age)
                else ChannelReading(phys, sim, sim, 2, policy, 0, 0)
            else -> ChannelReading(phys, sim, sim, 2, Policy.SIMULATED, 0, 0)
        }
    }

    private fun housekeeping(now: Long, lagMs: Long): Packet.Housekeeping {
        val list = images.list()
        return Packet.Housekeeping(
            clock.utcMs() - lagMs, false, mode, missionElapsedS, contact, sun, linkMode.code,
            List(CHANNEL_COUNT) { resolve(it, now) }, minOf(list.size, 255), list.lastOrNull()?.id ?: 0, captureState,
            recorder.housekeepingDepth, bootCount,
        )
    }

    private fun emitHousekeeping(now: Long, lagMs: Long) {
        val hk = housekeeping(now, lagMs)
        if (linkUp()) sendPacket(hk) else recorder.add(hk)
    }

    private fun sensorsPacket(now: Long, lagMs: Long): Packet.Sensors {
        val s = sensors?.sample()
        val nan3 = List(3) { Float.NaN }
        fun v3(a: FloatArray?) = if (a != null && a.size == 3) a.toList() else nan3
        if (s == null) return Packet.Sensors(clock.utcMs() - lagMs, false, Float.NaN, Float.NaN, Float.NaN, nan3, nan3, nan3, config.sensorsSource, 0, config.sensorSources)
        val age = s.oldestMonoMs?.let { maxOf(0L, now - it) } ?: 0L
        return Packet.Sensors(
            clock.utcMs() - lagMs - age, false, s.lightLux ?: Float.NaN, s.pressureHpa ?: Float.NaN, s.proximityCm ?: Float.NaN,
            v3(s.accel), v3(s.gyro), v3(s.mag), config.sensorsSource, age, config.sensorSources,
        )
    }

    private fun emitSensors(now: Long, lagMs: Long) {
        val p = sensorsPacket(now, lagMs)
        if (linkUp()) sendPacket(p) else recorder.add(p)
    }

    private fun emitCraftStatus(lagMs: Long) {
        val v = vehicle?.status() ?: return
        if (linkUp()) sendPacket(Packet.CraftStatus(clock.utcMs() - lagMs, false, v.wheelRpm, v.dipoleAm2, v.panelW, 2,
            Packet.CraftStatus.Control(v.controlMode, modeReason, v.sunAngleDeg),
            v.tempC?.let { Packet.CraftStatus.Thermal(it, v.heaterOn) },
            if (v.tempC != null) Packet.CraftStatus.PointingState(v.pointing, v.nadirAngleDeg) else null,
            if (v.tempC != null) vehicle.equipment else null))
    }

    private fun emitAttitude(now: Long, lagMs: Long) {
        if (!linkUp()) return
        val a = attitude?.sample()
        val pkt = if (a == null) Packet.Attitude(clock.utcMs() - lagMs, false, Float.NaN, Float.NaN, Float.NaN, Float.NaN, config.attitudeSource, 2, 0)
        else {
            val age = maxOf(0L, now - a.sampleMonoMs)
            Packet.Attitude(clock.utcMs() - lagMs - age, false, a.qx, a.qy, a.qz, a.qw, config.attitudeSource, if (age > STALE_MS) 1 else 0, age)
        }
        sendPacket(pkt)
    }

    /** Returns the sequence count the packet was sent with. */
    private fun sendPacket(p: Packet): Int {
        val n = seq.next(p.apid); val bytes = PacketCodec.encode(p, n); val link = frames
        when {
            link == null -> sink.sendBinary(bytes)
            // What waits for the end of the tick has lower sequence counts, so it goes first.
            answerPlain -> { link.flush(SpaceLink.LIVE); sink.sendBinary(bytes) }
            p is Packet.ImageChunk || p is Packet.FilePdu -> link.send(SpaceLink.IMAGES, bytes)
            (p is Packet.Housekeeping && p.playback) || (p is Packet.Sensors && p.playback) -> link.send(SpaceLink.PLAYBACK, bytes)
            else -> link.send(SpaceLink.LIVE, bytes, urgent = p is Packet.Verification || p is Packet.SecurityReply)
        }
        return n
    }

    // ---------------- commands ----------------

    private fun verify(id: Long, stage: Int, reason: Int, payload: ByteArray = ByteArray(0)) {
        if (stage == Stage.ACCEPTED) lastCommandMono = clock.monoMs()
        sendPacket(Packet.Verification(clock.utcMs(), false, id, stage, reason, payload))
        if (stage != Stage.ACCEPTED) remember(id, Final(stage, payload))
    }

    /** A value that cannot be stored must not stop the command that changes it. */
    private fun store(key: String, value: String) { try { kv.putString(key, value) } catch (e: Exception) { log("$key not stored: ${e.javaClass.simpleName}") } }

    private fun remember(id: Long, f: Final) {
        cmdLog.remove(id); cmdLog[id] = f
        while (cmdLog.size > CMD_HISTORY) cmdLog.remove(cmdLog.keys.first())
        store(KEY_CMDS, cmdLog.entries.joinToString("\n") { "${it.key}:${it.value.stage}:${hex(it.value.payload)}" })
    }

    private fun reject(id: Long, reason: Int) = verify(id, Stage.REJECTED, reason)

    private fun handleCommand(c: Packet.Command) {
        val id = c.commandId
        if (pending?.commandId == id) {
            sendPacket(Packet.Verification(clock.utcMs(), false, id, Stage.ACCEPTED, Reason.DUPLICATE, ByteArray(0))); return
        }
        if (transfers.any { it.commandId == id }) {
            sendPacket(Packet.Verification(clock.utcMs(), false, id, Stage.ACCEPTED, Reason.DUPLICATE, ByteArray(0))); return
        }
        cmdLog[id]?.let {
            sendPacket(Packet.Verification(clock.utcMs(), false, id, it.stage, Reason.DUPLICATE, it.payload)); return
        }
        val op = c.opcode
        // Sent again after a restart the frame would count a second time. SAFE twice does no harm.
        if (safeOnly && !(op == Opcode.SET_MODE && c.args.size == 1 && c.args[0].toInt() == 0)) return reject(id, Reason.HARDWARE_FAILURE)
        val known = when (op) {
            in 1..8 -> true
            Opcode.SET_FAULT -> vehicle != null
            Opcode.SET_POINTING -> vehicle?.canPoint == true
            Opcode.SET_EQUIPMENT -> vehicle?.equipment != null
            else -> false
        }
        // Inside the link there is only the spacecraft, and it does not know the simulator's commands.
        if (!known || (framesOn && !answerPlain && op in SIMULATOR_OPCODES)) return reject(id, Reason.UNKNOWN_OPCODE)
        if (op <= 5 || op == Opcode.SET_POINTING || op == Opcode.SET_EQUIPMENT) {
            // With frames in use a command comes in an authenticated frame, and needs no contact.
            if (!framesOn && linkMode == LinkMode.MISSION && contact != 1 && !expired) return reject(id, Reason.NO_CONTACT)
            if (expired && op != Opcode.PING) return reject(id, Reason.ENVIRONMENT_UNKNOWN)
        }
        val a = ByteBuffer.wrap(c.args).order(ByteOrder.BIG_ENDIAN)
        when (op) {
            Opcode.PING -> { verify(id, Stage.ACCEPTED, 0); verify(id, Stage.COMPLETED, 0) }
            Opcode.SET_MODE -> {
                // args: u8 mode (0 SAFE, 1 NOMINAL, 2 POWER_SAVE); POWER_SAVE may add u16 engineeringIntervalS (big-endian).
                val m = if (c.args.isEmpty()) -1 else c.args[0].toInt() and 0xFF
                val okShape = (c.args.size == 1 && m in 0..2) || (c.args.size == 3 && m == MODE_POWER_SAVE)
                if (!okShape) return reject(id, Reason.BAD_ARGUMENTS)
                val interval = if (c.args.size == 3) ((c.args[1].toInt() and 0xFF) shl 8) or (c.args[2].toInt() and 0xFF) else null
                if (interval != null && interval > ENG_INTERVAL_MAX_S) return reject(id, Reason.BAD_ARGUMENTS)
                if (m == 1 && batteryTooLow()) return reject(id, Reason.LOW_BATTERY)
                verify(id, Stage.ACCEPTED, 0)
                // SAFE again changes nothing about why the craft is there.
                if (!(m == 0 && mode == 0 && modeReason == ModeReason.LOW_BATTERY && batteryTooLow())) modeReason = ModeReason.COMMAND
                mode = m
                if (interval != null) { engineeringIntervalS = interval; store(KEY_ENG_INTERVAL, interval.toString()) }
                store(KEY_POWER_SAVE, if (m == MODE_POWER_SAVE) "1" else "0")
                refreshModel()
                verify(id, Stage.COMPLETED, 0)
            }
            Opcode.CAPTURE -> {
                if (c.args.isNotEmpty()) return reject(id, Reason.BAD_ARGUMENTS)
                if (mode != 1) return reject(id, Reason.WRONG_MODE)
                if (captureState == 1) return reject(id, Reason.BUSY)
                verify(id, Stage.ACCEPTED, 0)
                if (camera == null) return reject(id, Reason.HARDWARE_FAILURE)
                startCapture(id)
            }
            Opcode.LIST_IMAGES -> {
                if (c.args.isNotEmpty()) return reject(id, Reason.BAD_ARGUMENTS)
                verify(id, Stage.ACCEPTED, 0)
                val list = images.list().takeLast(255)
                val bb = ByteBuffer.allocate(1 + list.size * 18).order(ByteOrder.BIG_ENDIAN)
                bb.put(list.size.toByte())
                for (i in list) { bb.putShort(i.id.toShort()); bb.putInt(i.length.toInt()); bb.putInt(i.crc32.toInt()); bb.putLong(i.capturedUtcMs) }
                verify(id, Stage.COMPLETED, 0, bb.array())
            }
            Opcode.GET_IMAGE -> {
                // args: u16 imageId, then up to MAX_IMAGE_RANGES of (u16 firstChunk, u16 chunks); without a range the whole image is sent.
                if (c.args.size < 2 || (c.args.size - 2) % 4 != 0 || c.args.size > 2 + 4 * MAX_IMAGE_RANGES) return reject(id, Reason.BAD_ARGUMENTS)
                val imgId = a.short.toInt() and 0xFFFF
                val data = images.load(imgId) ?: return reject(id, Reason.NOT_FOUND)
                val count = maxOf(1, (data.size + PacketCodec.MAX_CHUNK - 1) / PacketCodec.MAX_CHUNK)
                val ranges = List((c.args.size - 2) / 4) { val first = a.short.toInt() and 0xFFFF; first until first + (a.short.toInt() and 0xFFFF) }
                if (ranges.any { it.isEmpty() || it.last >= count }) return reject(id, Reason.BAD_ARGUMENTS)
                if (ranges.isEmpty() && filesOn && files != null) return sendPicture(files, id, imgId, data)
                if (transfers.size >= MAX_TRANSFERS) return reject(id, Reason.BUSY)
                verify(id, Stage.ACCEPTED, 0)
                // Every chunk goes out once, however the ranges overlap.
                val wanted = if (ranges.isEmpty()) (0 until count).toList() else ranges.flatten().distinct().sorted()
                val now = clock.monoMs()
                frames?.flush(SpaceLink.LIVE) // the answer goes before the first chunk
                if (transfers.isEmpty()) transmitterFreeAt = maxOf(transmitterFreeAt, now.toDouble())
                transfers.addLast(Transfer(id, imgId, data, Crc.crc32(data), count, wanted))
                sendTransfers(now)
            }
            Opcode.SET_GPS -> {
                // args: u8 receiver (0 off, 1 on), u8 realCoordinates (0 not sent, 1 sent). Both kept across restarts.
                if (c.args.size != 2) return reject(id, Reason.BAD_ARGUMENTS)
                val rx = c.args[0].toInt() and 0xFF; val real = c.args[1].toInt() and 0xFF
                if (rx > 1 || real > 1) return reject(id, Reason.BAD_ARGUMENTS)
                verify(id, Stage.ACCEPTED, 0)
                gpsReceiverEnabled = rx == 1; gpsRealCoordinates = real == 1
                store(KEY_GPS_RECEIVER, rx.toString()); store(KEY_GPS_REAL, real.toString())
                updateGps()
                verify(id, Stage.COMPLETED, 0)
            }
            Opcode.SET_OVERRIDE -> {
                if (c.args.size != 7) return reject(id, Reason.BAD_ARGUMENTS)
                val ch = a.get().toInt() and 0xFF; val v = a.float; val dur = a.short.toInt() and 0xFFFF
                if (ch >= CHANNEL_COUNT || v.isNaN() || v.isInfinite() || dur !in 1..600) return reject(id, Reason.BAD_ARGUMENTS)
                verify(id, Stage.ACCEPTED, 0)
                ovValue[ch] = v; ovUntil[ch] = clock.monoMs() + dur * 1000L
                verify(id, Stage.COMPLETED, 0)
            }
            Opcode.SET_FAULT -> {
                // args: u8 fault, u8 active. Only a craft with a vehicle model knows this command.
                if (c.args.size != 2 || c.args[1].toInt() !in 0..1 || !vehicle!!.setFault(c.args[0].toInt() and 0xFF, c.args[1].toInt() == 1)) return reject(id, Reason.BAD_ARGUMENTS)
                verify(id, Stage.ACCEPTED, 0); verify(id, Stage.COMPLETED, 0)
            }
            Opcode.SET_POINTING -> {
                // args: u8 target (0 off, 1 Sun, 2 nadir). Not kept across restarts: a restarted craft points at the Sun.
                if (c.args.size != 1) return reject(id, Reason.BAD_ARGUMENTS)
                val target = c.args[0].toInt() and 0xFF
                // Saving the battery comes first until it has recovered.
                if (target in listOf(Pointing.OFF, Pointing.NADIR) && savingBattery()) return reject(id, Reason.LOW_BATTERY)
                if (!vehicle!!.setPointing(target)) return reject(id, Reason.BAD_ARGUMENTS)
                verify(id, Stage.ACCEPTED, 0); verify(id, Stage.COMPLETED, 0)
            }
            Opcode.SET_EQUIPMENT -> {
                // args: u8 item, u8 setting, see Equipment. Not kept across restarts: a restarted craft has setting 0 everywhere.
                if (c.args.size != 2) return reject(id, Reason.BAD_ARGUMENTS)
                val item = c.args[0].toInt() and 0xFF; val setting = c.args[1].toInt() and 0xFF
                if (item == Equipment.HEATER && setting == Equipment.HEATER_ON && savingBattery()) return reject(id, Reason.LOW_BATTERY)
                if (!vehicle!!.setEquipment(item, setting)) return reject(id, Reason.BAD_ARGUMENTS)
                verify(id, Stage.ACCEPTED, 0); verify(id, Stage.COMPLETED, 0)
                if (item == Equipment.DOWNLINK_RATE) { setSlowRate(); sendSimState(clock.monoMs()) }
            }
            Opcode.CLEAR_OVERRIDE -> {
                if (c.args.size != 1 || (c.args[0].toInt() and 0xFF) >= CHANNEL_COUNT) return reject(id, Reason.BAD_ARGUMENTS)
                verify(id, Stage.ACCEPTED, 0)
                ovUntil[c.args[0].toInt() and 0xFF] = -1
                verify(id, Stage.COMPLETED, 0)
            }
        }
    }

    private fun rateSetting() = vehicle?.equipment?.get(Equipment.DOWNLINK_RATE - 1)
    /** The rate that the ground chose instead of the high one. */
    private fun chosenBps() = when (rateSetting()) {
        Equipment.RATE_LOW -> config.radio?.downlinkLowBps
        Equipment.RATE_RELAY -> config.radio?.downlinkRelayBps
        else -> null
    }
    private fun downlinkBps() = chosenBps() ?: config.radio!!.downlinkBps
    private fun paced() = config.radio != null && linkMode == LinkMode.MISSION
    /** At the relay rate a frame takes about a second, so telemetry has to share the transmitter with everything else. */
    private fun relayRate() = paced() && rateSetting() == Equipment.RATE_RELAY && chosenBps() != null
    private fun setSlowRate() {
        val link = frames ?: return
        link.setSlowRate(if (relayRate() && !closing) downlinkBps() else null) // before it closes, the answers have to go
        // The link keeps the time itself while it is slow, and that gives no transmit credit afterwards.
        if (link.slow) transmitterFreeAt = maxOf(transmitterFreeAt, clock.monoMs().toDouble())
    }
    /** Whether pictures and files have to wait. The relay rate keeps one of their frames ready. */
    private fun transmitterBusy(now: Long): Boolean {
        val link = frames
        return if (link != null && link.slow) link.hasFrame(SpaceLink.IMAGES) else paced() && transmitterFreeAt > now
    }

    /**
     * Send what the transmitter has time for. A craft with a radio sends chunks at its bit rate, in real seconds; without
     * one, or in ENGINEERING, everything goes at once. Out of contact the rest is dropped: the ground asks again for what
     * it misses. Telemetry between the chunks is not counted. With frames in use the bit rate is that of the frames, so
     * packet headers, security fields and the fill of the last frame take their time too. Frames cost computing time, so
     * with them only [CHUNKS_AT_ONCE] go in one call, and the next tick goes on: other callers get the core in between.
     */
    private fun sendTransfers(now: Long) {
        syncFiles(now)
        if (sendChunks(now)) sendFiles(now)
    }

    /** False while chunks still wait, so that nothing else takes their turn. */
    private fun sendChunks(now: Long): Boolean {
        var left = if (frames != null) CHUNKS_AT_ONCE else Int.MAX_VALUE
        while (true) {
            val t = transfers.firstOrNull() ?: return true
            if (!linkUp()) { transfers.removeFirst(); reject(t.commandId, Reason.NO_CONTACT); continue }
            val ready = frames?.ready(SpaceLink.IMAGES) != false
            if (frames?.runningOut == true) return false // ends with the connection, without a final answer
            if (!ready) { transfers.removeFirst(); reject(t.commandId, Reason.HARDWARE_FAILURE); continue }
            val paced = paced()
            while (t.next < t.wanted.size) {
                if (transmitterBusy(now) || left-- == 0) return false
                val k = t.wanted[t.next++]; val from = k * PacketCodec.MAX_CHUNK
                val part = t.data.copyOfRange(from, minOf(t.data.size, from + PacketCodec.MAX_CHUNK))
                val link = frames; val sentBefore = link?.framesSent ?: 0L
                sendPacket(Packet.ImageChunk(clock.utcMs(), false, t.imageId, k, t.chunkCount, t.data.size.toLong(), t.crc, part))
                val chunkFrames = if (link != null) link.framesSent - sentBefore else 0L
                sendBesideChunk(now, paced)
                // Until the last chunk the open frame waits for the next one instead of going out half empty.
                val flushedFrom = link?.framesSent ?: 0L
                if (t.next == t.wanted.size) link?.flush(SpaceLink.IMAGES)
                // The frames of the chunk and of the flush: the PDU beside it has counted its own.
                val bits = if (link != null) (chunkFrames + link.framesSent - flushedFrom) * SpaceLink.FRAME_BITS.toDouble() else part.size * 8.0
                if (paced) transmitterFreeAt += bits * 1000.0 / downlinkBps()
            }
            // The last chunk has to be out before the transfer counts as done.
            if (frames?.slow == true) { if (frames!!.waiting(SpaceLink.IMAGES)) return false } else if (transmitterBusy(now)) return false
            transfers.removeFirst()
            verify(t.commandId, Stage.COMPLETED, 0, u16b(t.imageId) + u16b(t.chunkCount))
        }
    }

    /** Beside a chunk go the ACKs that are due and one more file PDU, so that chunks do not hold the transactions up. */
    private fun sendBesideChunk(now: Long, paced: Boolean) {
        val entity = files ?: return
        val link = frames ?: return
        if (!canSendFiles()) return
        do {
            val ack = entity.hasAck
            val sentBefore = link.framesSent
            val pdu = entity.nextPdu(now) ?: break
            sendPacket(Packet.FilePdu(pdu))
            if (paced) transmitterFreeAt += (link.framesSent - sentBefore) * SpaceLink.FRAME_BITS * 1000.0 / downlinkBps()
        } while (ack)
        logEnded(entity)
    }

    // ---------------- pictures by CFDP ----------------

    /** Out of contact, without a ground that takes files or a working VC 2, the transactions stand still (727.0 4.12). */
    private fun canSendFiles(): Boolean {
        val link = frames ?: return false
        return filesOn && linkUp() && link.ready(SpaceLink.IMAGES) && !link.runningOut
    }

    private fun syncFiles(now: Long) {
        val entity = files ?: return
        if (canSendFiles()) return entity.thaw(now)
        entity.freeze(now)
        filesIdle = true // a gap gives no transmit credit
    }

    /** GET_IMAGE without ranges from a ground that takes files. It is complete once the transaction exists. */
    private fun sendPicture(entity: SenderEntity, id: Long, imageId: Int, data: ByteArray) {
        val now = clock.monoMs()
        syncFiles(now)
        val name = "images/$imageId.jpg"
        val running = entity.find(name)
        if (running == null && entity.transactions.size >= MAX_TRANSFERS) return reject(id, Reason.BUSY)
        verify(id, Stage.ACCEPTED, 0)
        val link = frames
        if (link != null && !link.ready(SpaceLink.IMAGES) && !link.runningOut) return reject(id, Reason.HARDWARE_FAILURE)
        val transaction = running ?: try {
            entity.start(GROUND_ENTITY, name, name, BytesSource(data), now, listOf(pictureNote(imageId, data)))
        } catch (e: Exception) {
            log("picture $imageId not started: ${e.javaClass.simpleName}")
            null
        } ?: return reject(id, Reason.HARDWARE_FAILURE)
        verify(id, Stage.COMPLETED, 0, u16b(imageId) + u16b(0) + u32b(transaction.sequence))
        frames?.flush(SpaceLink.LIVE) // the answer goes before the first PDU
        sendTransfers(now)
    }

    /** Message to user: `KLIM`, real and mission time of the capture, CRC-32 of the picture. */
    private fun pictureNote(imageId: Int, data: ByteArray): Tlv {
        val real = images.list().firstOrNull { it.id == imageId }?.capturedUtcMs ?: 0L
        val mission = captureTimes().firstOrNull { it.startsWith("$imageId,$real,") }?.substringAfterLast(',')?.toLongOrNull() ?: real
        val note = ByteBuffer.allocate(24).order(ByteOrder.BIG_ENDIAN)
        note.put("KLIM".toByteArray(Charsets.US_ASCII)).putLong(real).putLong(mission).putInt(Crc.crc32(data).toInt())
        return Tlv(TlvType.MESSAGE_TO_USER, note.array())
    }

    private fun captureTimes() = try { kv.getString(KEY_CAPTURE_TIMES)?.lines().orEmpty() } catch (_: Exception) { emptyList() }

    /** The image store keeps the real time only. */
    private fun rememberCaptureTime(imageId: Int, realMs: Long) {
        val others = captureTimes().filterNot { it.startsWith("$imageId,") }.takeLast(254)
        store(KEY_CAPTURE_TIMES, (others + "$imageId,$realMs,${missionUtcMs()}").joinToString("\n"))
    }

    /** Kept across restarts, and on disk before it is used: the ground must never see one number for two transfers. */
    private fun nextTransactionNumber(): Long {
        val next = ((kv.getString(KEY_TRANSACTION)?.toLongOrNull() ?: 0L) + 1) and 0xFFFF_FFFFL
        kv.putString(KEY_TRANSACTION, next.toString())
        return next
    }

    private fun receiveFilePdu(pdu: ByteArray) {
        val entity = files ?: return
        if (!filesOn) return log("ignored file PDU: the ground did not take files")
        val now = clock.monoMs()
        syncFiles(now)
        if (!entity.receive(pdu, now)) log("ignored file PDU")
        logEnded(entity)
    }

    private fun logEnded(entity: SenderEntity) {
        for (t in entity.takeEnded()) log("file ${t.sourceName}, transaction ${t.sequence}: ${t.state}, condition ${t.condition}")
    }

    /** Paced like the chunks: PDUs leave when the transmitter has time, and the last frame goes when there is no more. */
    private fun sendFiles(now: Long) {
        val entity = files ?: return
        val link = frames ?: return
        if (!canSendFiles()) return
        val paced = paced()
        if (filesIdle) transmitterFreeAt = maxOf(transmitterFreeAt, now.toDouble())
        var left = FILE_PDUS_AT_ONCE
        while (true) {
            if (transmitterBusy(now) || left-- == 0) { filesIdle = false; break }
            val sentBefore = link.framesSent
            val pdu = entity.nextPdu(now)
            if (pdu != null) sendPacket(Packet.FilePdu(pdu)) else link.flush(SpaceLink.IMAGES)
            if (paced) transmitterFreeAt += (link.framesSent - sentBefore) * SpaceLink.FRAME_BITS * 1000.0 / downlinkBps()
            if (pdu == null) { filesIdle = true; break }
        }
        logEnded(entity)
    }

    /** Start a capture without waiting for it. [commandId] is null for a scheduled capture. */
    private fun startCapture(commandId: Long?) {
        val cam = camera
        if (cam == null) { captureState = 3; return }
        val token = ++captureToken
        pending = PendingCapture(token, commandId, clock.monoMs())
        captureState = 1
        try {
            cam.capture { r -> finished.add(Finished(token, r)) }
        } catch (e: Exception) {
            finished.add(Finished(token, CaptureResult.Failure("provider threw: $e")))
        }
    }

    /** Called from tick(): finish or time out the pending capture. Results for abandoned captures are dropped. */
    private fun pollCapture(now: Long) {
        while (true) {
            val f = finished.poll() ?: break
            val p = pending
            if (p == null || p.token != f.token) continue
            when (val r = f.result) {
                is CaptureResult.Success -> {
                    val real = clock.utcMs()
                    val img = images.save(r.jpeg, real); captureState = 2; pending = null
                    if (config.link != null) rememberCaptureTime(img, real)
                    log("capture -> $img")
                    p.commandId?.let { verify(it, Stage.COMPLETED, 0, u16b(img)) }
                }
                is CaptureResult.Failure -> failCapture(p, r.message)
            }
        }
        val p = pending
        if (p != null && now - p.startMono > CAPTURE_TIMEOUT_MS) failCapture(p, "timed out")
    }

    private fun failCapture(p: PendingCapture, why: String) {
        log("capture failed: $why")
        captureState = 3; pending = null
        p.commandId?.let { verify(it, Stage.REJECTED, Reason.HARDWARE_FAILURE) }
    }

    private fun u16b(v: Int) = byteArrayOf((v shr 8).toByte(), v.toByte())
    private fun u32b(v: Long) = u16b((v ushr 16).toInt()) + u16b(v.toInt())
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    private fun unhex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}
