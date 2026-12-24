package space.klsat.core.link

/** What a secured virtual channel puts around and into its frame data field. */
class Protected(val header: ByteArray, val data: ByteArray, val trailer: ByteArray)

/** The security layer's hook (355.0). Lengths are 0 and 0 for a virtual channel without a Security Association. */
interface TmSecurity {
    fun headerLength(vc: Int): Int
    fun trailerLength(vc: Int): Int
    /** Only called when one of the lengths is not 0. [data] comes back with the same length. */
    fun protect(vc: Int, primaryHeader: ByteArray, data: ByteArray): Protected
}

/** Counts that outlive a restart of the channel. */
data class TmCounts(val master: Int, val virtual: Map<Int, Int>, val idlePackets: Int)

/**
 * Sender for one master channel of TM Transfer Frames (132.0): fixed length, FECF and OCF on every frame,
 * no secondary header. Virtual channels 0 to 2 carry space packets, 7 carries only idle data.
 */
class TmChannel(
    private val scid: Int,
    /** The 4 octets of the Operational Control Field, asked once for each frame. */
    private val ocf: () -> ByteArray,
    private val security: TmSecurity? = null,
) {
    private class Channel {
        var count = 0
        var pending = ByteArray(0)
        /** Offsets in [pending] where a packet starts. */
        val starts = ArrayList<Int>()
        /** How much of [pending], from its start, is more than idle packet. */
        var real = 0

        fun add(packet: ByteArray) {
            starts.add(pending.size)
            pending += packet
        }

        fun clear() {
            pending = ByteArray(0); starts.clear(); real = 0
        }
    }

    private val channels = PACKET_VCS.associateWith { Channel() }
    private var masterCount = 0
    private var idleCount = 0
    private var idleFrameCount = 0
    /** State of the OID data generator: started once, never restarted (132.0 4.1.4.6.2.1). Bit 0 is next out. */
    private var noise = -1

    init { require(scid in 0..1023) { "spacecraft ID $scid" } }

    private fun channel(vc: Int) = requireNotNull(channels[vc]) { "virtual channel $vc carries no packets" }

    private fun capacity(vc: Int) =
        LENGTH - HEADER - OCF - FECF - (security?.let { it.headerLength(vc) + it.trailerLength(vc) } ?: 0)

    /** Queues one whole space packet and returns the frames that are now full. */
    fun send(vc: Int, packet: ByteArray): List<ByteArray> {
        queue(vc, packet)
        return full(vc, channel(vc))
    }

    /** Queues one whole space packet for [take]. */
    fun queue(vc: Int, packet: ByteArray) {
        val c = channel(vc)
        require(packet.size >= MIN_PACKET) { "not a space packet" }
        c.add(packet)
        c.real = c.pending.size
    }

    /** Octets that wait, without the idle packet at their end. */
    fun waiting(vc: Int): Int = channel(vc).real

    /** Whether what waits is enough for a frame without fill. */
    fun hasFrame(vc: Int): Boolean = waiting(vc) >= capacity(vc)

    /** The next frame, with an idle packet where the queue does not fill it. The rest of the queue stays. */
    fun take(vc: Int): ByteArray {
        val c = channel(vc)
        val capacity = capacity(vc)
        if (c.pending.size < capacity) c.add(idlePacket(maxOf(capacity - c.pending.size, MIN_PACKET)))
        return next(vc, c, capacity)
    }

    /**
     * Releases what is queued, the rest of the last frame as an idle packet. Where fewer than 7 octets are left,
     * the shortest idle packet runs over into the next frame of the channel (132.0 4.2.2.5), and stays queued.
     * With [force] a frame comes out even when nothing is queued, for its control word.
     */
    fun flush(vc: Int, force: Boolean = false): List<ByteArray> {
        val c = channel(vc)
        if (c.real == 0 && !force) return emptyList()
        val capacity = capacity(vc)
        val used = c.pending.size % capacity
        if (used != 0 || c.pending.isEmpty()) c.add(idlePacket(maxOf(capacity - used, MIN_PACKET)))
        return full(vc, c)
    }

    /** An Only Idle Data frame on virtual channel 7, which has no security (355.0 4.2.2.2.3). */
    fun idle(): ByteArray {
        val data = ByteArray(LENGTH - HEADER - OCF - FECF) { nextNoise() }
        return frame(IDLE_VC, idleFrameCount, FHP_IDLE, ByteArray(0), data, ByteArray(0))
            .also { idleFrameCount = (idleFrameCount + 1) and 0xFF }
    }

    /** Forgets queued packets and parts of packets, for when the transmitter stops. Counts stay. */
    fun drop() = channels.values.forEach { it.clear() }

    fun snapshot() = TmCounts(
        masterCount, channels.mapValues { it.value.count } + (IDLE_VC to idleFrameCount), idleCount,
    )

    fun restore(counts: TmCounts) {
        masterCount = counts.master and 0xFF
        for ((vc, c) in channels) c.count = (counts.virtual[vc] ?: 0) and 0xFF
        idleFrameCount = (counts.virtual[IDLE_VC] ?: 0) and 0xFF
        idleCount = counts.idlePackets and 0x3FFF
    }

    private fun full(vc: Int, c: Channel): List<ByteArray> {
        val frames = ArrayList<ByteArray>()
        while (c.pending.size >= capacity(vc)) frames.add(next(vc, c, capacity(vc)))
        return frames
    }

    private fun next(vc: Int, c: Channel, capacity: Int): ByteArray {
        val first = c.starts.firstOrNull()?.takeIf { it < capacity } ?: FHP_NONE
        var data = c.pending.copyOf(capacity)
        var header = ByteArray(0)
        var trailer = ByteArray(0)
        val headerLength = security?.headerLength(vc) ?: 0
        val trailerLength = security?.trailerLength(vc) ?: 0
        if (headerLength + trailerLength > 0) {
            val p = security!!.protect(vc, primaryHeader(vc, c.count, first), data)
            require(p.header.size == headerLength && p.trailer.size == trailerLength && p.data.size == capacity) {
                "security changed a field length"
            }
            header = p.header; data = p.data; trailer = p.trailer
        }
        val out = frame(vc, c.count, first, header, data, trailer)
        c.count = (c.count + 1) and 0xFF
        c.pending = c.pending.copyOfRange(capacity, c.pending.size)
        c.starts.removeAll { it < capacity }
        c.starts.replaceAll { it - capacity }
        c.real = maxOf(0, c.real - capacity)
        return out
    }

    /** 132.0 4.1.2: version 00, OCF flag 1; no secondary header, synchronous, segment length ID 11. */
    private fun primaryHeader(vc: Int, vcCount: Int, firstHeader: Int): ByteArray {
        val id = (scid shl 4) or (vc shl 1) or 1
        val status = (0b11 shl 11) or firstHeader
        return byteArrayOf(
            (id ushr 8).toByte(), id.toByte(), masterCount.toByte(), vcCount.toByte(),
            (status ushr 8).toByte(), status.toByte(),
        )
    }

    private fun frame(vc: Int, vcCount: Int, firstHeader: Int, secHeader: ByteArray, data: ByteArray, trailer: ByteArray): ByteArray {
        val control = ocf()
        require(control.size == OCF) { "the OCF has 4 octets" }
        val out = (primaryHeader(vc, vcCount, firstHeader) + secHeader + data + trailer + control).copyOf(LENGTH)
        val crc = Crc16.compute(out, 0, LENGTH - FECF)
        out[LENGTH - 2] = (crc ushr 8).toByte()
        out[LENGTH - 1] = crc.toByte()
        masterCount = (masterCount + 1) and 0xFF
        return out
    }

    /** 133.0 4.1: APID all ones, no secondary header, unsegmented. The data pattern is free (4.1.4.3.4). */
    private fun idlePacket(length: Int): ByteArray {
        val p = ByteArray(length) { 0x55 }
        val sequence = 0xC000 or idleCount
        idleCount = (idleCount + 1) and 0x3FFF
        byteArrayOf(
            0x07, 0xFF.toByte(), (sequence ushr 8).toByte(), sequence.toByte(),
            ((length - 7) ushr 8).toByte(), (length - 7).toByte(),
        ).copyInto(p)
        return p
    }

    /** s[n+32] = s[n+31] + s[n+30] + s[n+10] + s[n], the Fibonacci form of D0+D1+D2+D22+D32 (132.0 annex D). */
    private fun nextNoise(): Byte {
        var v = 0
        repeat(8) {
            v = (v shl 1) or (noise and 1)
            val next = ((noise ushr 31) xor (noise ushr 30) xor (noise ushr 10) xor noise) and 1
            noise = (noise ushr 1) or (next shl 31)
        }
        return v.toByte()
    }

    companion object {
        const val LENGTH = 1115
        const val IDLE_VC = 7
        val PACKET_VCS = listOf(0, 1, 2)
        private const val HEADER = 6
        private const val OCF = 4
        private const val FECF = 2
        private const val MIN_PACKET = 7
        private const val FHP_NONE = 0x7FF
        private const val FHP_IDLE = 0x7FE
    }
}
