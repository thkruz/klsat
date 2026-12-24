package space.klsat.core.files

import space.klsat.core.link.Crc16
import java.io.ByteArrayOutputStream

/** Condition codes (727.0 table 5-5). */
object Condition {
    const val NO_ERROR = 0
    const val ACK_LIMIT = 1
    const val KEEP_ALIVE_LIMIT = 2
    const val INVALID_TRANSMISSION_MODE = 3
    const val FILESTORE_REJECTION = 4
    const val CHECKSUM_FAILURE = 5
    const val FILE_SIZE_ERROR = 6
    const val NAK_LIMIT = 7
    const val INACTIVITY = 8
    const val INVALID_FILE_STRUCTURE = 9
    const val CHECK_LIMIT = 10
    const val UNSUPPORTED_CHECKSUM = 11
    const val SUSPEND_REQUEST = 14
    const val CANCEL_REQUEST = 15
}

/** Directive codes (727.0 table 5-4). */
object Directive {
    const val EOF = 4
    const val FINISHED = 5
    const val ACK = 6
    const val METADATA = 7
    const val NAK = 8
    const val PROMPT = 9
    const val KEEP_ALIVE = 12
}

/** Transaction status of an ACK (727.0 5.2.4). */
object TransactionStatus { const val UNDEFINED = 0; const val ACTIVE = 1; const val TERMINATED = 2; const val UNRECOGNIZED = 3 }

/** TLV types (727.0 5.4). */
object TlvType {
    const val FILESTORE_REQUEST = 0
    const val FILESTORE_RESPONSE = 1
    const val MESSAGE_TO_USER = 2
    const val FAULT_HANDLER_OVERRIDE = 4
    const val FLOW_LABEL = 5
    const val ENTITY_ID = 6
}

/** The fixed PDU header (727.0 table 5-1). Eight-octet IDs and numbers are kept as their bit patterns. */
data class PduHeader(
    val sourceId: Long,
    val sequence: Long,
    val destinationId: Long,
    val toSender: Boolean = false,
    val unacknowledged: Boolean = false,
    val crc: Boolean = false,
    val largeFile: Boolean = false,
    val segmentationControl: Boolean = false,
    val entityIdLength: Int = 2,
    val sequenceLength: Int = 4,
)

class Tlv(val type: Int, val value: ByteArray)

/** A gap a receiver asks for; zero to zero stands for the Metadata (727.0 5.2.6). [end] is after the last octet. */
data class SegmentRequest(val start: Long, val end: Long)

sealed class PduBody {
    class Metadata(
        val fileSize: Long,
        val sourceName: ByteArray,
        val destinationName: ByteArray,
        val closureRequested: Boolean = false,
        val checksumType: Int = ChecksumType.MODULAR,
        val options: List<Tlv> = emptyList(),
    ) : PduBody()

    /** [data] is the octets from [from], [length] long. [recordState] is null without segment metadata. */
    class FileData(
        val offset: Long,
        val data: ByteArray,
        val from: Int = 0,
        val length: Int = data.size - from,
        val recordState: Int? = null,
        val segmentMetadata: ByteArray = ByteArray(0),
    ) : PduBody()

    class Eof(val condition: Int, val checksum: Long, val fileSize: Long, val faultLocation: Long? = null) : PduBody()

    class Finished(
        val condition: Int,
        val incomplete: Boolean,
        val fileStatus: Int,
        val filestoreResponses: List<ByteArray> = emptyList(),
        val faultLocation: Long? = null,
    ) : PduBody()

    /** [directive] is EOF or FINISHED, the PDU being acknowledged. */
    class Ack(val directive: Int, val condition: Int, val status: Int) : PduBody()

    class Nak(val scopeStart: Long, val scopeEnd: Long, val requests: List<SegmentRequest>) : PduBody()

    class Prompt(val keepAlive: Boolean) : PduBody()

    class KeepAlive(val progress: Long) : PduBody()
}

class Pdu(val header: PduHeader, val body: PduBody) {
    /** Throws IllegalArgumentException for values that the header cannot carry: a mistake of the caller. */
    fun encode(): ByteArray {
        val h = header
        require(h.entityIdLength in 1..8 && h.sequenceLength in 1..8) { "ID length" }
        val field = Writer(h.largeFile)
        writeBody(field)
        val data = field.out
        val length = data.size() + if (h.crc) 2 else 0
        require(length <= 0xFFFF) { "PDU too long" }

        val out = Writer(h.largeFile)
        out.u8(
            (1 shl 5) or bit(body is PduBody.FileData, 0x10) or bit(h.toSender, 0x08) or
                bit(h.unacknowledged, 0x04) or bit(h.crc, 0x02) or bit(h.largeFile, 0x01)
        )
        out.uint(length.toLong(), 2)
        val segmented = (body as? PduBody.FileData)?.recordState != null
        out.u8(bit(h.segmentationControl, 0x80) or ((h.entityIdLength - 1) shl 4) or bit(segmented, 0x08) or (h.sequenceLength - 1))
        out.id(h.sourceId, h.entityIdLength)
        out.id(h.sequence, h.sequenceLength)
        out.id(h.destinationId, h.entityIdLength)
        data.writeTo(out.out)
        if (h.crc) {
            val sofar = out.out.toByteArray()
            out.uint(Crc16.compute(sofar).toLong(), 2)
        }
        return out.out.toByteArray()
    }

    private fun writeBody(w: Writer) {
        when (val b = body) {
            is PduBody.FileData -> {
                b.recordState?.let {
                    require(it in 0..3 && b.segmentMetadata.size <= 63) { "segment metadata" }
                    w.u8((it shl 6) or b.segmentMetadata.size)
                    w.bytes(b.segmentMetadata)
                }
                w.fss(b.offset)
                w.out.write(b.data, b.from, b.length)
            }
            is PduBody.Eof -> {
                w.u8(Directive.EOF)
                w.u8(b.condition shl 4)
                w.uint(b.checksum, 4)
                w.fss(b.fileSize)
                b.faultLocation?.let { w.entity(it, header.entityIdLength) }
            }
            is PduBody.Finished -> {
                w.u8(Directive.FINISHED)
                w.u8((b.condition shl 4) or bit(b.incomplete, 0x04) or (b.fileStatus and 3))
                b.filestoreResponses.forEach { w.tlv(TlvType.FILESTORE_RESPONSE, it) }
                b.faultLocation?.let { w.entity(it, header.entityIdLength) }
            }
            is PduBody.Ack -> {
                w.u8(Directive.ACK)
                // The subtype is 1 for Finished and 0 otherwise (table 5-8).
                w.u8((b.directive shl 4) or bit(b.directive == Directive.FINISHED, 0x01))
                w.u8((b.condition shl 4) or (b.status and 3))
            }
            is PduBody.Metadata -> {
                w.u8(Directive.METADATA)
                w.u8(bit(b.closureRequested, 0x40) or (b.checksumType and 0x0F))
                w.fss(b.fileSize)
                w.lv(b.sourceName)
                w.lv(b.destinationName)
                b.options.forEach { w.tlv(it.type, it.value) }
            }
            is PduBody.Nak -> {
                w.u8(Directive.NAK)
                w.fss(b.scopeStart)
                w.fss(b.scopeEnd)
                b.requests.forEach { w.fss(it.start); w.fss(it.end) }
            }
            is PduBody.Prompt -> {
                w.u8(Directive.PROMPT)
                w.u8(bit(b.keepAlive, 0x80))
            }
            is PduBody.KeepAlive -> {
                w.u8(Directive.KEEP_ALIVE)
                w.fss(b.progress)
            }
        }
    }

    companion object {
        /** More TLVs than this in one PDU are refused. */
        private const val MAX_TLVS = 256

        /**
         * Null for anything that is not exactly one well-formed PDU, including a wrong CRC (727.0 4.1.2). File sizes and
         * offsets from 2^63 up are refused. A File Data PDU's data points into [bytes].
         */
        fun decode(bytes: ByteArray): Pdu? = try {
            parse(bytes)
        } catch (_: Malformed) {
            null
        }

        private fun parse(bytes: ByteArray): Pdu {
            val head = Reader(bytes, 0, bytes.size, false)
            val first = head.u8()
            check(first ushr 5 == 1)
            val length = head.uint(2).toInt()
            val fourth = head.u8()
            val idLength = ((fourth ushr 4) and 7) + 1
            val sequenceLength = (fourth and 7) + 1
            val source = head.uint(idLength)
            val sequence = head.uint(sequenceLength)
            val destination = head.uint(idLength)
            check(head.left == length)
            var end = bytes.size
            val crc = first and 0x02 != 0
            if (crc) {
                check(length >= 2)
                end -= 2
                val stated = ((bytes[end].toInt() and 0xFF) shl 8) or (bytes[end + 1].toInt() and 0xFF)
                check(Crc16.compute(bytes, 0, end) == stated)
            }
            val header = PduHeader(
                source, sequence, destination,
                toSender = first and 0x08 != 0,
                unacknowledged = first and 0x04 != 0,
                crc = crc,
                largeFile = first and 0x01 != 0,
                segmentationControl = fourth and 0x80 != 0,
                entityIdLength = idLength,
                sequenceLength = sequenceLength,
            )
            val r = Reader(bytes, head.at, end, header.largeFile)
            val body = if (first and 0x10 != 0) fileData(r, fourth and 0x08 != 0) else directive(r)
            check(r.left == 0)
            return Pdu(header, body)
        }

        private fun fileData(r: Reader, segmented: Boolean): PduBody {
            var state: Int? = null
            var metadata = ByteArray(0)
            if (segmented) {
                val octet = r.u8()
                state = octet ushr 6
                metadata = r.bytes(octet and 0x3F)
            }
            val offset = r.fss()
            val from = r.at
            val length = r.left
            r.skip(length)
            check(offset + length >= 0)
            return PduBody.FileData(offset, r.all, from, length, state, metadata)
        }

        private fun directive(r: Reader): PduBody = when (r.u8()) {
            Directive.EOF -> {
                val condition = r.u8() ushr 4
                val checksum = r.uint(4)
                val size = r.fss()
                PduBody.Eof(condition, checksum, size, if (r.left > 0) r.entity() else null)
            }
            Directive.FINISHED -> {
                val octet = r.u8()
                val responses = ArrayList<ByteArray>()
                var location: Long? = null
                while (r.left > 0) {
                    if (r.peek() == TlvType.ENTITY_ID) {
                        location = r.entity()
                        break
                    }
                    check(responses.size < MAX_TLVS)
                    val tlv = r.tlv()
                    check(tlv.type == TlvType.FILESTORE_RESPONSE)
                    responses.add(tlv.value)
                }
                PduBody.Finished(octet ushr 4, octet and 0x04 != 0, octet and 3, responses, location)
            }
            Directive.ACK -> {
                val acknowledged = r.u8() ushr 4
                check(acknowledged == Directive.EOF || acknowledged == Directive.FINISHED)
                val octet = r.u8()
                PduBody.Ack(acknowledged, octet ushr 4, octet and 3)
            }
            Directive.METADATA -> {
                val octet = r.u8()
                val size = r.fss()
                val source = r.bytes(r.u8())
                val destination = r.bytes(r.u8())
                val options = ArrayList<Tlv>()
                while (r.left > 0) {
                    check(options.size < MAX_TLVS)
                    options.add(r.tlv())
                }
                PduBody.Metadata(size, source, destination, octet and 0x40 != 0, octet and 0x0F, options)
            }
            Directive.NAK -> {
                val start = r.fss()
                val end = r.fss()
                val requests = ArrayList<SegmentRequest>()
                while (r.left > 0) requests.add(SegmentRequest(r.fss(), r.fss()))
                PduBody.Nak(start, end, requests)
            }
            Directive.PROMPT -> PduBody.Prompt(r.u8() and 0x80 != 0)
            Directive.KEEP_ALIVE -> PduBody.KeepAlive(r.fss())
            else -> throw Malformed()
        }

        private fun check(ok: Boolean) {
            if (!ok) throw Malformed()
        }

        private fun bit(set: Boolean, mask: Int) = if (set) mask else 0
    }
}

private class Malformed : RuntimeException()

/** Reads [all] from [at] up to [end]; every read past the end is Malformed. */
private class Reader(val all: ByteArray, var at: Int, private val end: Int, private val large: Boolean) {
    val left get() = end - at

    fun skip(n: Int) {
        if (n > left) throw Malformed()
        at += n
    }

    fun peek(): Int = if (left > 0) all[at].toInt() and 0xFF else throw Malformed()
    fun u8(): Int = peek().also { at++ }
    fun uint(octets: Int): Long {
        var v = 0L
        repeat(octets) { v = (v shl 8) or u8().toLong() }
        return v
    }

    /** A file size sensitive value (727.0 5.1.10). */
    fun fss(): Long = uint(if (large) 8 else 4).also { if (it < 0) throw Malformed() }

    fun bytes(n: Int): ByteArray {
        val from = at
        skip(n)
        return all.copyOfRange(from, at)
    }

    fun tlv(): Tlv {
        val type = u8()
        return Tlv(type, bytes(u8()))
    }

    fun entity(): Long {
        if (u8() != TlvType.ENTITY_ID) throw Malformed()
        val n = u8()
        if (n !in 1..8) throw Malformed()
        return uint(n)
    }
}

private class Writer(private val large: Boolean) {
    val out = ByteArrayOutputStream()

    fun u8(v: Int) = out.write(v)
    fun bytes(b: ByteArray) = out.write(b, 0, b.size)

    fun uint(v: Long, octets: Int) {
        require(octets == 8 || v ushr (8 * octets) == 0L) { "value does not fit in $octets octets" }
        for (i in octets - 1 downTo 0) u8((v ushr (8 * i)).toInt())
    }

    fun id(v: Long, octets: Int) = uint(v, octets)
    fun fss(v: Long) = uint(v, if (large) 8 else 4)

    fun lv(b: ByteArray) {
        require(b.size <= 255) { "value too long" }
        u8(b.size)
        bytes(b)
    }

    fun tlv(type: Int, value: ByteArray) {
        u8(type)
        lv(value)
    }

    fun entity(id: Long, octets: Int) {
        u8(TlvType.ENTITY_ID)
        u8(octets)
        id(id, octets)
    }
}
