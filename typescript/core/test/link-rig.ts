import { concat, equalBytes, toHex, uint, uintBig } from '../src/bytes.ts';
import { decodePacket, encodePacket } from '../src/codec.ts';
import type { Decoded, Verification } from '../src/codec.ts';
import { FlightCore } from '../src/flight-core.ts';
import type { FlightConfig, FlightHost } from '../src/flight-core.ts';
import { crc16, rsEncode, tmRandomize } from '../src/link/coding.ts';
import { gcmOpen } from '../src/link/security/crypto.ts';
import type { SpaceLinkConfig } from '../src/link/space-link.ts';
import { MemoryImageStore } from '../src/providers.ts';
import { MemoryStore } from '../src/store.ts';
import type { KeyValueStore } from '../src/store.ts';
import { closed, encodeCltu, KEY_IDS, SCID, tcFrame, testKey, testKeys, u16 } from './ground.ts';
import { FakeCamera, FakeClock } from './harness.ts';
import type { Of } from './harness.ts';

/** One received transfer frame. */
export interface Received { vc: number; mc: number; vcCount: number; ocf: Uint8Array; iv: number | null; data: Uint8Array }
const isFsr = (f: Received): boolean => (f.ocf[0] & 0x80) !== 0;
const need = (ok: boolean, what: string): void => { if (!ok) throw new Error(`the ground found a bad frame: ${what}`); };

/** The ground's end of the link, written for the tests from the books and the design. */
export class TestGround {
  readonly keys = new Map<number, Uint8Array>();
  /** Key of each SPI. */
  readonly sas = new Map([[1, 128], [2, 129], [4, 130], [17, 131], [18, 132], [19, 133]]);
  readonly lastTc = new Map<number, number>();
  vs = 0;
  /** Frames may get lost. Otherwise a jump in a frame count is an error. */
  gaps = false;
  nextId = 100;
  frames: Received[] = [];
  readonly packets: Decoded[] = [];
  /** Virtual channel of each entry of [packets]. */
  readonly channels: number[] = [];
  readonly scid: number;
  private bd = 0;
  private readonly partial = new Map<number, Uint8Array>();
  constructor(scid = SCID, key: (id: number) => Uint8Array = testKey) { this.scid = scid; for (const id of KEY_IDS) this.keys.set(id, key(id)); }

  get clcw(): Uint8Array { return this.frames.findLast((f) => !isFsr(f))!.ocf; }
  get lockout(): boolean { return (this.clcw[2] & 0x20) !== 0; }
  get retransmit(): boolean { return (this.clcw[2] & 0x08) !== 0; }
  get reportValue(): number { return this.clcw[3]; }
  get farmB(): number { return (this.clcw[2] >>> 1) & 3; }
  get fsr(): Uint8Array { return this.frames.findLast(isFsr)!.ocf; }
  /** Alarm, bad sequence number, bad MAC, bad SA. */
  get fsrFlags(): string { return (this.fsr[0] & 15).toString(2).padStart(4, '0'); }
  get fsrSpi(): number { return uint(this.fsr, 1, 2); }
  frameKinds(): { clcw: boolean; fsr: boolean } { return { clcw: this.frames.some((f) => !isFsr(f)), fsr: this.frames.some(isFsr) }; }

  /** The keys of [testKeys] with the same offset. */
  useKeys(offset: number): void { for (const id of KEY_IDS) this.keys.set(id, testKey(id + offset)); }
  /** Goes on where [other] is, like a ground with a state file. */
  takeNumbers(other: TestGround): this { for (const [k, v] of other.lastTc) this.lastTc.set(k, v); this.vs = other.vs; return this; }

  frame(data: Uint8Array, spi: number, o: { vc?: number; map?: number; bypass?: boolean; flags?: number; ns?: number; number?: number; key?: Uint8Array } = {}): Uint8Array {
    let { ns, number } = o;
    if (ns === undefined) { if (o.bypass) ns = this.bd++ & 0xff; else { ns = this.vs; this.vs = (this.vs + 1) & 0xff; } }
    if (number === undefined) { number = (this.lastTc.get(spi) ?? 0) + 1; this.lastTc.set(spi, number); }
    return closed(tcFrame({ ...o, scid: this.scid, spi, data, ns, number, key: o.key ?? this.keys.get(this.sas.get(spi) ?? 128)! }));
  }
  private control(data: number[]): Uint8Array {
    return encodeCltu(closed(Uint8Array.of(0x30 | (this.scid >>> 8), this.scid & 0xff, 0, 5 + data.length + 2 - 1, 0, ...data)));
  }
  unlock(): Uint8Array { return this.control([0]); }
  setVr(v: number): Uint8Array { this.vs = v; return this.control([0x82, 0, v]); }
  ad(packet: Uint8Array): Uint8Array { return encodeCltu(this.frame(packet, 1)); }
  expedited(packet: Uint8Array): Uint8Array { return encodeCltu(this.frame(packet, 4, { vc: 1, bypass: true })); }
  security(pdu: Uint8Array): Uint8Array { return encodeCltu(this.frame(this.securityPacket(pdu), 2, { map: 1 })); }
  /** A command packet with APID 12 and no secondary header. */
  securityPacket(pdu: Uint8Array): Uint8Array { return concat(u16(0x100c), u16(0xc000), u16(pdu.length - 1), pdu); }

  receive(cadu: Uint8Array): void {
    need(cadu.length === 1279 && toHex(cadu.slice(0, 4)) === '1acffc1d', 'CADU');
    const block = tmRandomize(cadu.slice(4)), f = block.slice(0, 1115);
    need(equalBytes(rsEncode(f), block), 'Reed-Solomon');
    need(crc16(f) === 0, 'CRC'); need((f[0] << 4 | f[1] >>> 4) === this.scid, 'spacecraft ID');
    const vc = (f[1] >>> 1) & 7, fhp = ((f[4] & 7) << 8) | f[5], last = this.frames.at(-1), lastVc = this.frames.findLast((x) => x.vc === vc);
    // Frames were lost on the way, so an open packet cannot be completed.
    if (this.gaps) { if (lastVc && ((lastVc.vcCount + 1) & 0xff) !== f[3]) this.partial.delete(vc); }
    else {
      need(!last || ((last.mc + 1) & 0xff) === f[2], `master channel count ${last?.mc} to ${f[2]}`);
      need(!lastVc || ((lastVc.vcCount + 1) & 0xff) === f[3], `count of VC ${vc}`);
    }
    const head = { vc, mc: f[2], vcCount: f[3], ocf: f.slice(1109, 1113) };
    if (vc === 7) { need(fhp === 0x7fe, 'idle pointer'); this.frames.push({ ...head, iv: null, data: f.slice(6, 1109) }); return; }
    const spi = uint(f, 6, 2), aad = concat([0, f[1] & 0x0e, 0, 0, 0, 0], u16(spi), new Uint8Array(12));
    const data = gcmOpen(this.keys.get(this.sas.get(spi)!)!, f.slice(8, 20), f.slice(20, 1109), aad);
    need(data !== null, `MAC of VC ${vc}`);
    this.unpack(vc, fhp, data!);
    this.frames.push({ ...head, iv: Number(uintBig(f, 12, 8)), data: data! });
  }

  private unpack(vc: number, fhp: number, data: Uint8Array): void {
    const before = this.partial.get(vc);
    this.partial.delete(vc);
    if (!before && fhp === 0x7ff) return;
    let buffer = before ? concat(before, data) : data.slice(fhp);
    while (buffer.length >= 6) {
      const length = 7 + uint(buffer, 4, 2);
      if (buffer.length < length) break;
      if ((buffer[0] & 7) !== 7 || buffer[1] !== 0xff) { this.packets.push(decodePacket(buffer.slice(0, length))); this.channels.push(vc); }
      buffer = buffer.slice(length);
    }
    if (buffer.length) this.partial.set(vc, buffer);
  }
  /** The craft dropped its open packets, or the connection is new. */
  forgetParts(): void { this.partial.clear(); }
}

export interface LinkRigOptions {
  /** Null for a craft without the link. */
  link?: SpaceLinkConfig | null;
  store?: KeyValueStore; camera?: FakeCamera; config?: Partial<FlightConfig>; images?: MemoryImageStore; ground?: TestGround;
  clock?: FakeClock; host?: Partial<FlightHost>;
}
/** The simulator's link takes a reset, the phone's does not. */
export const simLink = (): SpaceLinkConfig => ({ scid: SCID, keys: testKeys(), allowReset: true });
export const phoneLink = (): SpaceLinkConfig => ({ scid: SCID, keys: testKeys() });

/** A core with the link, its sink and a ground. */
export class LinkRig {
  readonly clock: FakeClock;
  texts: string[] = [];
  /** Binary messages that are no CADU. */
  readonly plain: Decoded[] = [];
  readonly log: string[] = [];
  /** Binary messages that do not arrive. */
  lost: (b: Uint8Array) => boolean = () => false;
  ground: TestGround;
  readonly images: MemoryImageStore;
  readonly core: FlightCore;
  lastId = 0;
  private token: object = {};

  constructor(o: LinkRigOptions = {}) {
    this.clock = o.clock ?? new FakeClock();
    this.ground = o.ground ?? new TestGround();
    this.images = o.images ?? new MemoryImageStore();
    const link = o.link === undefined ? simLink() : o.link;
    this.core = new FlightCore({ ...o.config, ...(link ? { link } : {}) }, {
      clock: this.clock, store: o.store ?? new MemoryStore(), images: this.images, camera: o.camera ?? new FakeCamera(), log: (t) => this.log.push(t), ...o.host,
      sink: {
        sendText: (t) => { this.texts.push(t); },
        sendBinary: (b) => {
          if (this.lost(b)) return;
          if (b.length === 1279 && b[0] === 0x1a) this.ground.receive(b); else this.plain.push(decodePacket(b));
        },
      },
    });
  }

  /** [answer]: what the ground's `paired` says about the link, such as `{ link: 1 }`. */
  connect(answer: object = { link: 1 }): this {
    this.token = {};
    this.core.linkOpened(this.token); this.ground.forgetParts(); this.core.sendHello();
    this.core.onText(JSON.stringify({ type: 'paired', missionId: 'm-1', ...answer }));
    return this;
  }
  disconnect(): void { this.core.linkClosed(this.token); }
  step(ms: number, stepMs = 50): this { for (let t = 0; t < ms; t += stepMs) { this.clock.mono += stepMs; this.core.tick(this.clock.mono); } return this; }

  packet(opcode: number, args: ArrayLike<number> = [], id = this.ground.nextId++): Uint8Array {
    this.lastId = id;
    return encodePacket({ kind: 'command', utcMs: this.clock.utcMs(), commandId: id, opcode, args: Uint8Array.from(args) }, 0);
  }
  send(bytes: Uint8Array): void { this.core.onBinary(bytes); }
  /** Sends on the sequence controlled channel and returns the stages of the answer in frames. */
  command(opcode: number, args: ArrayLike<number> = [], id?: number): number[] { this.send(this.ground.ad(this.packet(opcode, args, id))); this.step(50); return this.stages(); }
  /** SAFE on the expedited channel. */
  safe(): number[] { this.send(this.ground.expedited(this.packet(2, [0]))); this.step(50); return this.stages(); }
  plainCommand(opcode: number, args: ArrayLike<number> = [], id?: number): number[] {
    this.send(this.packet(opcode, args, id)); this.step(50);
    return this.answers(this.plain).map((v) => v.stage);
  }
  /** A key procedure, and its reply. */
  secured(pdu: Uint8Array): string | null {
    const before = this.securityReplies().length;
    this.send(this.ground.security(pdu)); this.step(50);
    return this.securityReplies().slice(before).join() || null;
  }
  securityReplies(): string[] { return this.received('linkSecurityReply').map((p) => toHex(p.pdu)); }
  stages(id = this.lastId): number[] { return this.answers(this.ground.packets, id).map((v) => v.stage); }
  reasons(id = this.lastId): number[] { return this.answers(this.ground.packets, id).map((v) => v.reason); }
  answers(from: Decoded[], id = this.lastId): Verification[] { return from.map((d) => d.packet).filter((p) => p.kind === 'verification' && p.commandId === id) as Verification[]; }
  received<K extends Decoded['packet']['kind']>(kind: K): Of<K>[] { return this.ground.packets.map((d) => d.packet).filter((p) => p.kind === kind) as Of<K>[]; }
  /** The answers to `link_reset`. */
  acks(): any[] { return this.texts.map((t) => JSON.parse(t)).filter((o) => o.type === 'link_reset_ack'); }
  hello(): any { return this.texts.map((t) => JSON.parse(t)).findLast((o) => o.type === 'hello'); }
  get offered(): boolean { return this.hello().capabilities.link !== undefined; }
}
export const connected = (o: LinkRigOptions = {}): LinkRig => new LinkRig(o).connect().step(200);
export const DONE = [1, 2], REFUSED = [3];
