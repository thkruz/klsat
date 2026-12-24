import { Apid, Equipment, MAX_CHUNK, Opcode } from '@klsat/core';
import { describe, expect, it } from 'vitest';
import { encodePacket } from '../../core/src/codec.ts';
import { FRAME_BITS } from '../../core/src/link/space-link.ts';
import { MemoryStore } from '../../core/src/store.ts';
import { encodeCltu, pdu, u16 } from '../../core/test/ground.ts';
import { FakeClock, scheduleJson } from '../../core/test/harness.ts';
import { DONE, LinkRig, phoneLink, REFUSED } from '../../core/test/link-rig.ts';
import { TestReceiver } from '../../core/test/receiver.ts';
import { bundledProfile, Craft } from '../src/index.ts';

// KLSAT-2 at 8 kbit/s, where one frame takes 8920 / 8000 = 1.115 s. The ground of the rig fails on a gap in the frame counts.
const FRAME_S = FRAME_BITS / 8000, { GET_IMAGE, PING, SET_EQUIPMENT } = Opcode;
const picture = (size: number): Uint8Array => Uint8Array.from({ length: size }, (_, i) => i * 31 + Math.trunc(i / 251));

interface Options { setting?: number; schedule?: Parameters<typeof scheduleJson>[0]; paired?: object; store?: MemoryStore }
class Relay extends LinkRig {
  static start({ setting = Equipment.RATE_RELAY, schedule = {}, paired = {}, store }: Options = {}): Relay {
    const clock = new FakeClock();
    const craft: Craft = new Craft(bundledProfile('klsat-2')!, clock, () => rig.core.missionUtcMs(), {});
    const rig: Relay = new Relay({ clock, config: craft.config(), host: craft.providers, ...(store && { store, link: phoneLink() }) });
    // Parts of packets are gone when the transmitter stops.
    rig.texts.push = (t: string): number => { if (t.includes('"transmitting":false')) rig.ground.forgetParts(); return Array.prototype.push.call(rig.texts, t); };
    rig.core.onText(scheduleJson(schedule));
    rig.connect({ link: 1, ...paired }).step(200);
    if (schedule.contact !== false) { rig.rate(setting); rig.step(3000); }
    return rig;
  }
  rate(setting: number): void { this.ask(SET_EQUIPMENT, [Equipment.DOWNLINK_RATE, setting]); }
  /** Sends without waiting for the answer. */
  ask(opcode: number, args: number[] = []): number { this.send(this.ground.ad(this.packet(opcode, args))); return this.lastId; }
  /** Runs until [done] and returns the seconds it took. */
  until(done: () => boolean, limitS = 120): number {
    const from = this.clock.mono;
    while (!done()) { this.step(50); if (this.clock.mono - from > limitS * 1000) throw new Error('took too long'); }
    return (this.clock.mono - from) / 1000;
  }
  played(): string[] {
    return this.ground.packets.flatMap(({ packet: p }) => ((p.kind === 'housekeeping' || p.kind === 'sensors') && p.playback ? [`${p.kind} ${p.utcMs}`] : []));
  }
}

describe('the relay rate', () => {
  it('sends frames one at a time, and all telemetry fits', () => {
    const r = Relay.start(), from = r.ground.packets.length, frames: number[] = [];
    for (let t = 0, seen = r.ground.frames.length; t < 120_000; t += 50) {
      r.step(50); const now = r.ground.frames.length;
      expect(now - seen).toBeLessThanOrEqual(1);
      if (now > seen) frames.push(r.clock.mono);
      seen = now;
    }
    expect(Math.abs(frames.length - 120 / FRAME_S)).toBeLessThan(1);
    for (let i = 1; i < frames.length; i++) expect(Math.abs(frames[i] - frames[i - 1] - FRAME_S * 1000)).toBeLessThanOrEqual(50);
    const kinds = r.ground.packets.slice(from).map((d) => d.packet.kind), count = (kind: string): number => kinds.filter((k) => k === kind).length;
    for (const kind of ['housekeeping', 'sensors', 'attitude', 'craftStatus']) expect(Math.abs(count(kind) - 120), kind).toBeLessThanOrEqual(2);
  });

  it('keeps telemetry fresh', () => {
    const r = Relay.start();
    for (let t = 0, seen = r.ground.packets.length; t < 60_000; t += 50) {
      r.step(50);
      for (; seen < r.ground.packets.length; seen++) {
        const { packet: p } = r.ground.packets[seen];
        if (p.kind === 'housekeeping') expect(r.clock.utcMs() - p.utcMs).toBeLessThan(2 * FRAME_S * 1000 + 100);
      }
    }
  });

  it('sends a picture beside telemetry and answers', () => {
    const r = Relay.start(), size = 3 * MAX_CHUNK, id = r.ask(GET_IMAGE, [0, r.images.save(picture(size), 0)]);
    const chunks = () => r.received('imageChunk');
    r.until(() => chunks().length === 1);
    const from = r.ground.frames.length, ping = r.ask(PING);
    expect(r.until(() => r.stages(ping).length === 2)).toBeLessThan(2 * FRAME_S + 0.1);
    r.until(() => r.stages(id).length === 2);
    expect(r.stages(id)).toEqual(DONE);
    expect(chunks().map((c) => c.chunkIndex)).toEqual([0, 1, 2]);
    // Telemetry alone needs more than a third of the frames.
    const live = r.ground.frames.slice(from).filter((f) => f.vc === 0).length / (r.ground.frames.length - from);
    expect(live).toBeGreaterThan(0.3); expect(live).toBeLessThan(0.7);
  });

  it('sends a file, and repeats what gets lost', () => {
    const r = Relay.start({ paired: { files: 1 } }), data = picture(6000), receiver = new TestReceiver(), id = r.ask(GET_IMAGE, [0, r.images.save(data, 0)]);
    let seen = 0, pdus = 0;
    r.until(() => {
      const all = r.received('filePdu');
      for (; seen < all.length; seen++) if (++pdus !== 3) receiver.receive(all[seen].pdu);
      for (let p; (p = receiver.nextPdu(r.clock.mono));) r.send(r.ground.ad(encodePacket({ kind: 'filePdu', pdu: p, fromGround: true }, 0)));
      return receiver.complete;
    });
    expect(r.stages(id)).toEqual(DONE);
    expect(receiver.data).toEqual(data);
  });

  describe('out of contact', () => {
    const start = (files: boolean): Relay => {
      const r = Relay.start({ schedule: { contact: false, events: [] }, paired: files ? { files: 1 } : {} });
      r.rate(Equipment.RATE_RELAY); r.step(3000); return r;
    };
    const down = (r: Relay): boolean => { const n = r.ground.frames.length; r.step(3000); return r.ground.frames.length > n; };

    it('sends a whole file, then goes off 60 s after the last frame of the ground', () => {
      const r = start(true), data = picture(95_163), receiver = new TestReceiver(); let seen = 0, last = 0;
      r.ask(GET_IMAGE, [0, r.images.save(data, 0)]);
      expect(r.until(() => {
        const all = r.received('filePdu');
        for (; seen < all.length; seen++) receiver.receive(all[seen].pdu);
        for (let p; (p = receiver.nextPdu(r.clock.mono));) { r.send(r.ground.ad(encodePacket({ kind: 'filePdu', pdu: p, fromGround: true }, 0))); last = r.clock.mono; }
        return receiver.complete;
      }, 400)).toBeGreaterThan(120);
      expect(receiver.data).toEqual(data);
      r.step(last + 55_000 - r.clock.mono); expect(down(r)).toBe(true);
      r.step(6000); expect(down(r)).toBe(false);
    });

    it('sends all image chunks, then goes off after 60 s', () => {
      const r = start(false), id = r.ask(GET_IMAGE, [0, r.images.save(picture(95_163), 0)]);
      expect(r.until(() => r.stages(id).length === 2, 400)).toBeGreaterThan(120);
      expect(r.stages(id)).toEqual(DONE);
      r.step(50_000); expect(down(r)).toBe(true);
      r.step(12_000); expect(down(r)).toBe(false);
    });

    it('stops 30 min after the last frame of the ground', () => {
      const r = start(false), id = r.ask(GET_IMAGE, [0, r.images.save(picture(2_000_000), 0)]);
      r.step(1_795_000); expect(down(r)).toBe(true);
      r.step(6000); expect(down(r)).toBe(false);
      expect(r.stages(id)).toEqual([1, 3]); expect(r.reasons(id).at(-1)).toBe(4);
    });
  });

  it.each([true, false])('plays the recorder back, confirmed: %s', (playbackAck) => {
    const r = Relay.start({ schedule: { contact: false, events: [[60, 'AOS']] }, paired: { playbackAck } });
    r.step(59_000); r.rate(Equipment.RATE_RELAY); // the uplink is always heard, and the transmitter stays on a while for it
    r.step(1500);
    const depth = r.core.recorderDepth; expect(depth).toBeGreaterThan(20);
    let seen = 0;
    r.until(() => {
      for (; seen < r.ground.packets.length; seen++) {
        const { packet: p, sequence } = r.ground.packets[seen];
        if (playbackAck && (p.kind === 'housekeeping' || p.kind === 'sensors') && p.playback) {
          r.core.onText(JSON.stringify({ type: 'playback_ack', apid: p.kind === 'housekeeping' ? Apid.HOUSEKEEPING : Apid.SENSORS, seqs: [sequence] }));
        }
      }
      return r.core.recorderDepth === 0 && r.played().filter((p) => p.startsWith('sensors')).length >= depth;
    });
    r.step(12_000);
    expect(new Set(r.played()).size, 'nothing twice').toBe(r.played().length);
  });

  it('shares the link between the recorder and a picture, also when no confirmation arrives', () => {
    const r = Relay.start({ schedule: { contact: false, events: [[400, 'AOS']] }, paired: { playbackAck: true } });
    r.step(399_000); r.rate(Equipment.RATE_RELAY); r.step(1500);
    const from = r.ground.packets.length, id = r.ask(GET_IMAGE, [0, r.images.save(picture(3 * MAX_CHUNK), 0)]);
    expect(r.until(() => r.stages(id).length === 2)).toBeLessThan(60);
    expect(r.played().length).toBeGreaterThan(20);
    const live = r.ground.packets.slice(from).filter(({ packet: p }) => p.kind === 'housekeeping' && !p.playback);
    expect(live.length, 'live telemetry goes on').toBeGreaterThan(30);
  });

  it('answers the command that chooses it', () => {
    const r = Relay.start({ setting: Equipment.RATE_LOW }); r.ask(GET_IMAGE, [0, r.images.save(picture(200 * MAX_CHUNK), 0)]); r.step(1000);
    r.rate(Equipment.RATE_RELAY); const id = r.lastId;
    expect(r.until(() => r.stages(id).length === 2)).toBeLessThan(2 * FRAME_S + 0.1);
  });

  it('reports a refused frame during a picture without an association for telemetry', () => {
    const r = Relay.start(), g = r.ground; r.ask(GET_IMAGE, [0, r.images.save(picture(40 * MAX_CHUNK), 0)]); r.step(3000);
    r.send(g.security(pdu(0x2e, u16(17)))); r.step(3000);
    r.send(encodeCltu(g.frame(r.packet(PING), 77, { number: 2 })));
    expect(r.until(() => g.fsrSpi === 77)).toBeLessThan(3 * FRAME_S);
    const from = g.frames.length; r.step(10_000);
    expect(g.frames.slice(from).filter((f) => f.vc === 2).length, 'the picture goes on').toBeGreaterThan(5);
  });

  it('still answers when its numbers run out', () => {
    let full = false;
    const store = new (class extends MemoryStore { override putString(k: string, v: string): void { if (full) throw new Error('full'); super.putString(k, v); } })();
    const r = Relay.start({ store }), asked: number[] = []; full = true;
    const live = () => r.ground.frames.findLast((f) => f.vc === 0)!.iv!;
    r.core.setAttitudePeriodMs(50); r.core.onText(scheduleJson({ linkMode: 'ENGINEERING' })); r.until(() => live() > 4080, 1000); // faster
    r.core.onText(scheduleJson()); r.step(3000); expect(r.core.connectionToClose).toBeNull();
    // The craft notices in the tick after a frame, so there has to be a command in each.
    for (let i = 0; r.core.connectionToClose === null; i++) { if (i > 6000) throw new Error('still open'); if (live() > 4090) asked.push(r.ask(PING)); r.step(50); }
    expect(asked.length).toBeGreaterThan(10); expect(asked.map((id) => r.stages(id))).toEqual(asked.map(() => REFUSED));
  });

  it('loses nothing when the ground goes back to a faster rate', () => {
    const r = Relay.start(), size = 8 * MAX_CHUNK, id = r.ask(GET_IMAGE, [0, r.images.save(picture(size), 0)]);
    r.step(8000);
    r.rate(Equipment.RATE_HIGH);
    expect(r.until(() => r.stages(id).length === 2)).toBeLessThan(1);
    expect(r.received('imageChunk').map((c) => c.chunkIndex)).toEqual([0, 1, 2, 3, 4, 5, 6, 7]);
    const attitude = r.received('attitude').length; r.step(10_000);
    expect(Math.abs(r.received('attitude').length - attitude - 50)).toBeLessThanOrEqual(1);
    const sequences = r.ground.packets.filter((d) => d.packet.kind === 'housekeeping').map((d) => d.sequence);
    expect(sequences).toEqual(sequences.map((_, i) => sequences[0] + i));
  });

  it('gives no transmit credit for the time at the relay rate', () => {
    const r = Relay.start(); r.step(60_000); r.rate(Equipment.RATE_LOW);
    const size = 40 * MAX_CHUNK, id = r.ask(GET_IMAGE, [0, r.images.save(picture(size), 0)]);
    expect(r.until(() => r.stages(id).length === 2)).toBeGreaterThan((size * 8) / 125_000);
  });

  it('drops what waits when contact ends, and rejects the picture', () => {
    const r = Relay.start({ schedule: { events: [[15, 'LOS'], [30, 'AOS']] } }), id = r.ask(GET_IMAGE, [0, r.images.save(picture(8 * MAX_CHUNK), 0)]);
    r.step(11_000);
    const frames = r.ground.frames.length; r.step(6000);
    expect(r.ground.frames.length - frames, 'only the answer still goes out').toBeLessThanOrEqual(2);
    expect(r.answers(r.ground.packets, id).at(-1)).toMatchObject({ stage: 3, reason: 4 });
    r.step(20_000); expect(r.stages(r.ask(PING))).toEqual([]); r.step(3000); expect(r.stages()).toEqual(DONE);
  });

  it('is as fast as a cable in ENGINEERING', () => {
    const r = Relay.start({ schedule: { linkMode: 'ENGINEERING' } }), id = r.ask(GET_IMAGE, [0, r.images.save(picture(8 * MAX_CHUNK), 0)]);
    expect(r.until(() => r.stages(id).length === 2)).toBeLessThan(0.5);
    const attitude = r.received('attitude').length; r.step(10_000); expect(r.received('attitude').length - attitude).toBeGreaterThanOrEqual(49);
  });

  it('tells the ground its rate', () => {
    const r = Relay.start(), state = () => r.texts.map((t) => JSON.parse(t)).findLast((o) => o.type === 'sim_state');
    expect(state().downlinkBitRateBps).toBe(8000);
    r.rate(Equipment.RATE_LOW); expect(state().downlinkBitRateBps).toBe(125_000);
    r.rate(Equipment.RATE_HIGH); expect(state().downlinkBitRateBps).toBeUndefined();
  });
});
