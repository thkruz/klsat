package space.klsat.core

import kotlin.test.*

class LowBatteryTest {
    private val rule = LowBatteryRule(30.0, 40.0)
    private fun rig(soc: Int, rule: LowBatteryRule? = this.rule, contact: Boolean = true) =
        Rig(config = FlightConfig(lowBattery = rule)).also { it.schedule(scheduleJson(soc = soc, contact = contact)); it.step(1000) }
    private fun Rig.soc(v: Float, s: Int = 600) = command(Opcode.SET_OVERRIDE, *overrideArgs(0, v, s))
    private fun Rig.result(id: Long) = verifications(id).last().let { it.stage to it.reason }

    @Test fun goesToSafeByItselfAndStaysThere() {
        val r = rig(80); r.setMode(1); assertEquals(1, r.core.mode); assertEquals(ModeReason.COMMAND, r.core.modeReason)
        r.soc(30f); r.step(1000); assertEquals(1, r.core.mode, "at the limit is not below it")
        r.soc(29f); r.step(1000); assertEquals(0, r.core.mode); assertEquals(ModeReason.LOW_BATTERY, r.core.modeReason)
        r.soc(90f); r.step(5000); assertEquals(0, r.core.mode, "only the ground returns it to NOMINAL")
        assertEquals(Stage.COMPLETED to Reason.NONE, r.result(r.setMode(1))); assertEquals(ModeReason.COMMAND, r.core.modeReason)
    }

    @Test fun refusesNominalUntilTheBatteryRecovers() {
        val r = rig(80); r.soc(39f); r.step(200)
        assertEquals(Stage.REJECTED to Reason.LOW_BATTERY, r.result(r.setMode(1))); assertEquals(0, r.core.mode)
        assertEquals(Stage.COMPLETED, r.result(r.setMode(0)).first)
        r.soc(40f); r.step(200); assertEquals(Stage.COMPLETED, r.result(r.setMode(1)).first)
    }

    @Test fun actsWithoutContact() {
        val r = Rig(config = FlightConfig(lowBattery = rule))
        r.schedule(scheduleJson(mode = "ENGINEERING", soc = 80)); r.step(1000); r.setMode(1)
        r.schedule(scheduleJson(soc = 80, contact = false)); r.step(1000); assertEquals(1, r.core.mode)
        r.soc(10f); r.step(1000); assertEquals(0, r.core.mode)
    }

    @Test fun withoutTheRuleOnlyCommandsChangeTheMode() {
        val r = rig(80, null); r.soc(1f); r.step(200); r.setMode(1); r.step(5000); assertEquals(1, r.core.mode)
    }

    @Test fun controlBlockSurvivesTheCodecAndIsOptional() {
        val p = Packet.CraftStatus(5, false, List(3) { 1f }, List(3) { 0f }, List(6) { 2f }, 2, Packet.CraftStatus.Control(2, 1, 0.5f))
        for (q in listOf(p, p.copy(control = null), p.copy(thermal = Packet.CraftStatus.Thermal(List(7) { it - 3.5f }, true)))) assertEquals(q, PacketCodec.decode(PacketCodec.encode(q, 1)).packet)
    }
}
