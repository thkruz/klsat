package space.klsat.core.files

/** The file being sent. It must not change while its transaction runs. */
interface FileSource {
    val size: Int
    /** Puts [length] octets from [offset] into [into] at [at] and returns how many it put there. */
    fun read(offset: Int, into: ByteArray, at: Int, length: Int): Int
}

/** A file already in memory, read where it is. */
class BytesSource(private val data: ByteArray) : FileSource {
    override val size get() = data.size
    override fun read(offset: Int, into: ByteArray, at: Int, length: Int): Int {
        data.copyInto(into, at, offset, offset + length)
        return length
    }
}

data class SenderConfig(
    /** File octets in one File Data PDU. */
    val segmentSize: Int = 1024,
    val ackTimeoutMs: Long = 5_000,
    /**
     * Repeats of the EOF at the end of the file before the Positive ACK Limit fault. With the timeout this is ten minutes,
     * like [inactivityMs]: the ground cannot answer while only the downlink is out, and a fade shorter than this must not lose the file.
     */
    val ackLimit: Int = 119,
    /** The same for the EOF (cancel), which has no file left to save. */
    val cancelAckLimit: Int = 5,
    val inactivityMs: Long = 600_000,
    val crc: Boolean = false,
    val entityIdLength: Int = 2,
    val sequenceLength: Int = 4,
    val checksumType: Int = ChecksumType.MODULAR,
    /** Gaps waiting to be sent again; the highest are forgotten beyond this, and the receiver asks again. */
    val maxResendRanges: Int = 1024,
    /**
     * Once the whole file has gone out, at most this many file sizes plus [repeatFloor] octets are sent again, then
     * the transaction faults with NAK Limit Reached. Honest loss gets there only above 8 lost PDUs in 9.
     */
    val repeatFiles: Int = 8,
    val repeatFloor: Long = 256 * 1024,
) {
    init {
        require(segmentSize in 1..65_000 && maxResendRanges > 0)
        require(checksumType == ChecksumType.MODULAR || checksumType == ChecksumType.NONE)
    }
}

/**
 * SENDING: Metadata, File Data and EOF are going out. WAITING: the EOF is out and the answer is not in.
 * CANCELING: the EOF (cancel) is going out or waits for its ACK. The rest are ends.
 */
enum class SenderState {
    SENDING, WAITING, CANCELING, COMPLETED, CANCELED, FAILED, ABANDONED;

    val ended get() = this >= COMPLETED
}

/**
 * The sending side of one file transaction (727.0 4.6), class 2 unless [acknowledged] is false. It does no I/O and has
 * no timer of its own: the caller passes the time, takes PDUs from [nextPdu] at the pace of the link and hands in what
 * arrives with [receive]. Timers count only time that is neither frozen (4.12) nor suspended (4.11.2.6). Not thread safe.
 */
class Sender(
    val localId: Long,
    val peerId: Long,
    val sequence: Long,
    val sourceName: String,
    val destinationName: String,
    source: FileSource,
    val options: List<Tlv> = emptyList(),
    val acknowledged: Boolean = true,
    private val config: SenderConfig = SenderConfig(),
) {
    // Refused here, so that no PDU fails to encode later.
    init {
        require(sourceName.toByteArray().size <= 255 && destinationName.toByteArray().size <= 255) { "name too long" }
        require(options.all { it.value.size <= 255 }) { "option too long" }
        require(config.sequenceLength == 8 || sequence ushr (8 * config.sequenceLength) == 0L) { "transaction number" }
    }

    /** Let go at the end of the transaction (4.11.1.1.1). */
    private var file: FileSource? = source
    val size = source.size

    var state = SenderState.SENDING
        private set
    var suspended = false
        private set
    var frozen = false
        private set

    /** Why the transaction was canceled or failed, or the condition of the receiver's Finished. */
    var condition = Condition.NO_ERROR
        private set

    /** File octets sent at least once. */
    var sent = 0
        private set

    /** The reception progress in the last Keep Alive, or null. */
    var peerProgress: Long? = null
        private set

    /** The receiver's Finished, or null. */
    var finished: PduBody.Finished? = null
        private set

    private val checksum = ModularChecksum()
    private var metadataDue = true
    private var metadataAgain = false
    private val resend = Ranges(config.maxResendRanges)
    /** The last file PDU was a repeat, so unsent data goes next. */
    private var repeatedLast = false
    /** Octets sent again since the whole file had gone out. */
    private var repeated = 0L
    /** The acknowledged EOF has been repeated to a silent receiver. */
    private var probed = false

    /** The EOF issued last, kept to be repeated (4.7.1). */
    private var eof: PduBody.Eof? = null
    private var eofDue = false
    private var awaitingAck = false
    private var retries = 0
    private var ackElapsed = 0L
    private var idleElapsed = 0L
    private var lastMs: Long? = null

    private var promptDue: Boolean? = null
    private var ackDue: PduBody.Ack? = null

    /** Gaps now waiting to be sent again. */
    val pendingRanges get() = resend.count

    val hasAck get() = ackDue != null

    /** Runs the timers up to [nowMs] and declares the faults that are due. */
    fun tick(nowMs: Long) {
        val last = lastMs
        lastMs = maxOf(nowMs, last ?: nowMs)
        if (last == null || frozen || suspended || state.ended) return
        val passed = maxOf(0L, nowMs - last)
        if (awaitingAck && !eofDue) {
            ackElapsed += passed
            if (ackElapsed >= config.ackTimeoutMs) {
                if (retries >= if (state == SenderState.CANCELING) config.cancelAckLimit else config.ackLimit) return fault(Condition.ACK_LIMIT)
                retries++
                eofDue = true
            }
        }
        // Nothing is expected from the receiver before the EOF, nor while its requests are being answered (4.10.1).
        if (acknowledged && state == SenderState.WAITING && !metadataAgain && resend.count == 0) {
            idleElapsed += passed
            if (idleElapsed < config.inactivityMs) return
            if (awaitingAck || probed) return fault(Condition.INACTIVITY)
            // Not in the book: the EOF goes once more, in case the receiver restarted from a state without it.
            probed = true
            eofDue = true
            idleElapsed = 0
        }
    }

    /** The next PDU to send, or null if there is none now. */
    fun nextPdu(nowMs: Long): ByteArray? {
        tick(nowMs)
        if (frozen) return null
        // Positive acknowledgments go out even when suspended (4.11.2.5.3).
        ackDue?.let {
            ackDue = null
            return pdu(it)
        }
        if (state.ended || suspended) return null
        val issued = eof
        if (eofDue && issued != null) return sendEof(issued)
        if (metadataDue) {
            metadataDue = false
            return metadata()
        }
        promptDue?.let {
            promptDue = null
            return pdu(PduBody.Prompt(it))
        }
        if (state == SenderState.CANCELING) return null
        if (metadataAgain) {
            metadataAgain = false
            return metadata().also { if (sent >= size) repeated += it.size }
        }
        // While there is unsent data, repeats and new segments take turns.
        if (resend.count > 0 && !(repeatedLast && state == SenderState.SENDING && sent < size)) {
            if (sent >= size && repeated >= config.repeatFiles.toLong() * size + config.repeatFloor) return canceled(Condition.NAK_LIMIT)
            repeatedLast = true
            val start = resend.start()
            val length = resend.take(config.segmentSize)
            if (sent >= size) repeated += length
            return fileData(start, length) ?: rejected()
        }
        if (state != SenderState.SENDING) return null
        if (sent < size) {
            repeatedLast = false
            val length = minOf(config.segmentSize, size - sent)
            return fileData(sent, length, addToChecksum = true)?.also { sent += length } ?: rejected()
        }
        val body = PduBody.Eof(Condition.NO_ERROR, checksumValue(), size.toLong())
        eof = body
        return sendEof(body)
    }

    /** Takes a PDU from the receiver. False if it is not a PDU of this transaction. */
    fun receive(bytes: ByteArray, nowMs: Long): Boolean {
        val pdu = Pdu.decode(bytes) ?: return false
        return receive(pdu, nowMs)
    }

    fun receive(pdu: Pdu, nowMs: Long): Boolean {
        val h = pdu.header
        if (!h.toSender || h.sourceId != localId || h.sequence != sequence || h.destinationId != peerId) return false
        if (h.unacknowledged == acknowledged) return false
        tick(nowMs)
        // Class 1 without closure expects nothing back.
        if (!acknowledged) return true
        idleElapsed = 0
        val body = pdu.body
        if (body is PduBody.Finished) {
            receiveFinished(body)
            return true
        }
        if (state.ended) return true
        when (body) {
            is PduBody.Ack -> receiveAck(body)
            // While canceling, only the positive acknowledgment procedures go on (4.11.2.2.2).
            is PduBody.Nak -> if (state != SenderState.CANCELING) receiveNak(body)
            is PduBody.KeepAlive -> peerProgress = body.progress
            else -> {}
        }
        return true
    }

    private fun receiveFinished(body: PduBody.Finished) {
        // Terminated only once an earlier Finished, or a fault or cancel, has ended the transaction (5.2.4).
        val status = if (state.ended) TransactionStatus.TERMINATED else TransactionStatus.ACTIVE
        ackDue = PduBody.Ack(Directive.FINISHED, body.condition, status)
        if (state.ended || state == SenderState.CANCELING) return
        finished = body
        condition = body.condition
        val good = (body.condition == Condition.NO_ERROR || body.condition == Condition.UNSUPPORTED_CHECKSUM) && !body.incomplete
        end(
            when {
                good -> SenderState.COMPLETED
                body.condition == Condition.CANCEL_REQUEST -> SenderState.CANCELED
                else -> SenderState.FAILED
            }
        )
    }

    private fun receiveAck(body: PduBody.Ack) {
        val issued = eof ?: return
        if (!awaitingAck || body.directive != Directive.EOF || body.condition != issued.condition) return
        awaitingAck = false
        eofDue = false
        if (state == SenderState.CANCELING) end(canceledState())
    }

    /** Queues what was asked for, as far as it has been sent (4.6.4.2.1); the rest is still to go. */
    private fun receiveNak(body: PduBody.Nak) {
        val wanted = ArrayList<IntArray>()
        for (request in body.requests) {
            if (request.start == 0L && request.end == 0L) {
                if (!metadataDue) metadataAgain = true
                continue
            }
            val end = minOf(request.end, sent.toLong())
            if (request.start < end) wanted.add(intArrayOf(request.start.toInt(), end.toInt()))
        }
        resend.addAll(wanted)
    }

    /** Asks the receiver for a NAK sequence, or for a Keep Alive (4.6.4.5, 4.6.5). */
    fun prompt(keepAlive: Boolean) {
        if (acknowledged && !state.ended) promptDue = keepAlive
    }

    /** The link to the receiver is gone: nothing is sent and no timer runs (4.12.2.1). */
    fun freeze(nowMs: Long) {
        tick(nowMs)
        frozen = true
    }

    fun thaw(nowMs: Long) {
        tick(nowMs)
        frozen = false
    }

    fun suspend(nowMs: Long) {
        tick(nowMs)
        if (!state.ended && state != SenderState.CANCELING) suspended = true
    }

    fun resume(nowMs: Long) {
        tick(nowMs)
        suspended = false
    }

    fun cancel(nowMs: Long) {
        tick(nowMs)
        if (!state.ended && state != SenderState.CANCELING) notifyCancel(Condition.CANCEL_REQUEST)
    }

    /** Both default faults here cancel; one during the cancel abandons the transaction (4.8, 4.11.2.2.3). */
    private fun fault(code: Int) {
        if (state == SenderState.CANCELING) end(SenderState.ABANDONED) else notifyCancel(code)
    }

    /** Notice of Cancellation at the sending entity (4.11.2.2). */
    private fun notifyCancel(code: Int) {
        condition = code
        suspended = false
        state = SenderState.CANCELING
        eof = PduBody.Eof(code, checksumValue(), sent.toLong(), localId)
        eofDue = true
        awaitingAck = false
        retries = 0
        metadataDue = false
        metadataAgain = false
        promptDue = null
        resend.clear()
    }

    private fun sendEof(body: PduBody.Eof): ByteArray {
        eofDue = false
        ackElapsed = 0
        val bytes = pdu(body)
        if (acknowledged) {
            if (!awaitingAck && state == SenderState.SENDING) {
                state = SenderState.WAITING
                idleElapsed = 0
            }
            // The repeat to a silent receiver waits for no ACK: the EOF has had one.
            if (!(probed && state == SenderState.WAITING)) awaitingAck = true
        } else {
            end(if (state == SenderState.CANCELING) canceledState() else SenderState.COMPLETED)
        }
        return bytes
    }

    private fun canceledState() = if (condition == Condition.CANCEL_REQUEST) SenderState.CANCELED else SenderState.FAILED

    private fun end(with: SenderState) {
        state = with
        file = null
        suspended = false
        eof = null
        eofDue = false
        awaitingAck = false
        metadataAgain = false
        promptDue = null
        resend.clear()
    }

    private fun checksumValue() = if (config.checksumType == ChecksumType.MODULAR) checksum.value else 0L

    private fun metadata() = pdu(
        PduBody.Metadata(
            size.toLong(), sourceName.toByteArray(Charsets.UTF_8), destinationName.toByteArray(Charsets.UTF_8),
            checksumType = config.checksumType, options = options,
        )
    )

    /** The file cannot be read: filestore rejection, whose default handler cancels (4.8). The EOF (cancel) goes out at once. */
    private fun rejected() = canceled(Condition.FILESTORE_REJECTION)

    private fun canceled(code: Int): ByteArray? {
        fault(code)
        return eof?.let { sendEof(it) }
    }

    /** Null when the source throws or gives less than was asked for. */
    private fun fileData(offset: Int, length: Int, addToChecksum: Boolean = false): ByteArray? {
        val chunk = ByteArray(length)
        val source = checkNotNull(file)
        val got = try { source.read(offset, chunk, 0, length) } catch (_: Exception) { -1 }
        if (got != length) return null
        if (addToChecksum) checksum.add(offset.toLong(), chunk)
        return pdu(PduBody.FileData(offset.toLong(), chunk))
    }

    private fun pdu(body: PduBody) = Pdu(
        PduHeader(
            localId, sequence, peerId, unacknowledged = !acknowledged, crc = config.crc,
            entityIdLength = config.entityIdLength, sequenceLength = config.sequenceLength,
        ),
        body,
    ).encode()
}

/** Disjoint ranges in file order, merged as they come in and never more than [max] of them. */
private class Ranges(private val max: Int) {
    private val list = ArrayList<IntArray>()
    val count get() = list.size

    fun start() = list[0][0]

    /** Merges [more] in with one sort, whatever their number and order. */
    fun addAll(more: List<IntArray>) {
        if (more.isEmpty()) return
        val all = (list + more).sortedBy { it[0] }
        list.clear()
        for (range in all) {
            val last = list.lastOrNull()
            if (last != null && range[0] <= last[1]) last[1] = maxOf(last[1], range[1])
            else if (list.size < max) list.add(range)
            else break
        }
    }

    /** Removes up to [limit] octets from the front of the first range and says how many. */
    fun take(limit: Int): Int {
        val first = list[0]
        val length = minOf(limit, first[1] - first[0])
        first[0] += length
        if (first[0] == first[1]) list.removeAt(0)
        return length
    }

    fun clear() = list.clear()
}
