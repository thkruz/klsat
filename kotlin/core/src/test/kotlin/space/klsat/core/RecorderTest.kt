package space.klsat.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Recorded frames over a link that loses them, with a ground that confirms what it gets. */
class RecorderTest {
    private val losAos = """{"tS":100,"kind":"LOS"},{"tS":400,"kind":"AOS"}"""   // rate 10: LOS at 10 s, AOS at 40 s
    private fun atAos(ack: Boolean = true) = Rig().apply {
        core.onText("""{"type":"paired","missionId":"m-1","playbackAck":$ack}""")
        schedule(scheduleJson(rate = 10, events = losAos)); step(39_900); sink.clear()
    }
    private fun Rig.playback() = sink.packets.filter { (it.packet as? Packet.Housekeeping)?.playback == true || (it.packet as? Packet.Sensors)?.playback == true }
    private fun key(p: Packet) = p.apid to p.utcMs
    private fun Rig.confirm(d: List<Decoded>) = d.groupBy { it.packet.apid }.forEach { (apid, l) -> core.onText("""{"type":"playback_ack","apid":$apid,"seqs":${l.map { it.sequence }}}""") }

    @Test fun everyRecordedFrameArrivesThoughMostAreLost() {
        val r = atAos(); val recorded = r.core.recorderDepth; assertTrue(recorded in 28..31)
        val got = HashSet<Pair<Int, Long>>(); val random = java.util.Random(7)
        repeat(300) {
            r.step(100); val arrived = r.playback().filter { random.nextInt(4) == 0 }; r.sink.clear()
            got += arrived.map { key(it.packet) }
            if (random.nextInt(4) > 0) r.confirm(arrived)      // the confirmation is lost sometimes as well
        }
        assertEquals(2 * recorded, got.size); assertEquals(0, r.core.recorderDepth); assertTrue(!r.core.busy())
        r.step(5000); assertEquals(0, r.playback().size)
    }

    @Test fun nothingIsForgottenWithoutAConfirmationAndRepeatsWait() {
        val r = atAos(); val recorded = r.core.recorderDepth
        r.step(900); val first = r.playback(); assertEquals(minOf(Recorder.WINDOW, 2 * recorded), first.size)
        assertEquals(first.size, first.map { it.packet.apid to it.sequence }.toSet().size)
        r.step(400); assertEquals(2 * first.size, r.playback().size); assertEquals(recorded, r.core.recorderDepth)
        assertTrue(r.sink.all<Packet.Housekeeping>().any { !it.playback }, "live frames go on")
        r.confirm(first)                                        // the late confirmation of the first copies is enough
        assertEquals(0, r.core.recorderDepth)
    }

    @Test fun unconfirmedFramesWaitForTheNextContact() {
        val r = Rig(); r.core.onText("""{"type":"paired","missionId":"m-1","playbackAck":true}""")
        r.schedule(scheduleJson(rate = 10, events = """{"tS":100,"kind":"LOS"},{"tS":200,"kind":"AOS"},{"tS":300,"kind":"LOS"},{"tS":400,"kind":"AOS"}"""))
        r.step(20_500); val oldest = r.playback().first().packet.utcMs; assertTrue(r.core.recorderDepth in 9..11)
        r.step(15_000); val depth = r.core.recorderDepth; assertTrue(depth in 14..17, "$depth"); r.sink.clear()
        r.step(3000); assertEquals(0, r.playback().size)
        r.step(3000); assertEquals(oldest, r.playback().first().packet.utcMs)
    }

    @Test fun aFullRecorderGoesOutInWindows() {
        val r = Rig(); r.core.onText("""{"type":"paired","missionId":"m-1","playbackAck":true}""")
        r.schedule(scheduleJson(rate = 1, contact = false, events = """{"tS":700,"kind":"AOS"}""")); r.step(699_000, 1000); assertEquals(600, r.core.recorderDepth)
        r.sink.clear(); val got = HashSet<Pair<Int, Long>>()
        repeat(40) { r.step(100); val p = r.playback(); assertTrue(p.size <= Recorder.WINDOW); got += p.map { key(it.packet) }; r.sink.clear(); r.confirm(p) }
        assertEquals(1200, got.size); assertEquals(0, r.core.recorderDepth)
    }

    @Test fun aGroundThatDoesNotConfirmGetsEachFrameOnce() {
        val r = atAos(ack = false); val recorded = r.core.recorderDepth
        r.step(5000); assertEquals(2 * recorded, r.playback().size); assertEquals(0, r.core.recorderDepth)
    }

    @Test fun badConfirmationsAreIgnored() {
        val r = atAos(); val recorded = r.core.recorderDepth; r.step(200)
        for (m in listOf(""""apid":3,"seqs":[0]""", """"apid":1""", """"seqs":[1]""", """"apid":1,"seqs":["x",null,99999,-1]""", """"apid":1,"seqs":5""")) r.core.onText("""{"type":"playback_ack",$m}""")
        assertEquals(recorded, r.core.recorderDepth)
    }
}
