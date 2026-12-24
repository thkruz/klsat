package space.klsat.core

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32

/** Raised by [PacketCodec.decode] for any packet the protocol says must be rejected. */
class PacketException(message: String) : Exception(message)

object Apid {
    const val HOUSEKEEPING = 1
    const val SENSORS = 2
    const val ATTITUDE = 3
    const val COMMAND = 5
    const val IMAGE_CHUNK = 8
    const val VERIFICATION = 9
    const val GPS = 10
    const val CRAFT_STATUS = 11
    const val SECURITY_REPLY = 12
    const val FILE_PDU = 13
}

object Opcode {
    const val PING = 1
    const val SET_MODE = 2
    const val CAPTURE = 3
    const val LIST_IMAGES = 4
    const val GET_IMAGE = 5
    const val SET_OVERRIDE = 6
    const val CLEAR_OVERRIDE = 7
    const val SET_GPS = 8
    const val SET_FAULT = 9
    const val SET_POINTING = 10
    const val SET_EQUIPMENT = 11
}

/** Pointing targets of SET_POINTING and APID 11. */
object Pointing { const val OFF = 0; const val SUN = 1; const val NADIR = 2 }

/** Items of SET_EQUIPMENT, and their settings. Setting 0 is what the craft has after a start. */
object Equipment {
    const val HEATER = 1; const val GYRO = 2; const val DOWNLINK_RATE = 3; const val CAMERA_COVER = 4
    const val COUNT = 4
    /** In APID 11: this craft has no such equipment. */
    const val NOT_FITTED = 255
    const val HEATER_AUTO = 0; const val HEATER_ON = 1; const val HEATER_OFF = 2
    const val GYRO_MAIN = 0; const val GYRO_SPARE = 1
    const val RATE_HIGH = 0; const val RATE_LOW = 1; const val RATE_RELAY = 2
    const val COVER_OPEN = 0; const val COVER_CLOSED = 1
    /** How many settings each item has, in item order. */
    val SETTINGS = listOf(3, 2, 3, 2)
}

object Stage { const val ACCEPTED = 1; const val COMPLETED = 2; const val REJECTED = 3 }

object Reason {
    const val NONE = 0
    const val UNKNOWN_OPCODE = 1
    const val BAD_ARGUMENTS = 2
    const val WRONG_MODE = 3
    const val NO_CONTACT = 4
    const val DUPLICATE = 5
    const val BUSY = 6
    const val NOT_FOUND = 7
    const val ENVIRONMENT_UNKNOWN = 8
    const val HARDWARE_FAILURE = 9
    const val LOW_BATTERY = 10
}

/** Why the operating mode last changed (APID 11). */
object ModeReason { const val START = 0; const val COMMAND = 1; const val LOW_BATTERY = 2 }

/** Channel source: 0 none, 1 physical, 2 simulated. Policy: 0 PHYSICAL, 1 SIMULATED, 2 AUTO, 3 OVERRIDE. Quality: 0 good, 1 stale, 2 unavailable. */
data class ChannelReading(
    val physical: Float, val simulated: Float, val effective: Float,
    val source: Int, val policy: Int, val quality: Int, val sampleAgeMs: Long,
) {
    // NaN != NaN for data-class equals on Float? Float.equals treats NaN equal, so default equals is fine.
    companion object { const val SIZE = 19 }
}

sealed class Packet {
    abstract val apid: Int
    abstract val utcMs: Long

    data class Housekeeping(
        override val utcMs: Long, val playback: Boolean,
        val mode: Int, val missionElapsedS: Long, val contact: Int, val sun: Int, val linkMode: Int,
        val channels: List<ChannelReading>,
        val imageCount: Int, val lastImageId: Int, val captureState: Int, val recorderDepth: Int, val bootCount: Int,
    ) : Packet() { override val apid get() = Apid.HOUSEKEEPING }

    data class Attitude(
        override val utcMs: Long, val playback: Boolean,
        val qx: Float, val qy: Float, val qz: Float, val qw: Float,
        val source: Int, val quality: Int, val sampleAgeMs: Long,
    ) : Packet() { override val apid get() = Apid.ATTITUDE }

    /** APID 2. Order: light, pressure, proximity, accel xyz, gyro xyz, mag xyz; NaN = no sample. */
    data class Sensors(
        override val utcMs: Long, val playback: Boolean,
        val lightLux: Float, val pressureHpa: Float, val proximityCm: Float,
        val accel: List<Float>, val gyro: List<Float>, val mag: List<Float>,
        val source: Int, val sampleAgeMs: Long,
        /** Source of light, pressure, proximity, accel, gyro and mag; null when the packet has no such block. */
        val fieldSources: List<Int>? = null,
    ) : Packet() {
        init {
            require(accel.size == 3 && gyro.size == 3 && mag.size == 3) { "sensors need 3-axis vectors" }
            require(fieldSources == null || fieldSources.size == 6) { "sensors need 6 field sources" }
        }
        override val apid get() = Apid.SENSORS
    }

    /**
     * APID 10. Simulated orbit position (from the schedule's ground track) and the phone receiver. NaN = no sample.
     * [receiverState]: 0 off, 1 permission denied, 2 no fix, 3 2D fix, 4 3D fix. [realSent] is the real-coordinates switch.
     * [realLat], [realLon], [realAltM] are NaN unless [realSent] is true and the receiver has a fix.
     */
    data class Gps(
        override val utcMs: Long, val playback: Boolean,
        val simLatDeg: Float, val simLonDeg: Float, val simAltKm: Float, val simSpeedKmS: Float,
        val receiverState: Int, val realSent: Boolean, val receiverEnabled: Boolean,
        val satsInView: Int, val satsUsed: Int, val meanCn0DbHz: Float, val hAccM: Float, val fixAgeS: Float,
        val realLatDeg: Float, val realLonDeg: Float, val realAltM: Float,
        /** Trailing network (Wi-Fi) position block; null when absent (a short packet from an older flight side). */
        val net: NetPos? = null,
        /** The receiver itself is modeled. */
        val receiverSimulated: Boolean = false,
    ) : Packet() { override val apid get() = Apid.GPS }

    /** Network position block of APID 10. NaN = no sample. The coordinates are NaN unless the real-coordinates switch is on. */
    data class NetPos(val state: Int, val accM: Float, val ageS: Float, val latDeg: Float, val lonDeg: Float, val altM: Float)

    /** APID 11, sent only by a craft with modeled actuators and panels. Vectors are body x, y, z; panels are +X, -X, +Y, -Y, +Z, -Z. */
    data class CraftStatus(
        override val utcMs: Long, val playback: Boolean,
        val wheelRpm: List<Float>, val dipoleAm2: List<Float>, val panelW: List<Float>, val source: Int,
        /** Null in packets from before the onboard control. */
        val control: Control? = null,
        /** Null in packets from before the thermal model. The control block always comes with it. */
        val thermal: Thermal? = null,
        /** Null in packets from before the pointing command. The thermal block always comes with it. */
        val pointing: PointingState? = null,
        /** Setting per item of [Equipment], or [Equipment.NOT_FITTED]. Null in packets from before SET_EQUIPMENT. The pointing block always comes with it. */
        val equipment: List<Int>? = null,
    ) : Packet() {
        init {
            require(thermal == null || control != null) { "the thermal block follows the control block" }
            require(pointing == null || thermal != null) { "the pointing block follows the thermal block" }
            require(equipment == null || pointing != null) { "the equipment block follows the pointing block" }
            require(equipment == null || equipment.size == Equipment.COUNT) { "equipment block needs ${Equipment.COUNT} settings" }
        }
        /** [target] is one of [Pointing]; NaN angle = not known. */
        data class PointingState(val target: Int, val nadirAngleDeg: Float)
        /** Faces +X, -X, +Y, -Y, +Z, -Z and the inside, degC. */
        data class Thermal(val tempC: List<Float>, val heaterOn: Boolean) { init { require(tempC.size == 7) { "thermal block needs 7 temperatures" } } }
        /** [mode] 0 off, 1 detumbling, 2 pointing at the Sun, 3 waiting for sunlight, 4 pointing at the Earth, 5 drifting by command; [modeReason] see [ModeReason]; NaN angle = not known. */
        data class Control(val mode: Int, val modeReason: Int, val sunAngleDeg: Float)

        init { require(wheelRpm.size == 3 && dipoleAm2.size == 3 && panelW.size == 6) { "craft status needs 3 wheels, 3 torquers and 6 panels" } }
        override val apid get() = Apid.CRAFT_STATUS
    }

    class Command(
        override val utcMs: Long, val commandId: Long, val opcode: Int, val args: ByteArray = ByteArray(0),
    ) : Packet() {
        override val apid get() = Apid.COMMAND
        override fun equals(other: Any?) = other is Command && utcMs == other.utcMs && commandId == other.commandId &&
            opcode == other.opcode && args.contentEquals(other.args)
        override fun hashCode() = commandId.hashCode() * 31 + opcode
        override fun toString() = "Command(id=$commandId, op=$opcode, args=${args.size}B)"
    }

    /** A reply of the link security procedures. Only sent inside frames. */
    class SecurityReply(override val utcMs: Long, val playback: Boolean, val pdu: ByteArray) : Packet() {
        override val apid get() = Apid.SECURITY_REPLY
        override fun equals(other: Any?) = other is SecurityReply && utcMs == other.utcMs && playback == other.playback && pdu.contentEquals(other.pdu)
        override fun hashCode() = pdu.contentHashCode()
        override fun toString() = "SecurityReply(${pdu.size}B)"
    }

    class ImageChunk(
        override val utcMs: Long, val playback: Boolean,
        val imageId: Int, val chunkIndex: Int, val chunkCount: Int, val totalLength: Long, val crc32: Long,
        val data: ByteArray,
    ) : Packet() {
        override val apid get() = Apid.IMAGE_CHUNK
        override fun equals(other: Any?) = other is ImageChunk && utcMs == other.utcMs && playback == other.playback &&
            imageId == other.imageId && chunkIndex == other.chunkIndex && chunkCount == other.chunkCount &&
            totalLength == other.totalLength && crc32 == other.crc32 && data.contentEquals(other.data)
        override fun hashCode() = imageId * 31 + chunkIndex
        override fun toString() = "ImageChunk(id=$imageId, ${chunkIndex + 0}/$chunkCount, ${data.size}B)"
    }

    class Verification(
        override val utcMs: Long, val playback: Boolean,
        val commandId: Long, val stage: Int, val reason: Int, val payload: ByteArray = ByteArray(0),
    ) : Packet() {
        override val apid get() = Apid.VERIFICATION
        override fun equals(other: Any?) = other is Verification && utcMs == other.utcMs && playback == other.playback &&
            commandId == other.commandId && stage == other.stage && reason == other.reason && payload.contentEquals(other.payload)
        override fun hashCode() = commandId.hashCode() * 31 + stage
        override fun toString() = "Verification(id=$commandId, stage=$stage, reason=$reason, payload=${payload.size}B)"
    }

    /** APID 13, one CFDP PDU without a secondary header, so it carries no time. [fromGround] is the packet type. */
    class FilePdu(val pdu: ByteArray, val fromGround: Boolean = false) : Packet() {
        override val utcMs get() = 0L
        override val apid get() = Apid.FILE_PDU
        override fun equals(other: Any?) = other is FilePdu && fromGround == other.fromGround && pdu.contentEquals(other.pdu)
        override fun hashCode() = pdu.contentHashCode()
        override fun toString() = "FilePdu(${pdu.size}B${if (fromGround) ", from ground" else ""})"
    }
}

/** A decoded packet together with its header sequence count. */
data class Decoded(val sequence: Int, val packet: Packet)

/** Per-APID 14-bit sequence counters. */
class SequenceCounters {
    private val counts = HashMap<Int, Int>()
    /** Returns the current count for [apid] and advances it (wraps 16383 to 0). */
    fun next(apid: Int): Int {
        val c = counts[apid] ?: 0
        counts[apid] = (c + 1) and 0x3FFF
        return c
    }
}

object Crc {
    fun crc32(data: ByteArray, off: Int = 0, len: Int = data.size): Long =
        CRC32().also { it.update(data, off, len) }.value
}

object PacketCodec {
    const val MAX_CHUNK = 4096
    private const val TM_SECONDARY = 9
    private const val TC_SECONDARY = 8
    private const val SENS_FIXED = 12 * 4 + 1 + 4
    /** Trailing source codes of APID 2, one u8 per field. Absent in older packets. */
    private const val SENS_SOURCES = 6
    private const val CRAFT_FIXED = 12 * 4 + 1
    private const val CRAFT_CONTROL = 1 + 1 + 4
    private const val CRAFT_POINTING = 1 + 4
    private const val CRAFT_EQUIPMENT = Equipment.COUNT
    private const val CRAFT_THERMAL = 7 * 4 + 1
    /** APID 10 application data bytes after the secondary header. */
    const val GPS_FIXED = 4 * 4 + 1 + 1 + 1 + 1 + 6 * 4
    /** Trailing network position block of APID 10: u8 state and five f32. Absent in older packets. */
    const val GPS_NET = 1 + 5 * 4
    /** Housekeeping bytes after the secondary header apart from the channel blocks. */
    private const val HK_REST = 1 + 4 + 1 + 1 + 1 + 1 + 2 + 1 + 2 + 2
    /** Protocol 1 housekeeping carried 6 channels; protocol 2 adds SUN_ILLUM as a 7th. A decoder takes both. */
    const val CHANNELS_V1 = 6
    const val CHANNELS = 7

    fun encode(packet: Packet, sequence: Int): ByteArray {
        if (packet is Packet.FilePdu) {
            require(packet.pdu.size in 1..65536) { "data field too long" }
            return ByteBuffer.allocate(6 + packet.pdu.size).order(ByteOrder.BIG_ENDIAN)
                .putShort(((if (packet.fromGround) 0x1000 else 0) or Apid.FILE_PDU).toShort())
                .putShort((0xC000 or (sequence and 0x3FFF)).toShort())
                .putShort((packet.pdu.size - 1).toShort()).put(packet.pdu).array()
        }
        val tc = packet is Packet.Command
        val buf: ByteBuffer = when (packet) {
            is Packet.Housekeeping -> ByteBuffer.allocate(TM_SECONDARY + HK_REST + packet.channels.size * ChannelReading.SIZE).order(ByteOrder.BIG_ENDIAN).also { o ->
                require(packet.channels.size == CHANNELS || packet.channels.size == CHANNELS_V1) { "housekeeping needs 6 or 7 channels" }
                o.putLong(packet.utcMs); o.put(flags(packet.playback))
                o.put(packet.mode.toByte()); o.putInt(packet.missionElapsedS.toInt())
                o.put(packet.contact.toByte()); o.put(packet.sun.toByte()); o.put(packet.linkMode.toByte())
                for (c in packet.channels) {
                    o.putFloat(c.physical); o.putFloat(c.simulated); o.putFloat(c.effective)
                    o.put(c.source.toByte()); o.put(c.policy.toByte()); o.put(c.quality.toByte()); o.putInt(c.sampleAgeMs.toInt())
                }
                o.put(packet.imageCount.toByte()); o.putShort(packet.lastImageId.toShort()); o.put(packet.captureState.toByte())
                o.putShort(packet.recorderDepth.toShort()); o.putShort(packet.bootCount.toShort())
            }
            is Packet.Attitude -> ByteBuffer.allocate(TM_SECONDARY + 16 + 6).order(ByteOrder.BIG_ENDIAN).also { o ->
                o.putLong(packet.utcMs); o.put(flags(packet.playback))
                o.putFloat(packet.qx); o.putFloat(packet.qy); o.putFloat(packet.qz); o.putFloat(packet.qw)
                o.put(packet.source.toByte()); o.put(packet.quality.toByte()); o.putInt(packet.sampleAgeMs.toInt())
            }
            is Packet.Sensors -> ByteBuffer.allocate(TM_SECONDARY + SENS_FIXED + (packet.fieldSources?.size ?: 0)).order(ByteOrder.BIG_ENDIAN).also { o ->
                o.putLong(packet.utcMs); o.put(flags(packet.playback))
                o.putFloat(packet.lightLux); o.putFloat(packet.pressureHpa); o.putFloat(packet.proximityCm)
                for (v in packet.accel + packet.gyro + packet.mag) o.putFloat(v)
                o.put(packet.source.toByte()); o.putInt(packet.sampleAgeMs.toInt())
                packet.fieldSources?.forEach { o.put(it.toByte()) }
            }
            is Packet.CraftStatus -> ByteBuffer.allocate(TM_SECONDARY + CRAFT_FIXED + (if (packet.control != null) CRAFT_CONTROL else 0) + (if (packet.thermal != null) CRAFT_THERMAL else 0) + (if (packet.pointing != null) CRAFT_POINTING else 0) + (if (packet.equipment != null) CRAFT_EQUIPMENT else 0)).order(ByteOrder.BIG_ENDIAN).also { o ->
                o.putLong(packet.utcMs); o.put(flags(packet.playback))
                for (v in packet.wheelRpm + packet.dipoleAm2 + packet.panelW) o.putFloat(v)
                o.put(packet.source.toByte())
                packet.control?.let { o.put(it.mode.toByte()); o.put(it.modeReason.toByte()); o.putFloat(it.sunAngleDeg) }
                packet.thermal?.let { t -> t.tempC.forEach { o.putFloat(it) }; o.put(if (t.heaterOn) 1 else 0) }
                packet.pointing?.let { o.put(it.target.toByte()); o.putFloat(it.nadirAngleDeg) }
                packet.equipment?.forEach { o.put(it.toByte()) }
            }
            is Packet.Gps -> ByteBuffer.allocate(TM_SECONDARY + GPS_FIXED + (if (packet.net != null) GPS_NET else 0)).order(ByteOrder.BIG_ENDIAN).also { o ->
                o.putLong(packet.utcMs); o.put(flags(packet.playback))
                o.putFloat(packet.simLatDeg); o.putFloat(packet.simLonDeg); o.putFloat(packet.simAltKm); o.putFloat(packet.simSpeedKmS)
                o.put(packet.receiverState.toByte())
                o.put(((if (packet.realSent) 1 else 0) or (if (packet.receiverEnabled) 2 else 0) or (if (packet.receiverSimulated) 4 else 0)).toByte())
                o.put(packet.satsInView.toByte()); o.put(packet.satsUsed.toByte())
                o.putFloat(packet.meanCn0DbHz); o.putFloat(packet.hAccM); o.putFloat(packet.fixAgeS)
                o.putFloat(packet.realLatDeg); o.putFloat(packet.realLonDeg); o.putFloat(packet.realAltM)
                packet.net?.let { n ->
                    o.put(n.state.toByte()); o.putFloat(n.accM); o.putFloat(n.ageS); o.putFloat(n.latDeg); o.putFloat(n.lonDeg); o.putFloat(n.altM)
                }
            }
            is Packet.Command -> ByteBuffer.allocate(TC_SECONDARY + 5 + packet.args.size).order(ByteOrder.BIG_ENDIAN).also { o ->
                o.putLong(packet.utcMs); o.putInt(packet.commandId.toInt()); o.put(packet.opcode.toByte()); o.put(packet.args)
            }
            is Packet.ImageChunk -> ByteBuffer.allocate(TM_SECONDARY + 14 + packet.data.size).order(ByteOrder.BIG_ENDIAN).also { o ->
                o.putLong(packet.utcMs); o.put(flags(packet.playback))
                o.putShort(packet.imageId.toShort()); o.putShort(packet.chunkIndex.toShort()); o.putShort(packet.chunkCount.toShort())
                o.putInt(packet.totalLength.toInt()); o.putInt(packet.crc32.toInt()); o.put(packet.data)
            }
            is Packet.SecurityReply -> ByteBuffer.allocate(TM_SECONDARY + packet.pdu.size).order(ByteOrder.BIG_ENDIAN).also { o ->
                o.putLong(packet.utcMs); o.put(flags(packet.playback)); o.put(packet.pdu)
            }
            is Packet.FilePdu -> error("written above")
            is Packet.Verification -> ByteBuffer.allocate(TM_SECONDARY + 6 + packet.payload.size).order(ByteOrder.BIG_ENDIAN).also { o ->
                o.putLong(packet.utcMs); o.put(flags(packet.playback))
                o.putInt(packet.commandId.toInt()); o.put(packet.stage.toByte()); o.put(packet.reason.toByte()); o.put(packet.payload)
            }
        }
        require(buf.position() == buf.capacity()) { "layout size mismatch" }
        val dataLen = buf.capacity()
        require(dataLen in 1..65536) { "data field too long" }
        val out = ByteBuffer.allocate(6 + dataLen).order(ByteOrder.BIG_ENDIAN)
        val w0 = (0 shl 13) or ((if (tc) 1 else 0) shl 12) or (1 shl 11) or packet.apid
        out.putShort(w0.toShort())
        out.putShort((0xC000 or (sequence and 0x3FFF)).toShort())
        out.putShort((dataLen - 1).toShort())
        out.put(buf.array())
        return out.array()
    }

    fun decode(bytes: ByteArray): Decoded {
        if (bytes.size < 6) throw PacketException("shorter than primary header")
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        val w0 = bb.short.toInt() and 0xFFFF
        val w1 = bb.short.toInt() and 0xFFFF
        val len = bb.short.toInt() and 0xFFFF
        if ((w0 ushr 13) != 0) throw PacketException("version not 0")
        if (w0 and 0x7FF == Apid.FILE_PDU) {
            if ((w0 and 0x0800) != 0) throw PacketException("APID 13 has no secondary header")
            if (w1 ushr 14 != 3) throw PacketException("segmented packet")
            if (len + 1 != bytes.size - 6) throw PacketException("length field mismatch")
            return Decoded(w1 and 0x3FFF, Packet.FilePdu(bytes.copyOfRange(6, bytes.size), w0 and 0x1000 != 0))
        }
        if ((w0 and 0x0800) == 0) throw PacketException("no secondary header")
        if (len + 1 != bytes.size - 6) throw PacketException("length field mismatch")
        val apid = w0 and 0x7FF
        val seq = w1 and 0x3FFF
        val remaining = { bb.remaining() }
        fun need(n: Int) { if (remaining() < n) throw PacketException("application data too short") }
        val packet: Packet = when (apid) {
            Apid.HOUSEKEEPING -> {
                need(TM_SECONDARY + HK_REST + CHANNELS_V1 * ChannelReading.SIZE)
                val nch = if (remaining() >= TM_SECONDARY + HK_REST + CHANNELS * ChannelReading.SIZE) CHANNELS else CHANNELS_V1
                val utc = bb.long; val pb = bb.get().toInt() and 1 != 0
                val mode = u8(bb); val mes = u32(bb); val contact = u8(bb); val sun = u8(bb); val link = u8(bb)
                val ch = List(nch) {
                    ChannelReading(bb.float, bb.float, bb.float, u8(bb), u8(bb), u8(bb), u32(bb))
                }
                Packet.Housekeeping(utc, pb, mode, mes, contact, sun, link, ch, u8(bb), u16(bb), u8(bb), u16(bb), u16(bb))
            }
            Apid.ATTITUDE -> {
                need(TM_SECONDARY + 22)
                val utc = bb.long; val pb = bb.get().toInt() and 1 != 0
                Packet.Attitude(utc, pb, bb.float, bb.float, bb.float, bb.float, u8(bb), u8(bb), u32(bb))
            }
            Apid.SENSORS -> {
                need(TM_SECONDARY + SENS_FIXED)
                val utc = bb.long; val pb = bb.get().toInt() and 1 != 0
                val light = bb.float; val press = bb.float; val prox = bb.float
                val v = List(9) { bb.float }
                Packet.Sensors(utc, pb, light, press, prox, v.subList(0, 3), v.subList(3, 6), v.subList(6, 9), u8(bb), u32(bb),
                    if (remaining() >= SENS_SOURCES) List(SENS_SOURCES) { u8(bb) } else null)
            }
            Apid.CRAFT_STATUS -> {
                need(TM_SECONDARY + CRAFT_FIXED)
                val utc = bb.long; val pb = bb.get().toInt() and 1 != 0
                Packet.CraftStatus(utc, pb, List(3) { bb.float }, List(3) { bb.float }, List(6) { bb.float }, u8(bb),
                    if (remaining() >= CRAFT_CONTROL) Packet.CraftStatus.Control(u8(bb), u8(bb), bb.float) else null,
                    if (remaining() >= CRAFT_THERMAL) Packet.CraftStatus.Thermal(List(7) { bb.float }, u8(bb) != 0) else null,
                    if (remaining() >= CRAFT_POINTING) Packet.CraftStatus.PointingState(u8(bb), bb.float) else null,
                    if (remaining() >= CRAFT_EQUIPMENT) List(CRAFT_EQUIPMENT) { u8(bb) } else null)
            }
            Apid.GPS -> {
                need(TM_SECONDARY + GPS_FIXED)
                val utc = bb.long; val pb = bb.get().toInt() and 1 != 0
                val la = bb.float; val lo = bb.float; val al = bb.float; val sp = bb.float
                val st = u8(bb); val fl = u8(bb); val sv = u8(bb); val su = u8(bb)
                val cn = bb.float; val ha = bb.float; val fa = bb.float; val rla = bb.float; val rlo = bb.float; val ral = bb.float
                // A packet from an older flight side ends here; the network block is optional and trailing bytes beyond it are ignored.
                val net = if (remaining() >= GPS_NET) Packet.NetPos(u8(bb), bb.float, bb.float, bb.float, bb.float, bb.float) else null
                Packet.Gps(utc, pb, la, lo, al, sp, st, fl and 1 != 0, fl and 2 != 0, sv, su, cn, ha, fa, rla, rlo, ral, net, fl and 4 != 0)
            }
            Apid.COMMAND -> {
                need(TC_SECONDARY + 5)
                val utc = bb.long; val id = u32(bb); val op = u8(bb)
                val args = ByteArray(bb.remaining()).also { bb.get(it) }
                Packet.Command(utc, id, op, args)
            }
            Apid.IMAGE_CHUNK -> {
                need(TM_SECONDARY + 14)
                val utc = bb.long; val pb = bb.get().toInt() and 1 != 0
                val id = u16(bb); val idx = u16(bb); val cnt = u16(bb); val total = u32(bb); val crc = u32(bb)
                Packet.ImageChunk(utc, pb, id, idx, cnt, total, crc, ByteArray(bb.remaining()).also { bb.get(it) })
            }
            Apid.VERIFICATION -> {
                need(TM_SECONDARY + 6)
                val utc = bb.long; val pb = bb.get().toInt() and 1 != 0
                val id = u32(bb); val stage = u8(bb); val reason = u8(bb)
                Packet.Verification(utc, pb, id, stage, reason, ByteArray(bb.remaining()).also { bb.get(it) })
            }
            Apid.SECURITY_REPLY -> {
                need(TM_SECONDARY + 3)
                val utc = bb.long; val pb = bb.get().toInt() and 1 != 0
                Packet.SecurityReply(utc, pb, ByteArray(bb.remaining()).also { bb.get(it) })
            }
            else -> throw PacketException("unknown APID $apid")
        }
        return Decoded(seq, packet)
    }

    private fun flags(playback: Boolean): Byte = if (playback) 1 else 0
    private fun u8(b: ByteBuffer) = b.get().toInt() and 0xFF
    private fun u16(b: ByteBuffer) = b.short.toInt() and 0xFFFF
    private fun u32(b: ByteBuffer) = b.int.toLong() and 0xFFFFFFFFL
}
