package space.klsat.core

import java.nio.ByteBuffer

class FakeClock(var mono: Long = 1_000_000L) : FlightClock {
    override fun monoMs() = mono
    override fun utcMs() = 1_797_638_400_000L + (mono - 1_000_000L)
}

class CollectSink : FlightSink {
    val texts = ArrayList<String>()
    val packets = ArrayList<Decoded>()
    override fun sendText(json: String) { texts.add(json) }
    override fun sendBinary(packet: ByteArray) { packets.add(PacketCodec.decode(packet)) }
    inline fun <reified T : Packet> all(): List<T> = packets.map { it.packet }.filterIsInstance<T>()
    fun clear() { texts.clear(); packets.clear() }
}

class FixedSensors(var sample: SensorsSample?) : SensorsProvider { override fun sample() = sample }

class FixedBattery(var sample: BatterySample?) : BatteryProvider { override fun sample() = sample }

/** [hold] = keep the callback until [complete] is called (a slow camera on another thread). */
class FakeCamera(var fail: Boolean = false, val size: Int = 10_000, var hold: Boolean = false) : CameraProvider {
    var shots = 0
    private val waiting = ArrayList<(CaptureResult) -> Unit>()
    private fun result() = if (fail) CaptureResult.Failure("no camera") else CaptureResult.Success(ByteArray(size) { (it * 7).toByte() })
    override fun capture(callback: (CaptureResult) -> Unit) {
        shots++
        if (hold) waiting.add(callback) else callback(result())
    }
    fun complete() { val w = ArrayList(waiting); waiting.clear(); w.forEach { it(result()) } }
}

class Rig(
    battery: BatteryProvider? = null,
    val kv: KeyValueStore = MemoryKeyValueStore(),
    val store: ImageStore = MemoryImageStore(),
    val camera: FakeCamera = FakeCamera(),
    config: FlightConfig = FlightConfig(),
    sensors: SensorsProvider? = null,
    gps: GpsProvider? = null,
    netPos: NetPosProvider? = null,
) {
    val clock = FakeClock()
    val sink = CollectSink()
    val core = FlightCore(config, clock, sink, kv, store, camera, battery, null, sensors = sensors, gps = gps, netPos = netPos)
    private var nextId = 1L

    fun step(ms: Long, stepMs: Long = 100) {
        var done = 0L
        while (done < ms) { clock.mono += stepMs; done += stepMs; core.tick(clock.mono) }
    }

    fun command(op: Int, vararg args: Byte, id: Long = nextId++): Long {
        core.onBinary(PacketCodec.encode(Packet.Command(clock.utcMs(), id, op, args), 0))
        return id
    }

    fun setMode(m: Int) = command(Opcode.SET_MODE, m.toByte())

    fun verifications(id: Long) = sink.all<Packet.Verification>().filter { it.commandId == id }

    fun schedule(json: String) = core.onText(json)

    fun overrideArgs(ch: Int, v: Float, dur: Int): ByteArray =
        ByteBuffer.allocate(7).put(ch.toByte()).putFloat(v).putShort(dur.toShort()).array()
}

fun scheduleJson(
    mode: String = "MISSION", rate: Int = 1, valid: Int = 5400, contact: Boolean = true, sun: Int = 2,
    events: String = "", soc: Int = 80,
) = """{"type":"schedule","missionId":"m-1","linkMode":"$mode","tle":["1","2"],"startUtcMs":1797638400000,
"rate":$rate,"validForS":$valid,"initial":{"contact":$contact,"sun":$sun},"events":[$events],
"power":{"capacityWh":8.7,"loadW":{"SAFE":0.8,"NOMINAL":1.6},"generationSunlitW":2.4,"initialSocPct":$soc}}"""
