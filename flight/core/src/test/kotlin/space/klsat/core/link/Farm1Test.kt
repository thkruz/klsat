package space.klsat.core.link

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Table 6-1 of 232.1, event by event in each state. */
class Farm1Test {
    private fun open() = Farm1().also { it.control(ControlCommand.SetVr(250)) }
    private fun waiting() = open().also { it.typeAd(250, buffer = false) }
    private fun locked() = open().also { it.typeAd(100) }

    /** state, V(R), lockout, wait, retransmit, FARM-B */
    private fun Farm1.all() = listOf(state, vr, lockout, wait, retransmit, farmB)

    private val s1 = Farm1.State.OPEN
    private val s2 = Farm1.State.WAIT
    private val s3 = Farm1.State.LOCKOUT

    @Test fun inSequenceFrames() {
        val f = open()
        assertTrue(f.typeAd(250)) // E1
        assertEquals(listOf(s1, 251, false, false, false, 1), f.all())
        assertFalse(f.typeAd(251, buffer = false)) // E2
        assertEquals(listOf(s2, 251, false, true, true, 1), f.all())
        assertFalse(f.typeAd(251))
        assertFalse(f.typeAd(251, buffer = false))
        assertEquals(listOf(s2, 251, false, true, true, 1), f.all())
        val l = locked()
        assertFalse(l.typeAd(250))
        assertFalse(l.typeAd(250, buffer = false))
        assertEquals(listOf(s3, 250, true, false, false, 1), l.all())
    }

    @Test fun windowEdges() {
        // V(R) = 250, PW = NW = 10: E3 is 251..3, E4 is 240..249, the rest is E5.
        for (ns in 0..255) {
            val ahead = (ns - 250 + 256) % 256
            val f = open()
            assertEquals(ahead == 0, f.typeAd(ns))
            when {
                ahead == 0 -> assertEquals(251, f.vr)
                ahead in 1..9 -> assertEquals(listOf(s1, 250, false, false, true, 1), f.all(), "ns $ns")
                ahead >= 246 -> assertEquals(listOf(s1, 250, false, false, false, 1), f.all(), "ns $ns")
                else -> assertEquals(listOf(s3, 250, true, false, false, 1), f.all(), "ns $ns")
            }
        }
    }

    @Test fun outOfSequenceInWaitAndLockout() {
        for (ns in listOf(251, 245)) { // E3, E4
            val w = waiting()
            assertFalse(w.typeAd(ns))
            assertEquals(listOf(s2, 250, false, true, true, 1), w.all())
            val l = locked()
            assertFalse(l.typeAd(ns))
            assertEquals(listOf(s3, 250, true, false, false, 1), l.all())
        }
        val w = waiting()
        w.typeAd(100) // E5 from Wait keeps the Wait flag
        assertEquals(listOf(s3, 250, true, true, true, 1), w.all())
    }

    @Test fun typeBdAndUnlock() {
        for ((f, state) in listOf(open() to s1, waiting() to s2, locked() to s3)) {
            assertTrue(f.typeBd()) // E6
            assertEquals(state, f.state)
            assertEquals(2, f.farmB)
            f.control(ControlCommand.Unlock) // E7
            assertEquals(listOf(s1, 250, false, false, false, 3), f.all())
        }
    }

    @Test fun setVrAndBufferRelease() {
        for (f in listOf(open(), waiting())) { // E8
            f.control(ControlCommand.SetVr(7))
            assertEquals(listOf(s1, 7, false, false, false, 2), f.all())
        }
        val l = locked()
        l.control(ControlCommand.SetVr(7))
        assertEquals(listOf(s3, 250, true, false, false, 2), l.all())

        val o = open()
        o.bufferRelease() // E10
        assertEquals(listOf(s1, 250, false, false, false, 1), o.all())
        val w = waiting()
        w.bufferRelease()
        assertEquals(listOf(s1, 250, false, false, true, 1), w.all())
        val from = waiting().also { it.typeAd(100); it.bufferRelease() }
        assertEquals(listOf(s3, 250, true, false, true, 1), from.all())
    }

    @Test fun clcwLayout() {
        val f = locked()
        repeat(2) { f.typeBd() }
        // 0 00 000 01 | VC 1, spare | lockout, FARM-B 3 | V(R) 250
        assertContentEquals(hex("01 04 26 FA"), f.report(1).encode())
        assertContentEquals(hex("01 00 D8 05"), Clcw(0, true, true, false, true, true, 4, 5).encode())
    }
}
