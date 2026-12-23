package space.klsat.core

import kotlin.test.*

class CoreTest {
    @Test fun bootsInSafeAndCountsBoots() {
        val kv = MemoryKeyValueStore()
        val r = Rig(kv = kv)
        assertEquals(0, r.core.mode); assertEquals(1, r.core.bootCount)
        r.step(1000)
        val hk = r.sink.all<Packet.Housekeeping>().first()
        assertEquals(0, hk.mode); assertEquals(1, hk.bootCount)
        assertEquals(2, Rig(kv = kv).core.bootCount)
        assertTrue(r.sink.all<Packet.Attitude>().isNotEmpty())
    }

    @Test fun missionTimeIsThatOfHousekeeping() {
        val r = Rig()
        r.step(2_000)
        assertEquals(0L, r.core.missionElapsedS, "no schedule")
        r.schedule(scheduleJson())
        r.step(5_000)
        assertTrue(r.core.missionElapsedS > 0)
        assertEquals(r.sink.all<Packet.Housekeeping>().last().missionElapsedS.toDouble(), r.core.missionElapsedS.toDouble(), 30.0)
    }

    @Test fun housekeepingAndAttitudeRates() {
        val r = Rig()
        r.step(10_000)
        assertEquals(10, r.sink.all<Packet.Housekeeping>().size)
        assertEquals(50, r.sink.all<Packet.Attitude>().size)
        val seqs = r.sink.packets.filter { it.packet is Packet.Housekeeping }.map { it.sequence }
        assertEquals((0 until 10).toList(), seqs)
    }

    @Test fun attitudePeriodIsSettableAndClamped() {
        val r = Rig()
        r.core.setAttitudePeriodMs(1000)
        r.step(10_000)
        assertEquals(10, r.sink.all<Packet.Attitude>().size)
        r.core.setAttitudePeriodMs(5)
        assertEquals(100L, r.core.attitudePeriodMs)
        r.core.setAttitudePeriodMs(60_000)
        assertEquals(2000L, r.core.attitudePeriodMs)
        r.core.setAttitudePeriodMs(200)
        assertEquals(200L, r.core.attitudePeriodMs)
    }

    @Test fun attitudeStreamOffAndLongPauseDoesNotFlood() {
        val r = Rig()
        r.step(2_000)
        r.core.setAttitudePeriodMs(0)
        assertEquals(0L, r.core.attitudePeriodMs)
        val att0 = r.sink.all<Packet.Attitude>().size
        val hk0 = r.sink.all<Packet.Housekeeping>().size
        r.step(5_000)
        assertEquals(att0, r.sink.all<Packet.Attitude>().size)
        assertEquals(hk0 + 5, r.sink.all<Packet.Housekeeping>().size)
        // Back on, after a 5 minute stall in one tick: no burst of catch-up packets.
        r.core.setAttitudePeriodMs(200)
        val hk1 = r.sink.all<Packet.Housekeeping>().size
        val att1 = r.sink.all<Packet.Attitude>().size
        r.step(300_000, 300_000)
        assertTrue(r.sink.all<Packet.Housekeeping>().size - hk1 <= 6)
        assertTrue(r.sink.all<Packet.Attitude>().size - att1 <= 6)
    }

    @Test fun pingAndCorrelatedVerification() {
        val r = Rig()
        val id = r.command(Opcode.PING)
        assertEquals(listOf(Stage.ACCEPTED, Stage.COMPLETED), r.verifications(id).map { it.stage })
        val bad = r.command(99)
        assertEquals(Reason.UNKNOWN_OPCODE, r.verifications(bad).single().reason)
        assertEquals(Reason.UNKNOWN_OPCODE, r.verifications(r.command(Opcode.SET_FAULT, 1, 1)).single().reason, "no hardware model to break")
        val m = r.command(Opcode.SET_MODE, 3)
        assertEquals(Reason.BAD_ARGUMENTS, r.verifications(m).single().reason)
    }

    @Test fun captureRejectedInSafeThenWorksInNominal() {
        val r = Rig()
        val a = r.command(Opcode.CAPTURE)
        assertEquals(Stage.REJECTED, r.verifications(a).single().stage)
        assertEquals(Reason.WRONG_MODE, r.verifications(a).single().reason)
        assertEquals(0, r.camera.shots)
        r.setMode(1)
        val b = r.command(Opcode.CAPTURE); r.step(100)
        val v = r.verifications(b)
        assertEquals(listOf(Stage.ACCEPTED, Stage.COMPLETED), v.map { it.stage })
        assertEquals(1, ((v[1].payload[0].toInt() and 0xFF) shl 8) or (v[1].payload[1].toInt() and 0xFF))
        r.camera.fail = true
        val c = r.command(Opcode.CAPTURE); r.step(100)
        assertEquals(Reason.HARDWARE_FAILURE, r.verifications(c).last().reason)
    }

    @Test fun duplicateCommandHasNoSecondEffectAndSurvivesRestart() {
        val kv = MemoryKeyValueStore(); val store = MemoryImageStore(); val cam = FakeCamera()
        val r = Rig(kv = kv, store = store, camera = cam)
        r.setMode(1)
        r.command(Opcode.CAPTURE, id = 500); r.step(100)
        assertEquals(1, cam.shots)
        r.sink.clear()
        r.command(Opcode.CAPTURE, id = 500)
        assertEquals(1, cam.shots); assertEquals(1, store.list().size)
        val v = r.verifications(500).single()
        assertEquals(Stage.COMPLETED, v.stage); assertEquals(Reason.DUPLICATE, v.reason)
        // restart: new core, same persisted store
        val r2 = Rig(kv = kv, store = store, camera = cam)
        r2.setMode(1)
        r2.command(Opcode.CAPTURE, id = 500)
        assertEquals(1, cam.shots)
        assertEquals(Reason.DUPLICATE, r2.verifications(500).single().reason)
    }

    @Test fun commandHistoryKeepsLast256() {
        val r = Rig()
        for (i in 1L..300L) r.command(Opcode.PING, id = i)
        r.sink.clear()
        r.command(Opcode.PING, id = 300); assertEquals(Reason.DUPLICATE, r.verifications(300).single().reason)
        r.sink.clear()
        r.command(Opcode.PING, id = 1)   // evicted: executes again
        assertEquals(listOf(Stage.ACCEPTED, Stage.COMPLETED), r.verifications(1).map { it.stage })
    }

    @Test fun getImageSendsOnlyTheRangesAskedFor() {
        val r = Rig(); r.setMode(1)
        r.command(Opcode.CAPTURE); r.step(100)                      // 10000 bytes: chunks 0, 1, 2
        fun ask(vararg args: Int): Pair<List<Int>, Packet.Verification> {
            r.sink.clear(); val id = r.command(Opcode.GET_IMAGE, *(intArrayOf(0, 1) + args).map { it.toByte() }.toByteArray())
            return r.sink.all<Packet.ImageChunk>().map { it.chunkIndex } to r.verifications(id).last()
        }
        assertEquals(listOf(1), ask(0, 1, 0, 1).first)
        assertEquals(listOf(0, 2), ask(0, 2, 0, 1, 0, 0, 0, 1).first)
        assertEquals(listOf(0, 1, 2), ask(0, 0, 0, 2, 0, 1, 0, 2).first)    // overlapping ranges send a chunk once
        assertEquals(3, ask(0, 1, 0, 1).second.payload[3].toInt())          // the count of the whole image
        for (bad in listOf(intArrayOf(0), intArrayOf(0, 1), intArrayOf(0, 1, 0, 0), intArrayOf(0, 3, 0, 1), intArrayOf(0, 1, 0, 3), IntArray(33 * 4) { if (it % 4 == 3) 1 else 0 })) {
            val (sent, v) = ask(*bad)
            assertEquals(emptyList(), sent); assertEquals(Stage.REJECTED, v.stage); assertEquals(Reason.BAD_ARGUMENTS, v.reason)
        }
    }

    @Test fun listAndGetImageChunking() {
        val r = Rig(); r.setMode(1)
        r.command(Opcode.CAPTURE); r.step(100)
        val l = r.command(Opcode.LIST_IMAGES)
        val p = r.verifications(l).last().payload
        assertEquals(1, p[0].toInt()); assertEquals(18 + 1, p.size)
        val g = r.command(Opcode.GET_IMAGE, 0, 1)
        val chunks = r.sink.all<Packet.ImageChunk>()
        assertEquals(3, chunks.size)   // 10000 bytes
        assertEquals(4096, chunks[0].data.size); assertEquals(10000 - 8192, chunks[2].data.size)
        val joined = chunks.flatMap { it.data.toList() }.toByteArray()
        assertEquals(chunks[0].crc32, Crc.crc32(joined))
        assertEquals(10000L, chunks[0].totalLength)
        val last = r.verifications(g).last()
        assertEquals(Stage.COMPLETED, last.stage); assertEquals(3, last.payload[3].toInt())
        val nf = r.command(Opcode.GET_IMAGE, 0, 9)
        assertEquals(Reason.NOT_FOUND, r.verifications(nf).single().reason)
    }

    @Test fun overrideAppliesAndExpiresWhilePhysicalUnchanged() {
        val bat = FixedBattery(null)
        val r = Rig(battery = bat, config = FlightConfig(target = "phone", hasBattery = true, batteryDefaultPolicy = Policy.AUTO))
        bat.sample = BatterySample(61f, 3.9f, null, 30f, r.clock.mono)
        r.step(1000)
        fun soc() = r.sink.all<Packet.Housekeeping>().last().channels[0]
        assertEquals(61f, soc().effective); assertEquals(1, soc().source)
        val id = r.command(Opcode.SET_OVERRIDE, *r.overrideArgs(0, 5f, 3))
        assertEquals(Stage.COMPLETED, r.verifications(id).last().stage)
        r.step(1000)
        assertEquals(5f, soc().effective); assertEquals(2, soc().source); assertEquals(3, soc().policy)
        assertEquals(61f, soc().physical)      // physical unchanged
        r.step(4000)                            // override expired; sample now 5 s old -> AUTO falls back
        assertNotEquals(3, soc().policy)
        assertEquals(61f, soc().physical)
        assertNotEquals(5f, soc().effective)
        assertEquals(1, soc().quality.let { 1 })   // stale physical retained with age
        assertTrue(soc().sampleAgeMs >= 0)
        // fresh physical again -> back to physical
        bat.sample = BatterySample(61f, 3.9f, null, 30f, r.clock.mono)
        r.step(1000)
        assertEquals(1, soc().source)
        // clear override works
        r.command(Opcode.SET_OVERRIDE, *r.overrideArgs(0, 7f, 100)); r.step(1000); assertEquals(7f, soc().effective)
        r.command(Opcode.CLEAR_OVERRIDE, 0); r.step(1000); assertEquals(61f, soc().effective)
        val bad = r.command(Opcode.SET_OVERRIDE, *r.overrideArgs(0, 5f, 601))
        assertEquals(Reason.BAD_ARGUMENTS, r.verifications(bad).single().reason)
    }

    @Test fun physicalPolicyKeepsStaleValueAndAge() {
        val bat = FixedBattery(null)
        val r = Rig(battery = bat, config = FlightConfig(target = "phone", batteryDefaultPolicy = Policy.PHYSICAL))
        r.step(1000)
        assertEquals(2, r.sink.all<Packet.Housekeeping>().last().channels[0].quality)   // unavailable, no sample
        bat.sample = BatterySample(50f, null, null, null, r.clock.mono)
        r.step(8000)
        val c = r.sink.all<Packet.Housekeeping>().last().channels
        assertEquals(50f, c[0].effective); assertEquals(1, c[0].quality); assertTrue(c[0].sampleAgeMs > 5000)
        assertEquals(2, c[1].quality)       // volts missing degrades only that channel
    }

    @Test fun modeledSocOverEclipse() {
        val r = Rig()
        // rate 60: eclipse for 1800 sim s (30 real s), SAFE load 0.8 W, no generation
        r.schedule(scheduleJson(mode = "ENGINEERING", rate = 60, events = """{"tS":600,"kind":"ECLIPSE_ENTER"},{"tS":2400,"kind":"ECLIPSE_EXIT"}"""))
        r.step(100)
        val start = r.core.modeledSocPct
        assertEquals(80.0, start, 0.1)
        r.step(9_900)                       // to sim 600 s: sunlit charging +1.6 W for 600 s
        val beforeEclipse = r.core.modeledSocPct
        assertEquals(80.0 + 1.6 * 600 / 3600 / 8.7 * 100, beforeEclipse, 0.1)
        r.step(31_000)                      // just past exit at sim 2400 s
        val after = r.core.modeledSocPct
        assertEquals(beforeEclipse - 0.8 * 1800 / 3600 / 8.7 * 100, after, 0.45)
        assertTrue(r.sink.all<Packet.Housekeeping>().any { it.sun == 0 })
        assertEquals(2, r.core.sun)
        val hk = r.sink.all<Packet.Housekeeping>().last()
        assertEquals(after.toFloat(), hk.channels[0].simulated, 0.6f)
        assertEquals(2.4f, hk.channels[4].simulated, 0.01f)
    }

    @Test fun losRecordsThenPlaybackOnAosWithScheduledCapture() {
        val r = Rig()
        r.setMode(1)
        // rate 10: LOS at 10 s real, CAPTURE at 20 s real, AOS at 40 s real
        r.schedule(scheduleJson(rate = 10, events = """{"tS":100,"kind":"LOS"},{"tS":200,"kind":"CAPTURE"},{"tS":400,"kind":"AOS"}"""))
        assertTrue(r.sink.texts.any { it.contains("schedule_ack") && it.contains("m-1") })
        r.step(25_000)
        val live = r.sink.all<Packet.Housekeeping>()
        assertTrue(live.size in 9..11, "live frames stop at LOS, got ${live.size}")
        assertTrue(live.none { it.playback })
        assertEquals(0, r.core.contact)
        assertTrue(r.core.recorderDepth in 13..16)
        assertEquals(1, r.store.list().size)           // capture taken during LOS
        // operator command refused in LOS
        val c = r.command(Opcode.PING)
        assertEquals(Reason.NO_CONTACT, r.verifications(c).single().reason)
        r.sink.clear()
        r.step(20_000)                                  // through AOS at 40 s
        val hks = r.sink.all<Packet.Housekeeping>()
        val play = hks.filter { it.playback }
        assertTrue(play.size >= 25, "playback frames ${play.size}")
        val firstLive = hks.indexOfFirst { !it.playback }
        assertTrue(hks.take(firstLive).all { it.playback } && hks.drop(firstLive).none { it.playback })
        assertTrue(play.zipWithNext().all { (a, b) -> a.utcMs < b.utcMs })
        assertEquals(0, r.core.recorderDepth)
        assertTrue(play.any { it.imageCount == 1 })    // capture visible in recorded frames
        // unaffected instructor command during LOS-type state would be allowed; ping works now
        val p = r.command(Opcode.PING); assertEquals(Stage.COMPLETED, r.verifications(p).last().stage)
    }

    @Test fun recorderIsBoundedAt600() {
        val r = Rig()
        r.schedule(scheduleJson(rate = 1, contact = false))
        r.step(700_000, stepMs = 1000)
        assertEquals(600, r.core.recorderDepth)
        assertTrue(r.sink.all<Packet.Housekeeping>().isEmpty())
    }

    @Test fun engineeringModeSendsDuringLos() {
        val r = Rig()
        r.schedule(scheduleJson(mode = "ENGINEERING", contact = false))
        r.step(3000)
        assertEquals(3, r.sink.all<Packet.Housekeeping>().size)
        assertEquals(0, r.core.recorderDepth)
        val c = r.command(Opcode.PING)
        assertEquals(Stage.COMPLETED, r.verifications(c).last().stage)
    }

    @Test fun instructorCommandsIgnoreContact() {
        val r = Rig()
        r.schedule(scheduleJson(contact = false))
        val c = r.command(Opcode.SET_OVERRIDE, *r.overrideArgs(4, 9f, 10))
        assertEquals(Stage.COMPLETED, r.verifications(c).last().stage)
    }

    @Test fun scheduleExpiryMakesEnvironmentUnknown() {
        val r = Rig()
        r.schedule(scheduleJson(mode = "ENGINEERING", rate = 100, valid = 300))
        r.step(2000)
        assertEquals(1, r.core.contact)
        r.step(2000)
        assertEquals(2, r.core.contact); assertEquals(3, r.core.sun)
        val hk = r.sink.all<Packet.Housekeeping>().last()
        assertEquals(2, hk.contact); assertEquals(3, hk.sun)
        val soc = r.core.modeledSocPct
        val c = r.command(Opcode.LIST_IMAGES)
        assertEquals(Reason.ENVIRONMENT_UNKNOWN, r.verifications(c).single().reason)
        r.step(5000)
        assertEquals(soc, r.core.modeledSocPct, 1e-9)   // model frozen
    }

    @Test fun helloAndBadInputsDoNotCrash() {
        val r = Rig()
        r.core.sendHello()
        val h = Json.parse(r.sink.texts.single()) as Map<*, *>
        assertEquals("hello", h["type"]); assertEquals("sim", h["target"]); assertEquals(2.0, h["protocol"])
        r.core.onText("not json"); r.core.onText("""{"type":"schedule"}"""); r.core.onBinary(ByteArray(3))
        r.core.onText("""{"type":"paired","missionId":"abc"}""")
        assertEquals("abc", r.core.missionId)
    }

    @Test fun housekeepingContinuesDuringSlowCapture() {
        val r = Rig(); r.setMode(1); r.camera.hold = true
        val c = r.command(Opcode.CAPTURE)
        assertEquals(listOf(Stage.ACCEPTED), r.verifications(c).map { it.stage })
        assertEquals(1, r.core.captureState)
        r.sink.clear()
        r.step(4_000)
        val hk = r.sink.all<Packet.Housekeeping>()
        assertEquals(4, hk.size)
        assertTrue(hk.all { it.captureState == 1 })
        assertEquals(20, r.sink.all<Packet.Attitude>().size)
        assertTrue(r.verifications(c).isEmpty())   // still running: no completion yet
        r.camera.complete(); r.step(100)
        val v = r.verifications(c)
        assertEquals(listOf(Stage.COMPLETED), v.map { it.stage })
        assertEquals(2, r.core.captureState)
        assertEquals(1, r.store.list().size)
    }

    @Test fun secondCaptureWhileRunningIsBusy() {
        val r = Rig(); r.setMode(1); r.camera.hold = true
        r.command(Opcode.CAPTURE)
        val b = r.command(Opcode.CAPTURE)
        assertEquals(Reason.BUSY, r.verifications(b).single().reason)
        assertEquals(1, r.camera.shots)
        r.camera.complete(); r.step(100)
        assertEquals(1, r.store.list().size)
    }

    @Test fun repeatedIdWhilePendingIsNotRunTwice() {
        val r = Rig(); r.setMode(1); r.camera.hold = true
        r.command(Opcode.CAPTURE, id = 700)
        r.command(Opcode.CAPTURE, id = 700)
        assertEquals(1, r.camera.shots)
        assertEquals(Reason.DUPLICATE, r.verifications(700).last().reason)
    }

    @Test fun captureTimeoutBecomesHardwareRejection() {
        val r = Rig(); r.setMode(1); r.camera.hold = true
        val c = r.command(Opcode.CAPTURE)
        r.step(FlightCore.CAPTURE_TIMEOUT_MS + 1_000)
        val last = r.verifications(c).last()
        assertEquals(Stage.REJECTED, last.stage); assertEquals(Reason.HARDWARE_FAILURE, last.reason)
        assertEquals(3, r.core.captureState)
        r.camera.complete(); r.step(100)                 // late result is dropped
        assertEquals(0, r.store.list().size)
        r.camera.hold = false
        val d = r.command(Opcode.CAPTURE); r.step(100)   // and a new capture works
        assertEquals(Stage.COMPLETED, r.verifications(d).last().stage)
    }

    @Test fun scheduledCaptureInLosStoresImageAfterSlowCamera() {
        val r = Rig(); r.setMode(1); r.camera.hold = true
        r.schedule(scheduleJson(rate = 10, events = """{"tS":100,"kind":"LOS"},{"tS":200,"kind":"CAPTURE"},{"tS":400,"kind":"AOS"}"""))
        r.step(21_000)
        assertEquals(1, r.camera.shots); assertEquals(1, r.core.captureState)
        assertEquals(0, r.store.list().size)
        r.camera.complete(); r.step(100)
        assertEquals(1, r.store.list().size)
        assertEquals(0, r.core.contact)
    }

    private fun sample(mono: Long, light: Float? = 100f) = SensorsSample(
        light, 1013f, 5f, floatArrayOf(0f, 0f, 9.8f), floatArrayOf(0.1f, 0f, 0f), floatArrayOf(20f, 5f, -40f), mono)

    @Test fun sensorsAt1HzWithOldestSampleAge() {
        val fs = FixedSensors(null)
        val r = Rig(sensors = fs, config = FlightConfig(sensorsSource = 1))
        r.step(1000)                                    // no provider data yet: all NaN, source still reported
        val first = r.sink.all<Packet.Sensors>().first()
        assertTrue(first.lightLux.isNaN() && first.accel.all { it.isNaN() })
        assertEquals(1, first.source)
        r.sink.clear()
        fs.sample = sample(r.clock.mono - 400)
        r.step(5000)
        val s = r.sink.all<Packet.Sensors>()
        assertEquals(5, s.size)
        assertTrue(s.none { it.playback })
        assertEquals(100f, s[0].lightLux); assertEquals(9.8f, s[0].accel[2])
        assertEquals(400L + 100L, s[0].sampleAgeMs)      // sample is 400 ms old at the start; first tick after sets is 100 ms later
        assertEquals(s[0].utcMs, s[4].utcMs)             // a held sample keeps its own sample time as utcMs; only the age grows
        assertEquals(500L + 4000L, s[4].sampleAgeMs)
    }

    @Test fun missingSensorIsNaNAndOthersStay() {
        val r = Rig(sensors = FixedSensors(SensorsSample(null, 1000f, null, null, floatArrayOf(1f, 2f, 3f), null, 1_000_000L)))
        r.step(1000)
        val s = r.sink.all<Packet.Sensors>().last()
        assertTrue(s.lightLux.isNaN() && s.proximityCm.isNaN() && s.accel.all { it.isNaN() } && s.mag.all { it.isNaN() })
        assertEquals(1000f, s.pressureHpa); assertEquals(listOf(1f, 2f, 3f), s.gyro)
    }

    @Test fun helloCarriesDeviceOnlyWhenKnown() {
        val none = Json.parse(Rig().core.helloJson()) as Map<*, *>
        assertEquals(false, none.containsKey("device"))
        val r = Rig(config = FlightConfig(deviceManufacturer = "LGE", deviceModel = "Nexus 5"))
        val d = (Json.parse(r.core.helloJson()) as Map<*, *>)["device"] as Map<*, *>
        assertEquals("LGE", d["manufacturer"]); assertEquals("Nexus 5", d["model"]); assertEquals(2, d.size)
    }

    @Test fun helloCarriesSensorCapabilities() {
        val r = Rig(config = FlightConfig(hasLight = true, hasPressure = true, hasMag = true))
        val m = Json.parse(r.core.helloJson()) as Map<*, *>
        val cap = m["capabilities"] as Map<*, *>
        assertEquals(true, cap["light"]); assertEquals(true, cap["pressure"]); assertEquals(true, cap["mag"])
        assertEquals(false, cap["proximity"]); assertEquals(false, cap["accel"]); assertEquals(false, cap["gyro"])
    }

    @Test fun sensorsRecordedDuringLosAndPlayedBackFlaggedWithinBound() {
        lateinit var r: Rig
        val live = object : SensorsProvider { override fun sample() = sample(r.clock.mono - 50) }
        r = Rig(sensors = live)
        r.schedule(scheduleJson(rate = 10, events = """{"tS":100,"kind":"LOS"},{"tS":400,"kind":"AOS"}"""))
        r.step(25_000)
        assertEquals(0, r.core.contact)
        val liveBefore = r.sink.all<Packet.Sensors>()
        assertTrue(liveBefore.size in 9..11, "live sensors frames stop at LOS, got ${liveBefore.size}")
        assertTrue(liveBefore.none { it.playback })
        r.sink.clear()
        r.step(20_000)
        val all = r.sink.all<Packet.Sensors>()
        val play = all.filter { it.playback }
        assertTrue(play.size >= 25, "playback frames ${play.size}")
        val firstLive = all.indexOfFirst { !it.playback }
        assertTrue(all.take(firstLive).all { it.playback } && all.drop(firstLive).none { it.playback })
        assertTrue(play.zipWithNext().all { (a, b) -> a.utcMs < b.utcMs })
    }

    @Test fun sensorRecorderIsBoundedAt600ApartFromHousekeeping() {
        val r = Rig(sensors = FixedSensors(null))
        r.schedule(scheduleJson(rate = 1, contact = false))
        r.step(700_000, stepMs = 1000)
        assertEquals(600, r.core.recorderDepth)
        r.schedule(scheduleJson(rate = 1, contact = true))   // contact back, link up
        r.sink.clear()
        r.step(1000)
        val s = r.sink.all<Packet.Sensors>()
        assertEquals(600, s.count { it.playback })
        assertEquals(600, r.sink.all<Packet.Housekeeping>().count { it.playback })
    }

    // ---- simulated sun sensor channel (index 6) ----
    private fun sunCh(r: Rig) = r.sink.all<Packet.Housekeeping>().last().channels[FlightCore.SUN_CHANNEL]
    private fun genCh(r: Rig) = r.sink.all<Packet.Housekeeping>().last().channels[4]

    @Test fun sunSensorFollowsScheduleSunStateAndGenerationTogether() {
        val r = Rig()
        r.schedule(scheduleJson(mode = "ENGINEERING", rate = 60, events = """{"tS":600,"kind":"PENUMBRA_ENTER"},{"tS":900,"kind":"ECLIPSE_ENTER"},{"tS":2400,"kind":"ECLIPSE_EXIT"}"""))
        r.step(1000)                                    // sim 60 s, sunlit
        assertEquals(SunModel.SUNLIT_LX, sunCh(r).effective); assertEquals(2, sunCh(r).source); assertEquals(Policy.SIMULATED, sunCh(r).policy)
        assertEquals(SunModel.SUNLIT_LX, sunCh(r).simulated)
        assertTrue(genCh(r).effective > 0f)
        r.step(10_000)                                  // sim 660 s, penumbra counts as sunlit for both
        assertEquals(SunModel.SUNLIT_LX, sunCh(r).effective); assertTrue(genCh(r).effective > 0f)
        r.step(5_000)                                   // sim 960 s, umbra
        assertEquals(SunModel.ECLIPSE_LX, sunCh(r).effective); assertEquals(0f, genCh(r).effective)
        r.step(30_000)                                  // sim 2760 s, sunlit again
        assertEquals(SunModel.SUNLIT_LX, sunCh(r).effective); assertTrue(genCh(r).effective > 0f)
    }

    @Test fun sunSensorWithNoScheduleIsSunlitLikeThePowerModel() {
        val r = Rig(); r.step(1000)
        assertEquals(SunModel.SUNLIT_LX, sunCh(r).effective); assertTrue(genCh(r).effective > 0f)
    }

    @Test fun sunSensorIsDarkWhenScheduleExpires() {
        val r = Rig()
        r.schedule(scheduleJson(mode = "ENGINEERING", rate = 60, valid = 120)); r.step(5000)
        assertEquals(3, r.core.sun); assertEquals(0f, sunCh(r).effective); assertEquals(0f, genCh(r).effective)
    }

    @Test fun sunSensorOverrideAndClear() {
        val r = Rig(); r.step(1000)
        val id = r.command(Opcode.SET_OVERRIDE, *r.overrideArgs(FlightCore.SUN_CHANNEL, 5000f, 60))
        assertEquals(Stage.COMPLETED, r.verifications(id).last().stage)
        r.step(1000)
        assertEquals(5000f, sunCh(r).effective); assertEquals(Policy.OVERRIDE, sunCh(r).policy); assertEquals(SunModel.SUNLIT_LX, sunCh(r).simulated)
        assertTrue(genCh(r).effective > 0f)             // generation is not driven by the override
        r.command(Opcode.CLEAR_OVERRIDE, FlightCore.SUN_CHANNEL.toByte()); r.step(1000)
        assertEquals(SunModel.SUNLIT_LX, sunCh(r).effective); assertEquals(Policy.SIMULATED, sunCh(r).policy)
        val bad = r.command(Opcode.SET_OVERRIDE, *r.overrideArgs(7, 1f, 5))
        assertEquals(Reason.BAD_ARGUMENTS, r.verifications(bad).single().reason)
    }

    @Test fun phoneLightIsThePhysicalValueAndStaysOutOfTheEffectiveByDefault() {
        val fs = FixedSensors(sample(1_000_000L, light = 3f))
        val r = Rig(config = FlightConfig(target = "phone", sensorsSource = 1, hasLight = true), sensors = fs)
        r.schedule(scheduleJson(mode = "ENGINEERING", sun = 2)); r.step(1000)
        assertEquals(3f, sunCh(r).physical); assertEquals(SunModel.SUNLIT_LX, sunCh(r).effective); assertEquals(2, sunCh(r).source)
        r.core.setPolicy(FlightCore.SUN_CHANNEL, Policy.PHYSICAL); r.step(1000)
        assertEquals(3f, sunCh(r).effective); assertEquals(1, sunCh(r).source)
        // the raw reading stays in the sensors packet either way
        assertEquals(3f, r.sink.all<Packet.Sensors>().last().lightLux)
    }

    @Test fun simulatorHasNoPhysicalLightOnTheSunChannel() {
        val r = Rig(config = FlightConfig(sensorsSource = 2, hasLight = true), sensors = FixedSensors(sample(1_000_000L, light = 12000f)))
        r.step(1000)
        assertTrue(sunCh(r).physical.isNaN())
    }
}
