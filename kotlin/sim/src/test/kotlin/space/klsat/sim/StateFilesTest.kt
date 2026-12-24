package space.klsat.sim

import java.io.File
import java.nio.file.Files
import java.util.Properties
import kotlin.test.*
import space.klsat.core.*
import space.klsat.core.link.SpaceLinkConfig

/** The real files of the simulator. */
class StateFilesTest {
    private val folder: File = Files.createTempDirectory("klsat-state").toFile()
    private val open = ArrayList<FileKeyValueStore>()

    @AfterTest fun clean() { open.forEach { it.close() }; assertTrue(folder.deleteRecursively(), "every file is closed") }

    private fun store(craft: String, scid: Int?) = FileKeyValueStore(folder, craft, scid).also { open.add(it) }
    private fun file(name: String) = Properties().also { p -> File(folder, name).inputStream().use(p::load) }

    @Test
    fun twoCraftInOneFolderKeepTheirOwnState() {
        val one = store("klsat-1", 0x0A1); val two = store("klsat-2", 0x0A2)
        one.putString("counts", "1"); one.putString("link.0a1.sdls.state", "1:0:1")
        two.putString("counts", "2"); two.putString("link.0a2.sdls.state", "2:0:2")
        one.putString("other", "3")
        one.close(); two.close()
        store("klsat-1", 0x0A1).run { assertEquals("1", getString("counts")); assertEquals("1:0:1", getString("link.0a1.sdls.state")); assertEquals("3", getString("other")) }
        store("klsat-2", 0x0A2).run { assertEquals("2", getString("counts")); assertEquals("2:0:2", getString("link.0a2.sdls.state")); assertNull(getString("other")) }
        assertEquals(setOf<Any>("counts", "other"), file("craft-klsat-1.properties").keys); assertEquals(setOf<Any>("link.0a1.sdls.state"), file("link-0a1.properties").keys)
    }

    @Test
    fun aSecondSimulatorOnTheSameStateIsRefused() {
        val first = store("klsat-1", 0x0A1)
        val same = assertFailsWith<StateInUse> { store("klsat-1", 0x0A1) }
        assertTrue("another simulator already runs craft klsat-1" in same.message!!, same.message)
        assertFailsWith<StateInUse>("another craft with the same keys") { store("bench", 0x0A1) }
        store("bench", null).close() // the refused one holds nothing
        first.putString("counts", "1"); first.close()
        assertEquals("1", store("klsat-1", 0x0A1).getString("counts"))
    }

    @Test
    fun aValueThatCouldNotBeStoredIsNotStoredLater() {
        for ((scid, key, other) in listOf(Triple(0x0A1, "link.0a1.sdls", "link.0a1.farm"), Triple(null, "a", "b"))) {
            val name = if (scid == null) "craft-klsat-1.properties" else "link-0a1.properties"
            val kv = store("klsat-1", scid); kv.putString(key, "old")
            val block = File(folder, "$name.tmp"); assertTrue(block.mkdir())
            assertFails { kv.putString(key, "refused") }; assertFails { kv.putString("$key.new", "refused") }
            assertEquals("old", kv.getString(key)); assertNull(kv.getString("$key.new"))
            assertTrue(block.delete()); kv.putString(other, "1"); kv.close()
            assertEquals("old", file(name).getProperty(key)); assertEquals(setOf<Any>(key, other), file(name).keys)
        }
    }

    @Test
    fun aFileThatCannotBeReadIsNamedAndKept() {
        val f = File(folder, "link-0a1.properties").also { it.writeText("link.0a1.sdls=\\u00zz") }
        val e = assertFailsWith<StateUnreadable> { store("klsat-1", 0x0A1) }
        assertTrue(f.name in e.message!!, e.message); assertEquals("link.0a1.sdls=\\u00zz", f.readText())
        store("klsat-1", null).close() // nothing stays locked
    }

    @Test
    fun aDamagedLinkFileIsNeverNew() {
        val f = File(folder, "link-0a1.properties")
        for (text in listOf("", "\u0000\u0000\u0000", "#Mon\nlink.0a1.sdls.state={}\n\u0000", "#only a date\n", "link.0a1.farm=1:0:0\n", "link.0a1.sdls.state=\n")) {
            f.writeText(text)
            val e = assertFailsWith<StateUnreadable>(text) { store("klsat-1", 0x0A1) }
            assertTrue(f.name in e.message!! && "kv.properties" !in e.message!!, e.message); assertEquals(text, f.readText())
        }
        File(folder, "kv.properties").writeText("counts=1\n")
        val e = assertFailsWith<StateUnreadable> { store("klsat-1", 0x0A1) }
        assertTrue(f.name in e.message!! && "kv.properties" in e.message!!, e.message)
        assertTrue(f.delete()); store("klsat-1", 0x0A1).close() // nothing stays locked
    }

    @Test
    fun anOldFileThatIsDamagedIsNamed() {
        val old = File(folder, "kv.properties")
        for (text in listOf("counts=\\u00zz", "", "\u0000\u0000", "counts=1\nlink.0a1.farm=1:0:0\n")) {
            old.writeText(text)
            val e = assertFailsWith<StateUnreadable>(text) { store("klsat-1", 0x0A1) }
            assertTrue(old.name in e.message!!, e.message); assertEquals(text, old.readText())
            assertFalse(File(folder, "link-0a1.properties").exists())
        }
        old.delete(); store("klsat-1", 0x0A1).run { putString("counts", "1"); putString("link.0a1.sdls.state", "{}"); close() }
        old.writeText("counts=\\u00zz"); assertEquals("1", store("klsat-1", 0x0A1).getString("counts"), "it is not needed any more")
    }

    @Test
    fun anotherProcessIsRefusedToo() {
        store("klsat-1", 0x0A1)
        val java = File(System.getProperty("java.home"), "bin/java").path
        val p = ProcessBuilder(java, "-cp", System.getProperty("java.class.path"), "space.klsat.sim.StateFilesTestKt", folder.path).redirectErrorStream(true).start()
        val said = p.inputStream.bufferedReader().readText()
        assertEquals(2, p.waitFor(), said); assertTrue("another simulator already runs" in said, said)
    }

    @Test
    fun theOldFileIsReadOnce() {
        val old = File(folder, "kv.properties")
        fun write(vararg v: Pair<String, String>) = old.outputStream().use { o -> Properties().also { it.putAll(v.toMap()) }.store(o, null) }
        write("counts" to "7", "link.0a1.sdls.state" to "7:0:0", "link.0a2.sdls.state" to "8:0:0")
        store("klsat-1", 0x0A1).run {
            assertEquals("7", getString("counts")); assertEquals("7:0:0", getString("link.0a1.sdls.state")); assertNull(getString("link.0a2.sdls.state"))
            putString("counts", "9"); close()
        }
        assertEquals(setOf<Any>("link.0a1.sdls.state"), file("link-0a1.properties").keys, "stored before the first change")
        write("counts" to "1", "link.0a1.sdls.state" to "1:0:0", "link.0a2.sdls.state" to "8:0:0")
        store("klsat-1", 0x0A1).run { assertEquals("9", getString("counts")); assertEquals("7:0:0", getString("link.0a1.sdls.state")) }
        assertEquals("8:0:0", store("klsat-2", 0x0A2).getString("link.0a2.sdls.state")); assertTrue(old.exists())
    }

    /** The core on the real store: numbers go on after a restart, and the craft without the link does not touch the link file. */
    @Test
    fun theCoreOnTheRealStore() {
        val clock = object : FlightClock { var mono = 1000L; override fun monoMs() = mono; override fun utcMs() = 1_797_638_400_000L + mono }
        fun run(link: Boolean): List<ByteArray> {
            val sent = ArrayList<ByteArray>()
            val sink = object : FlightSink { override fun sendText(json: String) {}; override fun sendBinary(packet: ByteArray) { sent.add(packet) } }
            store("klsat-1", 0x0A1).use { kv ->
                val core = FlightCore(FlightConfig(link = if (link) SpaceLinkConfig(0x0A1) else null), clock, sink, kv, MemoryImageStore(), null, null, null)
                core.linkOpened(this); core.sendHello(); core.onText("""{"type":"paired","missionId":"m-1"${if (link) ",\"link\":1" else ""}}""")
                repeat(40) { clock.mono += 50; core.tick(clock.mono) }
                core.linkClosed(this)
            }
            return sent
        }
        run(false); assertFalse(File(folder, "link-0a1.properties").exists())
        val first = run(true); val second = run(true)
        assertTrue(first.all { it.size == 1279 } && first.isNotEmpty())
        val all = (first + second).map { it.asList() }; assertEquals(all.size, all.toSet().size)
        assertEquals(setOf<Any>("link.0a1.farm", "link.0a1.sdls.state", "link.0a1.tmCounts"), file("link-0a1.properties").keys + "link.0a1.farm")
    }
}

/** For the test with a second process. */
fun main(args: Array<String>) {
    try { FileKeyValueStore(File(args[0]), "klsat-1", 0x0A1) } catch (e: StateInUse) { System.err.println(e.message); kotlin.system.exitProcess(2) }
}
