package space.klsat.core

import space.klsat.core.link.LinkRig
import kotlin.test.*

class FakePlatform : PowerPlatform {
    val events = ArrayList<String>()
    var asleep = false
    var alarmDelay: Long? = null
    override fun enterSleep() { asleep = true }
    override fun armWake(delayMs: Long) { alarmDelay = delayMs }
    override fun resume() { asleep = false; alarmDelay = null }
    override fun record(event: String) { if (event != "pass-missed") events.add(event) }   // this fake has no link
}

class PowerSaveTest {
    /** Short timings and no command grace, so the plain sleep and wake cycle is what is tested here. */
    private val OLD = PowerSaveConfig(leadS = 20, stayAwakeS = 60, commandGraceS = 0)

    /** LOS at 100 s, AOS at 1000 s (rate 1). Starts in contact. */
    private fun rig(events: String = """{"tS":100,"kind":"LOS"},{"tS":1000,"kind":"AOS"},{"tS":1100,"kind":"LOS"}"""): Triple<Rig, FakePlatform, PowerSaveController> {
        val r = Rig(config = FlightConfig(target = "phone"))
        r.schedule(scheduleJson(mode = "MISSION", rate = 1, events = events))
        val p = FakePlatform()
        return Triple(r, p, PowerSaveController(r.core, r.clock, p, OLD))
    }

    private fun enter(r: Rig, interval: Int? = null) {
        val args = if (interval == null) byteArrayOf(2) else byteArrayOf(2, (interval shr 8).toByte(), interval.toByte())
        val id = r.command(Opcode.SET_MODE, *args)
        assertEquals(Stage.COMPLETED, r.verifications(id).last().stage)
    }

    /** Advance time. While the platform sleeps only alarms run, like the phone in deep sleep. */
    private fun run(r: Rig, p: FakePlatform, c: PowerSaveController, seconds: Long) {
        var left = seconds * 1000
        while (left > 0) {
            val a = p.alarmDelay
            if (p.asleep && a != null) {
                val d = minOf(a, left)
                r.clock.mono += d; left -= d
                if (d == a) { p.alarmDelay = null; c.onAlarm() }
            } else {
                r.clock.mono += 100; left -= 100; r.core.tick(r.clock.mono); c.onTick()
            }
        }
    }

    @Test fun modeValueAndPersistence() {
        val r = Rig(); enter(r, 300)
        assertEquals(FlightCore.MODE_POWER_SAVE, r.core.mode)
        assertEquals(300, r.core.engineeringIntervalS)
        val again = FlightCore(FlightConfig(), r.clock, CollectSink(), r.kv, MemoryImageStore(), null, null, null)
        assertEquals(FlightCore.MODE_POWER_SAVE, again.mode)
        assertEquals(300, again.engineeringIntervalS)
        r.setMode(1)
        val third = FlightCore(FlightConfig(), r.clock, CollectSink(), r.kv, MemoryImageStore(), null, null, null)
        assertEquals(0, third.mode)
    }

    @Test fun badSetModeArgumentsRejected() {
        val r = Rig()
        assertEquals(Stage.REJECTED, r.verifications(r.command(Opcode.SET_MODE, 3)).last().stage)
        assertEquals(Stage.REJECTED, r.verifications(r.command(Opcode.SET_MODE, 1, 0, 5)).last().stage)
        assertEquals(Stage.REJECTED, r.verifications(r.command(Opcode.SET_MODE)).last().stage)
        assertEquals(0, r.core.mode)
    }

    @Test fun offByDefaultNeverSleeps() {
        val (r, p, c) = rig()
        run(r, p, c, 600)
        assertTrue(p.events.isEmpty()); assertFalse(c.asleep)
    }

    @Test fun staysAwakeInContact() {
        val (r, p, c) = rig(); enter(r)
        run(r, p, c, 90)
        assertTrue(p.events.isEmpty())
    }

    @Test fun sleepsAtLosSamplesEveryIntervalAndWakesBeforeAos() {
        val (r, p, c) = rig(); enter(r, 300)
        run(r, p, c, 101)                        // just past LOS
        assertTrue(c.asleep)
        assertEquals(listOf("sleep"), p.events)
        assertEquals(300_000L, p.alarmDelay)     // engineering interval is nearer than the AOS wake (880 s)
        val before = r.core.recorderDepth
        run(r, p, c, 300)                        // first engineering sample
        assertEquals(before + 1, r.core.recorderDepth)
        assertTrue(c.asleep)
        run(r, p, c, 300)                        // second
        assertEquals(before + 2, r.core.recorderDepth)
        // now ~ t=701 s; next alarm is the pre-AOS wake (1000-20 = 980 s), 279 s away, not 300 s
        assertTrue(c.asleep)
        assertTrue(p.alarmDelay!! in 270_000L..285_000L)
        run(r, p, c, 280)
        assertFalse(c.asleep)
        assertEquals("wake-engineering", p.events.last())
        // reconnect: 20 s before AOS, the core is still out of contact; link wakes, frames are recorded until AOS
        r.sink.clear()
        run(r, p, c, 21)
        assertEquals(1, r.core.contact)
        val playback = r.sink.all<Packet.Housekeeping>().filter { it.playback }
        assertTrue(playback.size >= 3)
        assertTrue(playback.all { it.mode == FlightCore.MODE_POWER_SAVE })
        val times = playback.map { it.utcMs }
        assertEquals(times.sorted(), times)
        // the two sleeping samples are 300 s apart
        val gaps = times.zipWithNext { x, y -> y - x }
        assertTrue(gaps.any { it in 299_000L..301_000L })
    }

    @Test fun engineeringIntervalZeroSleepsToAosOnly() {
        val (r, p, c) = rig(); enter(r, 0)
        run(r, p, c, 101)
        assertTrue(c.asleep)
        assertTrue(p.alarmDelay!! in 878_000L..881_000L)
        run(r, p, c, 900)
        assertFalse(c.asleep)
    }

    @Test fun staysAwakeWhenAosCloserThanSixtySeconds() {
        val (r, p, c) = rig("""{"tS":100,"kind":"LOS"},{"tS":150,"kind":"AOS"}""")
        enter(r)
        run(r, p, c, 120)
        assertTrue(p.events.isEmpty()); assertFalse(c.asleep)
    }

    @Test fun shortGapStillSleepsUntilLeadTimeBeforeAos() {
        val (r, p, c) = rig("""{"tS":100,"kind":"LOS"},{"tS":175,"kind":"AOS"}"""); enter(r)
        run(r, p, c, 101)
        assertTrue(c.asleep)
        assertTrue(p.alarmDelay!! in 53_000L..55_000L)
    }

    @Test fun noScheduleOrEngineeringLinkNeverSleeps() {
        val r = Rig(); enter(r)
        val p = FakePlatform(); val c = PowerSaveController(r.core, r.clock, p, OLD)
        run(r, p, c, 60)
        assertTrue(p.events.isEmpty())
        val r2 = Rig(); r2.schedule(scheduleJson(mode = "ENGINEERING", contact = false)); enter(r2)
        val p2 = FakePlatform(); val c2 = PowerSaveController(r2.core, r2.clock, p2, OLD)
        run(r2, p2, c2, 60)
        assertTrue(p2.events.isEmpty())
    }

    @Test fun recordedSamplesCarryRealTimesAndMode() {
        val (r, p, c) = rig(); enter(r, 300)
        run(r, p, c, 101)
        val t0 = r.clock.utcMs()
        run(r, p, c, 300)
        r.sink.clear()
        run(r, p, c, 700)
        val pb = r.sink.all<Packet.Housekeeping>().filter { it.playback }
        assertTrue(pb.any { it.utcMs in (t0 + 299_000)..(t0 + 301_000) })
    }

    @Test fun msToNextAosWithoutScheduleIsNull() {
        assertNull(Rig().core.msToNextAos(1_000_000L))
    }

    /** A craft with the space link, out of contact, that an authenticated frame has put in power save. */
    private fun outOfContact(events: String): Triple<LinkRig, FakePlatform, PowerSaveController> {
        val r = LinkRig()
        r.connect(); r.step(200)
        val p = FakePlatform()
        val c = PowerSaveController(r.core, r.clock, p)
        r.core.onText(scheduleJson(valid = 90_000, contact = false, events = events))
        assertEquals(listOf(Stage.ACCEPTED, Stage.COMPLETED), r.command(Opcode.SET_MODE, 2, 0, 0))
        return Triple(r, p, c)
    }

    private fun run(r: LinkRig, c: PowerSaveController, seconds: Long) = repeat((seconds * 10).toInt()) { r.step(100, 100); c.onTick() }

    @Test fun staysAwakeUntilTheUplinkWindowEndsThenSleeps() {
        val (r, p, c) = outOfContact("""{"tS":1000,"kind":"AOS"},{"tS":1100,"kind":"LOS"}""")
        run(r, c, 55)
        assertFalse(c.asleep); assertFalse(p.asleep)
        run(r, c, 10)
        assertTrue(c.asleep); assertTrue(p.asleep)
    }

    @Test fun aFrameShortlyBeforeAosLeavesTheContactRequestAtAos() {
        val (r, _, c) = outOfContact("""{"tS":20,"kind":"AOS"},{"tS":65,"kind":"LOS"}""")
        fun requests() = r.texts.count { "contact_request" in it }
        run(r, c, 15)
        assertEquals(listOf(Stage.ACCEPTED, Stage.COMPLETED), r.command(Opcode.PING))
        assertEquals(0, requests())
        run(r, c, 10)
        assertEquals(1, r.core.contact); assertEquals(1, requests())
    }
}
