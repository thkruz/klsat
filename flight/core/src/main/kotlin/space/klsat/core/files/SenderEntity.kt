package space.klsat.core.files

/**
 * The sending CFDP entity: a few transactions that take turns, and the answers owed to ones that have ended.
 * [nextSequence] gives out transaction numbers; the caller keeps the counter across restarts. Not thread safe.
 */
class SenderEntity(
    val localId: Long,
    private val nextSequence: () -> Long,
    private val config: SenderConfig = SenderConfig(),
    private val maxTransactions: Int = 4,
) {
    private val running = ArrayList<Sender>()
    /** Ended transactions, kept to answer a repeated Finished (727.0 4.7.2). */
    private val history = ArrayList<Sender>()
    private val unread = ArrayList<Sender>()
    /** ACKs for transactions that are not remembered. */
    private val strays = ArrayList<ByteArray>()
    private var turn = 0

    var frozen = false
        private set

    /** The running transactions, oldest first. */
    val transactions: List<Sender> get() = running.toList()

    /** The transaction that is sending [sourceName]. One being canceled sends it no more, though it keeps its place. */
    fun find(sourceName: String): Sender? =
        running.firstOrNull { it.sourceName == sourceName && it.state != SenderState.CANCELING }

    /**
     * Starts sending a file, or returns the transaction that is already sending [sourceName]. Null when all places are
     * taken. Names are at most 255 octets of UTF-8.
     */
    fun start(
        peerId: Long,
        sourceName: String,
        destinationName: String,
        source: FileSource,
        nowMs: Long,
        options: List<Tlv> = emptyList(),
        acknowledged: Boolean = true,
    ): Sender? {
        tick(nowMs)
        find(sourceName)?.let { return it }
        if (running.size >= maxTransactions) return null
        val sender = Sender(localId, peerId, nextSequence(), sourceName, destinationName, source, options, acknowledged, config)
        if (frozen) sender.freeze(nowMs) else sender.tick(nowMs)
        running.add(sender)
        return sender
    }

    /** One PDU from whoever's turn it is, or null. */
    fun nextPdu(nowMs: Long): ByteArray? {
        tick(nowMs)
        if (frozen) return null
        if (strays.isNotEmpty()) return strays.removeAt(0)
        history.firstOrNull { it.hasAck }?.let { return it.nextPdu(nowMs) }
        running.firstOrNull { it.hasAck }?.let { sender -> return sender.nextPdu(nowMs).also { sweep() } }
        for (i in running.indices) {
            val at = (turn + i) % running.size
            val pdu = running[at].nextPdu(nowMs) ?: continue
            turn = at + 1
            sweep()
            return pdu
        }
        sweep()
        return null
    }

    /** Takes a PDU from a receiver. False if it is not for this entity or nothing could be done with it. */
    fun receive(bytes: ByteArray, nowMs: Long): Boolean {
        val pdu = Pdu.decode(bytes) ?: return false
        val h = pdu.header
        if (!h.toSender || h.sourceId != localId) return false
        val sender = running.firstOrNull { it.sequence == h.sequence } ?: history.firstOrNull { it.sequence == h.sequence }
        if (sender != null) {
            val taken = sender.receive(pdu, nowMs)
            sweep()
            return taken
        }
        val body = pdu.body
        if (body !is PduBody.Finished || h.unacknowledged) return false
        val answer = PduHeader(
            localId, h.sequence, h.destinationId, crc = h.crc,
            entityIdLength = h.entityIdLength, sequenceLength = h.sequenceLength,
        )
        if (strays.size >= maxTransactions) strays.removeAt(0)
        strays.add(Pdu(answer, PduBody.Ack(Directive.FINISHED, body.condition, TransactionStatus.UNDEFINED)).encode())
        return true
    }

    /** An ACK is due: it is what [nextPdu] gives next. */
    val hasAck get() = strays.isNotEmpty() || history.any { it.hasAck } || running.any { it.hasAck }

    fun tick(nowMs: Long) {
        running.forEach { it.tick(nowMs) }
        sweep()
    }

    fun freeze(nowMs: Long) {
        frozen = true
        running.forEach { it.freeze(nowMs) }
        history.forEach { it.freeze(nowMs) }
    }

    fun thaw(nowMs: Long) {
        frozen = false
        running.forEach { it.thaw(nowMs) }
        history.forEach { it.thaw(nowMs) }
    }

    /** Transactions that ended since the last call. */
    fun takeEnded(): List<Sender> {
        sweep()
        return unread.toList().also { unread.clear() }
    }

    private fun sweep() {
        var i = 0
        while (i < running.size) {
            val sender = running[i]
            if (!sender.state.ended) {
                i++
                continue
            }
            running.removeAt(i)
            if (i < turn) turn--
            history.add(sender)
            if (history.size > HISTORY) history.removeAt(0)
            unread.add(sender)
            if (unread.size > HISTORY) unread.removeAt(0)
        }
    }

    private companion object {
        const val HISTORY = 8
    }
}
