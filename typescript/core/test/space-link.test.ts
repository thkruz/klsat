import { describe, expect, test } from 'vitest';
import { bytesOf, concat, equalBytes, hex, textBytes, toHex } from '../src/bytes.ts';
import { Opcode, Reason } from '../src/codec.ts';
import { channelId } from '../src/link/security/associations.ts';
import { gcmOpen } from '../src/link/security/crypto.ts';
import { SpaceLink, trainingKeys } from '../src/link/space-link.ts';
import { PowerSaveController } from '../src/power-save.ts';
import { MemoryStore } from '../src/store.ts';
import { encodeCltu, flip, KEY_IDS, otar, pdu, SCID, testKey, testKeys, testKeyText, u16 } from './ground.ts';
import { FakeCamera, overrideArgs, scheduleJson } from './harness.ts';
import { connected, DONE, LinkRig, phoneLink, simLink, TestGround } from './link-rig.ts';

const { PING, SET_MODE, CAPTURE, GET_IMAGE, SET_OVERRIDE, CLEAR_OVERRIDE } = Opcode;
const STATE = 'link.0a1.sdls.state';
const channel = (vc: number, map = 0) => bytesOf(channelId(SCID, vc, map), 4);
const reset = (offset: number, tcNumbersFrom: unknown = { 1: 2000, 2: 3000, 4: 1 }) => JSON.stringify({ type: 'link_reset', keys: JSON.parse(testKeyText(offset)), tcNumbersFrom });
const wrongKey = { key: testKey(99) };

describe('commands and frames', () => {
  test('the hello offers the link and the answer turns it on', () => {
    const r = new LinkRig();
    r.core.linkOpened(r); r.core.sendHello(); r.step(1500);
    expect(r.hello().capabilities.link).toEqual({ version: 1, scid: 161 });
    expect(r.plain.length > 0 && r.ground.frames.length === 0, 'plain packets until the ground has answered').toBe(true);
    const before = r.plain.length;
    r.core.onText('{"type":"paired","missionId":"m-1","link":1}'); r.step(2000);
    expect(r.plain.length).toBe(before);
    expect(r.received('housekeeping').length).toBeGreaterThan(0);
    expect(new LinkRig({ link: null }).connect().offered).toBe(false);
  });

  test('a command in a CLTU is answered in a CADU', () => {
    const r = connected();
    expect(r.command(PING)).toEqual(DONE);
    expect(r.ground.channels[r.ground.packets.findLastIndex((d) => d.packet.kind === 'verification')]).toBe(0);
    expect([r.ground.reportValue, r.answers(r.plain).length, r.ground.fsrSpi, r.ground.fsrFlags]).toEqual([1, 0, 1, '0000']);
  });

  test('one bit error per codeword is corrected', () => {
    const r = connected(), cltu = r.ground.ad(r.packet(PING));
    r.send(flip(cltu, ...Array.from({ length: (cltu.length - 10) / 8 }, (_, i) => 16 + i * 64 + ((i * 11) % 63)))); r.step(50);
    expect(r.stages()).toEqual(DONE);
    // Two in the first codeword: the frame is gone, and the same frame sent again is taken.
    const next = r.ground.ad(r.packet(PING));
    r.send(flip(next, 20, 40)); r.step(50); expect(r.stages()).toEqual([]);
    r.send(next); r.step(50); expect(r.stages()).toEqual(DONE);
  });

  test('duplicates and gaps', () => {
    const r = connected(), g = r.ground, one = g.ad(r.packet(PING)), id = r.lastId;
    r.send(one); r.send(one); r.step(50);
    expect(r.stages(id), 'FARM-1 drops the repeated frame').toEqual(DONE);
    const two = g.ad(r.packet(PING)), three = g.ad(r.packet(PING));
    r.send(three); r.step(50);
    expect([g.retransmit, g.lockout, g.reportValue, r.stages()]).toEqual([true, false, 1, []]);
    r.send(two); r.send(three); r.step(50);
    expect([g.retransmit, g.reportValue, r.stages()]).toEqual([false, 3, DONE]);
    // The operator's resend is a new frame with the old command number.
    r.command(PING, [], id);
    expect(r.reasons(id).at(-1)).toBe(Reason.DUPLICATE);
  });

  test('lockout stops commands but not SAFE', () => {
    const r = connected(), g = r.ground, sent = (b: Uint8Array) => { r.send(b); r.step(50); };
    r.command(PING);
    // A forged frame needs no key for this.
    sent(encodeCltu(g.frame(r.packet(PING), 1, { ns: 100, number: 9, ...wrongKey })));
    expect(g.lockout).toBe(true);
    expect(r.command(PING)).toEqual([]);
    const b = g.farmB;
    expect(r.safe()).toEqual(DONE); expect(r.core.mode).toBe(0);
    expect([g.lockout, g.farmB], 'the CLCW is about VC 0 only').toEqual([true, b]);
    sent(g.setVr(50)); expect(g.lockout && g.reportValue !== 50).toBe(true);
    sent(g.unlock()); expect(g.lockout).toBe(false);
    sent(g.setVr(50)); expect(g.reportValue).toBe(50);
    expect(r.command(PING)).toEqual(DONE);
  });

  test('forged, replayed and unknown frames are refused and reported', () => {
    const r = connected(), g = r.ground;
    r.command(PING);
    const flags = (spi: number, number: number, more = {}) => { r.send(encodeCltu(g.frame(r.packet(SET_MODE, [0]), spi, { number, ...more }))); r.step(50); expect(r.stages()).toEqual([]); return g.fsrFlags; };
    expect(flags(1, 2, wrongKey)).toBe('1010');
    expect(flags(1, 1)).toBe('1100');
    expect(flags(1, 5000)).toBe('1100');
    expect(flags(77, 2)).toBe('1001'); expect(g.fsrSpi).toBe(77);
    expect(flags(4, 2), 'the SA of another channel').toBe('1001');
    expect(g.reportValue, 'FARM-1 took them all, because it comes first').toBe(6);
    expect(r.command(PING)).toEqual(DONE); expect(g.fsrFlags, 'the alarm stays').toBe('1000');
    expect(r.secured(pdu(0x37))).toBeNull(); expect(g.fsrFlags).toBe('0000');
  });

  test('procedures travel in space packets', () => {
    const r = connected(), g = r.ground, ping = g.securityPacket(pdu(0x31));
    expect(r.secured(pdu(0x31))).toBe('b10000');
    const replies = r.securityReplies().length, changed = (at: number, v: number) => { const p = ping.slice(); p[at] = v; return p; };
    const ignored = (what: string, data: Uint8Array, more: object, spi = 2) => { r.send(encodeCltu(g.frame(data, spi, more))); r.step(50); expect(r.securityReplies().length, what).toBe(replies); };
    ignored('the raw octets', pdu(0x31), { map: 1 });
    ignored('another APID', changed(1, 0x0d), { map: 1 });
    ignored('a telemetry packet', changed(0, 0), { map: 1 });
    ignored("the commands' MAP", ping, {}, 1);
    ignored('a wrong key', ping, { map: 1, number: 90, ...wrongKey });
    // SA status and ping in one frame.
    r.send(encodeCltu(g.frame(concat(g.securityPacket(pdu(0x1f, u16(4))), ping), 2, { map: 1 }))); r.step(50);
    expect(r.securityReplies().slice(replies)).toEqual(['9f0018000403', 'b10000']);
  });

  test('a command over several segments', () => {
    const r = connected(), p = r.packet(PING);
    for (const [data, flags] of [[p.slice(0, 5), 1], [p.slice(5, 9), 0], [p.slice(9), 2]] as const) r.send(encodeCltu(r.ground.frame(data, 1, { flags })));
    r.step(50); expect(r.stages()).toEqual(DONE);
  });

  test('key change from end to end', () => {
    const r = connected(), g = r.ground, up = testKey(201), down = testKey(202), challenge = new Uint8Array(16).fill(7);
    const step = (p: Uint8Array) => { const out = r.secured(p); expect(g.fsrFlags).toBe('0000'); return out; };
    for (const [id, key] of [[140, up], [141, down]] as const) {
      step(otar([id, key])); step(pdu(0x02, u16(id)));
      const reply = hex(step(pdu(0x04, u16(id), challenge))!);
      expect(gcmOpen(key, reply.slice(5, 17), reply.slice(17, 49))).toEqual(challenge);
      g.keys.set(id, key);
    }
    // Uplink: SPI 11 takes over from SPI 1.
    step(pdu(0x16, u16(11), u16(140), new Uint8Array(12))); step(pdu(0x1b, u16(11), channel(0)));
    expect(step(pdu(0x1f, u16(11)))).toBe('9f0018000b0b');
    g.sas.set(11, 140);
    const over11 = () => { r.send(encodeCltu(g.frame(r.packet(PING), 11))); r.step(50); return r.stages(); };
    expect(r.command(PING), 'both work in between').toEqual(DONE); expect(over11()).toEqual(DONE);
    step(pdu(0x1e, u16(1))); step(pdu(0x19, u16(1))); step(pdu(0x03, u16(128)));
    expect(over11()).toEqual(DONE); expect(r.command(PING)).toEqual([]);
    // Downlink: SPI 27 takes over VC 0 with its start. TestGround checks each frame with the key of its SPI.
    g.sas.set(27, 141);
    r.secured(pdu(0x26, u16(27), u16(141), new Uint8Array(12))); r.secured(pdu(0x2b, u16(27), channel(0)));
    g.sas.delete(17);
    expect(r.secured(pdu(0x2f, u16(27)))).toBe('af0018001b0b');
    r.secured(pdu(0x2e, u16(17))); r.secured(pdu(0x29, u16(17))); r.secured(pdu(0x03, u16(131)));
    expect(over11()).toEqual(DONE);
    // SAFE cannot lose its association.
    r.secured(pdu(0x1e, u16(4))); expect(r.safe()).toEqual(DONE);
    const said = [...r.log, ...r.texts].join('\n').toLowerCase();
    for (const k of [up, down, ...KEY_IDS.slice(1).map(testKey)]) expect(said).not.toContain(toHex(k));
  });

  test('a virtual channel without association is silent and idle frames carry both reports', () => {
    const r = connected(), g = r.ground;
    r.secured(pdu(0x2e, u16(17)));
    g.frames.splice(0, g.frames.length - 1);
    r.command(PING); r.step(3000);
    g.frames.shift();
    expect(g.frames.every((f) => f.vc === 7)).toBe(true); expect(g.frameKinds()).toEqual({ clcw: true, fsr: true });
    expect(r.log.filter((l) => l.includes('virtual channel 0 has no working')).length).toBe(1);
    r.secured(pdu(0x2b, u16(17), channel(0)));
    expect(r.command(PING)).toEqual(DONE);
  });
});

describe('restart and connection', () => {
  test('a restart goes on where it was', () => {
    const store = new MemoryStore(), r = connected({ store }), g = r.ground;
    r.command(PING); const old = g.ad(r.packet(PING)); r.send(old);
    r.send(encodeCltu(g.frame(r.packet(PING), 1, { ns: 100, number: 9, ...wrongKey })));
    r.step(50); r.disconnect();
    const live = () => g.frames.findLast((f) => f.vc === 0)!.iv!, iv = live(), vs = g.vs;
    // The ground stays, and its checks of the frame counts go on. Other first keys do not replace the saved ones.
    const s = connected({ store, link: { scid: SCID, keys: testKeys(50) }, ground: g });
    expect(live()).toBeGreaterThan(iv);
    expect([g.lockout, g.reportValue]).toEqual([true, 2]);
    expect(s.safe()).toEqual(DONE);
    s.send(g.unlock()); s.step(50); expect(g.reportValue).toBe(vs);
    s.send(g.setVr(1)); s.send(old); s.step(50); expect(g.fsrFlags, 'a replay from before the restart').toBe('1100');
    g.vs = 2; // FARM-1 took the number of the replayed frame
    expect(s.command(PING)).toEqual(DONE);
  });

  test('a restart without saved state still takes SAFE', () => {
    const r = connected(); for (let i = 0; i < 3; i++) r.command(PING); r.safe();
    const ground = new TestGround().takeNumbers(r.ground), s = connected({ ground });
    expect(s.safe(), "numbers ahead of the craft's, inside the window").toEqual(DONE);
    expect(s.command(PING), 'V(S) is not V(R)').toEqual([]); expect(ground.retransmit).toBe(true);
    s.send(ground.setVr(0)); s.step(50); expect(s.command(PING)).toEqual(DONE);
  });

  test('a new connection keeps counts and needs its own answer', () => {
    const r = connected(); r.command(PING); r.disconnect();
    const frames = r.ground.frames.length;
    r.connect({}); r.step(1500);
    expect(r.ground.frames.length).toBe(frames); expect(r.plain.length).toBeGreaterThan(0);
    r.disconnect(); r.connect(); r.step(1200);
    expect(r.ground.frames.length).toBeGreaterThan(frames); expect(r.ground.reportValue).toBe(1);
    expect(r.command(PING)).toEqual(DONE);
  });

  test('nothing is sent with a number that is not on disk', () => {
    let full = false;
    const store = new (class extends MemoryStore { override putString(k: string, v: string): void { if (full) throw new Error('full'); super.putString(k, v); } })();
    const r = connected({ store }), live = () => r.ground.frames.filter((f) => f.vc === 0), one = live().at(-1)!.iv!;
    full = true; r.step(3_600_000, 500);
    const last = live().at(-1)!.iv!;
    expect(last >= one + 1900 && last <= one + 4097, `${last}`).toBe(true);
    expect(r.ground.frames.at(-1)!.vc, 'idle frames go on').toBe(7);
    expect(r.log.filter((l) => l.includes('not saved')).length).toBe(1);
    full = false; r.step(2000);
    expect(live().find((f) => f.iv! > last)!.iv).toBe(last + 1);
    expect(r.command(PING)).toEqual(DONE);
  });

  test('numbers of other keys block the link until the reset', () => {
    const store = new MemoryStore(), r = connected({ store }); r.command(PING); r.disconnect();
    store.putString(STATE, store.getString(STATE)!.replace(toHex(testKey(128)), toHex(testKey(90))));
    const s = connected({ store, ground: r.ground }).step(1000), g = s.ground, from = g.frames.length;
    s.step(3000);
    expect(g.frames.length > from && g.frames.slice(from).every((f) => f.vc === 7)).toBe(true);
    expect(s.safe()).toEqual([]);
    expect(s.log.some((l) => l.includes('until link_reset'))).toBe(true); expect(s.log.join()).not.toContain(toHex(testKey(90)));
    s.core.onText(reset(50)); g.useKeys(50); g.lastTc.set(1, 1999);
    expect(s.safe()).toEqual(DONE); expect(s.command(PING)).toEqual(DONE);
  });

  test('every stored state is whole wherever the craft stops', () => {
    const states: string[] = [];
    const store = new (class extends MemoryStore { override putString(k: string, v: string): void { super.putString(k, v); if (k === STATE) states.push(v); } })();
    const r = connected({ store }), g = r.ground;
    for (const p of [otar([134, testKey(77)]), pdu(0x02, u16(134)), pdu(0x2e, u16(17)), pdu(0x26, u16(27), u16(134), new Uint8Array(12)), pdu(0x2b, u16(27), channel(0))]) {
      r.send(g.security(p)); if (p[0] === 0x2b) { g.keys.set(134, testKey(77)); g.sas.set(27, 134); }
      r.step(50);
    }
    expect(r.log.filter((l) => l.includes('refused'))).toEqual([]);
    expect(r.command(PING)).toEqual(DONE);
    r.core.onText(reset(50)); expect(r.acks()).toMatchObject([{ ok: true }]);
    expect(states.length).toBeGreaterThanOrEqual(7);
    for (const [i, state] of states.entries()) {
      const log: string[] = [], link = new SpaceLink(simLink(), new MemoryStore([[STATE, state]]), { nowMs: () => 0, log: (t) => log.push(t), sendCadu: () => {} });
      link.open(); link.send(0, Uint8Array.of(0, 1, 0xc0, 0, 0, 0, 0)); link.endOfTick();
      expect(log.filter((l) => l.includes('other keys')), `write ${i}`).toEqual([]);
    }
  });

  // Which side starts again, and with its state file or without.
  const kinds = ['stays', 'restarts', 'empty'];
  test.each(kinds.flatMap((c) => kinds.map((g) => [c, g])))('SAFE after craft %s, ground %s', (craft, side) => {
    let store = new MemoryStore();
    const one = connected({ store }), g = one.ground, old: Uint8Array[] = [];
    for (let i = 0; i < 3; i++) { const f = g.ad(one.packet(PING)); old.push(f); one.send(f); one.step(50); expect(one.stages()).toEqual(DONE); }
    const oldSafe = g.expedited(one.packet(SET_MODE, [0])); old.push(oldSafe); one.send(oldSafe); one.step(50);
    // The first half of a command that the connection cuts off, and one that never left the ground.
    one.send(encodeCltu(g.frame(one.packet(PING).slice(0, 9), 1, { flags: 1 })));
    old.push(g.ad(one.packet(PING)));
    const nextId = g.nextId;
    one.step(50); one.disconnect();

    const ground = side === 'stays' ? g : new TestGround();
    if (side === 'restarts') ground.takeNumbers(g);
    ground.nextId = nextId;
    if (craft === 'empty') { store = new MemoryStore(); ground.frames = []; }
    let r = one;
    if (craft === 'stays') { one.ground = ground; one.connect(); one.step(200); } else r = connected({ store, ground });
    if (craft === 'empty' || side === 'empty') {
      // The ground takes the numbers of the answer when they are higher than its own.
      r.core.onText(reset(50, Object.fromEntries([1, 2, 4].map((spi) => [spi, (ground.lastTc.get(spi) ?? 0) + 1]))));
      expect(r.acks(), r.log.join()).toMatchObject([{ ok: true }]);
      for (const spi of [1, 2, 4]) ground.lastTc.set(spi, r.acks()[0].tcNumbersFrom[spi] - 1);
      ground.useKeys(50);
    }
    const from = ground.packets.length;
    expect(r.safe(), r.log.slice(-5).join()).toEqual(DONE);
    r.send(ground.unlock()); r.send(ground.setVr(0)); const number = ground.lastTc.get(1) ?? 0;
    // The rest of the cut command must find nothing to complete.
    r.send(encodeCltu(ground.frame(r.packet(PING, [], nextId - 2).slice(9), 1, { flags: 2 })));
    for (const f of old) { r.send(ground.setVr(0)); r.send(f); r.step(50); }
    expect(ground.packets.slice(from).filter(({ packet: p }) => p.kind === 'verification' && p.commandId < nextId)).toEqual([]);
    r.send(ground.setVr(0)); expect(ground.lastTc.get(1)).toBeGreaterThan(number);
    expect(r.command(PING), r.log.slice(-5).join()).toEqual(DONE);
  });
});

describe('transmitter', () => {
  test('an idle frame at least once a second', () => {
    const r = connected(), g = r.ground;
    r.send(g.security(pdu(0x2e, u16(17)))); r.step(1000); // VC 0 is silent now, so only idle frames remain
    const before = g.frames.length; r.step(10_000);
    const more = g.frames.slice(before);
    expect(more.length >= 10 && more.length <= 12, `${more.length}`).toBe(true);
    expect(more.every((f) => f.vc === 7)).toBe(true);
  });

  test('engineering mode keeps the link without contact', () => {
    const r = connected();
    r.core.onText(scheduleJson({ linkMode: 'ENGINEERING', events: [[10, 'LOS']] })); r.step(12_000);
    const before = r.ground.frames.length; r.step(10_000);
    expect(r.ground.frames.length).toBeGreaterThanOrEqual(before + 10);
    expect(r.command(PING)).toEqual(DONE);
    expect(r.secured(pdu(0x31))).toBe('b10000');
  });

  test('mission mode out of contact is silent', () => {
    const r = connected(), g = r.ground;
    r.core.onText(scheduleJson({ events: [[10, 'LOS'], [40, 'AOS']] })); r.step(11_000);
    const before = g.frames.length; r.step(20_000);
    expect(g.frames.length).toBe(before);
    expect(r.secured(pdu(0x31)), 'a procedure is not carried out when its reply cannot be sent').toBeNull();
    r.step(12_000);
    expect(g.frames.length).toBeGreaterThan(before);
    const recorded = g.packets.map(({ packet: p }) => (p.kind === 'housekeeping' || p.kind === 'sensors') && p.playback);
    expect(recorded).toContain(true);
    expect(g.channels).toEqual(recorded.map((is) => (is ? 1 : 0)));
    expect(r.command(PING)).toEqual(DONE);
  });

  test('power save drops the connection and comes back', () => {
    const r = connected();
    let asleep = false, alarm = 0;
    const control = new PowerSaveController(r.core, r.clock, {
      radioControllable: false, record: () => {}, enterSleep: () => { asleep = true; r.disconnect(); }, armWake: (ms) => { alarm = r.clock.mono + ms; }, resume: () => { asleep = false; },
    });
    r.core.onText(scheduleJson({ validForS: 90_000, events: [[100, 'LOS'], [1000, 'AOS']] })); r.step(100);
    expect(r.command(SET_MODE, [2, 0, 0])).toEqual(DONE);
    for (let i = 0; i < 3000 && !asleep; i++) { r.step(100); control.onTick(); }
    expect(asleep).toBe(true);
    const frames = r.ground.frames.length;
    while (asleep) { r.clock.mono = alarm; control.onAlarm(); }
    r.connect();
    for (let i = 0; i < 20; i++) { r.step(100); control.onTick(); }
    while (r.ground.frames.length === frames && r.clock.mono < 3_000_000) r.step(1000);
    expect(r.command(PING), 'same counts, same numbers').toEqual(DONE);
  });

  test('images have their channel and take the time of their frames', () => {
    const r = connected({ camera: Object.assign(new FakeCamera(), { size: 50_000 }), config: { radio: RADIO } }), g = r.ground;
    r.core.onText(scheduleJson()); r.step(100);
    r.command(SET_MODE, [1]); r.command(CAPTURE); r.step(500);
    const start = r.clock.mono;
    r.send(g.ad(r.packet(GET_IMAGE, [0, 1])));
    while (!r.stages().includes(2) && r.clock.mono < start + 60_000) r.step(50);
    const took = r.clock.mono - start, frames = g.frames.filter((f) => f.vc === 2).length;
    expect(r.received('imageChunk').reduce((n, c) => n + c.data.length, 0)).toBe(50_000);
    expect(g.packets.every((d, i) => d.packet.kind !== 'imageChunk' || g.channels[i] === 2)).toBe(true);
    expect(frames >= 47 && frames <= 50, `${frames} frames`).toBe(true);
    expect(Math.abs(took - (frames * 1115 * 8 * 1000) / 40_000), `${took} ms`).toBeLessThanOrEqual(300);
  });
});
const RADIO = {
  downlinkHz: 437e6, transmitW: 1, downlinkBps: 40_000, downlinkRequiredEbN0Db: 6, uplinkHz: 435e6, receiveNoiseK: 600, uplinkBps: 9600, uplinkRequiredEbN0Db: 11,
  lineLossDb: 1, antennas: [{ boresight: [0, 0, -1], peakGainDbi: 2, beamwidthDeg: 90, floorGainDbi: -10 }],
};

describe('the simulator beside the link', () => {
  test('plain commands only for the simulator', () => {
    const r = connected(), args = overrideArgs(0, 1, 5);
    expect(r.plainCommand(SET_OVERRIDE, args)).toEqual(DONE); expect(r.stages()).toEqual([]);
    expect(r.plainCommand(CLEAR_OVERRIDE, [0])).toEqual(DONE);
    expect(r.plainCommand(SET_MODE, [0])).toEqual([]); expect(r.stages()).toEqual([]);
    expect(r.log.some((l) => l.includes('ignored plain command'))).toBe(true);
    r.command(SET_OVERRIDE, args);
    expect([r.stages(), r.reasons()]).toEqual([[3], [Reason.UNKNOWN_OPCODE]]);
  });

  test('a link reset gives both sides new keys and numbers', () => {
    const r = connected(), g = r.ground;
    r.command(PING); r.safe(); r.safe();
    r.core.onText(reset(50));
    expect(r.texts.at(-1)).toBe('{"type":"link_reset_ack","ok":true,"tcNumbersFrom":{"1":2000,"2":3000,"4":1,"11":1,"12":1,"14":1}}');
    g.useKeys(50);
    expect(r.command(PING), 'number too low').toEqual([]);
    g.lastTc.set(1, 1999); expect(r.command(PING)).toEqual(DONE);
    g.lastTc.set(4, 0); expect(r.safe()).toEqual(DONE);
    // The TM keys of any earlier file are refused, and nothing changes.
    r.core.onText(reset(0)); r.core.onText(reset(50));
    expect(r.acks().slice(1).map((a) => a.reason)).toEqual(Array(2).fill('TM key 131 is not new'));
    expect(r.command(PING)).toEqual(DONE);
    for (const bad of ['{"type":"link_reset"}', reset(80, { 1: 5 }), reset(80, 7), '{"type":"link_reset","keys":{},"tcNumbersFrom":{"1":1,"2":1,"4":1}}']) r.core.onText(bad);
    expect(r.acks().map((a) => a.ok)).toEqual([true, ...Array(6).fill(false)]); expect(r.command(PING)).toEqual(DONE);
    const said = [...r.log, ...r.texts].join('\n');
    expect(said).toContain('no TC number for SPI'); expect(said).toContain('resynchronized');
    for (const id of KEY_IDS) for (const o of [0, 50, 80]) if (id > 1) expect(said).not.toContain(toHex(testKey(id + o)));
  });

  test('a link reset only where allowed', () => {
    const r = connected({ link: phoneLink() });
    r.core.onText(reset(50)); r.step(50);
    expect(r.acks()).toEqual([{ type: 'link_reset_ack', ok: false, reason: 'not allowed on this craft' }]);
    const without = new LinkRig({ link: null }).connect(); without.core.onText(reset(50));
    expect(without.acks()).toEqual([]); expect(without.log).toContain('ignored control link_reset');
    expect(r.command(PING)).toEqual(DONE);
    // It is no telecommand either.
    const s = connected(); s.send(textBytes(reset(50))); s.step(50); expect(s.acks()).toEqual([]);
  });

  test('the bundled keys are the training keys', () => {
    const keys = trainingKeys(SCID);
    expect(keys.publicTraining).toBe(true);
    expect(keys.keys.map((k) => k.id)).toEqual(KEY_IDS);
    expect(equalBytes(keys.keys[0].bytes, trainingKeys(0x0a2).keys[0].bytes)).toBe(false);
  });
});
