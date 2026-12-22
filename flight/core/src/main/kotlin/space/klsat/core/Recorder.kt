package space.klsat.core

/**
 * Frames recorded out of contact, oldest first, at most [max] per kind (the oldest is dropped). With a ground that confirms
 * playback a frame stays here until its confirmation arrives, so a frame lost on the way is sent again.
 */
class Recorder(private val max: Int) {
    private class Entry(val packet: Packet) { var sentMono = -1L; val counts = ArrayList<Int>(1) }

    private val housekeeping = ArrayDeque<Entry>()
    private val sensors = ArrayDeque<Entry>()
    /** Every sequence count a waiting frame was sent with: a late confirmation of an earlier copy also counts. */
    private val sent = HashMap<Int, Entry>()

    val housekeepingDepth: Int get() = housekeeping.size
    fun isNotEmpty() = housekeeping.isNotEmpty() || sensors.isNotEmpty()

    fun add(p: Packet.Housekeeping) = add(housekeeping, p.copy(playback = true))
    fun add(p: Packet.Sensors) = add(sensors, p.copy(playback = true))
    private fun add(q: ArrayDeque<Entry>, p: Packet) {
        q.addLast(Entry(p))
        while (q.size > max) forget(q.removeFirst())
    }

    /** Send everything once and forget it, for a ground that does not confirm. */
    fun dump(send: (Packet) -> Int) {
        for (e in housekeeping + sensors) send(e.packet)
        housekeeping.clear(); sensors.clear(); sent.clear()
    }

    /** Keep up to [WINDOW] frames on the way, oldest first, and repeat one that stays unconfirmed for [RESEND_MS]. [send] returns the sequence count. */
    fun sendWindow(nowMonoMs: Long, send: (Packet) -> Int) {
        var n = 0
        for (q in listOf(housekeeping, sensors)) for (e in q) {
            if (n++ == WINDOW) return
            if (e.sentMono >= 0 && nowMonoMs - e.sentMono < RESEND_MS) continue
            val count = send(e.packet); e.sentMono = nowMonoMs
            sent.put(key(e.packet.apid, count), e)
            e.counts += count
        }
    }

    fun confirm(apid: Int, count: Int) {
        val e = sent[key(apid, count)] ?: return
        forget(e)
        (if (apid == Apid.HOUSEKEEPING) housekeeping else sensors).remove(e)
    }

    private fun forget(e: Entry) { for (c in e.counts) if (sent[key(e.packet.apid, c)] === e) sent.remove(key(e.packet.apid, c)) }
    private fun key(apid: Int, count: Int) = (apid shl 14) or count

    companion object {
        const val WINDOW = 64
        const val RESEND_MS = 1000L
    }
}
