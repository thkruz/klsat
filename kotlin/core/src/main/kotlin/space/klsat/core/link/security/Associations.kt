package space.klsat.core.link.security

/** SA states of 355.1 figure 5-11. The code is the two-bit value used there; null is "not in the table". */
enum class SaState(val code: Int) { UNKEYED(1), KEYED(2), OPERATIONAL(3) }

/** Baseline window sizes (design section 4). */
const val TC_WINDOW = 1024L
const val TM_WINDOW = 1_048_576L

/** A GVCID/GMAP ID as 355.1 D5.2.2 packs it: TFVN 4, SCID 16, VCID 6, MAP 6 bits. TFVN is 0 for TC and TM. */
fun channelId(scid: Int, vcid: Int, mapId: Int = 0): Long =
    (scid.toLong() shl 12) or (vcid.toLong() shl 6) or mapId.toLong()

/**
 * One SA of the craft. [uplink] SAs are TC with CMAC and a 32-bit number; the others are TM with GCM and
 * a 96-bit IV. [sequence] is the last number accepted (uplink) or sent (downlink).
 */
class SecurityAssociation internal constructor(val spi: Int, val uplink: Boolean) {
    var state = SaState.UNKEYED
        internal set
    var keyId: Int? = null
        internal set
    var sequence = 0L
        internal set
    var window = if (uplink) TC_WINDOW else TM_WINDOW
        internal set
    var channels: List<Long> = emptyList()
        internal set

    /** Fingerprint of the key that [sequence] belongs to. */
    internal var keyPrint: String? = null

    /** Procedure identification of the last state transition, for the SA status reply. */
    internal var lastDirective: Int? = null

    /** The newest start wins when two downlink SAs serve one channel. */
    internal var startOrder = 0L

    override fun toString() = "SA(spi=$spi, ${state.name.lowercase()}, keyId=$keyId)"
}
