package space.klsat.craft

import space.klsat.core.Json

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
        /** These share the Sensors packet, which has one source field for all of them. */
        val IN_SENSORS_PACKET = setOf(GYRO, ACCELEROMETER, MAGNETOMETER, SUN_SENSOR, PRESSURE)
    }
}

/** What makes one simulated spacecraft different from another. */
data class CraftProfile(
    val id: String, val displayName: String,
    val epochUtcMs: Long, val initial: OrbitState,
    val tumbleAxis: Vec3, val tumbleDegS: Double,
    val sources: Map<Component, Source>,
) {
    companion object {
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
            val id = o["id"] as? String ?: throw IllegalArgumentException("id missing")
            return CraftProfile(
                id, o["displayName"] as? String ?: id, num(orbit["epochUtcMs"], "epochUtcMs").toLong(),
                OrbitState(r, vec(orbit["velocityKmS"], "velocityKmS")), axis.unit(), num(tumble["rateDegS"], "rateDegS"), sources,
            )
        }
    }
}
