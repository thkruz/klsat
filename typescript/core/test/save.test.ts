import { describe, expect, it } from 'vitest';
import { Opcode } from '../src/codec.ts';
import { Mode } from '../src/flight-core.ts';
import { MemoryStore } from '../src/store.ts';
import { overrideArgs, Rig } from './harness.ts';

/** A new core that takes the state of [r] through JSON. */
function next(r: Rig, store = new MemoryStore()): Rig {
  const b = new Rig({}, { store, images: r.images });
  b.clock.mono = r.clock.mono;
  b.core.restore(JSON.parse(JSON.stringify(r.core.save())));
  return b;
}

describe('saving a craft on the bench', () => {
  it('goes on with the schedule, its track and the modeled battery', () => {
    const track = { stepS: 60, samples: [[0, 10, 500, 7.6], [3, 14, 501, 7.6], [6, 18, 502, 7.6]] };
    const r = new Rig(); r.schedule({ track, events: [[20, 'LOS'], [40, 'AOS'], [50, 'ECLIPSE_ENTER']] }); r.step(30_050, 50);
    r.command(Opcode.SET_OVERRIDE, overrideArgs(0, 42, 60)); r.core.setAttitudePeriodMs(500);
    const b = next(r); r.clear(); r.step(60_000); b.step(60_000);
    expect(b.packets).toEqual(r.packets); expect(b.texts).toEqual(r.texts);
    expect(b.all('housekeeping').some((h) => h.playback)).toBe(true);
    expect(b.all('gps').at(-1)!.simLatDeg).toBeGreaterThan(3);
  });

  it('knows the commands it has done, also after a restart of the restored craft', () => {
    const r = new Rig(); r.schedule(); const id = r.setMode(Mode.NOMINAL); r.step(100);
    const store = new MemoryStore([['bootCount', '40']]), b = next(r, store);
    expect(b.core.bootCount).toBe(1); expect(b.core.mode).toBe(Mode.NOMINAL);
    b.command(Opcode.SET_MODE, [Mode.NOMINAL], id); expect(b.result(id)).toEqual([2, 5]);
    const c = new Rig({}, { store }); expect(c.core.bootCount).toBe(2);
    c.command(Opcode.SET_MODE, [Mode.NOMINAL], id); expect(c.result(id)).toEqual([2, 5]);
  });

  it('ends a capture that was running, and the command can run again', () => {
    const r = new Rig(); r.schedule(); r.setMode(Mode.NOMINAL); r.camera.hold = true; const id = r.command(Opcode.CAPTURE); r.step(200);
    const b = next(r); b.step(200);
    expect(b.last('housekeeping')?.captureState ?? 3).toBe(3); expect(b.answers(id)).toEqual([]);
    b.command(Opcode.CAPTURE, [], id); b.step(200); expect(b.result(id)).toEqual([2, 0]);
  });

  it('never gives a file transaction number again', () => {
    const r = new Rig(); r.store.putString('cfdpTransaction', '7');
    const ahead = new MemoryStore([['cfdpTransaction', '9']]), behind = new MemoryStore();
    next(r, ahead); next(r, behind);
    expect(ahead.getString('cfdpTransaction')).toBe('9'); expect(behind.getString('cfdpTransaction')).toBe('7');
  });

  it('refuses a core that runs, another format and another craft', () => {
    const state = new Rig().core.save(), running = new Rig(); running.step(100);
    expect(() => running.core.restore(state)).toThrow('new flight core');
    const open = new Rig(); open.core.linkOpened('a'); expect(() => open.core.restore(state)).toThrow('new flight core');
    expect(() => new Rig().core.restore({ ...state, format: 'klsat.flight/9' })).toThrow('unknown');
    expect(() => new Rig({ craft: { id: 'x', name: 'X' } }).core.restore(state)).toThrow('none');
  });
});
