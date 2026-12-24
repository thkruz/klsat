import { Equipment, MemoryImageStore, MemoryStore, Mode, Opcode, Pointing } from '@klsat/core';
import { describe, expect, it } from 'vitest';
import { encodePacket } from '../../core/src/codec.ts';
import { simLink } from '../../core/test/link-rig.ts';
import { FakeClock, overrideArgs } from '../../core/test/harness.ts';
import { Fault, restoreSession, saveSession } from '../src/index.ts';
import type { Session } from '../src/index.ts';
import { craftRig, profile, T0 } from './rig.ts';

type CraftRig = ReturnType<typeof craftRig>;
const throughJson = (s: Session): Session => JSON.parse(JSON.stringify(s));
/** A new craft and core that go on from [from]; its clock shows [laterMs] more and has its own zero. */
function goOn(from: CraftRig, laterMs = 0, monoOffset = 0): CraftRig {
  const clock = new FakeClock(), start = from.clock.mono;
  clock.mono = start + monoOffset;
  clock.utcMs = () => T0 + laterMs + (clock.mono - monoOffset) - 1_000_000;
  const images = new MemoryImageStore();
  for (const i of from.images.list()) images.save(from.images.load(i.id)!, i.capturedUtcMs);
  const next = craftRig({ clock, host: { images } });
  restoreSession(next.core, next.craft, throughJson(saveSession(from.core, from.craft)));
  next.clear();
  return next;
}
const sent = (r: CraftRig): unknown => ({ texts: r.texts, packets: r.packets.map((d) => [d.sequence, Buffer.from(encodePacket(d.packet, 0)).toString('hex')]) });
/** Both do the same from now on, bit for bit. */
function sameFlight(a: CraftRig, b: CraftRig, ms: number, stepMs = 100): void {
  a.clear();
  a.step(ms, stepMs); b.step(ms, stepMs);
  expect(a.packets.length).toBeGreaterThan(0);
  a.packets.forEach((d, i) => expect(b.packets[i]).toEqual(d));
  expect(sent(b)).toEqual(sent(a));
  expect(JSON.stringify(b.craft.save())).toBe(JSON.stringify(a.craft.save()));
}

const parts = (r: CraftRig) => [r.core, r.craft] as const;

describe('a saved run', () => {
  it('goes on exactly, with pointing, a fault, equipment, an override and recorded frames', () => {
    const r = craftRig();
    r.schedule({ rate: 60, validForS: 600_000, events: [[9300, 'LOS'], [12_000, 'AOS'], [12_600, 'CAPTURE']] });
    r.setMode(Mode.NOMINAL); r.step(150_000);
    r.command(Opcode.SET_POINTING, [Pointing.NADIR]); r.command(Opcode.SET_FAULT, [Fault.PANEL_PX, 1]); r.command(Opcode.SET_EQUIPMENT, [Equipment.HEATER, 1]);
    r.command(Opcode.SET_OVERRIDE, overrideArgs(1, 3.3, 200));
    r.step(20_050, 50);
    expect(r.core.recorderDepth).toBeGreaterThan(5);
    const b = goOn(r, 0, 0);
    expect(b.core.recorderDepth).toBe(r.core.recorderDepth);
    sameFlight(r, b, 60_000);
    expect(b.last('craftStatus').pointing!.target).toBe(Pointing.NADIR);
    expect(b.core.captureState).toBe(r.core.captureState);
  });

  it('goes on after a pause on a clock with another zero, and the pause does not count', () => {
    const r = craftRig(); r.schedule({ rate: 60, validForS: 600_000 }); r.step(120_030, 30);
    const b = goOn(r, 86_400_000, -900_000);
    expect(b.core.missionUtcMs()).toBe(r.core.missionUtcMs());
    b.step(30_000); r.step(30_000);
    expect(b.craft.save()).toEqual(r.craft.save());
  });

  it('moves to the present when no schedule gives the time, and keeps its charge', () => {
    const r = craftRig(); r.step(60_000);
    const soc = r.craft.vehicle.socPct, b = goOn(r, 7 * 86_400_000);
    expect(b.craft.vehicle.socPct).toBe(soc);
    expect(Math.abs(b.craft.vehicle.utcMs - b.clock.utcMs())).toBeLessThan(1000);
    b.step(1000); expect(b.last('housekeeping').mode).toBe(Mode.SAFE);
  });

  it('does not change when the run goes on', () => {
    const r = craftRig(); r.schedule({ rate: 60, validForS: 600_000 }); r.step(20_000);
    const state = saveSession(r.core, r.craft), text = JSON.stringify(state);
    r.command(Opcode.SET_FAULT, [Fault.WHEEL_X, 1]); r.step(200_000);
    expect(JSON.stringify(state)).toBe(text);
  });

  it('is only for a craft of the same kind', () => {
    const state = throughJson(saveSession(...parts(craftRig())));
    const other = craftRig({ profile: { ...profile, id: 'other' } });
    expect(() => restoreSession(other.core, other.craft, state)).toThrow('klsat-2');
    const plain = craftRig({ profile: { ...profile, equipment: [] } });
    expect(() => restoreSession(plain.core, plain.craft, state)).toThrow('equipment');
    const free = craftRig({ profile: { ...profile, control: undefined } });
    expect(() => restoreSession(free.core, free.craft, state)).toThrow('attitude control');
  });
});

it('leaves link keys and encryption numbers out of a saved run', () => {
  const r = craftRig({ config: { link: simLink() }, host: { store: new MemoryStore(), images: new MemoryImageStore() } });
  r.schedule(); r.step(1000);
  const text = JSON.stringify(saveSession(r.core, r.craft));
  expect([...r.store.values.keys()].some((k) => k.startsWith('link'))).toBe(true);
  for (const [k, v] of r.store.values) if (k.startsWith('link') && v.length > 8) expect(text, k).not.toContain(v);
  expect(text).not.toContain('link.');
  for (const id of [1, 128]) expect(text).not.toContain(id.toString(16).padStart(2, '0').repeat(32));
});
