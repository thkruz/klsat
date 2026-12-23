package space.klsat.core

import space.klsat.core.link.SpaceLinkConfig
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/** All that a craft without the space link sends in one scenario, against what it sent before the link existed. */
class OldPathTest {
    /** Digests of the hello and of all other messages in order, texts and packets alike. */
    private fun run(config: FlightConfig, paired: String): Pair<String, String> {
        val clock = FakeClock()
        val hello = MessageDigest.getInstance("SHA-256"); val rest = MessageDigest.getInstance("SHA-256")
        val sink = object : FlightSink {
            override fun sendText(json: String) { (if ("\"hello\"" in json) hello else rest).update("T$json".toByteArray()) }
            override fun sendBinary(packet: ByteArray) { rest.update("B${packet.size}:".toByteArray() + packet) }
        }
        val core = FlightCore(config, clock, sink, MemoryKeyValueStore(), MemoryImageStore(), FakeCamera(), null, null)
        var id = 0L
        fun step(ms: Long) = repeat((ms / 100).toInt()) { clock.mono += 100; core.tick(clock.mono) }
        fun command(op: Int, vararg args: Byte) { core.onBinary(PacketCodec.encode(Packet.Command(clock.utcMs(), ++id, op, args), id.toInt())); step(300) }
        val token = Any()
        core.linkOpened(token); core.sendHello(); core.onText(paired); step(3000)
        command(Opcode.PING)
        core.onText(scheduleJson(events = """{"tS":20,"kind":"LOS"},{"tS":40,"kind":"AOS"}"""))
        step(2000)
        command(Opcode.SET_MODE, 1); command(Opcode.CAPTURE); command(Opcode.LIST_IMAGES); command(Opcode.GET_IMAGE, 0, 1)
        command(Opcode.SET_OVERRIDE, 1, 0, 0, 0, 0, 0, 9); command(99)
        core.onBinary(byteArrayOf(1, 2, 3))
        step(20_000) // contact is lost, telemetry goes to the recorder
        command(Opcode.PING)
        step(25_000)
        core.linkClosed(token); core.linkOpened(token); core.sendHello(); core.onText(paired)
        command(Opcode.PING); step(3000)
        fun MessageDigest.text() = digest().joinToString("") { "%02x".format(it) }
        return hello.text() to rest.text()
    }

    private val plain = FlightConfig(
        craftId = "klsat-1", craftName = "KLSAT-1",
        radio = RadioSpec(437e6, 1.0, 40_000.0, 6.0, 435e6, 600.0, 9600.0, 11.0, 1.0, listOf(AntennaSpec(listOf(0.0, 0.0, -1.0), 2.0, 90.0, -10.0))),
    )
    private val ground = """{"type":"paired","missionId":"m-1","playbackAck":false}"""

    @Test
    fun aCraftWithoutTheLinkSendsWhatItAlwaysSent() {
        assertEquals(HELLO to MESSAGES, run(plain, ground))
    }

    @Test
    fun aGroundThatDoesNotKnowTheLinkGetsTheSame() {
        val craft = plain.copy(link = SpaceLinkConfig(SpaceLinkConfig.KLSAT_1))
        assertEquals(MESSAGES, run(craft, ground).second)
        assertEquals(MESSAGES, run(craft, ground.replace("}", ",\"link\":2}")).second, "another version of it")
        assertNotEquals(HELLO, run(craft, ground).first)
        assertNotEquals(MESSAGES, run(craft, ground.replace("}", ",\"link\":1}")).second)
    }

    companion object {
        // Taken with this test from the code as it was before the link.
        const val HELLO = "b98c11878189ab0c1b1199762f55f60666734fbf368368653c0307ce9c94f06b"
        const val MESSAGES = "a93cab7b4f2ed4adf9242ab31f35e910901ac98e80aab4949cfa0937a4cec015"
    }
}
