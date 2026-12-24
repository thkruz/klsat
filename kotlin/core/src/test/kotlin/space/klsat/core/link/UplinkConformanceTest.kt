package space.klsat.core.link

import space.klsat.core.*
import space.klsat.core.link.security.KeyFile
import space.klsat.core.link.security.testKey
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/** The shared cases of `conformance/flight/uplink.json`. The format is in `conformance/README.md`. */
class UplinkConformanceTest {
    private fun cases(): List<Map<*, *>> {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, "conformance/flight").isDirectory) dir = dir.parentFile
        val text = File(assertNotNull(dir, "conformance"), "conformance/flight/uplink.json").readText()
        return ((Json.parse(text) as Map<*, *>)["cases"] as List<*>).map { it as Map<*, *> }
    }

    @Test
    fun uplinkCases() = cases().forEach(::run)

    private fun run(c: Map<*, *>) {
        val link = SpaceLinkConfig(SpaceLinkConfig.KLSAT_1, KeyFile.parse(linkTestKeys()), allowReset = true)
        val r = LinkRig(link = link.takeIf { c["link"] != false })
        if (c["files"] == true) r.connect("1,\"files\":1") else r.connect()
        r.step(100, 100)
        var last = ByteArray(0)
        fun send(bytes: ByteArray) { r.send(bytes); r.step(100, 100) }
        fun packet(m: Map<*, *>) = r.packet((m["op"] as Number).toInt(), *hex(m["args"] as String), id = (m["id"] as Number).toLong())
        (c["steps"] as List<*>).forEachIndexed { i, raw ->
            val s = raw as Map<*, *>
            val at = "${c["name"]}, step ${i + 1}"
            val frames = r.ground.frames.size; val packets = r.ground.packets.size; val plain = r.plain.size
            when (val action = s.keys.single { it != "expect" }) {
                "schedule" -> r.core.onText(Json.write(s[action]))
                "command" -> send(packet(s[action] as Map<*, *>))
                "frame" -> {
                    val m = s[action] as Map<*, *>
                    last = if (m["forged"] == true) CltuEncoder.encode(r.ground.frame(packet(m), 1, key = testKey(9))) else r.ground.ad(packet(m))
                    send(last)
                }
                "expedited" -> {
                    val m = s[action] as Map<*, *>
                    last = r.ground.expedited(packet(m))
                    send(last)
                }
                "picture" -> {
                    val m = s[action] as Map<*, *>
                    val image = r.store.save(ByteArray((m["bytes"] as Number).toInt()), 0)
                    send(r.ground.ad(r.packet(Opcode.GET_IMAGE, 0, image.toByte(), id = (m["id"] as Number).toLong())))
                }
                "procedure" -> send(r.ground.security(hex(s[action] as String)))
                "unlock" -> send(r.ground.unlock())
                "replay" -> send(last)
                "runMs" -> r.step((s[action] as Number).toLong(), 100)
                else -> error("$at: unknown step $action")
            }
            val got = (r.ground.packets.drop(packets) + r.plain.drop(plain)).map { it.packet }
            (s["expect"] as? Map<*, *>)?.forEach { (key, want) ->
                when (key) {
                    "downlink" -> assertEquals(want, r.ground.frames.size > frames, at)
                    "replies" -> assertEquals(
                        (want as List<*>).map { row -> (row as List<*>).map { if (it is Number) "${it.toInt()}" else "$it" } },
                        got.filterIsInstance<Packet.Verification>().map { v ->
                            listOf("${v.commandId}", "${v.stage}", "${v.reason}", v.payload.joinToString("") { "%02x".format(it) })
                        }, at,
                    )
                    "procedureReplies" -> assertEquals(want, got.filterIsInstance<Packet.SecurityReply>().map { p -> p.pdu.joinToString("") { "%02x".format(it) } }, at)
                    else -> error("$at: unknown expectation $key")
                }
            }
        }
    }
}
