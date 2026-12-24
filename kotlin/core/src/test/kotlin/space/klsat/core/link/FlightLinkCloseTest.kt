package space.klsat.core.link

import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.*
import space.klsat.core.*
import space.klsat.core.link.security.KeyFile

/** The craft ends a connection without numbers over a real WebSocket, and comes back with plain packets. */
class FlightLinkCloseTest {
    /** What one connection brought: its hello, when it began, and its first binary message that is no frame. */
    private class Contact(val hello: String, val atMs: Long) { @Volatile var plain: ByteArray? = null; @Volatile var closeCode: Int? = null }

    /** As much of a WebSocket server as this test needs. Accepts frames in each `paired`. */
    private class Ground : AutoCloseable {
        private val server = ServerSocket(0, 5, InetAddress.getLoopbackAddress())
        val port get() = server.localPort
        val contacts = LinkedBlockingQueue<Contact>()
        private val worker = thread(isDaemon = true) { try { while (true) server.accept().use(::serve) } catch (_: java.io.IOException) {} }
        override fun close() { server.close(); worker.join(5000) }

        private fun serve(s: Socket) = try {
            val input = DataInputStream(s.getInputStream().buffered()); val out = s.getOutputStream()
            val head = generateSequence { input.readLine() }.takeWhile { it.isNotEmpty() }.toList()
            val key = head.first { it.startsWith("Sec-WebSocket-Key:", true) }.substringAfter(':').trim()
            val accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1").digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()))
            out.write("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: $accept\r\n\r\n".toByteArray())
            var contact: Contact? = null
            while (true) {
                val op = input.readUnsignedByte() and 15
                val n = input.readUnsignedByte() and 127
                val length = when (n) { 126 -> input.readUnsignedShort(); 127 -> input.readLong().toInt(); else -> n }
                val mask = ByteArray(4).also(input::readFully)
                val data = ByteArray(length).also(input::readFully); for (i in data.indices) data[i] = (data[i].toInt() xor mask[i % 4].toInt()).toByte()
                fun answer(op: Int, d: ByteArray) = out.write(byteArrayOf((0x80 or op).toByte(), d.size.toByte()) + d)
                when (op) {
                    1 -> if ("\"hello\"" in data.decodeToString()) {
                        contact = Contact(data.decodeToString(), System.nanoTime() / 1_000_000).also(contacts::add)
                        answer(1, """{"type":"paired","missionId":"m-1","link":1}""".toByteArray())
                    }
                    2 -> if (data.size != 1279 && contact?.plain == null) contact?.plain = data
                    9 -> answer(10, data)
                    8 -> { contact?.closeCode = ((data[0].toInt() and 0xFF) shl 8) or (data[1].toInt() and 0xFF); answer(8, data); break }
                }
            }
        } catch (_: java.io.EOFException) {} catch (_: java.net.SocketException) {}
    }

    @Test
    fun itClosesAndComesBackWithPlainPackets() {
        val kept = MemoryKeyValueStore(); var full = false
        val kv = object : KeyValueStore by kept { override fun putString(key: String, value: String) { if (full) throw java.io.IOException("full"); kept.putString(key, value) } }
        val pictures = MemoryImageStore(); val id = pictures.save(ByteArray(6_000_000), 0)
        val sink = SocketSink()
        val core = FlightCore(FlightConfig(link = SpaceLinkConfig(SpaceLinkConfig.KLSAT_1, KeyFile.parse(linkTestKeys()))), SystemFlightClock(), sink, kv, pictures, null, null, null)
        Ground().use { ground ->
            val link = FlightLink(core, sink, "ws://127.0.0.1:${ground.port}/flight").also { it.tickMs = 1; it.start() }
            try {
                val first = assertNotNull(ground.contacts.poll(10, TimeUnit.SECONDS)); assertTrue("\"link\":{" in first.hello)
                val end = System.nanoTime() + 5_000_000_000
                while (core.spaceLinkUse != SpaceLinkUse.IN_USE && System.nanoTime() < end) Thread.sleep(5)
                // A picture uses the numbers of its channel up quickly.
                core.onBinary(TestGround(key = ::testKeyOf).ad(PacketCodec.encode(Packet.Command(0, 1, Opcode.GET_IMAGE, byteArrayOf((id shr 8).toByte(), id.toByte())), 0)))
                full = true
                val second = assertNotNull(ground.contacts.poll(60, TimeUnit.SECONDS), "it did not come back")
                assertEquals(1000, first.closeCode); assertNull(first.plain)
                assertFalse("\"link\":{" in second.hello)
                assertNull(ground.contacts.poll(3, TimeUnit.SECONDS), "the second connection stays")
                assertTrue(PacketCodec.decode(assertNotNull(second.plain)).packet !is Packet.Command)
                assertEquals(SpaceLinkUse.NOT_STORED, core.spaceLinkUse)
            } finally { link.stop() }
        }
    }

    private fun testKeyOf(id: Int) = space.klsat.core.link.security.testKey(id)
}
