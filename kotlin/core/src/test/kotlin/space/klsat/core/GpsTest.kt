package space.klsat.core

import kotlin.math.abs
import kotlin.test.*

class FakeGps(var state: Int = GpsState.FIX_3D) : GpsProvider {
    var on = false
    val calls = ArrayList<Boolean>()
    override fun setActive(active: Boolean) { on = active; calls.add(active) }
    // Fake coordinates only.
    override fun sample() = GpsSample(state, 12, 8, 33.5f, 5f, 500L, 1.25, 2.5, 30.0)
}

class FakeNetPos(var state: Int = NetPosState.POSITION) : NetPosProvider {
    var on = false
    val calls = ArrayList<Boolean>()
    override fun setActive(active: Boolean) { on = active; calls.add(active) }
    // Fake coordinates only, different from FakeGps.
    override fun sample() = NetPosSample(state, 25f, 7000L, 0.5, 0.75, 12.0)
}

class GpsTest {
    private val track = """"track":{"stepS":10,"samples":[[0,170,400,7.5],[10,-170,410,7.6],[20,-160,420,7.7]]},"""
    private fun sched(): String = scheduleJson().replace("\"tle\"", track + "\"tle\"")
    private fun rig(gps: FakeGps = FakeGps()) = Rig(config = FlightConfig(target = "phone", hasGps = true), gps = gps).also { it.schedule(sched()) }
    private fun last(r: Rig) = r.sink.all<Packet.Gps>().last()

    @Test fun trackInterpolatesAcrossTheAntimeridian() {
        val t = GroundTrack.fromJson(Json.parse("""{"stepS":10,"samples":[[0,170,400,7.5],[10,-170,410,7.6]]}""") as Map<*, *>)
        val p = t.at(5.0)!!
        assertEquals(5.0, p.latDeg, 1e-9); assertEquals(180.0 - 360.0, p.lonDeg, 1e-9)
        assertEquals(405.0, p.altKm, 1e-9)
        assertNull(t.at(-1.0)); assertNull(t.at(11.0))
        assertTrue(abs(t.at(2.5)!!.lonDeg - 175.0) < 1e-9)
    }

    @Test fun simulatedPositionFlowsWithoutAReceiver() {
        val r = Rig(config = FlightConfig(target = "phone")); r.schedule(sched()); r.step(6000)
        val g = last(r)
        assertEquals(GpsState.OFF, g.receiverState)
        assertTrue(g.simLatDeg > 0f); assertTrue(g.simAltKm in 400f..420f)
        assertTrue(g.realLatDeg.isNaN())
    }

    @Test fun realCoordinatesOffByDefaultThenGatedBySwitch() {
        val r = rig(); r.step(6000)
        var g = last(r)
        assertEquals(GpsState.FIX_3D, g.receiverState); assertFalse(g.realSent); assertTrue(g.receiverEnabled)
        assertTrue(g.realLatDeg.isNaN() && g.realLonDeg.isNaN() && g.realAltM.isNaN())
        assertEquals(12, g.satsInView); assertEquals(8, g.satsUsed)
        val id = r.command(Opcode.SET_GPS, 1, 1)
        assertEquals(Stage.COMPLETED, r.verifications(id).last().stage)
        r.step(5000); g = last(r)
        assertTrue(g.realSent); assertEquals(1.25f, g.realLatDeg); assertEquals(2.5f, g.realLonDeg); assertEquals(30f, g.realAltM)
        // no fix: switch stays on but no coordinates are invented
        val r2 = rig(FakeGps(GpsState.NO_FIX)); r2.command(Opcode.SET_GPS, 1, 1); r2.step(6000)
        assertTrue(last(r2).realSent); assertTrue(last(r2).realLatDeg.isNaN())
    }

    @Test fun switchesPersistAcrossRestart() {
        val r = rig(); r.command(Opcode.SET_GPS, 0, 1)
        val again = FlightCore(FlightConfig(), r.clock, CollectSink(), r.kv, MemoryImageStore(), null, null, null)
        assertFalse(again.gpsReceiverEnabled); assertTrue(again.gpsRealCoordinates)
        val fresh = Rig(); assertTrue(fresh.core.gpsReceiverEnabled); assertFalse(fresh.core.gpsRealCoordinates)
    }

    @Test fun badArgumentsRejected() {
        val r = rig()
        assertEquals(Stage.REJECTED, r.verifications(r.command(Opcode.SET_GPS, 1)).last().stage)
        assertEquals(Stage.REJECTED, r.verifications(r.command(Opcode.SET_GPS, 2, 0)).last().stage)
    }

    @Test fun receiverFollowsContactSwitchAndRelease() {
        val g = FakeGps()
        val r = Rig(config = FlightConfig(target = "phone", hasGps = true), gps = g)
        r.schedule(scheduleJson(events = """{"tS":10,"kind":"LOS"}"""))
        r.step(5000); assertTrue(g.on)
        r.step(8000); assertFalse(g.on)             // out of contact
        val r2 = rig(g); r2.step(2000); assertTrue(g.on)
        r2.command(Opcode.SET_GPS, 0, 0); r2.step(1000); assertFalse(g.on)
        val n = r2.sink.all<Packet.Gps>().size; r2.step(6000)
        assertEquals(GpsState.OFF, last(r2).receiverState); assertTrue(r2.sink.all<Packet.Gps>().size > n)
        r2.command(Opcode.SET_GPS, 1, 0); r2.step(1000); assertTrue(g.on)
        r2.core.releaseGps(); assertFalse(g.on)
    }

    @Test fun gpsPacketRoundTrips() {
        val p = Packet.Gps(1_797_638_400_000L, true, 1f, 2f, 400f, 7.5f, 4, true, true, 12, 8, 33f, 5f, 0.5f, 1.5f, 2.5f, 30f)
        val d = PacketCodec.decode(PacketCodec.encode(p, 3)).packet
        assertEquals(p, d)
        assertEquals(6 + 9 + PacketCodec.GPS_FIXED, PacketCodec.encode(p, 0).size)
    }

    private fun netRig(net: FakeNetPos = FakeNetPos(), gps: FakeGps = FakeGps()) =
        Rig(config = FlightConfig(target = "phone", hasGps = true), gps = gps, netPos = net).also { it.schedule(sched()) }

    @Test fun networkPositionStateAlwaysSentCoordinatesGatedBySwitch() {
        val r = netRig(); r.step(6000)
        var n = last(r).net!!
        assertEquals(NetPosState.POSITION, n.state); assertEquals(25f, n.accM); assertEquals(7f, n.ageS)
        assertTrue(n.latDeg.isNaN() && n.lonDeg.isNaN() && n.altM.isNaN())
        // the GPS receiver fields never carry the network position
        assertTrue(last(r).realLatDeg.isNaN())
        r.command(Opcode.SET_GPS, 1, 1); r.step(5000)
        n = last(r).net!!
        assertEquals(0.5f, n.latDeg); assertEquals(0.75f, n.lonDeg); assertEquals(12f, n.altM)
        assertEquals(1.25f, last(r).realLatDeg)     // GPS keeps its own values
        // no current position: no coordinates even with the switch on
        val r2 = netRig(FakeNetPos(NetPosState.NO_POSITION)); r2.command(Opcode.SET_GPS, 1, 1); r2.step(6000)
        assertEquals(NetPosState.NO_POSITION, last(r2).net!!.state); assertTrue(last(r2).net!!.latDeg.isNaN())
    }

    @Test fun networkPositionFollowsTheReceiverLifeCycle() {
        val net = FakeNetPos(); val g = FakeGps()
        val r = netRig(net, g); r.step(2000); assertTrue(net.on)
        r.command(Opcode.SET_GPS, 0, 0); r.step(1000); assertFalse(net.on)
        r.step(6000); assertEquals(NetPosState.OFF, last(r).net!!.state)
        r.command(Opcode.SET_GPS, 1, 0); r.step(1000); assertTrue(net.on)
        r.core.releaseGps(); assertFalse(net.on)
        val net2 = FakeNetPos()
        val r2 = Rig(config = FlightConfig(target = "phone", hasGps = true), netPos = net2)
        r2.schedule(scheduleJson(events = """{"tS":10,"kind":"LOS"}"""))
        r2.step(5000); assertTrue(net2.on); r2.step(8000); assertFalse(net2.on)
    }

    @Test fun networkBlockRoundTripsAndOldPacketsDecode() {
        val net = Packet.NetPos(2, 25f, 7f, 0.5f, 0.75f, 12f)
        val p = Packet.Gps(1_797_638_400_000L, false, 1f, 2f, 400f, 7.5f, 4, true, true, 12, 8, 33f, 5f, 0.5f, 1.5f, 2.5f, 30f, net)
        val bytes = PacketCodec.encode(p, 3)
        assertEquals(6 + 9 + PacketCodec.GPS_FIXED + PacketCodec.GPS_NET, bytes.size)
        assertEquals(p, PacketCodec.decode(bytes).packet)
        // a packet from a flight side without the block (44 bytes of application data) decodes with net = null
        val old = PacketCodec.encode(p.copy(net = null), 3)
        assertEquals(6 + 9 + PacketCodec.GPS_FIXED, old.size)
        assertNull((PacketCodec.decode(old).packet as Packet.Gps).net)
    }
}
