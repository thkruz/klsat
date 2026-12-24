package space.klsat.craft

import space.klsat.core.*
import java.io.File
import kotlin.math.abs
import kotlin.test.*

/** The shared behavior cases of `conformance/flight`. The format is in `conformance/README.md`. */
class FlightConformanceTest {
    @Test fun commands() = check("commands")
    @Test fun schedule() = check("schedule")
    @Test fun battery() = check("battery")

    private fun check(file: String) {
        val failures = ArrayList<String>()
        for (case in Conformance.cases("flight/$file.json")) {
            val run = FlightRun(case)
            (case["steps"] as List<*>).forEachIndexed { i, step ->
                try { run.step(step as Map<*, *>) } catch (e: Exception) { run.wrong.add("failed: $e") }
                failures += run.wrong.map { "${case["name"]}, step ${i + 1}: $it" }; run.wrong.clear()
            }
        }
        assertTrue(failures.isEmpty(), failures.joinToString("\n"))
    }
}

object Conformance {
    fun read(path: String): Map<*, *> {
        val folder = generateSequence(File("").absoluteFile) { it.parentFile }.map { File(it, "conformance") }.first { it.isDirectory }
        return Json.parse(File(folder, path).readText()) as Map<*, *>
    }
    fun cases(path: String) = (read(path)["cases"] as List<*>).map { it as Map<*, *> }.also { check(it.isNotEmpty()) { "no cases in $path" } }
}

private class FlightRun(private val case: Map<*, *>) {
    private class Clock : FlightClock { var mono = 1_000_000L; override fun monoMs() = mono; override fun utcMs() = 1_797_638_400_000L + mono - 1_000_000L }
    private class Sink : FlightSink {
        val packets = ArrayList<Packet>(); val texts = ArrayList<String>()
        override fun sendText(json: String) { texts.add((Json.parse(json) as Map<*, *>)["type"] as String) }
        override fun sendBinary(packet: ByteArray) { packets.add(PacketCodec.decode(packet).packet) }
    }
    private class TestCamera : CameraProvider {
        var mode = "ok"; val waiting = ArrayList<(CaptureResult) -> Unit>()
        val picture = ByteArray(10_000) { (it * 7).toByte() }
        override fun capture(callback: (CaptureResult) -> Unit) {
            when (mode) { "hold" -> waiting.add(callback); "fail" -> callback(CaptureResult.Failure("no camera")); else -> callback(CaptureResult.Success(picture)) }
        }
        fun release() { waiting.forEach { it(CaptureResult.Success(picture)) }; waiting.clear(); mode = "ok" }
    }
    private class TestBattery : BatteryProvider { var sample: BatterySample? = null; override fun sample() = sample }

    val wrong = ArrayList<String>()
    private val tolerance = case["tolerance"] as Double? ?: 1e-3
    private val clock = Clock(); private val sink = Sink(); private val camera = TestCamera(); private val battery = TestBattery()
    private val kv = MemoryKeyValueStore(); private val images = MemoryImageStore()
    private lateinit var core: FlightCore
    init { start() }

    private fun start() {
        val rule = (case["lowBattery"] as Map<*, *>?)?.let { LowBatteryRule(it["safeBelowPct"] as Double, it["nominalFromPct"] as Double) }
        val config = FlightConfig(lowBattery = rule, batteryDefaultPolicy = (case["batteryPolicy"] as Double? ?: 1.0).toInt())
        val id = case["craft"] as String?
        if (id == null) { core = FlightCore(config, clock, sink, kv, images, camera, battery, null); return }
        val c = Craft(CraftProfile.bundled(id)!!, clock, { core.missionUtcMs() }, pictures = { _, done -> camera.capture(done) })
        core = FlightCore(c.config(FlightConfig()), clock, sink, kv, images, camera, c.battery, c.attitude, sensors = c.sensors, gps = c.gps,
            netPos = c.netPos, environment = c.environment, vehicle = c.vehicle)
    }

    fun step(step: Map<*, *>) {
        sink.packets.clear(); sink.texts.clear()
        for ((key, v) in step) when (key) {
            "schedule" -> core.onText(Json.write(v))
            "command" -> { v as Map<*, *>
                core.onBinary(PacketCodec.encode(Packet.Command(clock.utcMs(), (v["id"] as Double).toLong(), (v["op"] as Double).toInt(), unhex(v["args"] as String)), 0)) }
            "runMs" -> repeat((v as Double).toInt() / 100) { clock.mono += 100; core.tick(clock.mono) }
            "camera" -> if (v == "release") camera.release() else camera.mode = v as String
            "battery" -> { v as Map<*, *>; fun f(k: String) = (v[k] as Double?)?.toFloat()
                battery.sample = BatterySample(f("levelPct"), f("volts"), f("amps"), f("tempC"), clock.mono) }
            "restart" -> start()
            "expect" -> {}
            else -> error("unknown step \"$key\"")
        }
        for ((k, v) in step["expect"] as Map<*, *>? ?: return) when (val key = k as String) {
            "replies" -> same(key, v, sink.packets.filterIsInstance<Packet.Verification>().map { listOf(it.commandId, it.stage, it.reason, hex(it.payload)) })
            "texts" -> same(key, v, sink.texts.filter { it != "sim_state" })
            "chunks" -> { val got = sink.packets.filterIsInstance<Packet.ImageChunk>()
                same(key, v, got.map { mapOf("imageId" to it.imageId, "chunkIndex" to it.chunkIndex, "chunkCount" to it.chunkCount, "totalLength" to it.totalLength, "crc32" to it.crc32, "bytes" to it.data.size) })
                for (c in got) if (!c.data.contentEquals(camera.picture.copyOfRange(c.chunkIndex * 4096, c.chunkIndex * 4096 + c.data.size))) wrong.add("chunk ${c.chunkIndex} holds other bytes") }
            "count" -> for ((kind, n) in v as Map<*, *>) { val got = sink.packets.count { name(it) == kind }.toDouble()
                val (low, high) = if (n is List<*>) n[0] as Double to n[1] as Double else n as Double to n
                if (got !in low..high) wrong.add("$got $kind packets, expected $n") }
            "playbackFirst" -> { val all = sink.packets.filterIsInstance<Packet.Housekeeping>(); val played = all.takeWhile { it.playback }
                if (played.isEmpty() || all.drop(played.size).any { it.playback } || played.zipWithNext().any { (a, b) -> a.utcMs >= b.utcMs }) wrong.add("playback is not first and oldest first") }
            "housekeeping", "gps", "craftStatus" -> same(key, v, sink.packets.lastOrNull { name(it) == key }?.let(::fields))
            else -> error("unknown expectation \"$key\"")
        }
    }

    private fun name(p: Packet) = when (p) {
        is Packet.Housekeeping -> if (p.playback) "housekeepingPlayback" else "housekeeping"
        is Packet.Attitude -> "attitude"; is Packet.Gps -> "gps"; is Packet.CraftStatus -> "craftStatus"; else -> null
    }

    /** Fields under the names of `protocol/fixtures.json`, and channels by ID. */
    private fun fields(p: Packet): Map<String, Any?> = when (p) {
        is Packet.Housekeeping -> mapOf("mode" to p.mode, "missionElapsedS" to p.missionElapsedS, "contact" to p.contact, "sun" to p.sun, "linkMode" to p.linkMode,
            "imageCount" to p.imageCount, "lastImageId" to p.lastImageId, "captureState" to p.captureState, "recorderDepth" to p.recorderDepth, "bootCount" to p.bootCount,
            "channels" to listOf("BATT_SOC", "BATT_V", "BATT_I", "BATT_T", "EPS_GEN", "EPS_LOAD", "SUN_ILLUM").zip(p.channels.map {
                mapOf("physical" to it.physical, "simulated" to it.simulated, "effective" to it.effective, "source" to it.source, "policy" to it.policy, "quality" to it.quality, "sampleAgeMs" to it.sampleAgeMs) }).toMap())
        is Packet.Gps -> mapOf("simLatDeg" to p.simLatDeg, "simLonDeg" to p.simLonDeg, "simAltKm" to p.simAltKm, "simSpeedKmS" to p.simSpeedKmS,
            "receiverState" to p.receiverState, "realSent" to p.realSent, "receiverEnabled" to p.receiverEnabled)
        is Packet.CraftStatus -> mapOf("source" to p.source, "equipment" to p.equipment, "pointing" to p.pointing?.let { mapOf("target" to it.target, "nadirAngleDeg" to it.nadirAngleDeg) },
            "control" to p.control?.let { mapOf("mode" to it.mode, "modeReason" to it.modeReason, "sunAngleDeg" to it.sunAngleDeg) })
        else -> error("no fields for $p")
    }

    /** Every expected entry has to be there and equal; objects may hold more. JSON null stands for NaN. */
    private fun same(what: String, want: Any?, got: Any?) {
        when (want) {
            is Map<*, *> -> if (got !is Map<*, *>) wrong.add("$what: expected $want, got $got")
                else for ((k, w) in want) if (k in got) same("$what.$k", w, got[k]) else wrong.add("$what has no $k")
            is List<*> -> if (got !is List<*> || got.size != want.size) wrong.add("$what: expected $want, got $got")
                else want.forEachIndexed { i, w -> same("$what[$i]", w, got[i]) }
            // Only measurements have a tolerance. Counts, codes, IDs and checksums are whole numbers and must be equal.
            is Double -> if (got !is Number || !(abs(want - got.toDouble()) <= if (got is Float || got is Double) maxOf(tolerance, 1e-7 * abs(want)) else 0.0)) wrong.add("$what: expected $want, got $got")
            null -> if (got != null && !(got is Float && got.isNaN())) wrong.add("$what: expected no value, got $got")
            else -> if (want != got) wrong.add("$what: expected $want, got $got")
        }
    }
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    private fun unhex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}
