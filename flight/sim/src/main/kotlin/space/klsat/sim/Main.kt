package space.klsat.sim

import space.klsat.core.*
import space.klsat.craft.CameraView
import space.klsat.craft.Craft
import space.klsat.craft.CraftProfile
import space.klsat.craft.PictureSource
import java.io.File
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.Properties
import kotlin.math.cos
import kotlin.math.sin

/** Slowly rotating attitude about a tilted axis, a pure function of elapsed monotonic time. */
class SimAttitude(private val clock: FlightClock) : AttitudeProvider {
    private val start = clock.monoMs()
    companion object {
        const val RATE = 0.1                            // rad/s
        const val AY = 0.6; const val AZ = 0.8          // unit axis (0, 0.6, 0.8)
        fun at(elapsedS: Double, now: Long = 0): AttitudeSample {
            val s = sin(elapsedS * RATE / 2)
            return AttitudeSample(0f, (AY * s).toFloat(), (AZ * s).toFloat(), cos(elapsedS * RATE / 2).toFloat(), now)
        }
    }
    override fun sample(): AttitudeSample {
        val now = clock.monoMs()
        return at((now - start) / 1000.0, now)
    }
}

/**
 * Simulated environment sensors, a pure function of elapsed monotonic time and the sun state of the schedule.
 * Light follows the sun (sunlit high, penumbra low, umbra near zero, unknown no sample); pressure is a steady
 * sea-level bench value; the gyro and magnetometer are consistent with [SimAttitude]'s rotation (0.1 rad/s about a
 * fixed axis): gyro is that rate in the body frame, mag and accel are fixed bench-frame vectors rotated into the body frame.
 */
class SimSensors(private val clock: FlightClock, private val sunState: () -> Int) : SensorsProvider {
    private val start = clock.monoMs()
    private fun noise(sec: Long, k: Int): Float {
        val x = sin(sec * 12.9898 + k * 78.233) * 43758.5453
        return ((x - Math.floor(x)) * 2 - 1).toFloat()
    }
    /** Rotate bench vector v into the body frame (inverse of the unit quaternion q). */
    private fun toBody(q: AttitudeSample, v: DoubleArray): FloatArray {
        val x = -q.qx.toDouble(); val y = -q.qy.toDouble(); val z = -q.qz.toDouble(); val w = q.qw.toDouble()
        // v' = v + 2w(u x v) + 2 u x (u x v) with u = conjugate vector part
        val cx = y * v[2] - z * v[1]; val cy = z * v[0] - x * v[2]; val cz = x * v[1] - y * v[0]
        val dx = y * cz - z * cy; val dy = z * cx - x * cz; val dz = x * cy - y * cx
        return floatArrayOf((v[0] + 2 * w * cx + 2 * dx).toFloat(), (v[1] + 2 * w * cy + 2 * dy).toFloat(), (v[2] + 2 * w * cz + 2 * dz).toFloat())
    }
    override fun sample(): SensorsSample {
        val now = clock.monoMs()
        val sec = (now - start) / 1000
        val q = SimAttitude.at((now - start) / 1000.0)
        val lux = when (sunState()) { 2 -> 12000f + 400f * noise(sec, 1); 1 -> 1500f + 100f * noise(sec, 1); 0 -> 0.4f + 0.1f * noise(sec, 1); else -> null }
        val acc = toBody(q, doubleArrayOf(0.0, 0.0, 9.81)).also { for (i in 0..2) it[i] += 0.02f * noise(sec, 2 + i) }
        val mag = toBody(q, doubleArrayOf(22.0, 4.0, -42.0)).also { for (i in 0..2) it[i] += 0.3f * noise(sec, 5 + i) }
        val gyro = floatArrayOf(0f, (SimAttitude.RATE * SimAttitude.AY).toFloat(), (SimAttitude.RATE * SimAttitude.AZ).toFloat())
            .also { for (i in 0..2) it[i] += 0.002f * noise(sec, 8 + i) }
        return SensorsSample(lux, 1013.25f + 0.15f * noise(sec, 11), 5.0f, acc, gyro, mag, now)
    }
}

/**
 * Fake phone receiver for the desktop simulator: a 3D fix with plausible satellite counts at fixed coordinates
 * (0 N, 0 E, 10 m: the Gulf of Guinea, obviously not a real home). It reports off while the core has it switched off.
 */
class SimGps(private val clock: FlightClock) : GpsProvider {
    companion object { const val LAT = 0.0; const val LON = 0.0; const val ALT_M = 10.0 }
    @Volatile private var active = false
    private val start = clock.monoMs()
    override fun setActive(active: Boolean) { this.active = active }
    override fun sample(): GpsSample {
        if (!active) return GpsSample(GpsState.OFF, 0, 0, null, null, null, null, null, null)
        // Test hook: while the file .klsat-sim/gps-no-fix exists the fake receiver reports NO_FIX (as indoors), so the
        // console's Wi-Fi position fallback can be tested while the fake network position stays available.
        if (File(".klsat-sim/gps-no-fix").exists()) return GpsSample(GpsState.NO_FIX, 5, 0, null, null, null, null, null, null)
        val sec = (clock.monoMs() - start) / 1000
        // Slow, bounded wiggle so the values visibly change on a plot; the coordinates stay fixed.
        val inView = 14 + (sec / 7 % 3).toInt()
        return GpsSample(GpsState.FIX_3D, inView, 9 + (sec / 11 % 2).toInt(), 36f + (sec % 5).toFloat() * 0.5f, 4.5f, 400L, LAT, LON, ALT_M)
    }
}

/**
 * Fake network (Wi-Fi) position for the desktop simulator: 0.01 N, 0.01 E, accuracy 25 m. Differs from the fake GPS (0, 0)
 * so a test can tell which sensor a coordinate came from. Obviously not a real place.
 */
class SimNetPos(private val clock: FlightClock) : NetPosProvider {
    companion object { const val LAT = 0.01; const val LON = 0.01; const val ALT_M = 12.0; const val ACC_M = 25f }
    @Volatile private var active = false
    private val start = clock.monoMs()
    override fun setActive(active: Boolean) { this.active = active }
    override fun sample(): NetPosSample {
        if (!active) return NetPosSample(NetPosState.OFF, null, null, null, null, null)
        return NetPosSample(NetPosState.POSITION, ACC_M, (clock.monoMs() - start) % 30_000L, LAT, LON, ALT_M)
    }
}

/** Always returns the bundled 1280x720 test pattern, after [delayMs] on its own thread (like a slow real camera). */
class ResourceCamera(private val delayMs: Long = 0) : CameraProvider {
    private val jpeg: ByteArray = ResourceCamera::class.java.getResourceAsStream("/test-pattern.jpg")!!.use { it.readBytes() }
    override fun capture(callback: (CaptureResult) -> Unit) {
        Thread({
            if (delayMs > 0) try { Thread.sleep(delayMs) } catch (_: InterruptedException) {}
            callback(CaptureResult.Success(jpeg.copyOf()))
        }, "klsat-sim-camera").also { it.isDaemon = true }.start()
    }
}

/**
 * Pictures from a renderer: a program that draws the Earth. The camera's view goes to [url] as a JSON POST (README, "Pictures
 * of the Earth"); the answer is the JPEG. A renderer that is missing, slow or wrong is a failed capture, never a stand-in.
 */
class RenderedPictures(url: String) : PictureSource {
    private val uri = URI(url)
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()
    companion object {
        /** Under the core's own limit, so that the log names the renderer. */
        val TIMEOUT: Duration = Duration.ofMillis(FlightCore.CAPTURE_TIMEOUT_MS - 1000)
        const val MAX_BYTES = 4_000_000
        fun body(v: CameraView): String {
            fun list(p: space.klsat.craft.Vec3) = listOf(p.x, p.y, p.z)
            return Json.write(linkedMapOf("utcMs" to v.utcMs, "positionKm" to list(v.positionKm), "look" to list(v.look), "up" to list(v.up),
                "fovDeg" to v.fovDeg, "width" to v.widthPx, "height" to v.heightPx))
        }
        fun result(status: Int, body: ByteArray): CaptureResult = when {
            status != 200 -> CaptureResult.Failure("renderer answered $status: ${String(body.copyOf(minOf(body.size, 200)))}")
            body.size > MAX_BYTES -> CaptureResult.Failure("picture of ${body.size} bytes is too large")
            body.size < 4 || body[0] != 0xFF.toByte() || body[1] != 0xD8.toByte() -> CaptureResult.Failure("renderer did not send a JPEG")
            else -> CaptureResult.Success(body)
        }
    }
    override fun take(view: CameraView?, callback: (CaptureResult) -> Unit) {
        if (view == null) return callback(CaptureResult.Failure("the craft profile has no camera block"))
        val request = HttpRequest.newBuilder(uri).timeout(TIMEOUT).header("content-type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body(view))).build()
        http.sendAsync(request, HttpResponse.BodyHandlers.ofByteArray()).whenComplete { r, e ->
            callback(if (e != null) CaptureResult.Failure("renderer: ${e.cause ?: e}") else result(r.statusCode(), r.body()))
        }
    }
}

/** Properties-file backed store; every put is written through. */
class FileKeyValueStore(private val file: File) : KeyValueStore {
    private val props = Properties()
    init { if (file.exists()) file.inputStream().use { props.load(it) } else file.parentFile?.mkdirs() }
    @Synchronized override fun getString(key: String): String? = props.getProperty(key)
    @Synchronized override fun putString(key: String, value: String) {
        props.setProperty(key, value)
        val tmp = File(file.path + ".tmp")
        tmp.outputStream().use { props.store(it, null) }
        if (!tmp.renameTo(file)) { file.delete(); tmp.renameTo(file) }
    }
}

/**
 * Desktop power save: sleeping closes the link, stops the tick thread and switches the simulated radio off; an alarm
 * thread wakes the craft. While the radio is off no link can be opened. Events go to [csv] in the same form as on the
 * phone (utcIso,event,levelPct,volts; the battery columns stay empty).
 */
class SimPowerPlatform(
    private val core: FlightCore, private val sink: SocketSink, private val url: String,
    private val clock: FlightClock, private val log: (String) -> Unit, private val csv: File,
) : PowerPlatform {
    lateinit var controller: PowerSaveController
    @Volatile var link: FlightLink? = null
    @Volatile private var radioIsOn = true
    private var generation = 0
    private val timer = java.util.Timer("klsat-sim-alarm", false)
    private var task: java.util.TimerTask? = null
    private val radio = RadioSwitch(true, { on -> radioIsOn = on; true }, ::record)
    override val radioControllable: Boolean get() = radio.controllable

    @Synchronized fun startLink() {
        radio.on()
        check(radioIsOn) { "radio is off" }
        if (link == null) link = FlightLink(core, sink, url, clock, log, onTick = { controller.onTick(it) }).also { it.start() }
    }
    @Synchronized override fun enterSleep() {
        val l = link; link = null
        val mine = ++generation
        // FlightLink.stop joins the tick thread, which is the caller here: stop from another thread.
        Thread({
            try { l?.stop() } catch (_: Exception) {}
            synchronized(this) { if (mine == generation) { sink.socket?.cancel(); sink.socket = null; radio.off() } }
        }, "klsat-sim-sleep").start()
    }
    @Synchronized override fun armWake(delayMs: Long) {
        task?.cancel()
        task = object : java.util.TimerTask() { override fun run() { try { controller.onAlarm() } catch (e: Exception) { log("alarm error: $e") } } }
        timer.schedule(task, delayMs)
    }
    @Synchronized override fun resume() { generation++; startLink() }
    @Synchronized override fun record(event: String) {
        log("power $event")
        try {
            if (!csv.exists()) { csv.absoluteFile.parentFile?.mkdirs(); csv.writeText("utcIso,event,levelPct,volts\n") }
            csv.appendText("${java.time.Instant.ofEpochMilli(clock.utcMs())},$event,,\n")
        } catch (e: Exception) { log("power-save csv: $e") }
    }
    @Synchronized fun stopAll() { task?.cancel(); timer.cancel(); link?.stop() }
}

fun main(args: Array<String>) {
    var host = "localhost"; var port = 8787; var token = System.getenv("KLSAT_DEV_TOKEN") ?: ""
    var captureDelayMs = 0L
    var cameraUrl: String? = null
    var profile: CraftProfile? = null
    var ps = PowerSaveConfig()
    var i = 0
    while (i < args.size) {
        when (args[i]) {
            // A bundled profile name, or the path of a profile file. Without it the simulator is KLSAT-1 on its bench.
            "--craft" -> {
                val name = args[++i]
                profile = try { CraftProfile.bundled(name) ?: CraftProfile.parse(File(name).readText()) }
                catch (e: Exception) { System.err.println("bad craft $name: ${e.message}"); System.exit(2); null }
            }
            "--host" -> host = args[++i]
            "--port" -> port = args[++i].toInt()
            "--token" -> token = args[++i]
            "--camera-url" -> cameraUrl = args[++i]
            "--capture-delay-ms" -> captureDelayMs = args[++i].toLong()
            "--power-lead-s" -> ps = ps.copy(leadS = args[++i].toLong())
            "--power-stay-awake-s" -> ps = ps.copy(stayAwakeS = args[++i].toLong())
            "--power-min-sleep-s" -> ps = ps.copy(minSleepS = args[++i].toLong())
            "--power-reply-timeout-s" -> ps = ps.copy(replyTimeoutS = args[++i].toLong())
            "--power-command-grace-s" -> ps = ps.copy(commandGraceS = args[++i].toLong())
            else -> { System.err.println("unknown argument ${args[i]}"); System.exit(2) }
        }
        i++
    }
    if (token.isEmpty()) { System.err.println("need --token or KLSAT_DEV_TOKEN"); System.exit(2) }
    if (cameraUrl != null && profile == null) { System.err.println("--camera-url needs --craft"); System.exit(2) }
    val log = { m: String -> println("[sim] $m") }
    val clock = SystemFlightClock()
    val sink = SocketSink()
    var coreRef: FlightCore? = null
    val bench = FlightConfig(target = "sim", hasBattery = false, hasBatteryCurrent = false, hasRotation = true, hasCamera = true,
        batteryDefaultPolicy = Policy.SIMULATED, attitudeSource = 2, sensorsSource = 2,
        hasLight = true, hasPressure = true, hasProximity = true, hasAccel = true, hasGyro = true, hasMag = true, hasGps = true,
        deviceManufacturer = "KLSAT", deviceModel = "Simulator", gpsSource = 2)
    val kv = FileKeyValueStore(File(".klsat-sim/kv.properties"))
    val camera = ResourceCamera(captureDelayMs)
    val craft = profile?.let { p -> Craft(p, clock, { coreRef?.missionUtcMs() ?: clock.utcMs() }, pictures = cameraUrl?.let { RenderedPictures(it) } ?: PictureSource { _, done -> camera.capture(done) }) }
    val core = if (craft != null) FlightCore(
        craft.config(bench), clock, sink, kv, MemoryImageStore(), craft.camera, craft.battery, craft.attitude, log,
        craft.sensors, craft.gps, craft.netPos, craft.environment, craft.vehicle,
    ) else FlightCore(
        bench, clock, sink, kv, MemoryImageStore(), camera, null, SimAttitude(clock), log,
        SimSensors(clock) { coreRef?.sun ?: 2 }, SimGps(clock), SimNetPos(clock),
    )
    coreRef = core
    val url = "ws://$host:$port/flight?token=" + URLEncoder.encode(token, "UTF-8")
    log("klsat sim, protocol v${Build.PROTOCOL_VERSION}, boot ${core.bootCount}, target $host:$port" + (craft?.let { ", craft ${it.profile.displayName}, sources ${it.inUse}" } ?: ""))
    val platform = SimPowerPlatform(core, sink, url, clock, log, File(".klsat-sim/power-save.csv"))
    platform.controller = PowerSaveController(core, clock, platform, ps)
    Runtime.getRuntime().addShutdownHook(Thread { platform.stopAll() })
    platform.startLink()
}
