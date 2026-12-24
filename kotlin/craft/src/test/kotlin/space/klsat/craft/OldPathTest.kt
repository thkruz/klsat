package space.klsat.craft

import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertEquals
import space.klsat.core.*
import space.klsat.core.link.SpaceLinkConfig

/** KLSAT-2 with its vehicle model and radio, against what it sent before the space link existed. */
class OldPathTest {
    private class Clock(val utc0: Long) : FlightClock { var mono = 1000L; override fun monoMs() = mono; override fun utcMs() = utc0 + mono }

    /** The digest of all packets. The simulator state is text with doubles and is left out. */
    private fun run(base: FlightConfig): String {
        val profile = CraftProfile.bundled("klsat-2")!!; val clock = Clock(profile.epochUtcMs)
        val all = MessageDigest.getInstance("SHA-256")
        val sink = object : FlightSink {
            override fun sendText(json: String) {}
            override fun sendBinary(packet: ByteArray) { all.update("B${packet.size}:".toByteArray() + packet) }
        }
        lateinit var core: FlightCore
        val camera = object : CameraProvider { override fun capture(callback: (CaptureResult) -> Unit) = callback(CaptureResult.Success(ByteArray(20_000) { it.toByte() })) }
        val craft = Craft(profile, clock, { core.missionUtcMs() }, pictures = { _, done -> camera.capture(done) })
        core = FlightCore(craft.config(base), clock, sink, MemoryKeyValueStore(), MemoryImageStore(), craft.camera, craft.battery, craft.attitude, {},
            craft.sensors, craft.gps, craft.netPos, craft.environment, craft.vehicle)
        var id = 0L
        fun step(ms: Long) = repeat((ms / 100).toInt()) { clock.mono += 100; core.tick(clock.mono) }
        fun command(op: Int, vararg args: Byte) { core.onBinary(PacketCodec.encode(Packet.Command(clock.utcMs(), ++id, op, args), id.toInt())); step(500) }
        core.linkOpened(this); core.sendHello(); core.onText("""{"type":"paired","missionId":"m-1","playbackAck":false}"""); step(2000)
        command(Opcode.SET_MODE, 1); command(Opcode.SET_POINTING, 1); command(Opcode.SET_EQUIPMENT, 1, 1); command(Opcode.SET_FAULT, 1, 1); command(Opcode.SET_GPS, 1, 0)
        command(Opcode.CAPTURE); step(3000); command(Opcode.GET_IMAGE, 0, 1); step(10_000); command(Opcode.SET_FAULT, 1, 0); command(Opcode.PING)
        return all.digest().joinToString("") { "%02x".format(it) }
    }

    @Test
    fun aCraftWithAVehicleSendsWhatItAlwaysSent() {
        assertEquals(PACKETS, run(FlightConfig()))
        assertEquals(PACKETS, run(FlightConfig(link = SpaceLinkConfig(SpaceLinkConfig.KLSAT_1))), "a ground without the link")
    }

    companion object {
        /** Taken with this test from the code as it was before the link. */
        const val PACKETS = "b03f932b4a5601b5b046fdcef7159dfbfec7a9f7c987d6ea875fa566d4b8d554"
    }
}
