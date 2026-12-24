package space.klsat.craft

import space.klsat.core.Json
import space.klsat.core.AntennaSpec
import space.klsat.core.LowBatteryRule
import space.klsat.core.RadioSpec

/** Where a component's readings come from. */
enum class Source {
    /** The physics model. */
    SIMULATED,
    /** The phone's hardware. When the phone lacks it the component reports nothing; it never falls back to the model. */
    PHONE,
    /** The phone when it has the hardware, otherwise the model. Decided once, when the craft starts. */
    AUTO,
    /** The craft does not carry this component. */
    NONE,
}

/** A component that both the model and a phone can supply. */
enum class Component(val key: String) {
    ATTITUDE("attitude"), GYRO("gyro"), ACCELEROMETER("accelerometer"), MAGNETOMETER("magnetometer"), SUN_SENSOR("sunSensor"),
    PRESSURE("pressure"), GPS("gps"), CAMERA("camera"), BATTERY("battery");

    companion object {
        val IN_SENSORS_PACKET = setOf(GYRO, ACCELEROMETER, MAGNETOMETER, SUN_SENSOR, PRESSURE)
    }
}

/** What makes one simulated spacecraft different from another. */
data class CraftProfile(
    val id: String, val displayName: String,
    val epochUtcMs: Long, val initial: OrbitState,
    val tumbleAxis: Vec3, val tumbleDegS: Double,
    val sources: Map<Component, Source>,
    val vehicle: VehicleSpec,
    /** Null leaves the craft without attitude control. */
    val control: ControlSpec? = null,
    /** Battery charge under which the craft drops from NOMINAL to SAFE by itself, and the charge it needs to accept NOMINAL; null has no such rule. */
    val lowBattery: LowBatteryRule? = null,
    /** Null lets every frame through, as over a cable. */
    val radio: RadioSpec? = null,
    /** Null leaves the simulated camera without a direction. */
    val camera: CameraSpec? = null,
    /** Extra hardware to command: [SPARE_GYRO], [CAMERA_COVER]. */
    val equipment: Set<String> = emptySet(),
) {
    /**
     * This craft with other sources: `camera=simulated,gyro=phone`, where `all` stands for every component the craft carries.
     * Later entries win. A component the profile leaves out (`none`) stays out unless it is named. Throws IllegalArgumentException.
     */
    fun withSources(list: String): CraftProfile {
        val out = sources.toMutableMap()
        for (entry in list.split(',').map { it.trim() }.filter { it.isNotEmpty() }) {
            val name = entry.substringBefore('=').trim(); val value = entry.substringAfter('=', "").trim()
            val source = Source.entries.find { it.name.lowercase() == value } ?: throw IllegalArgumentException("unknown source in \"$entry\"")
            if (name == "all") sources.filterValues { it != Source.NONE }.keys.forEach { out[it] = source }
            else out[Component.entries.find { it.key == name } ?: throw IllegalArgumentException("unknown component in \"$entry\"")] = source
        }
        return copy(sources = out)
    }

    companion object {
        const val SPARE_GYRO = "spareGyro"
        const val CAMERA_COVER = "cameraCover"

        /** A profile shipped with the program, or null. */
        fun bundled(id: String): CraftProfile? =
            if (!Regex("[a-z0-9-]+").matches(id)) null
            else CraftProfile::class.java.getResourceAsStream("profiles/$id.json")?.bufferedReader()?.use { parse(it.readText()) }

        /** Throws IllegalArgumentException when the profile is not valid. */
        fun parse(json: String): CraftProfile {
            fun obj(v: Any?, name: String) = v as? Map<*, *> ?: throw IllegalArgumentException("$name missing")
            fun num(v: Any?, name: String) = (v as? Double)?.takeIf { it.isFinite() } ?: throw IllegalArgumentException("$name missing")
            fun vec(v: Any?, name: String): Vec3 {
                val l = v as? List<*>
                require(l != null && l.size == 3) { "$name needs three numbers" }
                return Vec3(num(l[0], name), num(l[1], name), num(l[2], name))
            }
            fun positive(v: Any?, name: String) = num(v, name).also { require(it > 0) { "$name must be above zero" } }
            fun thermal(t: Map<*, *>): ThermalSpec {
                val area = obj(t["faceAreaM2"], "faceAreaM2"); val heat = obj(t["faceJPerK"], "faceJPerK"); val faces = listOf("+X", "-X", "+Y", "-Y", "+Z", "-Z")
                fun share(v: Any?, name: String) = positive(v, name).also { require(it <= 1) { "$name must be at most 1" } }
                val on = num(t["heaterOnC"], "heaterOnC"); val off = num(t["heaterOffC"], "heaterOffC"); require(on < off) { "heaterOnC must be under heaterOffC" }
                return ThermalSpec(
                    faces.map { positive(area[it], "faceAreaM2 $it") }, faces.map { positive(heat[it], "faceJPerK $it") },
                    positive(t["insideJPerK"], "insideJPerK"), positive(t["batteryJPerK"], "batteryJPerK"),
                    share(t["absorptivity"], "absorptivity"), share(t["emissivity"], "emissivity"),
                    positive(t["faceToInsideWPerK"], "faceToInsideWPerK"), positive(t["insideToBatteryWPerK"], "insideToBatteryWPerK"),
                    positive(t["heaterW"], "heaterW"), on, off, num(t["initialC"], "initialC").also { require(it > -273.15) { "initialC is below absolute zero" } },
                )
            }
            fun vehicle(o: Map<*, *>): VehicleSpec {
                val body = obj(o["body"], "body"); val wheels = obj(o["wheels"], "wheels"); val power = obj(o["power"], "power")
                val areas = obj(power["panelAreaM2"], "panelAreaM2")
                fun fraction(v: Any?, name: String) = positive(v, name).also { require(it <= 1) { "$name must be at most 1" } }
                fun notNegative(v: Any?, name: String) = num(v, name).also { require(it >= 0) { "$name must not be negative" } }
                val inertia = vec(body["inertiaKgM2"], "inertiaKgM2")
                require(inertia.x > 0 && inertia.y > 0 && inertia.z > 0 && inertia.x + inertia.y >= inertia.z &&
                    inertia.y + inertia.z >= inertia.x && inertia.z + inertia.x >= inertia.y) { "inertiaKgM2 is not a possible body" }
                return VehicleSpec(
                    inertia, vec(body["residualDipoleAm2"], "residualDipoleAm2"),
                    positive(wheels["inertiaKgM2"], "wheel inertiaKgM2"), positive(wheels["maxRpm"], "maxRpm"), positive(wheels["maxTorqueNm"], "maxTorqueNm"),
                    notNegative(obj(o["torquers"], "torquers")["maxDipoleAm2"], "maxDipoleAm2"),
                    listOf("+X", "-X", "+Y", "-Y", "+Z", "-Z").map { notNegative(areas[it], "panelAreaM2 $it") },
                    fraction(power["panelEfficiency"], "panelEfficiency"), positive(power["capacityWh"], "capacityWh"),
                    notNegative(power["initialSocPct"], "initialSocPct").also { require(it <= 100) { "initialSocPct must be at most 100" } },
                    fraction(power["chargeEfficiency"], "chargeEfficiency"),
                    notNegative(power["loadSafeW"], "loadSafeW"), notNegative(power["loadNominalW"], "loadNominalW"),
                    thermal(obj(o["thermal"], "thermal")),
                )
            }
            fun control(c: Map<*, *>): ControlSpec {
                val axis = vec(c["sunAxis"], "sunAxis"); require(axis.norm > 0) { "sunAxis is zero" }
                val above = positive(c["detumbleAboveDegS"], "detumbleAboveDegS"); val below = positive(c["pointBelowDegS"], "pointBelowDegS")
                val slew = positive(c["maxSlewDegS"], "maxSlewDegS")
                require(below < above && slew < above) { "pointBelowDegS and maxSlewDegS must be under detumbleAboveDegS" }
                return ControlSpec(axis.unit(), above, below, slew)
            }
            fun radio(r: Map<*, *>): RadioSpec {
                val down = obj(r["downlink"], "downlink"); val up = obj(r["uplink"], "uplink")
                val antennas = (r["antennas"] as? List<*>).orEmpty().map { a ->
                    val o = obj(a, "antenna"); val axis = vec(o["boresight"], "boresight"); require(axis.norm > 0) { "boresight is zero" }
                    val b = axis.unit(); val peak = num(o["peakGainDbi"], "peakGainDbi"); val floor = num(o["floorGainDbi"], "floorGainDbi")
                    require(floor < peak) { "floorGainDbi must be under peakGainDbi" }
                    AntennaSpec(listOf(b.x, b.y, b.z), peak, positive(o["beamwidthDeg"], "beamwidthDeg").also { require(it < 180) { "beamwidthDeg must be under 180" } }, floor)
                }
                require(antennas.isNotEmpty()) { "a radio needs an antenna" }
                return RadioSpec(
                    positive(down["frequencyHz"], "downlink frequencyHz"), positive(down["powerW"], "powerW"), positive(down["bitRateBps"], "downlink bitRateBps"), num(down["requiredEbN0Db"], "downlink requiredEbN0Db"),
                    positive(up["frequencyHz"], "uplink frequencyHz"), positive(up["systemTemperatureK"], "systemTemperatureK"), positive(up["bitRateBps"], "uplink bitRateBps"), num(up["requiredEbN0Db"], "uplink requiredEbN0Db"),
                    num(r["lineLossDb"], "lineLossDb").also { require(it >= 0) { "lineLossDb must not be negative" } }, antennas,
                    (down["lowBitRateBps"])?.let { v -> positive(v, "lowBitRateBps").also { require(it < positive(down["bitRateBps"], "bitRateBps")) { "lowBitRateBps must be under bitRateBps" } } },
                    (down["relayBitRateBps"])?.let { v ->
                        positive(v, "relayBitRateBps").also { require(down["lowBitRateBps"] != null && it < positive(down["lowBitRateBps"], "lowBitRateBps")) { "relayBitRateBps needs a lowBitRateBps above it" } }
                    },
                )
            }
            fun camera(c: Map<*, *>): CameraSpec {
                fun axis(name: String) = vec(c[name], "camera $name").also { require(it.norm > 0) { "camera $name is zero" } }.unit()
                fun pixels(name: String) = positive(c[name], name).also { require(it == Math.floor(it) && it in 16.0..4096.0) { "$name must be a whole number from 16 to 4096" } }.toInt()
                val look = axis("boresight"); val up = axis("up")
                require(Math.abs(look dot up) < 1e-6) { "camera up must be at a right angle to its boresight" }
                return CameraSpec(look, up, positive(c["fovDeg"], "fovDeg").also { require(it < 180) { "fovDeg must be under 180" } }, pixels("widthPx"), pixels("heightPx"))
            }
            fun lowBattery(c: Map<*, *>) = LowBatteryRule(num(c["safeBelowPct"], "safeBelowPct"), num(c["nominalFromPct"], "nominalFromPct"))
            val o = obj(Json.parse(json), "profile")
            require(o["schema"] == "klsat.craft/1") { "unknown profile schema ${o["schema"]}" }
            val orbit = obj(o["orbit"], "orbit"); val tumble = obj(o["tumble"], "tumble"); val given = obj(o["sources"], "sources")
            val unknown = given.keys - Component.entries.map { it.key }.toSet()
            require(unknown.isEmpty()) { "unknown components $unknown" }
            val sources = Component.entries.associateWith { c ->
                val name = given[c.key] as? String ?: throw IllegalArgumentException("source for ${c.key} missing")
                Source.entries.find { it.name.lowercase() == name } ?: throw IllegalArgumentException("unknown source $name for ${c.key}")
            }
            val axis = vec(tumble["axis"], "tumble axis")
            require(axis.norm > 0) { "tumble axis is zero" }
            val r = vec(orbit["positionKm"], "positionKm")
            require(r.norm > Orbit.RE) { "orbit starts inside the Earth" }
            val equipment = (o["equipment"] ?: emptyList<Any?>()).let { it as? List<*> ?: throw IllegalArgumentException("equipment must be a list") }.map { it.toString() }.toSet()
            require((equipment - setOf(SPARE_GYRO, CAMERA_COVER)).isEmpty()) { "unknown equipment $equipment" }
            val id = o["id"] as? String ?: throw IllegalArgumentException("id missing")
            return CraftProfile(
                id, o["displayName"] as? String ?: id, num(orbit["epochUtcMs"], "epochUtcMs").toLong(),
                OrbitState(r, vec(orbit["velocityKmS"], "velocityKmS")), axis.unit(), num(tumble["rateDegS"], "rateDegS"), sources, vehicle(o),
                (o["control"])?.let { control(obj(it, "control")) }, (o["lowBattery"])?.let { lowBattery(obj(it, "lowBattery")) },
                (o["radio"])?.let { radio(obj(it, "radio")) }, (o["camera"])?.let { camera(obj(it, "camera")) }, equipment,
            )
        }
    }
}
