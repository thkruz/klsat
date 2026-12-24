import { hexOrNull, toHex } from './bytes.ts';
import { apidOf, decodePacket, encodePacket } from './codec.ts';
import type { Housekeeping, Sensors } from './codec.ts';

type Recorded = Housekeeping | Sensors;
interface Entry { packet: Recorded; sentAt: number | null; counts: number[] }
type Send = (packet: Recorded) => number;

const WINDOW = 64;
const RESEND_MS = 1000;
const keyOf = (apid: number, count: number): number => (apid << 14) | count;

/**
 * Frames recorded out of contact, oldest first, at most [max] of each kind (the oldest is dropped). With a ground that
 * confirms playback a frame stays here until its confirmation arrives, so a frame lost on the way is sent again.
 */
export class Recorder {
  private readonly max: number;
  private readonly queues: Record<Recorded['kind'], Entry[]> = { housekeeping: [], sensors: [] };
  /** Every sequence count a waiting frame was sent with: a late confirmation of an earlier copy also counts. */
  private readonly sent = new Map<number, Entry>();
  constructor(max: number) { this.max = max; }

  get housekeepingDepth(): number { return this.queues.housekeeping.length; }
  get isEmpty(): boolean { return !this.queues.housekeeping.length && !this.queues.sensors.length; }

  add(packet: Recorded): void {
    const q = this.queues[packet.kind];
    q.push({ packet: { ...packet, playback: true }, sentAt: null, counts: [] });
    while (q.length > this.max) this.forget(q.shift()!);
  }

  /** The waiting frames as packets in hex, which keeps values that JSON has no number for. What is on its way counts as not sent. */
  save(): string[] { return this.all().map((e) => toHex(encodePacket(e.packet, 0))); }
  restore(frames: readonly string[]): void {
    this.queues.housekeeping = []; this.queues.sensors = [];
    this.sent.clear();
    for (const f of frames) {
      const bytes = hexOrNull(f), packet = bytes && decodePacket(bytes).packet;
      if (packet?.kind !== 'housekeeping' && packet?.kind !== 'sensors') throw new Error('bad recorded frame');
      this.add(packet);
    }
  }

  private all(): Entry[] { return [...this.queues.housekeeping, ...this.queues.sensors]; }

  /** Send everything once and forget it, for a ground that does not confirm. What there is no [room] for stays. */
  dump(send: Send, room: () => boolean = () => true): void {
    for (const q of [this.queues.housekeeping, this.queues.sensors]) {
      let sent = 0;
      while (sent < q.length && room()) send(q[sent++].packet);
      for (const e of q.splice(0, sent)) this.forget(e);
    }
  }

  /**
   * Keep up to 64 frames on the way, oldest first, and repeat one that stays unconfirmed for [resendMs]. [send] returns the
   * sequence count. Stops when there is no [room].
   */
  sendWindow(nowMs: number, send: Send, resendMs: number = RESEND_MS, room: () => boolean = () => true): void {
    for (const e of this.all().slice(0, WINDOW)) {
      if (e.sentAt !== null && nowMs - e.sentAt < resendMs) continue;
      if (!room()) return;
      const count = send(e.packet);
      e.sentAt = nowMs;
      e.counts.push(count);
      this.sent.set(keyOf(apidOf(e.packet), count), e);
    }
  }

  confirm(apid: number, count: number): void {
    const e = this.sent.get(keyOf(apid, count));
    if (!e) return;
    this.forget(e);
    const q = this.queues[e.packet.kind];
    q.splice(q.indexOf(e), 1);
  }

  private forget(e: Entry): void {
    for (const c of e.counts) {
      const key = keyOf(apidOf(e.packet), c);
      if (this.sent.get(key) === e) this.sent.delete(key);
    }
  }
}
