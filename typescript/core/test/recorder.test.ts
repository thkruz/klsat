import { expect, test } from 'vitest';
import { apidOf } from '../src/codec.ts';
import type { Decoded } from '../src/codec.ts';
import { random } from './ground.ts';
import { Rig } from './harness.ts';
import type { ScheduleOptions } from './harness.ts';

// Recorded frames over a link that loses them, with a ground that confirms what it gets.
const WINDOW = 64;
const flying = (schedule: ScheduleOptions, playbackAck = true) => { const r = new Rig(); r.core.onText(JSON.stringify({ type: 'paired', missionId: 'm-1', playbackAck })); r.schedule(schedule); return r; };
/** Just before AOS at 40 s, after LOS at 10 s. */
const atAos = (ack = true) => { const r = flying({ rate: 10, events: [[100, 'LOS'], [400, 'AOS']] }, ack); r.step(39_900); r.clear(); return r; };
const playback = (r: Rig) => r.packets.filter(({ packet: p }) => (p.kind === 'housekeeping' || p.kind === 'sensors') && p.playback);
const utc = (d: Decoded) => (d.packet as { utcMs: number }).utcMs;
const key = (d: Decoded) => `${apidOf(d.packet)}:${utc(d)}`;
const confirm = (r: Rig, got: Decoded[]) => {
  for (const apid of new Set(got.map((d) => apidOf(d.packet)))) r.core.onText(JSON.stringify({ type: 'playback_ack', apid, seqs: got.filter((d) => apidOf(d.packet) === apid).map((d) => d.sequence) }));
};

test('every recorded frame arrives though most are lost', () => {
  const r = atAos(), recorded = r.core.recorderDepth, got = new Set<string>(), next = random(7);
  expect(recorded >= 28 && recorded <= 31, `${recorded}`).toBe(true);
  for (let i = 0; i < 300; i++) {
    r.step(100); const arrived = playback(r).filter(() => next() < 0.25); r.clear();
    for (const d of arrived) got.add(key(d));
    if (next() < 0.75) confirm(r, arrived); // the confirmation is lost sometimes as well
  }
  expect([got.size, r.core.recorderDepth, r.core.busy]).toEqual([2 * recorded, 0, false]);
  r.step(5000); expect(playback(r)).toEqual([]);
});

test('nothing is forgotten without a confirmation, and repeats wait', () => {
  const r = atAos(), recorded = r.core.recorderDepth; r.step(900);
  const first = playback(r); expect(first.length).toBe(Math.min(WINDOW, 2 * recorded));
  expect(new Set(first.map((d) => `${apidOf(d.packet)}:${d.sequence}`)).size).toBe(first.length);
  r.step(400); expect([playback(r).length, r.core.recorderDepth]).toEqual([2 * first.length, recorded]);
  expect(r.all('housekeeping').some((h) => !h.playback), 'live frames go on').toBe(true);
  confirm(r, first); expect(r.core.recorderDepth, 'the late confirmation of the first copies is enough').toBe(0);
});

test('unconfirmed frames wait for the next contact', () => {
  const r = flying({ rate: 10, events: [[100, 'LOS'], [200, 'AOS'], [300, 'LOS'], [400, 'AOS']] }); r.step(20_500);
  const oldest = utc(playback(r)[0]), depth = () => r.core.recorderDepth; expect(depth() >= 9 && depth() <= 11, `${depth()}`).toBe(true);
  r.step(15_000); expect(depth() >= 14 && depth() <= 17, `${depth()}`).toBe(true);
  r.clear(); r.step(3000); expect(playback(r)).toEqual([]);
  r.step(3000); expect(utc(playback(r)[0])).toBe(oldest);
});

test('a full recorder goes out in windows', () => {
  const r = flying({ contact: false, events: [[700, 'AOS']] }); r.step(699_000, 1000); expect(r.core.recorderDepth).toBe(600);
  r.clear(); const got = new Set<string>();
  for (let i = 0; i < 40; i++) { r.step(100); const p = playback(r); expect(p.length).toBeLessThanOrEqual(WINDOW); for (const d of p) got.add(key(d)); r.clear(); confirm(r, p); }
  expect([got.size, r.core.recorderDepth]).toEqual([1200, 0]);
});

test('a ground that does not confirm gets each frame once', () => {
  const r = atAos(false), recorded = r.core.recorderDepth; r.step(5000); expect([playback(r).length, r.core.recorderDepth]).toEqual([2 * recorded, 0]);
});

test('bad confirmations are ignored', () => {
  const r = atAos(), recorded = r.core.recorderDepth; r.step(200);
  for (const m of [{ apid: 3, seqs: [0] }, { apid: 1 }, { seqs: [1] }, { apid: 1, seqs: ['x', null, 99999, -1] }, { apid: 1, seqs: 5 }]) r.core.onText(JSON.stringify({ type: 'playback_ack', ...m }));
  expect(r.core.recorderDepth).toBe(recorded);
});
