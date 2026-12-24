package space.klsat.core.files

/** A small class 2 receiver for the sender's tests: deferred NAK, Finished repeated until it is acknowledged. */
internal class TestReceiver(private val crc: Boolean = false) {
    var metadata: PduBody.Metadata? = null
        private set
    var data = ByteArray(0)
        private set
    var complete = false
        private set
    private var have = BooleanArray(0)
    private var eof: PduBody.Eof? = null
    private var header: PduHeader? = null
    private val out = ArrayDeque<PduBody>()
    private var nakAt = 0L
    private var finishedAt = 0L
    private var acknowledged = false

    fun receive(bytes: ByteArray) {
        val pdu = checkNotNull(Pdu.decode(bytes)) { "the sender made a bad PDU" }
        val h = pdu.header
        header = PduHeader(h.sourceId, h.sequence, h.destinationId, toSender = true, crc = crc)
        when (val b = pdu.body) {
            is PduBody.Metadata -> {
                metadata = b
                grow(b.fileSize.toInt())
            }
            is PduBody.FileData -> {
                val at = b.offset.toInt()
                grow(at + b.length)
                b.data.copyInto(data, at, b.from, b.from + b.length)
                have.fill(true, at, at + b.length)
            }
            is PduBody.Eof -> {
                out.add(PduBody.Ack(Directive.EOF, b.condition, TransactionStatus.ACTIVE))
                if (b.condition == Condition.NO_ERROR) eof = b
            }
            is PduBody.Ack -> if (b.directive == Directive.FINISHED) acknowledged = true
            else -> {}
        }
    }

    private fun grow(size: Int) {
        if (size <= data.size) return
        data = data.copyOf(size)
        have = have.copyOf(size)
    }

    fun nextPdu(nowMs: Long): ByteArray? {
        val end = eof
        val head = header ?: return null
        if (end != null) {
            val meta = metadata
            if (!complete && meta != null && data.size == end.fileSize.toInt() && have.all { it }) {
                complete = ModularChecksum().also { it.add(0, data) }.value == end.checksum
                check(complete) { "checksum" }
            }
            if (complete && !acknowledged && nowMs >= finishedAt) {
                finishedAt = nowMs + 5_000
                out.add(PduBody.Finished(Condition.NO_ERROR, false, 2))
            }
            if (!complete && nowMs >= nakAt) {
                nakAt = nowMs + 10_000
                grow(end.fileSize.toInt())
                nak(end.fileSize)
            }
        }
        return out.removeFirstOrNull()?.let { Pdu(head, it).encode() }
    }

    private fun nak(size: Long) {
        val gaps = ArrayList<SegmentRequest>()
        if (metadata == null) gaps.add(SegmentRequest(0, 0))
        var i = 0
        while (i < have.size) {
            if (have[i]) {
                i++
                continue
            }
            val from = i
            while (i < have.size && !have[i]) i++
            gaps.add(SegmentRequest(from.toLong(), i.toLong()))
        }
        var start = 0L
        val parts = gaps.chunked(10)
        parts.forEachIndexed { n, part ->
            val end = if (n == parts.lastIndex) size else part.last().end
            out.add(PduBody.Nak(start, end, part))
            start = end
        }
    }
}
