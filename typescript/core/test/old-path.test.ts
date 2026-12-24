import { createHash } from 'node:crypto';
import { expect, it } from 'vitest';
import { apidOf, decodePacket, encodePacket, Opcode } from '../src/codec.ts';
import { FlightCore } from '../src/flight-core.ts';
import type { FlightConfig } from '../src/flight-core.ts';
import { scidOf } from '../src/link/space-link.ts';
import { MemoryImageStore } from '../src/providers.ts';
import { MemoryStore } from '../src/store.ts';
import { FakeCamera, FakeClock, scheduleJson } from './harness.ts';

/** Digests that the Kotlin port has for the same scenario (OldPathTest.kt): both ports send the same octets and texts. */
const MESSAGES = 'a93cab7b4f2ed4adf9242ab31f35e910901ac98e80aab4949cfa0937a4cec015';
const CONFIRMED = 'c1faa91eb8d7dcabd75a64b0f1b7e84c23ee05f543292d958f7e5d43fc833736';

function run(config: Partial<FlightConfig>, paired: string, more = false): string {
  const clock = new FakeClock(), digest = createHash('sha256');
  const recorded: [number, number][] = [];
  const core = new FlightCore(config, {
    clock, store: new MemoryStore(), images: new MemoryImageStore(), camera: new FakeCamera(),
    sink: {
      sendText: (t) => { if (!t.includes('"hello"')) digest.update(`T${t}`); },
      sendBinary: (b) => {
        digest.update(`B${b.length}:`).update(b);
        if (!more) return;
        const { packet: p, sequence } = decodePacket(b);
        if ((p.kind === 'housekeeping' || p.kind === 'sensors') && p.playback) recorded.push([apidOf(p), sequence]);
      },
    },
  });
  let id = 0;
  const step = (ms: number): void => {
    for (let t = 0; t < ms; t += 100) {
      clock.mono += 100; core.tick(clock.mono);
      // Every fifth confirmation gets lost, so its frame comes again.
      for (const [apid, n] of recorded.splice(0)) if (n % 5) core.onText(JSON.stringify({ type: 'playback_ack', apid, seqs: [n] }));
    }
  };
  const command = (opcode: number, ...args: number[]): void => {
    id++;
    core.onBinary(encodePacket({ kind: 'command', utcMs: clock.utcMs(), commandId: id, opcode, args: Uint8Array.from(args) }, id));
    step(300);
  };
  const token = {};
  core.linkOpened(token); core.sendHello(); core.onText(paired); step(3000);
  command(Opcode.PING);
  core.onText(scheduleJson({ events: [[20, 'LOS'], [40, 'AOS']] }));
  step(2000);
  command(Opcode.SET_MODE, 1); command(Opcode.CAPTURE); command(Opcode.LIST_IMAGES); command(Opcode.GET_IMAGE, 0, 1);
  command(Opcode.SET_OVERRIDE, 1, 0, 0, 0, 0, 0, 9); command(99);
  if (more) { command(Opcode.SET_GPS, 1, 1); command(Opcode.SET_GPS, 0, 2); command(Opcode.SET_FAULT, 1, 1); }
  core.onBinary(Uint8Array.of(1, 2, 3));
  step(20_000); // contact is lost, telemetry goes to the recorder
  command(Opcode.PING);
  step(25_000);
  core.linkClosed(token); core.linkOpened(token); core.sendHello(); core.onText(paired);
  command(Opcode.PING); step(3000);
  return digest.digest('hex');
}

const plain: Partial<FlightConfig> = {
  craft: { id: 'klsat-1', name: 'KLSAT-1' },
  radio: {
    downlinkHz: 437e6, transmitW: 1, downlinkBps: 40_000, downlinkRequiredEbN0Db: 6, uplinkHz: 435e6, receiveNoiseK: 600, uplinkBps: 9600, uplinkRequiredEbN0Db: 11,
    lineLossDb: 1, antennas: [{ boresight: [0, 0, -1], peakGainDbi: 2, beamwidthDeg: 90, floorGainDbi: -10 }],
  },
};
const withLink = { ...plain, link: { scid: scidOf('klsat-1') } } as Partial<FlightConfig>;
const paired = (more: object = {}): string => JSON.stringify({ type: 'paired', missionId: 'm-1', playbackAck: false, ...more });

it('sends exactly what the Kotlin port sends without frames', () => { expect(run(plain, paired())).toBe(MESSAGES); });
it('sends the same to a ground that does not know the link, or another version of it', () => {
  expect(run(withLink, paired())).toBe(MESSAGES);
  expect(run(withLink, paired({ link: 2 }))).toBe(MESSAGES);
  expect(run(withLink, paired({ link: 1 }))).not.toBe(MESSAGES);
});
it('sends the same with confirmed playback and the GPS switch', () => {
  expect(run(plain, paired({ playbackAck: true }), true)).toBe(CONFIRMED);
  expect(run(withLink, paired({ playbackAck: true }), true)).toBe(CONFIRMED);
});
