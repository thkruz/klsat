package space.klsat.core

enum class LinkMode(val code: Int) { ENGINEERING(0), MISSION(1) }

data class ScheduleEvent(val tS: Double, val kind: String)

data class PowerSpec(
    val capacityWh: Double = 8.7, val loadSafeW: Double = 0.8, val loadNominalW: Double = 1.6,
    val generationSunlitW: Double = 2.4, val initialSocPct: Double = 80.0,
)

/** The craft's simulated orbit position: geodetic latitude and longitude in degrees, altitude in km, speed in km/s. */
data class OrbitPosition(val latDeg: Double, val lonDeg: Double, val altKm: Double, val speedKmS: Double)

/**
 * Ground track uploaded with the schedule, computed on the ground from the same TLE and clock that produce the pass
 * and eclipse events. Sample i is the position at mission time i * [stepS]. The flight side only interpolates:
 * latitude, altitude and speed linearly, longitude linearly along the shorter way round, so the antimeridian is safe.
 */
class GroundTrack(val stepS: Double, private val samples: List<DoubleArray>) {
    init { require(stepS > 0 && samples.isNotEmpty() && samples.all { it.size == 4 }) { "bad track" } }
    val size get() = samples.size

    /** Position at mission time [tS]; null outside the sampled span. */
    fun at(tS: Double): OrbitPosition? {
        if (tS < 0 || tS > (samples.size - 1) * stepS) return null
        val f = tS / stepS
        val i = minOf(f.toInt(), samples.size - 2).coerceAtLeast(0)
        val a = samples[i]; val b = samples[minOf(i + 1, samples.size - 1)]
        val w = if (samples.size == 1) 0.0 else f - i
        var dLon = b[1] - a[1]
        while (dLon > 180) dLon -= 360
        while (dLon < -180) dLon += 360
        var lon = a[1] + dLon * w
        while (lon >= 180) lon -= 360
        while (lon < -180) lon += 360
        return OrbitPosition(a[0] + (b[0] - a[0]) * w, lon, a[2] + (b[2] - a[2]) * w, a[3] + (b[3] - a[3]) * w)
    }

    companion object {
        /** Parses {"stepS":10,"samples":[[latDeg,lonDeg,altKm,speedKmS],...]}; throws IllegalArgumentException if invalid. */
        fun fromJson(o: Map<*, *>): GroundTrack {
            val step = o["stepS"] as? Double ?: throw IllegalArgumentException("track stepS missing")
            val list = (o["samples"] as? List<*>)?.map { row ->
                val r = row as? List<*> ?: throw IllegalArgumentException("bad track sample")
                require(r.size == 4 && r.all { it is Double && it.isFinite() }) { "bad track sample" }
                DoubleArray(4) { r[it] as Double }
            } ?: throw IllegalArgumentException("track samples missing")
            return GroundTrack(step, list)
        }
    }
}

data class Schedule(
    val missionId: String, val linkMode: LinkMode, val startUtcMs: Long, val rate: Double, val validForS: Double,
    val initialContact: Boolean, val initialSun: Int, val events: List<ScheduleEvent>, val power: PowerSpec,
    val track: GroundTrack? = null,
    /** Only the time changes: a craft with its own hardware goes on with the battery, heat and pointing it has. */
    val keepState: Boolean = false,
) {
    companion object {
        val EVENT_KINDS = setOf("AOS", "LOS", "ECLIPSE_ENTER", "ECLIPSE_EXIT", "PENUMBRA_ENTER", "PENUMBRA_EXIT", "CAPTURE")

        /** Parses a decoded "schedule" control object; throws IllegalArgumentException if invalid. */
        fun fromJson(o: Map<String, Any?>): Schedule {
            fun num(v: Any?, name: String): Double = (v as? Double) ?: throw IllegalArgumentException("$name missing")
            val mode = when (o["linkMode"]) {
                "MISSION" -> LinkMode.MISSION; "ENGINEERING", null -> LinkMode.ENGINEERING
                else -> throw IllegalArgumentException("bad linkMode")
            }
            val rate = num(o["rate"], "rate")
            require(rate > 0) { "rate must be positive" }
            val initial = o["initial"] as? Map<*, *>
            val contact = initial?.get("contact") as? Boolean ?: true
            val sun = ((initial?.get("sun") as? Double) ?: 2.0).toInt()
            require(sun in 0..3) { "bad sun" }
            val events = (o["events"] as? List<*> ?: emptyList<Any?>()).map {
                val e = it as? Map<*, *> ?: throw IllegalArgumentException("bad event")
                val kind = e["kind"] as? String ?: throw IllegalArgumentException("bad event kind")
                require(kind in EVENT_KINDS) { "unknown event $kind" }
                ScheduleEvent(num(e["tS"], "tS"), kind)
            }.sortedBy { it.tS }
            val p = o["power"] as? Map<*, *>
            val d = PowerSpec()
            val load = p?.get("loadW") as? Map<*, *>
            val power = PowerSpec(
                capacityWh = p?.get("capacityWh") as? Double ?: d.capacityWh,
                loadSafeW = load?.get("SAFE") as? Double ?: d.loadSafeW,
                loadNominalW = load?.get("NOMINAL") as? Double ?: d.loadNominalW,
                generationSunlitW = p?.get("generationSunlitW") as? Double ?: d.generationSunlitW,
                initialSocPct = p?.get("initialSocPct") as? Double ?: d.initialSocPct,
            )
            require(power.capacityWh > 0) { "capacity must be positive" }
            return Schedule(
                o["missionId"] as? String ?: throw IllegalArgumentException("missionId missing"),
                mode, num(o["startUtcMs"], "startUtcMs").toLong(), rate, num(o["validForS"], "validForS"),
                contact, sun, events, power,
                (o["track"] as? Map<*, *>)?.let { GroundTrack.fromJson(it) },
                o["keepState"] as? Boolean ?: false,
            )
        }
    }
}

/**
 * The one place that decides what sunlight the craft sees. The power model (generation) and the sun sensor
 * channel both read it, so they cannot disagree. Penumbra counts as sunlit, as it does for generation.
 * Unknown sun (schedule expired) counts as dark, as generation does.
 */
object SunModel {
    /**
     * Direct solar illuminance above the atmosphere, lux. The CIE luminous solar constant is about 1.28e5 lx
     * (Darula, Kittler and Gueymard, Solar Energy 79, 2005). A real sun sensor reads a fraction of this that
     * depends on its angle to the Sun; the simulation uses the face-on value.
     */
    const val SUNLIT_LX = 128_000f
    /** Illuminance in Earth's shadow. A sun sensor sees no direct sunlight there. */
    const val ECLIPSE_LX = 0f

    /** True for sunlit (2) and penumbra (1); false for umbra (0) and unknown (3). */
    fun lit(sun: Int) = sun == 1 || sun == 2
    fun illuminanceLx(sun: Int): Float = if (lit(sun)) SUNLIT_LX else ECLIPSE_LX
}
