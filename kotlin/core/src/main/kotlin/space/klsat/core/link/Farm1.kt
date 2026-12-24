package space.klsat.core.link

/** Communications Link Control Word of COP-1 (232.0 4.2). */
data class Clcw(
    val vcid: Int,
    val noRf: Boolean,
    val noBitLock: Boolean,
    val lockout: Boolean,
    val wait: Boolean,
    val retransmit: Boolean,
    val farmB: Int,
    val reportValue: Int,
) {
    /** Control word type 0, version 00, status field 000, COP in effect 01. */
    fun encode(): ByteArray {
        fun bit(on: Boolean, at: Int) = if (on) 1 shl at else 0
        val flags = bit(noRf, 7) or bit(noBitLock, 6) or bit(lockout, 5) or bit(wait, 4) or bit(retransmit, 3) or
            ((farmB and 3) shl 1)
        return byteArrayOf(0x01, ((vcid and 0x3F) shl 2).toByte(), flags.toByte(), reportValue.toByte())
    }
}

/**
 * FARM-1 of one virtual channel (232.1 section 6, table 6-1). Only valid frames come here: an invalid one (E9)
 * changes nothing. Each call that takes a frame says whether its data is accepted.
 */
class Farm1(
    private val window: Int = 20,
    /** State kept from before a restart. There is no wait state to keep: the craft always has room. */
    vr: Int = 0, lockout: Boolean = false, farmB: Int = 0,
) {
    enum class State { OPEN, WAIT, LOCKOUT }

    var state = if (lockout) State.LOCKOUT else State.OPEN
        private set
    var lockout = lockout
        private set
    var wait = false
        private set
    var retransmit = false
        private set
    var farmB = farmB
        private set
    /** V(R), the sequence number expected next. */
    var vr = vr
        private set

    init { require(window in 2..254 && window % 2 == 0) { "FARM window $window" } }

    /** A Type-AD frame with sequence number [ns]. [buffer]: there is room for its data. */
    fun typeAd(ns: Int, buffer: Boolean = true): Boolean {
        val ahead = (ns - vr) and 0xFF
        val half = window / 2 // PW = NW = W/2
        when {
            ahead == 0 -> when {
                state == State.OPEN && buffer -> { // E1
                    vr = (vr + 1) and 0xFF
                    retransmit = false
                    return true
                }
                state == State.OPEN -> { // E2
                    retransmit = true; wait = true; state = State.WAIT
                }
            }
            ahead < half -> if (state == State.OPEN) retransmit = true // E3
            ahead >= 256 - half -> {} // E4
            state != State.LOCKOUT -> { // E5
                lockout = true; state = State.LOCKOUT
            }
        }
        return false
    }

    /** E6: a Type-BD frame is accepted in every state. */
    fun typeBd(): Boolean {
        count()
        return true
    }

    /** E7 and E8: a Type-BC frame with a legal command. */
    fun control(command: ControlCommand) {
        count()
        when (command) {
            ControlCommand.Unlock -> {
                retransmit = false; wait = false; lockout = false; state = State.OPEN
            }
            is ControlCommand.SetVr -> if (state != State.LOCKOUT) {
                retransmit = false; wait = false; vr = command.value and 0xFF; state = State.OPEN
            }
        }
    }

    /** E10. */
    fun bufferRelease() {
        if (state == State.OPEN) return
        wait = false
        if (state == State.WAIT) state = State.OPEN
    }

    /** E11. The RF and bit lock flags belong to the physical channel, not to FARM. */
    fun report(vcid: Int, noRf: Boolean = false, noBitLock: Boolean = false) =
        Clcw(vcid, noRf, noBitLock, lockout, wait, retransmit, farmB and 3, vr)

    private fun count() {
        farmB = (farmB + 1) and 0xFF
    }
}
