package space.klsat.core

import kotlin.test.*

private class RadioPlatform(private val clock: FakeClock, private val core: FlightCore, private val refuse: Boolean = false) : PowerPlatform {
    val log = ArrayList<String>()
    var asleep = false
    var alarmDelay: Long? = null
    var alarmAt = 0L
    var radioOn = true
    val radio = RadioSwitch(true, { on -> if (refuse && !on) false else { radioOn = on; true } }) { log.add(it) }
    override val radioControllable: Boolean get() = radio.controllable
    override fun enterSleep() { log.add("enterSleep"); asleep = true; core.linkClosed("link"); radio.off() }
    override fun armWake(delayMs: Long) { log.add("arm"); alarmDelay = delayMs; alarmAt = clock.mono + delayMs }
    override fun resume() { asleep = false; alarmDelay = null; radio.on() }
    override fun record(event: String) { log.add(event) }
}

class RadioDutyTest {
    private val twoPasses = """{"tS":100,"kind":"LOS"},{"tS":1000,"kind":"AOS"},{"tS":1100,"kind":"LOS"}"""

    private inner class Craft(events: String = twoPasses, refuse: Boolean = false, interval: Int = 0, valid: Int = 90_000) {
        val r = Rig(config = FlightConfig(target = "phone"))
        val p = RadioPlatform(r.clock, r.core, refuse)
        val c = PowerSaveController(r.core, r.clock, p)
        /** True: a link opens whenever the craft is awake. */
        var ground = true
        /** Reply to each contact request with this control message, or nothing. */
        var reply: String? = null
        var requests = 0
        val notices get() = r.sink.texts.filter { it.contains("sleep_notice") }

        init {
            r.schedule(scheduleJson(mode = "MISSION", rate = 1, valid = valid, events = events))
            val id = r.command(Opcode.SET_MODE, 2, (interval shr 8).toByte(), interval.toByte())
            assertEquals(Stage.COMPLETED, r.verifications(id).last().stage)
        }

        fun run(seconds: Long) {
            val end = r.clock.mono + seconds * 1000
            while (r.clock.mono < end) {
                if (p.asleep) {
                    if (p.alarmDelay == null || p.alarmAt > end) { r.clock.mono = end; return }
                    r.clock.mono = maxOf(r.clock.mono, p.alarmAt)
                    p.alarmDelay = null
                    c.onAlarm()
                } else {
                    r.clock.mono += 100
                    if (ground && !r.core.linkConnected) r.core.linkOpened("link")
                    if (!ground) r.core.linkClosed("link")
                    r.core.tick(r.clock.mono); c.onTick()
                    val n = r.sink.texts.count { it.contains("contact_request") }
                    if (n > requests) { requests = n; reply?.let { r.schedule(it) } }
                }
            }
        }

        fun hold(s: Int) = """{"type":"contact_instruction","action":"HOLD","holdS":$s}"""
        val release = """{"type":"contact_instruction","action":"RELEASE"}"""
    }

    @Test fun releaseSleepsBeforeLosAfterCommandGraceAndSkipsThatPass() {
        val k = Craft(interval = 30); k.reply = k.release
        k.run(50)
        assertEquals(1, k.requests)
        assertFalse(k.p.asleep, "the SET_MODE command holds the craft for 60 s")
        k.run(15)
        assertTrue(k.p.asleep); assertFalse(k.p.radioOn); assertEquals(1, k.r.core.contact)
        assertTrue(k.notices.single().contains("\"released\""))
        // engineering alarms fall inside the released contact: recorded, radio stays off
        k.run(40)
        assertTrue(k.p.asleep); assertFalse(k.p.radioOn); assertFalse("wake-contact" in k.p.log)
        k.run(870)                                   // woken before the next pass
        assertFalse(k.p.asleep); assertTrue(k.p.radioOn); assertEquals(1, k.requests)
        k.run(26)
        assertEquals(2, k.requests); assertTrue(k.p.asleep, "asked at the new contact and released again")
    }

    @Test fun preAosWakeLeadsByFortyFiveSeconds() {
        val k = Craft(); k.reply = k.release
        k.run(70)
        assertTrue(k.p.asleep)
        assertTrue(k.p.alarmAt in (1_000_000L + 954_000)..(1_000_000L + 956_000))
    }

    @Test fun holdKeepsTheRadioOnPastLosUntilItExpires() {
        val k = Craft(); k.reply = k.hold(200)
        k.run(150)                                   // LOS at 100
        assertFalse(k.p.asleep); assertTrue(k.p.radioOn); assertEquals(0, k.r.core.contact)
        k.run(60)
        assertTrue(k.p.asleep); assertFalse(k.p.radioOn)
        assertTrue("hold-expired" in k.p.log)
        assertTrue(k.notices.single().contains("hold-expired"))
    }

    @Test fun holdIsCappedAndCanBeRenewedOrReleased() {
        val k = Craft("""{"tS":100,"kind":"LOS"},{"tS":9000,"kind":"AOS"}"""); k.reply = k.hold(100_000)
        k.run(1700)
        assertFalse(k.p.asleep)
        k.run(200)
        assertTrue(k.p.asleep, "one hold lasts at most 1800 s")
        val j = Craft(); j.reply = j.hold(80)
        j.run(70); j.r.schedule(j.hold(200)); j.run(100)
        assertFalse(j.p.asleep)
        j.r.schedule(j.release); j.run(1)
        assertTrue(j.p.asleep)
    }

    @Test fun noAnswerIsReleaseAfterTheTimeout() {
        val k = Craft()                              // an old ground never answers
        k.run(65)
        assertTrue(k.p.asleep); assertFalse(k.p.radioOn)
        assertTrue("release-timeout" in k.p.log)
    }

    @Test fun alarmIsArmedBeforeTheRadioGoesOff() {
        val k = Craft(); k.reply = k.release
        k.run(70)
        assertTrue(k.p.log.indexOf("arm") in 0 until k.p.log.indexOf("radio-off"))
        assertTrue(k.p.log.indexOf("arm") < k.p.log.indexOf("enterSleep"))
    }

    @Test fun engineeringWakeLeavesTheRadioOffAndArmsAgain() {
        val k = Craft(interval = 100); k.reply = k.release
        k.run(70); k.p.log.clear()
        k.run(300)
        assertTrue(k.p.asleep); assertFalse(k.p.radioOn); assertNotNull(k.p.alarmDelay)
        assertFalse("radio-on" in k.p.log); assertTrue("wake-engineering" in k.p.log)
    }

    @Test fun leavingPowerSaveKeepsTheRadioOnAndClearsTheHold() {
        val k = Craft(); k.reply = k.hold(300)
        k.run(70)
        k.r.setMode(1)
        k.run(500)
        assertFalse(k.p.asleep); assertTrue(k.p.radioOn); assertEquals(1, k.r.core.mode)
    }

    @Test fun missedPassStaysOnThroughItThenSleepsToTheNext() {
        val k = Craft(twoPasses + """,{"tS":2000,"kind":"AOS"},{"tS":2100,"kind":"LOS"}""")
        k.reply = k.release
        k.run(70)
        k.ground = false
        k.run(980)                                   // 1050 s: inside the missed pass
        assertFalse(k.p.asleep); assertTrue(k.p.radioOn)
        k.run(60)                                    // past its LOS
        assertTrue(k.p.asleep); assertTrue("pass-missed" in k.p.log)
        assertTrue(k.p.alarmAt > 1_000_000L + 1_900_000, "one missed pass with the next one soon: no retry timer")
    }

    @Test fun twoMissedPassesRetryOnATimerUntilALinkSucceeds() {
        val k = Craft(twoPasses + """,{"tS":2000,"kind":"AOS"},{"tS":2100,"kind":"LOS"},{"tS":20000,"kind":"AOS"}""")
        k.reply = k.release
        k.run(70); k.ground = false
        k.run(2040)                                  // 2110 s: two passes without a link
        assertTrue(k.p.asleep)
        assertTrue(k.p.alarmDelay!! in 1_780_000L..1_800_000L)
        k.p.log.clear()
        k.run(1820)                                  // the retry window opens
        assertTrue("retry" in k.p.log); assertFalse(k.p.asleep); assertTrue(k.p.radioOn)
        k.run(130)                                   // no link: off again after 2 minutes
        assertTrue(k.p.asleep); assertFalse(k.p.radioOn)
        k.ground = true
        k.run(1900)
        assertTrue(k.p.asleep, "linked, so it sleeps again")
        assertTrue(k.p.alarmAt > 1_000_000L + 19_000_000, "no retry after a link succeeded")
    }

    @Test fun missedPassWithTheNextAosFarAwayRetries() {
        val k = Craft("""{"tS":100,"kind":"LOS"},{"tS":1000,"kind":"AOS"},{"tS":1100,"kind":"LOS"},{"tS":20000,"kind":"AOS"}""")
        k.reply = k.release
        k.run(70); k.ground = false
        k.run(1050)
        assertTrue(k.p.asleep)
        assertTrue(k.p.alarmDelay!! in 1_780_000L..1_800_000L)
    }

    @Test fun refusedByTheOsKeepsWorkingWithTheRadioOn() {
        val k = Craft(refuse = true); k.reply = k.release
        k.run(70)
        assertTrue(k.p.asleep); assertTrue(k.p.radioOn)
        assertTrue("radio-off-refused" in k.p.log); assertFalse(k.p.radioControllable)
        k.run(900)
        assertFalse(k.p.asleep)
    }

    @Test fun loopbackHostIsNeverSwitchedOff() {
        for (h in listOf("localhost", "127.0.0.1", "::1", "[::1]")) assertTrue(RadioSwitch.isLoopback(h), h)
        assertFalse(RadioSwitch.isLoopback("ground.example"))
        var calls = 0
        val s = RadioSwitch(false, { calls++; true }) {}
        s.off(); assertEquals(0, calls)
        s.on(); assertEquals(1, calls)
    }

    @Test fun playbackIsSentBeforeAReleaseTakesEffect() {
        val k = Craft(interval = 100); k.reply = k.release
        k.run(70); k.r.sink.clear(); k.requests = 0
        k.run(1000)
        val played = k.r.sink.all<Packet.Housekeeping>().count { it.playback }
        assertTrue(played >= 5, "played $played")
        assertTrue(k.p.asleep)
    }
}

class ContactControlTest {
    private val text = java.io.File(generateSequence(java.io.File(".").absoluteFile) { it.parentFile }
        .first { java.io.File(it, "protocol/control-fixtures.json").exists() }, "protocol/control-fixtures.json").readText()
    @Suppress("UNCHECKED_CAST")
    private fun fixture(name: String) = (Json.parse(text) as List<Map<String, Any?>>).first { it["name"] == name }["text"] as String

    @Test fun craftMessagesAndGroundInstructionsMatchTheFixtures() {
        val r = Rig()
        r.schedule(scheduleJson().replace("\"m-1\"", "\"m-20261222-01\""))
        r.sink.clear()
        r.core.sendContactRequest()
        r.core.sendSleepNotice("released", 1200, true)
        r.core.sendSleepNotice("los", null, false)
        assertEquals(listOf(fixture("contact-request"), fixture("sleep-notice"), fixture("sleep-notice-no-next-contact")).map { Json.parse(it) }, r.sink.texts.map { Json.parse(it) })
        r.core.onText(fixture("contact-instruction-hold"))
        assertEquals(ContactInstruction(true, 300, r.clock.mono), r.core.takeInstruction())
        r.core.onText(fixture("contact-instruction-release"))
        assertEquals(false, r.core.takeInstruction()?.hold)
        assertNull(r.core.takeInstruction())
    }
}
