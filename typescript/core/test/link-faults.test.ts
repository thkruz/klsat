import { describe, expect, test } from 'vitest';
import { bytesOf, concat } from '../src/bytes.ts';
import { Opcode, Reason } from '../src/codec.ts';
import { crc16, tmRandomize } from '../src/link/coding.ts';
import { channelId } from '../src/link/security/associations.ts';
import { trainingKeys } from '../src/link/space-link.ts';
import { MemoryImageStore } from '../src/providers.ts';
import { MemoryStore } from '../src/store.ts';
import type { KeyValueStore } from '../src/store.ts';
import { encodeCltu, pdu, testKey, testKeyText, u16 } from './ground.ts';
import { FakeCamera, scheduleJson } from './harness.ts';
import { connected, DONE, LinkRig, phoneLink, REFUSED, TestGround } from './link-rig.ts';

const { PING, SET_MODE, SET_GPS, CAPTURE, GET_IMAGE } = Opcode;
const STATE = 'link.0a1.sdls.state', FARM = 'link.0a1.farm', COUNTS = 'link.0a1.tmCounts';
class Disk extends MemoryStore {
  writes: string[] = []; full = false;
  override putString(key: string, value: string): void { if (this.full) throw new Error('full'); this.writes.push(key); super.putString(key, value); }
  linkWrites(): number { return this.writes.filter((k) => k.startsWith('link.')).length; }
}
const numbers = { 1: 1, 2: 1, 4: 1 };
const resetWith = (keys: object, tcNumbersFrom: object = numbers) => JSON.stringify({ type: 'link_reset', keys, tcNumbersFrom });
const reset = (offset: number, from: object = numbers) => resetWith(JSON.parse(testKeyText(offset)), from);
const newKeys = (g: TestGround, offset: number) => { g.useKeys(offset); g.lastTc.clear(); };
const chunks = (r: LinkRig) => r.received('imageChunk');
const image = (r: LinkRig) => { r.command(SET_MODE, [1]); r.command(CAPTURE); r.step(200); };
const phone = (store: KeyValueStore, more: { images?: MemoryImageStore; ground?: TestGround } = {}) => new LinkRig({ store, link: phoneLink(), ...more });
const flies = (r: LinkRig) => r.plain.some((d) => d.packet.kind === 'housekeeping');
const plainSafe = (r: LinkRig) => r.plainCommand(SET_MODE, [0]);

describe('stores that fail', () => {
  test.each([['a craft without the link', null], ['a craft with it', phoneLink()]])('commands are answered: %s', (_, link) => {
    const store = new Disk(), r = new LinkRig({ store, link }).connect({}).step(200);
    store.full = true;
    for (const [op, args] of [[PING, []], [SET_MODE, [1]], [SET_GPS, [1, 1]], [SET_MODE, [0]]] as const) expect(r.plainCommand(op, args), `${op}`).toEqual(DONE);
    expect(r.log.some((l) => l.includes('not stored'))).toBe(true);
  });

  test('only SAFE while the numbers cannot be stored', () => {
    const store = new Disk(), r = connected({ store });
    r.command(SET_MODE, [1]);
    store.full = true;
    expect(r.command(PING)).toEqual(REFUSED); expect(r.reasons()).toEqual([Reason.HARDWARE_FAILURE]);
    expect(r.command(SET_MODE, [2])).toEqual(REFUSED);
    r.send(r.ground.expedited(r.packet(PING))); r.step(50); expect(r.stages()).toEqual(REFUSED);
    expect(r.secured(pdu(0x31)), 'no procedure either').toBeNull();
    expect(r.safe()).toEqual(DONE);
    expect(r.log.some((l) => l.includes('only SAFE'))).toBe(true);
    store.full = false;
    expect(r.command(PING)).toEqual(DONE); expect(r.safe()).toEqual(DONE);
  });

  test('a reset that cannot be stored says so', () => {
    const store = new Disk(), r = connected({ store }); r.command(PING);
    store.full = true; r.core.onText(reset(50));
    expect(r.acks()).toEqual([{ type: 'link_reset_ack', ok: false, reason: 'the new state could not be stored' }]);
    store.full = false;
    expect(r.command(PING), 'the old keys go on').toEqual(DONE);
    r.core.onText(reset(50)); expect(r.acks()[1].ok).toBe(true);
    newKeys(r.ground, 50); expect(r.command(PING)).toEqual(DONE); expect(r.safe()).toEqual(DONE);
  });

  test.each(['', '{', '{"version":2}', '\0\0'])('a damaged state blocks only the link: %j', (text) => {
    const r = new LinkRig({ store: new Disk([[STATE, text]]) }).connect({}).step(1500);
    expect(r.log.some((l) => l.includes('the saved state is damaged'))).toBe(true);
    expect(r.offered, 'the ground can reset it').toBe(true);
    expect(flies(r)).toBe(true);
    expect(r.plainCommand(PING)).toEqual(DONE);
    r.plainCommand(SET_MODE, [1]); expect(plainSafe(r)).toEqual(DONE);
    r.disconnect(); r.connect().step(1500);
    expect(plainSafe(r), 'with frames in use a plain packet is ignored').toEqual([]);
    expect(r.ground.frames.length > 0 && r.ground.frames.every((f) => f.vc === 7)).toBe(true);
    expect(r.safe()).toEqual([]);
    r.core.onText(reset(50)); newKeys(r.ground, 50);
    expect(r.safe()).toEqual(DONE); expect(r.command(PING)).toEqual(DONE);
  });

  test('damaged counts start from zero', () => {
    for (const text of ['', 'x', '1:2', '1:7:0', '999:0:0', '1:0:0:9:9:9:9', '-1:0:0:0:0:0', '300:0:0:0:0:0']) {
      const store = new Disk(), one = connected({ store }); one.command(PING); one.disconnect();
      expect(store.getString(COUNTS)!.split(':').length).toBe(6);
      store.putString(FARM, text); store.putString(COUNTS, text);
      const ground = new TestGround(); ground.lastTc.set(1, 1); ground.nextId = 500;
      const r = connected({ store, ground });
      expect([ground.frames[0].mc, ground.reportValue], text).toEqual([0, 0]);
      expect(r.command(PING), text).toEqual(DONE);
      expect(r.log.some((l) => l.includes('tmCounts is damaged')), text).toBe(true);
    }
  });

  test('counts are not stored without the link state', () => {
    let refuse = true;
    const store = new (class extends MemoryStore { override putString(k: string, v: string): void { if (refuse && k === STATE) throw new Error('full'); super.putString(k, v); } })();
    const linkKeys = () => [...store.values.keys()].filter((k) => k.startsWith('link.'));
    const r = connected({ store }); r.disconnect();
    expect(linkKeys()).toEqual([]);
    refuse = false; r.connect().step(3000); r.disconnect();
    expect(linkKeys()).toEqual(expect.arrayContaining([STATE, COUNTS]));
  });
});

describe('a craft that nobody can reset over the connection', () => {
  test('offers no damaged link', () => {
    const disk = new Disk(); connected({ store: disk, link: phoneLink() });
    const good = disk.getString(STATE)!;
    const stopped = good.replaceAll('"operational"', '"keyed"'), other = good.replace(/"print":"[^"]*"/, '"print":"0"');
    expect(new Set([good, stopped, other]).size).toBe(3);
    // Also when the ground asks for frames without an offer.
    for (const text of ['', '{', '\0\0', 'unreadable', stopped, other]) for (const answer of [{}, { link: 1 }]) {
      const r = phone(new Disk([[STATE, text]])); expect(r.core.spaceLinkUse).toBe('damaged');
      r.connect(answer).step(1500);
      expect([r.offered, r.core.spaceLinkUse, r.ground.frames.length, flies(r)]).toEqual([false, 'damaged', 0, true]);
      r.plainCommand(SET_MODE, [1]); expect(r.core.mode).toBe(1);
      expect(plainSafe(r)).toEqual(DONE); expect(r.core.mode).toBe(0);
    }
  });

  test('a store that cannot be read is damaged and not new', () => {
    const store = new (class extends MemoryStore { override getString(k: string): string | null { if (k.startsWith('link.')) throw new Error('no'); return super.getString(k); } })();
    const r = phone(store).connect().step(1500);
    expect(r.offered).toBe(false); expect(plainSafe(r)).toEqual(DONE);
    expect(store.values.has(STATE)).toBe(false);
  });

  test('after a failed write the next hello has no offer', () => {
    const store = new Disk(), r = connected({ store, link: phoneLink() });
    const again = (answer?: object) => { r.disconnect(); r.connect(answer).step(200); return [r.offered, r.core.spaceLinkUse]; };
    expect([r.offered, r.core.spaceLinkUse]).toEqual([true, 'in-use']);
    store.full = true; expect(r.command(PING)).toEqual(REFUSED); expect(r.safe(), 'SAFE runs in the link').toEqual(DONE);
    expect(again()).toEqual([false, 'not-stored']); expect(plainSafe(r)).toEqual(DONE);
    store.full = false;
    expect(again()).toEqual([true, 'in-use']); expect(r.command(PING)).toEqual(DONE); expect(r.safe()).toEqual(DONE);
    expect(again({})[1]).toBe('declined'); expect(plainSafe(r)).toEqual(DONE);
    expect(new LinkRig({ link: null }).core.spaceLinkUse).toBe('off');
    const full = new Disk(); full.full = true;
    expect(connected({ store: full }).offered, 'the simulator still offers it').toBe(true);
  });

  test('a good state on a full store is not offered', () => {
    const store = new Disk(), one = connected({ store, link: phoneLink() }); one.command(PING); one.disconnect();
    store.full = true;
    const r = phone(store); r.ground.nextId = 500; r.connect().step(1500);
    expect([r.offered, r.core.spaceLinkUse, r.ground.frames.length, flies(r)]).toEqual([false, 'not-stored', 0, true]);
    expect(r.plainCommand(PING)).toEqual(DONE); expect(plainSafe(r)).toEqual(DONE);
  });

  /** Fills the store and lets the craft fly until it wants the connection closed. */
  const runOut = (r: LinkRig, store: Disk) => {
    store.full = true; r.core.setAttitudePeriodMs(100);
    for (let ticks = 0; r.core.connectionToClose === null; r.step(50)) if (++ticks > 20_000) throw new Error(`still open after ${r.ground.frames.length} frames`);
  };

  test('closes the connection before its numbers run out', () => {
    const store = new Disk(), r = connected({ store, link: phoneLink() }); r.command(SET_MODE, [1]);
    r.step(5000); expect(r.core.connectionToClose).toBeNull();
    runOut(r, store);
    expect(r.safe(), 'the answer still goes out').toEqual(DONE); expect(r.core.mode).toBe(0);
    const before = r.received('housekeeping').length;
    r.disconnect(); expect(r.core.connectionToClose).toBeNull();
    r.connect().step(3000);
    expect(r.offered).toBe(false); expect(plainSafe(r)).toEqual(DONE); expect(r.core.connectionToClose).toBeNull();
    // Nothing was lost on the way: the sequence counts go on without a gap.
    const hk = [...r.ground.packets, ...r.plain].filter((d) => d.packet.kind === 'housekeeping').map((d) => d.sequence);
    expect(hk.length).toBeGreaterThan(before); expect(hk).toEqual(hk.map((_, i) => (hk[0] + i) & 0x3fff));

    store.full = false;
    r.disconnect(); r.connect().step(1000);
    expect(r.offered).toBe(true); expect(r.command(PING)).toEqual(DONE);
    // The same after a restart.
    const ground = new TestGround().takeNumbers(r.ground); ground.nextId = 9000;
    const again = connected({ store, link: phoneLink(), ground });
    expect(again.offered).toBe(true); expect(again.command(PING)).toEqual(DONE);
    const used = [...r.ground.frames, ...ground.frames].filter((f) => f.iv !== null).map((f) => `${f.vc}:${f.iv}`);
    expect(new Set(used).size, 'no number twice').toBe(used.length);
  });

  test('SAFE runs without a number left for its answer', () => {
    const store = new Disk(), r = connected({ store, link: phoneLink() }); r.command(SET_MODE, [1]);
    runOut(r, store); r.step(60_000); // nobody closes it
    expect(r.safe()).toEqual([]); expect(r.core.mode).toBe(0);
    expect(r.core.connectionToClose).not.toBeNull();
  });

  test('pictures wait for the next connection', () => {
    const store = new Disk(), images = new MemoryImageStore(), r = connected({ store, link: phoneLink(), images });
    const id = u16(images.save(new Uint8Array(6_000_000), 0));
    r.command(GET_IMAGE, id); const get = r.lastId;
    store.full = true;
    for (let ticks = 0; r.core.connectionToClose === null; r.step(50)) if (++ticks > 5000) throw new Error('still open');
    r.step(1000);
    expect(r.stages(get), 'no final answer, so the same command can run again').toEqual([1]);
    expect(r.safe(), 'other channels still have numbers').toEqual(DONE);
    r.disconnect(); r.connect().step(100);
    expect(r.offered).toBe(false);
    r.plainCommand(GET_IMAGE, id, get); r.step(50);
    expect(r.answers(r.plain).map((v) => v.stage)).toEqual(DONE);
  });

  test('reconnects use few numbers', () => {
    const store = new Disk(), r = connected({ store, link: phoneLink() });
    const reserved = () => Object.values(JSON.parse(store.getString(STATE)!).iv).reduce((n: number, v) => n + Number(v), 0);
    const first = reserved(), sent = r.ground.frames.length; store.writes = [];
    for (let i = 0; i < 100; i++) { r.disconnect(); r.connect().step(200); expect(r.offered).toBe(true); }
    expect(reserved() - first).toBeLessThanOrEqual(r.ground.frames.length - sent + 100);
    expect(r.ground.frames.findLast((f) => f.vc === 0)!.iv).toBeLessThanOrEqual(r.ground.frames.length);
    expect(store.linkWrites()).toBeLessThanOrEqual(500);
  });
});

test('the simulator keeps the connection without numbers', () => {
  const store = new Disk(), r = connected({ store }); store.full = true;
  r.core.setAttitudePeriodMs(100); r.step(500_000);
  expect(r.core.connectionToClose).toBeNull(); expect(r.ground.frames.slice(-5).every((f) => f.vc === 7)).toBe(true);
  store.full = false; expect(r.command(PING)).toEqual(DONE);
});

test('a key whose last number is the end of the half is refused in a reset', () => {
  // The uplink keys of reset(50) again, with new downlink keys.
  const keys = JSON.parse(testKeyText(50)), down = JSON.parse(testKeyText(90)).keys;
  keys.keys = keys.keys.map((k: any) => (k.id >= 131 && k.id <= 133 ? down.find((d: any) => d.id === k.id) : k));
  for (const [last, ok] of [[2 ** 31 - 2, true], [2 ** 31 - 1, false]] as const) {
    const r = connected();
    r.core.onText(reset(50, { ...numbers, 1: last })); newKeys(r.ground, 50); r.ground.lastTc.set(1, last - 1);
    expect(r.command(PING)).toEqual(DONE); // takes the number `last`
    r.core.onText(resetWith(keys));
    expect(r.acks().map((a) => a.ok), `last number ${last}`).toEqual([true, ok]);
  }
});

describe('what goes to the disk', () => {
  test('few writes', () => {
    const store = new Disk(), r = connected({ store }), g = r.ground; r.step(60_000);
    store.writes = []; const sent = g.frames.length; r.step(600_000);
    expect(store.linkWrites()).toBeLessThanOrEqual((g.frames.length - sent) / 100 + 1);
    store.writes = []; for (let i = 0; i < 100; i++) expect(r.command(PING)).toEqual(DONE);
    expect(store.linkWrites() >= 100 && store.linkWrites() <= 206, `${store.linkWrites()} writes`).toBe(true);
    // Frames that anybody can send cost nothing, whatever they do to FARM-1.
    store.writes = [];
    for (let i = 0; i < 50; i++) { r.send(encodeCltu(g.frame(r.packet(PING), 1, { number: 5000 + i, key: testKey(99) }))); r.send(g.unlock()); r.send(g.setVr(i)); }
    r.step(50);
    expect(store.linkWrites()).toBeLessThanOrEqual(1);
  });

  test('a killed craft repeats no count', () => {
    const store = new Disk(); let r = connected({ store }); const g = r.ground; g.gaps = true;
    const live = (from = 0) => g.frames.slice(from).filter((f) => f.vc === 0);
    for (const s of [3, 40, 200]) {
      r.step(s * 1000);
      const last = g.frames.at(-1)!.mc, lastLive = live().at(-1)!.vcCount, before = g.frames.length;
      r = connected({ store, ground: g }); // without close
      for (const ahead of [(g.frames[before].mc - last) & 0xff, (live(before)[0].vcCount - lastLive) & 0xff]) expect(ahead >= 1 && ahead <= 129, `${ahead}`).toBe(true);
    }
    expect(r.command(PING)).toEqual(DONE);
    // After a clean end the counts just go on, and the ground checks each of them.
    r.disconnect(); g.gaps = false;
    expect(connected({ store, ground: g }).command(PING)).toEqual(DONE);
  });
});

test('a command for one craft does not run on another', () => {
  const [a1, a2] = [0x0a1, 0x0a2].map((scid) => {
    const keys = new Map(trainingKeys(scid).keys.map((k) => [k.id, k.bytes]));
    return connected({ link: { scid }, ground: new TestGround(scid, (id) => keys.get(id)!) });
  });
  const frame = a1.ground.frame(a1.packet(PING), 1), id = a1.lastId, changed = frame.slice(0, -2);
  changed[1] = 0xa2;
  a2.send(encodeCltu(concat(changed, bytesOf(crc16(changed), 2)))); a2.step(50);
  expect(a2.stages(id)).toEqual([]); expect(a2.log.some((l) => l.includes('bad-mac')), a2.log.join()).toBe(true);
  a1.send(encodeCltu(frame)); a1.step(50); expect(a1.stages(id)).toEqual(DONE);
  expect(new Set([a1, a2].flatMap((r) => [...r.ground.keys.values()].map(String))).size, 'no key twice').toBe(14);
});

describe('images and the recorder', () => {
  const indexes = (from: number, to: number) => Array.from({ length: to - from }, (_, i) => from + i);
  const jpeg = (n: number) => Uint8Array.from({ length: n }, (_, i) => i * 7);
  const camera = (size: number) => Object.assign(new FakeCamera(), { size });

  test('without an association an image fails and the recorder waits', () => {
    const r = connected(); image(r);
    const tm = (tag: number, spi: number, vc?: number) => { r.send(r.ground.security(pdu(tag, u16(spi), vc === undefined ? [] : bytesOf(channelId(r.ground.scid, vc), 4)))); r.step(50); };
    tm(0x2e, 19);
    expect(r.command(GET_IMAGE, [0, 1])).toEqual([1, 3]); expect(r.reasons().at(-1)).toBe(Reason.HARDWARE_FAILURE);
    expect(chunks(r).length).toBe(0);
    tm(0x2b, 19, 2); expect(r.command(GET_IMAGE, [0, 1])).toEqual(DONE); expect(chunks(r).length).toBe(3);

    tm(0x2e, 18);
    r.core.onText(scheduleJson({ events: [[2, 'LOS'], [12, 'AOS']] })); r.step(15_000);
    const recorded = () => r.received('housekeeping').filter((h) => h.playback).length;
    expect(recorded()).toBe(0); expect(r.log.filter((l) => l.includes('recorder playback failed')).length).toBe(1);
    tm(0x2b, 18, 1); r.step(1000);
    expect(recorded()).toBeGreaterThanOrEqual(9);
  });

  test('a large image goes in pieces', () => {
    const r = connected({ camera: camera(600_000) }); image(r);
    r.send(r.ground.ad(r.packet(GET_IMAGE, [0, 1]))); const id = r.lastId;
    let before = chunks(r).length, ticks = 0, pinged = false;
    expect(before, 'in the call of the command').toBeLessThanOrEqual(16);
    while (!r.stages(id).includes(2)) {
      r.step(50); const now = chunks(r).length;
      expect(now - before).toBeLessThanOrEqual(16); before = now; expect(++ticks).toBeLessThan(100);
      if (ticks === 3) { expect(r.command(PING)).toEqual(DONE); pinged = now < 147; before = chunks(r).length; }
    }
    expect(pinged, 'a command is answered while the image is on its way').toBe(true);
    expect(chunks(r).map((c) => c.chunkIndex)).toEqual(indexes(0, 147));
    const packets = r.ground.packets.map((d) => d.packet);
    expect(packets.findLastIndex((p) => p.kind === 'verification' && p.commandId === id && p.stage === 2)).toBeGreaterThan(packets.findLastIndex((p) => p.kind === 'imageChunk'));
    expect(concat(...chunks(r).map((c) => c.data))).toEqual(jpeg(600_000));
  });

  test('lost frames of an image come again', () => {
    const r = connected({ camera: camera(100_000) }); image(r); r.ground.gaps = true;
    let n = 0;
    r.lost = (cadu) => ((tmRandomize(cadu.slice(4))[1] >>> 1) & 7) === 2 && ++n % 17 === 0;
    const parts = new Map<number, Uint8Array>(), take = () => chunks(r).forEach((c) => parts.set(c.chunkIndex, c.data));
    r.command(GET_IMAGE, [0, 1]); r.step(500); take();
    expect(parts.size > 0 && parts.size < 25, `${parts.size} of 25 chunks came`).toBe(true);
    expect(r.stages()).toContain(2);
    r.lost = () => false;
    const missing = indexes(0, 25).filter((i) => !parts.has(i));
    expect(r.command(GET_IMAGE, [0, 1, ...missing.slice(0, 8).flatMap((i) => [0, i, 0, 1])])).toEqual(DONE); take();
    expect(concat(...indexes(0, 25).map((i) => parts.get(i)!))).toEqual(jpeg(100_000));
  });

  test('an image whose connection drops starts again', () => {
    const r = connected({ camera: camera(600_000) }); image(r);
    r.send(r.ground.ad(r.packet(GET_IMAGE, [0, 1]))); r.step(100);
    const some = chunks(r).length; expect(some >= 1 && some <= 100, `${some}`).toBe(true);
    r.disconnect(); r.step(1000); r.connect().step(500);
    expect(chunks(r).length, 'nothing goes on by itself').toBe(some); expect(r.stages()).not.toContain(2);
    r.send(r.ground.ad(r.packet(GET_IMAGE, [0, 1]))); r.step(1000);
    expect(r.stages()).toEqual(DONE); expect(chunks(r).slice(some).map((c) => c.chunkIndex)).toEqual(indexes(0, 147));
  });

  test('a reset drops half of a command', () => {
    const r = connected(), g = r.ground, p = r.packet(PING), id = r.lastId;
    r.send(encodeCltu(g.frame(p.slice(0, 10), 1, { flags: 1 })));
    r.core.onText(reset(50)); newKeys(g, 50);
    r.send(encodeCltu(g.frame(p.slice(10), 1, { flags: 2 }))); r.step(50);
    expect(r.stages(id)).toEqual([]);
    expect(r.command(PING)).toEqual(DONE);
  });
});
