package space.klsat.core

/** Time source. Both values are read by the core; tests supply a fake. */
interface FlightClock {
    /** Monotonic milliseconds (never jumps with wall-clock changes). */
    fun monoMs(): Long
    /** UTC Unix epoch milliseconds. */
    fun utcMs(): Long
}

/** Real clock for JVM and Android (System.nanoTime based). */
class SystemFlightClock : FlightClock {
    override fun monoMs(): Long = System.nanoTime() / 1_000_000L
    override fun utcMs(): Long = System.currentTimeMillis()
}

/**
 * One reading of the phone battery. Any field may be null when the sensor is missing.
 * [sampleMonoMs] is the [FlightClock.monoMs] time the values were measured (not the time of polling),
 * so the core can compute age. The core keeps the last non-null value per field.
 */
data class BatterySample(
    val levelPct: Float?, val volts: Float?, val amps: Float?, val tempC: Float?, val sampleMonoMs: Long,
)

/** Physical battery. The simulator passes null for the provider. Amps: positive = charging. */
interface BatteryProvider {
    /** Latest sample, or null if none yet. Called every tick; must not block. May repeat an old sample. */
    fun sample(): BatterySample?
}

/** Body-to-bench quaternion (unit), measured at [sampleMonoMs]. */
data class AttitudeSample(val qx: Float, val qy: Float, val qz: Float, val qw: Float, val sampleMonoMs: Long)

interface AttitudeProvider {
    /** Latest attitude, or null if no sensor. Must not block. */
    fun sample(): AttitudeSample?
}

/**
 * One reading of the phone's environment sensors. Any field may be null when that sensor is absent or has not reported.
 * Vectors are phone-frame x, y, z: accel m/s^2, gyro rad/s, mag microtesla. [oldestMonoMs] is the
 * [FlightClock.monoMs] time of the oldest field that has a value (null when no field has one).
 */
data class SensorsSample(
    val lightLux: Float?, val pressureHpa: Float?, val proximityCm: Float?,
    val accel: FloatArray?, val gyro: FloatArray?, val mag: FloatArray?,
    val oldestMonoMs: Long?,
)

interface SensorsProvider {
    /** Latest values, or null if no sensor. Must not block. */
    fun sample(): SensorsSample?
}

/** Receiver state in the GPS packet: 0 off, 1 permission denied, 2 no fix, 3 2D fix, 4 3D fix. */
object GpsState { const val OFF = 0; const val PERMISSION_DENIED = 1; const val NO_FIX = 2; const val FIX_2D = 3; const val FIX_3D = 4 }

/**
 * One reading of a GNSS receiver. Fields are null when the receiver has nothing to report (no fix yet, no satellites tracked).
 * [fixAgeMs] is the age of the last fix at the time of the call, null if there never was one. The coordinates are those
 * of the last fix and are kept after the fix is lost; [state] says whether it is current.
 */
data class GpsSample(
    val state: Int, val satsInView: Int, val satsUsed: Int,
    val meanCn0DbHz: Float?, val hAccM: Float?, val fixAgeMs: Long?,
    val latDeg: Double?, val lonDeg: Double?, val altM: Double?,
)

interface GpsProvider {
    /** Latest reading, or null if the receiver is absent. Must not block. */
    fun sample(): GpsSample?
    /** Switch the receiver on or off. Must not block, may be called often with the same value, and must never throw. */
    fun setActive(active: Boolean)
}

/** Network (Wi-Fi) position state in the GPS packet: 0 off, 1 no position, 2 position, 3 permission denied, 4 unavailable. */
object NetPosState { const val OFF = 0; const val NO_POSITION = 1; const val POSITION = 2; const val PERMISSION_DENIED = 3; const val UNAVAILABLE = 4 }

/**
 * One reading of the phone network position (Wi-Fi positioning, not the GPS receiver). [ageMs] is the age of the position at
 * the time of the call. The coordinates are real; the core publishes them only while the real-coordinates switch is on and
 * [state] is POSITION.
 */
data class NetPosSample(
    val state: Int, val accM: Float?, val ageMs: Long?,
    val latDeg: Double?, val lonDeg: Double?, val altM: Double?,
)

interface NetPosProvider {
    /** Latest reading, or null if the provider is absent. Must not block. */
    fun sample(): NetPosSample?
    /** Switch the provider on or off. Must not block, may be called often with the same value, and must never throw. */
    fun setActive(active: Boolean)
}

/**
 * The craft's own surroundings, for a simulated spacecraft that owns its orbit. With one, the core takes position and
 * sunlight from here; the ground track and the eclipse events of the schedule, which are the ground's prediction, are ignored.
 * Times are mission time, UTC milliseconds. Must not block or throw for any time a schedule can reach.
 */
interface EnvironmentProvider {
    fun position(utcMs: Long): OrbitPosition
    /** 0 umbra, 1 penumbra, 2 sunlit. */
    fun sun(utcMs: Long): Int
    /** True state for the ground's radio model (`sim_state`), or null when there is none. */
    fun simState(utcMs: Long): SimState? = null
}

/** Inertial position (km), velocity (km/s) and the body-to-inertial quaternion x, y, z, w. */
data class SimState(val rKm: List<Double>, val vKmS: List<Double>, val q: List<Double>)

/** One antenna of the simulated radio: [boresight] in body axes, peak gain, full half-power beamwidth, and the gain far off the beam. */
data class AntennaSpec(val boresight: List<Double>, val peakGainDbi: Double, val beamwidthDeg: Double, val floorGainDbi: Double)

/**
 * The radio of a simulated spacecraft as the ground's link model needs it. Power is at the transmitter output, noise
 * temperature at the receiver input; [lineLossDb] lies between either one and the antennas. Eb/N0 values are what the
 * decoder needs, losses of the real receiver included.
 */
data class RadioSpec(
    val downlinkHz: Double, val transmitW: Double, val downlinkBps: Double, val downlinkRequiredEbN0Db: Double,
    val uplinkHz: Double, val receiveNoiseK: Double, val uplinkBps: Double, val uplinkRequiredEbN0Db: Double,
    val lineLossDb: Double, val antennas: List<AntennaSpec>,
    /** The slower downlink rate that [Equipment.DOWNLINK_RATE] can choose; null for a radio with one rate. */
    val downlinkLowBps: Double? = null,
    /** A still slower rate for the way over a relay satellite, for a radio that also has [downlinkLowBps]. */
    val downlinkRelayBps: Double? = null,
) {
    fun json(): Map<String, Any?> = linkedMapOf(
        "downlink" to linkedMapOf("frequencyHz" to downlinkHz, "powerW" to transmitW, "bitRateBps" to downlinkBps, "requiredEbN0Db" to downlinkRequiredEbN0Db) + (downlinkLowBps?.let { mapOf("lowBitRateBps" to it) } ?: emptyMap()) +
            (downlinkRelayBps?.let { mapOf("relayBitRateBps" to it) } ?: emptyMap()),
        "uplink" to linkedMapOf("frequencyHz" to uplinkHz, "systemTemperatureK" to receiveNoiseK, "bitRateBps" to uplinkBps, "requiredEbN0Db" to uplinkRequiredEbN0Db),
        "lineLossDb" to lineLossDb,
        "antennas" to antennas.map { linkedMapOf("boresight" to it.boresight, "peakGainDbi" to it.peakGainDbi, "beamwidthDeg" to it.beamwidthDeg, "floorGainDbi" to it.floorGainDbi) },
    )
}

sealed class CaptureResult {
    class Success(val jpeg: ByteArray) : CaptureResult()
    class Failure(val message: String) : CaptureResult()
}

interface CameraProvider {
    /**
     * Start one picture and return at once; never block the caller. When finished, call [callback] exactly once
     * with the JPEG bytes or a Failure, from any thread. Never throws. If the callback never comes the core times out.
     */
    fun capture(callback: (CaptureResult) -> Unit)
}

data class ImageInfo(val id: Int, val length: Long, val crc32: Long, val capturedUtcMs: Long)

interface ImageStore {
    /** Store [jpeg] and return its new image id (1..65535, never reused, 0 is reserved). */
    fun save(jpeg: ByteArray, capturedUtcMs: Long): Int
    /** All stored images, ascending id. */
    fun list(): List<ImageInfo>
    /** Image bytes, or null if unknown. */
    fun load(id: Int): ByteArray?
}

/** Small persistent string store (recent command ids and boot count live here). Writes must be durable on return. */
interface KeyValueStore {
    fun getString(key: String): String?
    /** Throws when the value is not stored for good; link security sends no frame whose number is not covered. */
    fun putString(key: String, value: String)
}

/** Where the core sends output. Implementations drop silently when the link is down. */
interface FlightSink {
    /** Bytes queued for the ground and not yet written out. */
    fun backlog(): Long = 0
    fun sendText(json: String)
    fun sendBinary(packet: ByteArray)
}

/** In-memory implementations, used by tests and the simulator. */
class MemoryKeyValueStore : KeyValueStore {
    private val m = HashMap<String, String>()
    @Synchronized override fun getString(key: String) = m[key]
    @Synchronized override fun putString(key: String, value: String) { m[key] = value }
}

class MemoryImageStore : ImageStore {
    private val images = java.util.TreeMap<Int, Pair<ByteArray, Long>>()
    private var nextId = 1
    @Synchronized override fun save(jpeg: ByteArray, capturedUtcMs: Long): Int {
        val id = nextId++; images[id] = jpeg to capturedUtcMs; return id
    }
    @Synchronized override fun list() = images.map { (id, v) -> ImageInfo(id, v.first.size.toLong(), Crc.crc32(v.first), v.second) }
    @Synchronized override fun load(id: Int) = images[id]?.first
}

/** Readings of the simulated actuators and panels for APID 11. Vectors are body x, y, z; panels are +X, -X, +Y, -Y, +Z, -Z. */
class VehicleStatus(
    val wheelRpm: List<Float>, val dipoleAm2: List<Float>, val panelW: List<Float>,
    /** Onboard attitude control: 0 off, 1 detumbling, 2 pointing at the Sun, 3 waiting for sunlight, 4 pointing at the Earth, 5 drifting by command. */
    val controlMode: Int = 0,
    /** Angle between the pointing axis and the Sun as the craft knows it; NaN when it does not. */
    val sunAngleDeg: Float = Float.NaN,
    /** Faces +X, -X, +Y, -Y, +Z, -Z and the inside, degC; null for a craft without a thermal model. */
    val tempC: List<Float>? = null, val heaterOn: Boolean = false,
    /** What the craft was told to point at, one of [Pointing]. */
    val pointing: Int = Pointing.OFF,
    /** Angle between the Earth-facing side and the center of the Earth as the craft knows it; NaN when it does not. */
    val nadirAngleDeg: Float = Float.NaN,
)

/** Attitude dynamics and power of a simulated spacecraft. It replaces the flight core's simple power model and needs an [EnvironmentProvider]. */
interface VehicleModel {
    /** Start again from the initial state at this mission time. */
    fun reset(utcMs: Long)
    /** Go on at another time with the state the craft has now. */
    fun moveTo(utcMs: Long) = reset(utcMs)
    /** Move on to this mission time in the given operating mode. */
    fun advanceTo(utcMs: Long, mode: Int)
    val socPct: Double
    val volts: Double
    /** Positive while charging. */
    val amps: Double
    val generationW: Double
    val loadW: Double
    val sunSensorLux: Double
    val batteryC: Double get() = 25.0
    /** Switch a simulated failure on or off; false for an id this craft does not know. */
    fun setFault(id: Int, active: Boolean): Boolean = false
    /** Whether this craft can turn itself. */
    val canPoint: Boolean get() = false
    /** Choose what to point at, one of [Pointing]; false for a target this craft cannot hold. */
    fun setPointing(target: Int): Boolean = false
    /** Setting per item of [Equipment], [Equipment.NOT_FITTED] for what is missing; null for a craft without commanded equipment. */
    val equipment: List<Int>? get() = null
    /** Set one item of [Equipment]; false for an item this craft does not have or a setting it does not know. */
    fun setEquipment(item: Int, setting: Int): Boolean = false
    fun status(): VehicleStatus
}
