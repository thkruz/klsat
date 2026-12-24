import { concat } from '../bytes.ts';
import { crc16 } from './coding.ts';

/** What a secured virtual channel puts around and into its frame data field. */
export interface Protected { header: Uint8Array; data: Uint8Array; trailer: Uint8Array }

/** The security layer's hook (355.0). Lengths are 0 and 0 for a virtual channel without a Security Association. */
export interface TmSecurity {
  headerLength(vc: number): number;
  trailerLength(vc: number): number;
  /** Only called when one of the lengths is not 0. The data comes back with the same length. */
  protect(vc: number, primaryHeader: Uint8Array, data: Uint8Array): Protected;
}

/** Counts that outlive a restart of the channel. [virtual] is by virtual channel. */
export interface TmCounts { master: number; virtual: Record<number, number>; idlePackets: number }

export const TM_FRAME_LENGTH = 1115;
export const IDLE_VC = 7;
export const PACKET_VCS = [0, 1, 2] as const;
const HEADER = 6, OCF = 4, FECF = 2, MIN_PACKET = 7, FHP_NONE = 0x7ff, FHP_IDLE = 0x7fe;
const EMPTY = new Uint8Array(0);

class Channel {
  count = 0;
  pending: Uint8Array = EMPTY;
  /** Offsets in [pending] where a packet starts. */
  starts: number[] = [];
  /** How much of [pending], from its start, is more than idle packet. */
  real = 0;

  add(packet: Uint8Array): void { this.starts.push(this.pending.length); this.pending = concat(this.pending, packet); }
  clear(): void { this.pending = EMPTY; this.starts = []; this.real = 0; }
}

/**
 * Sender for one master channel of TM Transfer Frames (132.0): fixed length, FECF and OCF on every frame,
 * no secondary header. Virtual channels 0 to 2 carry space packets, 7 carries only idle data.
 */
export class TmChannel {
  private readonly channels = new Map(PACKET_VCS.map((vc) => [vc as number, new Channel()]));
  private masterCount = 0;
  private idleCount = 0;
  private idleFrameCount = 0;
  /** State of the OID data generator: started once, never restarted (132.0 4.1.4.6.2.1). Bit 0 is next out. */
  private noise = -1;
  private readonly scid: number;
  private readonly ocf: () => Uint8Array;
  private readonly security: TmSecurity | null;

  /** [ocf] gives the 4 octets of the Operational Control Field, asked once for each frame. */
  constructor(scid: number, ocf: () => Uint8Array, security: TmSecurity | null = null) {
    if (scid < 0 || scid > 1023) throw new RangeError(`spacecraft ID ${scid}`);
    this.scid = scid; this.ocf = ocf; this.security = security;
  }

  private channel(vc: number): Channel {
    const c = this.channels.get(vc);
    if (!c) throw new RangeError(`virtual channel ${vc} carries no packets`);
    return c;
  }
  private overhead(vc: number): number { return this.security ? this.security.headerLength(vc) + this.security.trailerLength(vc) : 0; }
  private capacity(vc: number): number { return TM_FRAME_LENGTH - HEADER - OCF - FECF - this.overhead(vc); }

  /** Queues one whole space packet and returns the frames that are now full. */
  send(vc: number, packet: Uint8Array): Uint8Array[] {
    this.queue(vc, packet);
    return this.full(vc, this.channel(vc));
  }

  /** Queues one whole space packet for [take]. */
  queue(vc: number, packet: Uint8Array): void {
    const c = this.channel(vc);
    if (packet.length < MIN_PACKET) throw new RangeError('not a space packet');
    c.add(packet);
    c.real = c.pending.length;
  }
  /** Octets that wait, without the idle packet at their end. */
  waiting(vc: number): number { return this.channel(vc).real; }
  /** Whether what waits is enough for a frame without fill. */
  hasFrame(vc: number): boolean { return this.waiting(vc) >= this.capacity(vc); }

  /** The next frame, with an idle packet where the queue does not fill it. The rest of the queue stays. */
  take(vc: number): Uint8Array {
    const c = this.channel(vc), capacity = this.capacity(vc);
    if (c.pending.length < capacity) c.add(this.idlePacket(Math.max(capacity - c.pending.length, MIN_PACKET)));
    return this.next(vc, c, capacity);
  }

  /**
   * Releases what is queued, the rest of the last frame as an idle packet. Where fewer than 7 octets are left,
   * the shortest idle packet runs over into the next frame of the channel (132.0 4.2.2.5), and stays queued.
   * With [force] a frame comes out even when nothing is queued, for its control word.
   */
  flush(vc: number, force = false): Uint8Array[] {
    const c = this.channel(vc);
    if (c.real === 0 && !force) return [];
    const capacity = this.capacity(vc), used = c.pending.length % capacity;
    if (used !== 0 || c.pending.length === 0) c.add(this.idlePacket(Math.max(capacity - used, MIN_PACKET)));
    return this.full(vc, c);
  }

  /** An Only Idle Data frame on virtual channel 7, which has no security (355.0 4.2.2.2.3). */
  idle(): Uint8Array {
    const data = Uint8Array.from({ length: TM_FRAME_LENGTH - HEADER - OCF - FECF }, () => this.nextNoise());
    const f = this.frame(IDLE_VC, this.idleFrameCount, FHP_IDLE, data);
    this.idleFrameCount = (this.idleFrameCount + 1) & 0xff;
    return f;
  }

  /** Forgets queued packets and parts of packets, for when the transmitter stops. Counts stay. */
  drop(): void { for (const c of this.channels.values()) c.clear(); }

  snapshot(): TmCounts {
    const virtual: Record<number, number> = { [IDLE_VC]: this.idleFrameCount };
    for (const [vc, c] of this.channels) virtual[vc] = c.count;
    return { master: this.masterCount, virtual, idlePackets: this.idleCount };
  }
  restore(counts: TmCounts): void {
    this.masterCount = counts.master & 0xff;
    for (const [vc, c] of this.channels) c.count = (counts.virtual[vc] ?? 0) & 0xff;
    this.idleFrameCount = (counts.virtual[IDLE_VC] ?? 0) & 0xff;
    this.idleCount = counts.idlePackets & 0x3fff;
  }

  private full(vc: number, c: Channel): Uint8Array[] {
    const frames: Uint8Array[] = [];
    while (c.pending.length >= this.capacity(vc)) frames.push(this.next(vc, c, this.capacity(vc)));
    return frames;
  }

  private next(vc: number, c: Channel, capacity: number): Uint8Array {
    const first = c.starts.length > 0 && c.starts[0] < capacity ? c.starts[0] : FHP_NONE;
    let body: Uint8Array = c.pending.slice(0, capacity);
    if (this.security && this.overhead(vc) > 0) {
      const p = this.security.protect(vc, this.primaryHeader(vc, c.count, first), body);
      if (p.header.length !== this.security.headerLength(vc) || p.trailer.length !== this.security.trailerLength(vc) || p.data.length !== capacity) {
        throw new RangeError('security changed a field length');
      }
      body = concat(p.header, p.data, p.trailer);
    }
    const out = this.frame(vc, c.count, first, body);
    c.count = (c.count + 1) & 0xff;
    c.pending = c.pending.slice(capacity);
    c.starts = c.starts.filter((s) => s >= capacity).map((s) => s - capacity);
    c.real = Math.max(0, c.real - capacity);
    return out;
  }

  /** 132.0 4.1.2: version 00, OCF flag 1; no secondary header, synchronous, segment length ID 11. */
  private primaryHeader(vc: number, vcCount: number, firstHeader: number): Uint8Array {
    const id = (this.scid << 4) | (vc << 1) | 1, status = (0b11 << 11) | firstHeader;
    return Uint8Array.of(id >>> 8, id, this.masterCount, vcCount, status >>> 8, status);
  }

  private frame(vc: number, vcCount: number, firstHeader: number, body: Uint8Array): Uint8Array {
    const control = this.ocf();
    if (control.length !== OCF) throw new RangeError('the OCF has 4 octets');
    const out = concat(this.primaryHeader(vc, vcCount, firstHeader), body, control, [0, 0]);
    const crc = crc16(out, TM_FRAME_LENGTH - FECF);
    out[TM_FRAME_LENGTH - 2] = crc >>> 8;
    out[TM_FRAME_LENGTH - 1] = crc;
    this.masterCount = (this.masterCount + 1) & 0xff;
    return out;
  }

  /** 133.0 4.1: APID all ones, no secondary header, unsegmented. The data pattern is free (4.1.4.3.4). */
  private idlePacket(length: number): Uint8Array {
    const p = new Uint8Array(length).fill(0x55), sequence = 0xc000 | this.idleCount;
    this.idleCount = (this.idleCount + 1) & 0x3fff;
    p.set([0x07, 0xff, sequence >>> 8, sequence, (length - 7) >>> 8, length - 7]);
    return p;
  }

  /** s[n+32] = s[n+31] + s[n+30] + s[n+10] + s[n], the Fibonacci form of D0+D1+D2+D22+D32 (132.0 annex D). */
  private nextNoise(): number {
    let v = 0, n = this.noise;
    for (let b = 0; b < 8; b++) {
      v = (v << 1) | (n & 1);
      n = (n >>> 1) | ((((n >>> 31) ^ (n >>> 30) ^ (n >>> 10) ^ n) & 1) << 31);
    }
    this.noise = n;
    return v;
  }
}
