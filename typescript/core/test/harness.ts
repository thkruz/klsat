import { decodePacket, encodePacket, Opcode } from '../src/codec.ts';
import type { Decoded, Packet, Verification } from '../src/codec.ts';
import { FlightCore } from '../src/flight-core.ts';
import type { FlightConfig, FlightHost } from '../src/flight-core.ts';
import { MemoryImageStore } from '../src/providers.ts';
import type { CameraProvider, CaptureResult } from '../src/providers.ts';
import { MemoryStore } from '../src/store.ts';

export const START_MONO = 1_000_000;
export const START_UTC = 1_797_638_400_000;
export class FakeClock {
  mono = START_MONO;
  monoMs(): number { return this.mono; }
  utcMs(): number { return START_UTC + this.mono - START_MONO; }
}

/** [hold] keeps the results until [complete], like a slow camera. */
export class FakeCamera implements CameraProvider {
  shots = 0; fail = false; hold = false; size = 10_000;
  private waiting: ((r: CaptureResult) => void)[] = [];
  picture(): Uint8Array { return Uint8Array.from({ length: this.size }, (_, i) => i * 7); }
  private result(): CaptureResult { return this.fail ? { failure: 'no camera' } : { jpeg: this.picture() }; }
  capture(done: (r: CaptureResult) => void): void { this.shots++; if (this.hold) this.waiting.push(done); else done(this.result()); }
  complete(): void { this.waiting.splice(0).forEach((done) => done(this.result())); }
}

export type Of<K extends Packet['kind']> = Extract<Packet, { kind: K }>;

/** A flight core with a clock that moves only in [step], and all that it sends as plain packets. */
export class Rig {
  readonly clock: FakeClock;
  texts: string[] = [];
  packets: Decoded[] = [];
  readonly logs: string[] = [];
  readonly store: MemoryStore;
  readonly images: MemoryImageStore;
  readonly camera: FakeCamera;
  readonly core: FlightCore;
  private nextId = 1;
  constructor(config: Partial<FlightConfig> = {}, host: Partial<FlightHost> & { clock?: FakeClock; store?: MemoryStore; images?: MemoryImageStore } = {}) {
    this.clock = host.clock ?? new FakeClock();
    this.store = host.store ?? new MemoryStore();
    this.images = host.images ?? new MemoryImageStore();
    this.camera = new FakeCamera();
    this.core = new FlightCore(config, {
      log: (t) => this.logs.push(t), camera: this.camera, ...host, clock: this.clock, store: this.store, images: this.images,
      sink: { sendText: (t) => { this.texts.push(t); }, sendBinary: (b) => { this.packets.push(decodePacket(b)); } },
    });
  }

  step(ms: number, stepMs = 100): void { for (let t = 0; t < ms; t += stepMs) { this.clock.mono += stepMs; this.core.tick(this.clock.mono); } }
  command(opcode: number, args: ArrayLike<number> = [], id = this.nextId++): number {
    this.core.onBinary(encodePacket({ kind: 'command', utcMs: this.clock.utcMs(), commandId: id, opcode, args: Uint8Array.from(args) }, 0));
    return id;
  }
  setMode(m: number): number { return this.command(Opcode.SET_MODE, [m]); }
  schedule(options: ScheduleOptions = {}): void { this.core.onText(scheduleJson(options)); }
  all<K extends Packet['kind']>(kind: K): Of<K>[] { return this.packets.map((d) => d.packet).filter((p) => p.kind === kind) as Of<K>[]; }
  last<K extends Packet['kind']>(kind: K): Of<K> { return this.all(kind).at(-1)!; }
  answers(id: number): Verification[] { return this.all('verification').filter((v) => v.commandId === id); }
  /** Stage and reason of the last answer. */
  result(id: number): number[] { const v = this.answers(id).at(-1)!; return [v.stage, v.reason]; }
  clear(): void { this.texts = []; this.packets = []; }
}

export function overrideArgs(channel: number, value: number, durationS: number): Uint8Array {
  const b = new Uint8Array(7), v = new DataView(b.buffer);
  v.setUint8(0, channel); v.setFloat32(1, value); v.setUint16(5, durationS);
  return b;
}

export interface ScheduleOptions {
  linkMode?: string; rate?: number; validForS?: number; contact?: boolean; sun?: number; events?: [number, string][]; soc?: number; track?: object; keepState?: boolean;
}
export const scheduleJson = ({ linkMode = 'MISSION', rate = 1, validForS = 5400, contact = true, sun = 2, events = [], soc = 80, track, keepState }: ScheduleOptions = {}): string =>
  JSON.stringify({
    type: 'schedule', missionId: 'm-1', linkMode, tle: ['1', '2'], startUtcMs: START_UTC, rate, validForS, initial: { contact, sun },
    events: events.map(([tS, kind]) => ({ tS, kind })), track, keepState,
    power: { capacityWh: 8.7, loadW: { SAFE: 0.8, NOMINAL: 1.6 }, generationSunlitW: 2.4, initialSocPct: soc },
  });
