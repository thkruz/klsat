package space.klsat.core.link

/** Lengths of the Security Header and Trailer of a virtual channel (232.0 6.3). */
data class SecurityLengths(val header: Int = 0, val trailer: Int = 0)

/** Sequence flags of the segment header (232.0 table 4-2). */
object Segment { const val CONTINUING = 0; const val FIRST = 1; const val LAST = 2; const val UNSEGMENTED = 3 }

/** The control commands of a Type-BC frame (232.0 4.1.3.3). */
sealed class ControlCommand {
    object Unlock : ControlCommand()
    data class SetVr(val value: Int) : ControlCommand()

    companion object {
        /** Null for any other bit combination. */
        fun decode(data: ByteArray): ControlCommand? = when {
            data.size == 1 && data[0].toInt() == 0 -> Unlock
            data.size == 3 && data[0] == 0x82.toByte() && data[1].toInt() == 0 -> SetVr(data[2].toInt() and 0xFF)
            else -> null
        }
    }
}

/** Why a frame failed validation (232.0 4.4.9.3.3), in the order of the tests. */
enum class TcReject { TOO_SHORT, VERSION, SPACECRAFT_ID, HEADER, LENGTH, CRC }

class TcRejected(val reason: TcReject) : Exception("TC frame rejected: $reason")

class TcFrame(
    val bypass: Boolean,
    val control: Boolean,
    val vcid: Int,
    val sequence: Int,
    /** Null in a control command frame, which has neither segment header nor security (232.0 4.1.3.2.2.1.3). */
    val segmentFlags: Int?,
    val mapId: Int?,
    val securityHeader: ByteArray,
    val data: ByteArray,
    val securityTrailer: ByteArray,
    /** The frame as received, without fill, up to but not including the FECF. */
    val octets: ByteArray,
) {
    companion object {
        private const val HEADER = 5
        private const val FECF = 2

        /** [bytes] may end in fill: the frame length field says where the frame ends. Throws [TcRejected]. */
        fun decode(
            bytes: ByteArray,
            scid: Int,
            virtualChannels: Set<Int> = setOf(0, 1),
            security: (vc: Int) -> SecurityLengths = { SecurityLengths() },
        ): TcFrame {
            fun u8(i: Int) = bytes[i].toInt() and 0xFF
            fun reject(reason: TcReject): Nothing = throw TcRejected(reason)
            if (bytes.size < HEADER) reject(TcReject.TOO_SHORT)
            if (u8(0) ushr 6 != 0) reject(TcReject.VERSION)
            if (((u8(0) and 3) shl 8 or u8(1)) != scid) reject(TcReject.SPACECRAFT_ID)
            val bypass = u8(0) and 0x20 != 0
            val control = u8(0) and 0x10 != 0
            val vc = u8(2) ushr 2
            // Spare bits are 00, a control command without bypass is reserved (table 4-1).
            if (u8(0) and 0x0C != 0 || (control && !bypass) || vc !in virtualChannels) reject(TcReject.HEADER)
            val length = ((u8(2) and 3) shl 8 or u8(3)) + 1
            val lengths = if (control) SecurityLengths() else security(vc)
            val segment = if (control) 0 else 1
            // The data field holds at least one octet.
            if (length > bytes.size || length < HEADER + segment + lengths.header + 1 + lengths.trailer + FECF) {
                reject(TcReject.LENGTH)
            }
            val end = length - FECF
            if (Crc16.compute(bytes, 0, end) != (u8(end) shl 8 or u8(end + 1))) reject(TcReject.CRC)
            val dataStart = HEADER + segment + lengths.header
            val dataEnd = end - lengths.trailer
            return TcFrame(
                bypass, control, vc, u8(4),
                segmentFlags = if (control) null else u8(HEADER) ushr 6,
                mapId = if (control) null else u8(HEADER) and 0x3F,
                securityHeader = bytes.copyOfRange(HEADER + segment, dataStart),
                data = bytes.copyOfRange(dataStart, dataEnd),
                securityTrailer = bytes.copyOfRange(dataEnd, end),
                octets = bytes.copyOf(end),
            )
        }
    }
}

/** Puts segmented service data units together again, one at a time for each MAP (232.0 4.4.1 and 4.4.2). */
class TcReassembler(private val maxLength: Int = 65542) {
    private val partial = HashMap<Int, ByteArray>()

    /**
     * The whole unit when [data] completes one, else null. A unit with a missing start is discarded, and so is an
     * unfinished one when a new start arrives or when it grows past the maximum.
     */
    fun accept(vcid: Int, mapId: Int, flags: Int, data: ByteArray): ByteArray? {
        val key = (vcid shl 6) or mapId
        val before = partial.remove(key)
        if (flags == Segment.UNSEGMENTED) return data
        val joined = if (flags == Segment.FIRST) data else (before ?: return null) + data
        if (joined.size > maxLength) return null
        if (flags == Segment.LAST) return joined
        partial[key] = joined
        return null
    }

    /** Part of the unit on this MAP is lost. */
    fun discard(vcid: Int, mapId: Int) { partial.remove((vcid shl 6) or mapId) }

    fun clear() = partial.clear()
}
