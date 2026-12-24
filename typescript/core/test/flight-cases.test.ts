import { readFileSync } from 'node:fs';
import { describe, expect, it } from 'vitest';
import { hex, toHex } from '../src/bytes.ts';
import { decodePacket, encodePacket } from '../src/codec.ts';
import type { Packet } from '../src/codec.ts';
import { CHANNEL_IDS, FlightCore } from '../src/flight-core.ts';
import type { LowBatteryRule } from '../src/flight-core.ts';
import { MemoryImageStore } from '../src/providers.ts';
import type { BatterySample, CaptureResult } from '../src/providers.ts';
import { MemoryStore } from '../src/store.ts';

/** The shared behavior cases of `conformance/flight`. The format is in `conformance/README.md`. */
type Json = null | boolean | number | string | Json[] | { [key: string]: Json };
type Fields = { [key: string]: Json };
interface Case {
  name: string; craft?: string; tolerance?: number; lowBattery?: LowBatteryRule; batteryPolicy?: number; steps: Record<string, unknown>[];
}
const cases = (file: string): Case[] =>
  JSON.parse(readFileSync(new URL(`../../../conformance/flight/${file}.json`, import.meta.url), 'utf8')).cases;

const PICTURE = Uint8Array.from({ length: 10_000 }, (_, i) => (i * 7) & 0xff);
/** Values that a packet carries as floating-point numbers. The others have to be equal. */
const MEASURED = /(Deg|Km|KmS|physical|simulated|effective)$/;

class Run {
  private readonly clock = { mono: 1_000_000, monoMs: () => this.clock.mono, utcMs: () => 1_797_638_400_000 + this.clock.mono - 1_000_000 };
  private packets: Packet[] = [];
  private texts: string[] = [];
  private cameraMode = 'ok';
  private waiting: ((r: CaptureResult) => void)[] = [];
  private battery: BatterySample | null = null;
  private readonly store = new MemoryStore();
  private readonly images = new MemoryImageStore();
  private readonly spec: Case;
  private core: FlightCore;
  constructor(spec: Case) { this.spec = spec; this.core = this.start(); }

  private start(): FlightCore {
    return new FlightCore({ lowBattery: this.spec.lowBattery, batteryDefaultPolicy: this.spec.batteryPolicy ?? 1 }, {
      clock: this.clock, store: this.store, images: this.images, battery: { sample: () => this.battery },
      sink: { sendText: (t) => { this.texts.push(JSON.parse(t).type); }, sendBinary: (b) => { this.packets.push(decodePacket(b).packet); } },
      camera: {
        capture: (done) => {
          if (this.cameraMode === 'hold') this.waiting.push(done);
          else done(this.cameraMode === 'fail' ? { failure: 'no camera' } : { jpeg: PICTURE });
        },
      },
    });
  }

  step(step: Record<string, any>): void {
    this.packets = []; this.texts = [];
    for (const [key, v] of Object.entries(step)) switch (key) {
      case 'schedule': this.core.onText(JSON.stringify(v)); break;
      case 'command':
        this.core.onBinary(encodePacket({ kind: 'command', utcMs: this.clock.utcMs(), commandId: v.id, opcode: v.op, args: hex(v.args) }, 0));
        break;
      case 'runMs': for (let t = 0; t < v; t += 100) { this.clock.mono += 100; this.core.tick(this.clock.mono); } break;
      case 'camera':
        if (v !== 'release') { this.cameraMode = v; break; }
        this.waiting.splice(0).forEach((done) => done({ jpeg: PICTURE }));
        this.cameraMode = 'ok';
        break;
      case 'battery':
        this.battery = { levelPct: v.levelPct ?? null, volts: v.volts ?? null, amps: v.amps ?? null, tempC: v.tempC ?? null, sampleMonoMs: this.clock.mono };
        break;
      case 'restart': this.core = this.start(); break;
      case 'expect': break;
      default: throw new Error(`unknown step "${key}"`);
    }
    for (const [key, want] of Object.entries(step.expect ?? {})) this.check(key, want as Json);
  }

  private check(key: string, want: Json): void {
    const of = <K extends Packet['kind']>(kind: K): Extract<Packet, { kind: K }>[] => this.packets.filter((p) => p.kind === kind) as Extract<Packet, { kind: K }>[];
    switch (key) {
      case 'replies': expect(of('verification').map((v) => [v.commandId, v.stage, v.reason, toHex(v.payload)])).toEqual(want); break;
      case 'texts': expect(this.texts.filter((t) => t !== 'sim_state')).toEqual(want); break;
      case 'chunks':
        expect(of('imageChunk').map(({ imageId, chunkIndex, chunkCount, totalLength, crc32, data }) =>
          ({ imageId, chunkIndex, chunkCount, totalLength, crc32, bytes: data.length }))).toEqual(want);
        for (const c of of('imageChunk')) expect(toHex(c.data)).toBe(toHex(PICTURE.slice(c.chunkIndex * 4096, c.chunkIndex * 4096 + c.data.length)));
        break;
      case 'count':
        for (const [kind, n] of Object.entries(want as Fields)) {
          const got = this.packets.filter((p) => name(p) === kind).length, [low, high] = (Array.isArray(n) ? n : [n, n]) as number[];
          expect(got >= low && got <= high, `${got} ${kind} packets, expected ${JSON.stringify(n)}`).toBe(true);
        }
        break;
      case 'playbackFirst': {
        const all = of('housekeeping'), live = all.findIndex((p) => !p.playback), played = live < 0 ? all : all.slice(0, live);
        expect(played.length).toBeGreaterThan(0);
        expect(all.slice(played.length).some((p) => p.playback)).toBe(false);
        for (let i = 1; i < played.length; i++) expect(played[i].utcMs).toBeGreaterThan(played[i - 1].utcMs);
        break;
      }
      case 'housekeeping': case 'gps': {
        const p = this.packets.filter((q) => name(q) === key).at(-1) as any;
        expect(p, `no ${key}`).toBeDefined();
        this.same(key, want, { ...p, linkMode: p.linkMode, channels: p.channels && Object.fromEntries(CHANNEL_IDS.map((id, i) => [id, p.channels[i]])) });
        break;
      }
      default: throw new Error(`unknown expectation "${key}"`);
    }
  }

  /** Every expected entry has to be there and equal; objects may hold more. JSON null stands for NaN. */
  private same(what: string, want: Json, got: any): void {
    if (want === null) expect(got, what).toBeNaN();
    else if (typeof want === 'object') for (const [k, w] of Object.entries(want)) { expect(got, what).toHaveProperty(k); this.same(`${what}.${k}`, w, got[k]); }
    else if (typeof want === 'number' && MEASURED.test(what)) {
      const allowed = Math.max(this.spec.tolerance ?? 1e-3, 1e-7 * Math.abs(want));
      expect(Math.abs(got - want) <= allowed, `${what}: expected ${want}, got ${got}`).toBe(true);
    } else expect(got, what).toBe(want);
  }
}
const name = (p: Packet): string => (p.kind === 'housekeeping' && p.playback ? 'housekeepingPlayback' : p.kind);

for (const file of ['commands', 'schedule', 'battery']) {
  describe(`flight cases: ${file}`, () => {
    for (const c of cases(file)) {
      // A craft model comes with the port of the craft.
      it.skipIf(c.craft !== undefined)(c.name, () => {
        const run = new Run(c);
        c.steps.forEach((s, i) => { try { run.step(s); } catch (e) { throw new Error(`step ${i + 1}: ${(e as Error).message}`, { cause: e }); } });
      });
    }
  });
}
