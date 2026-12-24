import { readFileSync } from 'node:fs';
import { expect, it, test } from 'vitest';
import { hex, toHex } from '../src/bytes.ts';
import { connected, DONE, LinkRig, simLink, TestGround } from './link-rig.ts';
import { encodeCltu, testKey } from './ground.ts';
import { scheduleJson } from './harness.ts';

/** The shared cases of `conformance/flight/uplink.json`. The format is in `conformance/README.md`. */
interface Case { name: string; link?: boolean; files?: boolean; steps: Record<string, any>[] }
const cases: Case[] = JSON.parse(readFileSync(new URL('../../../conformance/flight/uplink.json', import.meta.url), 'utf8')).cases;

it.each(cases.map((c) => [c.name, c] as const))('uplink: %s', (_, c) => {
  const link = c.link === false ? null : simLink(), ground = new TestGround();
  const r = new LinkRig({ link, ground }).connect(c.files ? { link: 1, files: 1 } : undefined);
  let last: Uint8Array = new Uint8Array(0);
  r.step(100, 100);
  c.steps.forEach((s, i) => {
    const before = { frames: ground.frames.length, packets: ground.packets.length, plain: r.plain.length };
    const send = (bytes: Uint8Array): void => { r.send(bytes); r.step(100, 100); };
    if (s.schedule) r.core.onText(JSON.stringify(s.schedule));
    else if (s.command) send(r.packet(s.command.op, hex(s.command.args), s.command.id));
    else if (s.frame) {
      const packet = r.packet(s.frame.op, hex(s.frame.args), s.frame.id);
      last = s.frame.forged ? encodeCltu(ground.frame(packet, 1, { key: testKey(9) })) : ground.ad(packet);
      send(last);
    } else if (s.expedited) {
      last = ground.expedited(r.packet(s.expedited.op, hex(s.expedited.args), s.expedited.id));
      send(last);
    } else if (s.picture) send(ground.ad(r.packet(5, [0, r.images.save(new Uint8Array(s.picture.bytes), 0)], s.picture.id)));
    else if (s.procedure) send(ground.security(hex(s.procedure)));
    else if (s.unlock) send(ground.unlock());
    else if (s.replay) send(last);
    else if (s.runMs) r.step(s.runMs, 100);
    else throw new Error(`unknown step ${i + 1}`);

    const packets = [...ground.packets.slice(before.packets), ...r.plain.slice(before.plain)].map((d) => d.packet);
    const at = `step ${i + 1}`;
    for (const [key, want] of Object.entries(s.expect ?? {})) {
      if (key === 'downlink') expect(ground.frames.length > before.frames, at).toBe(want);
      else if (key === 'replies') expect(packets.flatMap((p) => (p.kind === 'verification' ? [[p.commandId, p.stage, p.reason, toHex(p.payload)]] : [])), at).toEqual(want);
      else if (key === 'procedureReplies') expect(packets.flatMap((p) => (p.kind === 'linkSecurityReply' ? [toHex(p.pdu)] : [])), at).toEqual(want);
      else throw new Error(`unknown expectation "${key}"`);
    }
  });
});

// Only this port saves a flight core.
test('uplink: a saved window goes on for the time that was left', () => {
  const first = connected();
  first.core.onText(scheduleJson({ contact: false }));
  expect(first.command(1)).toEqual(DONE);
  first.step(30_000, 100).disconnect();
  const state = JSON.parse(JSON.stringify(first.core.save()));
  const r = new LinkRig({ ground: first.ground });
  r.core.restore(state);
  r.ground.gaps = true;
  r.connect();
  const frames = (ms: number): number => { const before = r.ground.frames.length; r.step(ms, 100); return r.ground.frames.length - before; };
  expect(frames(2000)).toBeGreaterThan(0);
  frames(30_000);
  expect(frames(3000)).toBe(0);
  delete state.times.uplinkUntil; delete state.times.uplinkLimit; // a save from before the window
  const old = new LinkRig();
  old.core.restore(state);
  expect(old.core.save().times.uplinkUntil).toBeNull();
});

test('uplink: a saved picture limit goes on for the time that was left', () => {
  const first = connected();
  first.core.onText(scheduleJson({ contact: false }));
  first.command(1);
  first.step(50_000, 100).disconnect();
  const r = new LinkRig({ ground: first.ground });
  r.core.restore(JSON.parse(JSON.stringify(first.core.save())));
  expect(r.core.save().times.uplinkLimit).toBe(first.core.save().times.uplinkLimit);
  expect(r.core.save().times.uplinkLimit).toBeGreaterThan(1_740_000);
});
