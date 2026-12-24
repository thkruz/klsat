package space.klsat.core

/**
 * What the platform does for power save. The controller decides when; the platform does the work.
 * All methods may be called from the flight tick thread or the alarm thread; implementations must not block
 * the caller on the thread that is being shut down (hand the work to another thread).
 */
interface PowerPlatform {
    /** True when this platform really switches its radio off in [enterSleep] (reported to the ground). */
    val radioControllable: Boolean get() = false
    /**
     * Close the radio link, then switch the radio off, unregister sensors, stop the tick loop and release locks.
     * The wake alarm is already armed when this is called.
     */
    fun enterSleep()
    /** Arm one alarm that makes the platform call [PowerSaveController.onAlarm] after [delayMs] of real time, deep sleep included. Replaces any armed one. */
    fun armWake(delayMs: Long)
    /** Switch the radio on, re-acquire the locks, register sensors, start ticking and reconnect the link. */
    fun resume()
    /** Measurement hook: [event] names a power save step ("sleep", "wake-contact", "released", "hold", ...). */
    fun record(event: String)
}

/**
 * The radio on/off switch of a platform. [canSwitchOff] is false when the radio is not what carries the link
 * (a loopback host through a USB tunnel). [set] returns false when the OS refuses; the craft then carries on with the radio on.
 */
class RadioSwitch(private val canSwitchOff: Boolean, private val set: (Boolean) -> Boolean, private val record: (String) -> Unit) {
    var controllable = canSwitchOff; private set
    private var off = false

    @Synchronized fun off() {
        if (!canSwitchOff) return
        if (apply(false)) { off = true; record("radio-off") } else { controllable = false; record("radio-off-refused") }
    }

    /** Always asks the OS, even when this process did not switch the radio off (it may have been left off). */
    @Synchronized fun on() {
        val ok = apply(true)
        if (off) record(if (ok) "radio-on" else "radio-on-refused")
        if (ok) off = false
    }

    private fun apply(on: Boolean) = try { set(on) } catch (_: Exception) { false }

    companion object {
        fun isLoopback(host: String): Boolean {
            val h = host.trim().lowercase().removePrefix("[").removeSuffix("]")
            return h == "localhost" || h == "::1" || h.startsWith("127.")
        }
    }
}

data class PowerSaveConfig(
    /** How long before the next AOS the craft wakes, switches the radio on and reconnects. */
    val leadS: Long = 45,
    /** If the next AOS is closer than this the craft stays awake. Keep at least [leadS] + [minSleepS]. */
    val stayAwakeS: Long = 90,
    /** A sleep shorter than this is not worth the wake and sleep cost; the craft stays awake instead. */
    val minSleepS: Long = 10,
    /** A contact request with no answer for this long counts as RELEASE. */
    val replyTimeoutS: Long = 20,
    /** Longest single HOLD. */
    val maxHoldS: Long = 1800,
    /** After an accepted command the craft stays up at least this long before a release takes effect. */
    val commandGraceS: Long = 60,
    /** Longest wait for playback, a capture or a transfer before sleeping anyway. */
    val flushMaxS: Long = 60,
    /** After missed passes: the radio is tried every [retryEveryS] for [retryOnS]. */
    val retryEveryS: Long = 1800,
    val retryOnS: Long = 120,
    /** One missed pass is enough for the retry timer when the next AOS is further away than this. */
    val missedFarS: Long = 10_800,
)

/**
 * Pure decision logic for the duty-cycled power save mode. No Android or socket code.
 *
 * Awake: [onTick] (called from the flight tick) asks the ground for instructions at each contact and puts the craft to
 * sleep at LOS, or earlier when released. A HOLD keeps it awake for its duration, also past LOS.
 * Asleep: [onAlarm] runs at each alarm; it records one engineering sample into the on-board recorder and either
 * sleeps again (radio off) or wakes fully.
 */
class PowerSaveController(
    private val core: FlightCore,
    private val clock: FlightClock,
    private val platform: PowerPlatform,
    private val cfg: PowerSaveConfig = PowerSaveConfig(),
) {
    @get:Synchronized var asleep = false; private set

    private var holdUntil: Long? = null
    /** Contact pass the ground (or the timeout) has released; it is not woken for or asked about again. */
    private var releasedPass = -1
    private var askedPass = -1
    private var askedAt = 0L
    private var askedLink = 0
    /** Contact pass seen and not yet judged, and the last pass that had a link. */
    private var openPass: Int? = null
    private var linkedPass = -1
    private var missedPasses = 0
    private var retryAt: Long? = null
    private var retryUntil = 0L
    private var flushSince: Long? = null
    private var sleepReason = "los"

    /** Call on every flight tick while awake. */
    @Synchronized fun onTick(nowMono: Long = clock.monoMs()) {
        if (asleep) return
        if (core.mode != FlightCore.MODE_POWER_SAVE) { reset(); return }
        trackPass()
        if (!core.sleepAllowed()) return
        val connected = core.linkConnected
        if (connected) { missedPasses = 0; retryAt = null; retryUntil = 0 }
        val inContact = core.contact == 1
        core.takeInstruction()?.let { i ->
            if (i.hold) {
                holdUntil = i.atMono + i.holdS.coerceIn(0, cfg.maxHoldS) * 1000
                releasedPass = -1
                platform.record("hold")
            } else {
                holdUntil = null
                if (inContact) releasedPass = core.passId
                platform.record("released")
            }
        }
        holdUntil?.let { until ->
            if (nowMono < until) return
            holdUntil = null
            if (inContact) releasedPass = core.passId
            sleepReason = "hold-expired"
            platform.record("hold-expired")
        }
        if (inContact) {
            val pass = core.passId
            if (releasedPass != pass) {
                if (connected && (askedPass != pass || askedLink != core.linkCount)) {
                    if (askedPass != pass) askedAt = nowMono
                    askedPass = pass; askedLink = core.linkCount
                    core.sendContactRequest()
                }
                if (askedPass != pass || nowMono - askedAt < cfg.replyTimeoutS * 1000) return
                releasedPass = pass
                platform.record("release-timeout")
            }
            val cmd = core.lastCommandMono
            if (cmd != null && nowMono - cmd < cfg.commandGraceS * 1000) return
            if (sleepReason == "los") sleepReason = "released"
        } else if (nowMono < retryUntil) return
        if (core.uplinkHeld()) return
        val toAos = core.msToNextAos(nowMono)
        if (toAos != null && toAos < cfg.stayAwakeS * 1000) return
        val delay = wakeDelayMs(toAos, nowMono) ?: return
        if (delay < cfg.minSleepS * 1000) return
        if (core.busy()) {
            val since = flushSince ?: nowMono.also { flushSince = it }
            if (nowMono - since < cfg.flushMaxS * 1000) return
        }
        flushSince = null
        asleep = true
        core.releaseGps()   // the receiver is off for the whole sleep
        platform.record("sleep")
        if (connected) core.sendSleepNotice(sleepReason, toAos?.let { maxOf(0L, it - cfg.leadS * 1000) / 1000 }, platform.radioControllable)
        sleepReason = "los"
        platform.armWake(delay)     // armed before the radio goes off
        platform.enterSleep()
    }

    /** Call when the alarm fires. */
    @Synchronized fun onAlarm(nowMono: Long = clock.monoMs()) {
        if (!asleep) return
        platform.armWake(FALLBACK_WAKE_MS)     // if anything below fails, another alarm still comes
        core.recordEngineeringSample(nowMono)
        trackPass()
        val releasedContact = core.contact == 1 && core.passId == releasedPass
        val canSleep = core.sleepAllowed() && !core.uplinkHeld() && (core.contact == 0 || releasedContact)
        val retryDue = retryAt?.let { nowMono >= it } == true
        val toAos = core.msToNextAos(nowMono)
        val delay = if (canSleep && !retryDue) wakeDelayMs(toAos, nowMono) else null
        val stay = delay == null || delay < cfg.minSleepS * 1000 || (toAos != null && toAos < cfg.stayAwakeS * 1000)
        if (stay) {
            asleep = false
            flushSince = null
            if (retryDue) {
                retryAt = null
                retryUntil = nowMono + cfg.retryOnS * 1000
                platform.record("retry")
            }
            platform.record(if (core.contact == 1) "wake-contact" else "wake-engineering")
            platform.resume()
        } else {
            platform.record("wake-engineering")
            platform.record("sleep")
            platform.armWake(delay!!)
        }
    }

    /** Judge a finished contact pass: without a link at any time during it, it was missed. */
    private fun trackPass() {
        val pass = core.passId
        val inContact = core.contact == 1
        openPass?.let { open ->
            if (!inContact || open != pass) {
                if (linkedPass != open) { missedPasses++; platform.record("pass-missed") }
                openPass = null
            }
        }
        if (inContact) {
            openPass = pass
            if (core.linkConnected) linkedPass = pass
        }
    }

    private fun reset() {
        core.takeInstruction()
        holdUntil = null; releasedPass = -1; askedPass = -1; openPass = null
        missedPasses = 0; retryAt = null; retryUntil = 0; flushSince = null; sleepReason = "los"
    }

    /** Delay to the earliest of the next engineering sample, the pre-AOS wake and the link retry; null when none exists. */
    private fun wakeDelayMs(toAosMs: Long?, nowMono: Long): Long? {
        val retryNeeded = missedPasses >= 2 || (missedPasses >= 1 && (toAosMs == null || toAosMs > cfg.missedFarS * 1000))
        retryAt = if (retryNeeded) retryAt ?: (nowMono + cfg.retryEveryS * 1000) else null
        val eng = core.engineeringIntervalS.takeIf { it > 0 }?.let { it * 1000L }
        val aos = toAosMs?.let { maxOf(0L, it - cfg.leadS * 1000) }
        val retry = retryAt?.let { maxOf(0L, it - nowMono) }
        return listOfNotNull(eng, aos, retry).minOrNull()
    }

    private companion object { const val FALLBACK_WAKE_MS = 300_000L }
}
