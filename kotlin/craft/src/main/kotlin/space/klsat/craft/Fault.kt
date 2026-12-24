package space.klsat.craft

/** A failure that the instructor can switch on and off. The craft does not report it: the ground has to find it in the telemetry. */
enum class Fault(val id: Int) {
    /** The motor gives no torque; the wheel keeps the speed it has. */
    WHEEL_X(1), WHEEL_Y(2), WHEEL_Z(3),
    TORQUERS(4),
    PANEL_PX(5), PANEL_PY(6),
    HEATER_STUCK_OFF(7), HEATER_STUCK_ON(8),
    /** The main gyro reads a constant rate too much about body x. The spare one is not affected. */
    GYRO_DRIFT(9),
    /** Half of the cells are lost, with their charge. */
    BATTERY_HALF(10),
    /** Something draws more power than it should. */
    POWER_LEAK(11);

    companion object {
        const val GYRO_DRIFT_RAD_S = 0.0035
        const val POWER_LEAK_W = 2.5
        fun of(id: Int) = entries.find { it.id == id }
    }
}
