import { describe, expect, test } from 'vitest';
import { concat, equalBytes, uint } from '../src/bytes.ts';
import { crc32, ModeReason, Opcode, Reason, Stage } from '../src/codec.ts';
import { CAPTURE_TIMEOUT_MS, Policy } from '../src/flight-core.ts';
import type { FlightConfig } from '../src/flight-core.ts';
import type { BatterySample, SensorsSample } from '../src/providers.ts';
import { SunModel } from '../src/schedule.ts';
import { MemoryImageStore } from '../src/providers.ts';
import { MemoryStore } from '../src/store.ts';
import { shared } from './ground.ts';
import { FakeCamera, overrideArgs, Rig, START_MONO } from './harness.ts';
import type { ScheduleOptions } from './harness.ts';

const { PING, SET_MODE, CAPTURE, LIST_IMAGES, GET_IMAGE, SET_OVERRIDE, CLEAR_OVERRIDE, SET_FAULT } = Opcode;
const stages = (r: Rig, id: number) => r.answers(id).map((v) => v.stage);
const rejected = (r: Rig, id: number, reason: number) => expect(r.answers(id).map((v) => [v.stage, v.reason])).toEqual([[Stage.REJECTED, reason]]);
const channel = (r: Rig, i: number) => r.last('housekeeping').channels[i];
const flying = (schedule: ScheduleOptions) => { const r = new Rig(); r.schedule(schedule); return r; };
const nominal = (host?: ConstructorParameters<typeof Rig>[1]) => { const r = new Rig({}, host); r.setMode(1); return r; };
/** Recorded frames come first and in order, and live ones after them. */
const playedBack = (all: { playback: boolean; utcMs: number }[]) => {
  const live = all.findIndex((p) => !p.playback), play = all.slice(0, live);
  expect(all.slice(live).some((p) => p.playback)).toBe(false);
  expect(play.length).toBeGreaterThanOrEqual(25);
  expect(play.every((p, i) => !i || p.utcMs > play[i - 1].utcMs)).toBe(true);
};
const between = (n: number, from: number, to: number) => expect(n >= from && n <= to, `${n} in ${from}..${to}`).toBe(true);

describe('telemetry', () => {
  test('boots in SAFE and counts boots', () => {
    const store = new MemoryStore(), r = new Rig({}, { store });
    expect([r.core.mode, r.core.bootCount]).toEqual([0, 1]);
    r.step(1000);
    expect(r.all('housekeeping')[0]).toMatchObject({ mode: 0, bootCount: 1 });
    expect(new Rig({}, { store }).core.bootCount).toBe(2);
    expect(r.all('attitude').length).toBeGreaterThan(0);
  });

  test('mission time is that of housekeeping', () => {
    const r = new Rig(); r.step(2000);
    expect(r.core.missionElapsedS, 'no schedule').toBe(0);
    r.schedule(); r.step(5000);
    expect(r.core.missionElapsedS).toBeGreaterThan(0);
    expect(Math.abs(r.last('housekeeping').missionElapsedS - r.core.missionElapsedS)).toBeLessThanOrEqual(30);
  });

  test('rates and sequence counts', () => {
    const r = new Rig(); r.step(10_000);
    expect([r.all('housekeeping').length, r.all('attitude').length]).toEqual([10, 50]);
    expect(r.packets.filter((d) => d.packet.kind === 'housekeeping').map((d) => d.sequence)).toEqual([0, 1, 2, 3, 4, 5, 6, 7, 8, 9]);
  });

  test('the attitude period is settable and clamped', () => {
    const r = new Rig(); r.core.setAttitudePeriodMs(1000); r.step(10_000);
    expect(r.all('attitude').length).toBe(10);
    for (const [ms, taken] of [[5, 100], [60_000, 2000], [200, 200]]) { r.core.setAttitudePeriodMs(ms); expect(r.core.attitudePeriodMs).toBe(taken); }
  });

  test('attitude off, and a long pause gives no flood', () => {
    const r = new Rig(), counts = () => [r.all('housekeeping').length, r.all('attitude').length];
    r.step(2000); r.core.setAttitudePeriodMs(0); expect(r.core.attitudePeriodMs).toBe(0);
    const [hk, att] = counts(); r.step(5000);
    expect(counts()).toEqual([hk + 5, att]);
    // Back on, after a 5 minute stall in one tick.
    r.core.setAttitudePeriodMs(200); r.step(300_000, 300_000);
    expect(counts()[0] - hk - 5).toBeLessThanOrEqual(6); expect(counts()[1] - att).toBeLessThanOrEqual(6);
  });

  test('bad inputs do not stop it', () => {
    const r = new Rig();
    for (const t of ['not json', '{"type":"schedule"}']) r.core.onText(t);
    r.core.onBinary(new Uint8Array(3));
    r.core.onText('{"type":"paired","missionId":"abc"}'); expect(r.core.missionId).toBe('abc');
  });
});

describe('hello', () => {
  const hello = (config: Partial<FlightConfig>) => JSON.parse(new Rig(config).core.helloJson());
  test('names the platform and what it has', () => {
    const r = new Rig(); r.core.sendHello();
    expect(r.texts.map((t) => JSON.parse(t))).toMatchObject([{ type: 'hello', target: 'sim', protocol: 2 }]);
    expect(hello({})).not.toHaveProperty('device');
    expect(hello({ device: { manufacturer: 'LGE', model: 'Nexus 5' } }).device).toEqual({ manufacturer: 'LGE', model: 'Nexus 5' });
    expect(hello({ capabilities: { light: true, pressure: true, mag: true } }).capabilities).toMatchObject({ light: true, pressure: true, mag: true, proximity: false, accel: false, gyro: false });
  });

  // The fixtures leave out what they are not about, so the hello may have more.
  test.each<[string, any]>(shared('protocol/hello-fixtures.json').map((f: any) => [f.name, f]))('fixture %s', (_, f) => {
    const wanted = JSON.parse(f.text), { battery, link } = wanted.capabilities, radio = wanted.craft?.radio;
    const made = hello({
      target: wanted.target, build: wanted.build, capabilities: { battery }, device: f.device ?? undefined, link: link && { scid: link.scid },
      craft: wanted.craft && { id: wanted.craft.id, name: wanted.craft.name },
      radio: radio && {
        downlinkHz: radio.downlink.frequencyHz, transmitW: radio.downlink.powerW, downlinkBps: radio.downlink.bitRateBps, downlinkLowBps: radio.downlink.lowBitRateBps, downlinkRelayBps: radio.downlink.relayBitRateBps,
        downlinkRequiredEbN0Db: radio.downlink.requiredEbN0Db, uplinkHz: radio.uplink.frequencyHz, receiveNoiseK: radio.uplink.systemTemperatureK,
        uplinkBps: radio.uplink.bitRateBps, uplinkRequiredEbN0Db: radio.uplink.requiredEbN0Db, lineLossDb: radio.lineLossDb, antennas: radio.antennas,
      },
    });
    if (wanted.craft) delete wanted.craft.attitudeReference; // only with a vehicle model
    expect(made).toMatchObject(wanted);
    expect('device' in made).toBe(f.device !== null);
  });
});

describe('commands', () => {
  test('ping and rejections carry the command ID', () => {
    const r = new Rig();
    expect(stages(r, r.command(PING))).toEqual([1, 2]);
    rejected(r, r.command(99), Reason.UNKNOWN_OPCODE);
    rejected(r, r.command(SET_FAULT, [1, 1]), Reason.UNKNOWN_OPCODE); // no hardware model to break
    rejected(r, r.command(SET_MODE, [3]), Reason.BAD_ARGUMENTS);
  });

  test('a duplicate has no second effect and survives a restart', () => {
    const host = { store: new MemoryStore(), images: new MemoryImageStore(), camera: new FakeCamera() }, r = nominal(host);
    r.command(CAPTURE, [], 500); r.step(100); r.clear();
    r.command(CAPTURE, [], 500);
    expect([host.camera.shots, host.images.list().length]).toEqual([1, 1]);
    expect(r.answers(500)).toMatchObject([{ stage: Stage.COMPLETED, reason: Reason.DUPLICATE }]);
    const after = nominal(host); after.command(CAPTURE, [], 500);
    expect(host.camera.shots).toBe(1); expect(after.answers(500).map((v) => v.reason)).toEqual([Reason.DUPLICATE]);
  });

  test('the history keeps the last 256', () => {
    const r = new Rig(); for (let i = 1; i <= 300; i++) r.command(PING, [], i);
    r.clear(); r.command(PING, [], 300); expect(r.answers(300).map((v) => v.reason)).toEqual([Reason.DUPLICATE]);
    r.command(PING, [], 1); expect(stages(r, 1), 'forgotten, so it runs again').toEqual([1, 2]);
  });
});

describe('pictures', () => {
  test('refused in SAFE, taken in NOMINAL, and a camera that fails', () => {
    const r = new Rig();
    rejected(r, r.command(CAPTURE), Reason.WRONG_MODE); expect(r.camera.shots).toBe(0);
    r.setMode(1); const id = r.command(CAPTURE); r.step(100);
    expect(stages(r, id)).toEqual([1, 2]); expect(uint(r.answers(id)[1].payload, 0, 2)).toBe(1);
    r.camera.fail = true; const bad = r.command(CAPTURE); r.step(100);
    expect(r.result(bad)).toEqual([Stage.REJECTED, Reason.HARDWARE_FAILURE]);
  });

  test('list and chunks', () => {
    const r = nominal(); r.command(CAPTURE); r.step(100);
    const list = r.answers(r.command(LIST_IMAGES)).at(-1)!.payload; expect([list[0], list.length]).toEqual([1, 19]);
    const get = r.command(GET_IMAGE, [0, 1]), chunks = r.all('imageChunk'), whole = concat(...chunks.map((c) => c.data));
    expect(chunks.map((c) => c.data.length)).toEqual([4096, 4096, 10_000 - 8192]);
    expect(chunks[0]).toMatchObject({ crc32: crc32(whole), totalLength: 10_000 }); expect(equalBytes(whole, r.camera.picture())).toBe(true);
    expect(r.answers(get).at(-1)).toMatchObject({ stage: 2 }); expect(r.answers(get).at(-1)!.payload[3]).toBe(3);
    rejected(r, r.command(GET_IMAGE, [0, 9]), Reason.NOT_FOUND);
  });

  test('only the ranges asked for', () => {
    const r = nominal(); r.command(CAPTURE); r.step(100); // chunks 0, 1, 2
    const ask = (...ranges: number[]) => { r.clear(); const id = r.command(GET_IMAGE, [0, 1, ...ranges]); return { sent: r.all('imageChunk').map((c) => c.chunkIndex), end: r.answers(id).at(-1)! }; };
    expect(ask(0, 1, 0, 1).sent).toEqual([1]);
    expect(ask(0, 2, 0, 1, 0, 0, 0, 1).sent).toEqual([0, 2]);
    expect(ask(0, 0, 0, 2, 0, 1, 0, 2).sent, 'overlapping ranges send a chunk once').toEqual([0, 1, 2]);
    expect(ask(0, 1, 0, 1).end.payload[3], 'the count of the whole image').toBe(3);
    for (const bad of [[0], [0, 1], [0, 1, 0, 0], [0, 3, 0, 1], [0, 1, 0, 3], Array.from({ length: 33 * 4 }, (_, i) => Number(i % 4 === 3))]) {
      expect(ask(...bad)).toMatchObject({ sent: [], end: { stage: Stage.REJECTED, reason: Reason.BAD_ARGUMENTS } });
    }
  });

  test('housekeeping goes on during a slow capture, and one more is refused', () => {
    const r = nominal(); r.camera.hold = true;
    const id = r.command(CAPTURE); expect(stages(r, id)).toEqual([1]); expect(r.core.captureState).toBe(1);
    r.clear(); r.step(4000);
    expect(r.all('housekeeping').map((h) => h.captureState)).toEqual([1, 1, 1, 1]); expect(r.all('attitude').length).toBe(20);
    expect(r.answers(id), 'still running').toEqual([]);
    rejected(r, r.command(CAPTURE), Reason.BUSY);
    r.command(CAPTURE, [], id); expect(r.answers(id).map((v) => v.reason)).toEqual([Reason.DUPLICATE]);
    expect(r.camera.shots).toBe(1); r.clear();
    r.camera.complete(); r.step(100);
    expect(stages(r, id)).toEqual([2]); expect([r.core.captureState, r.images.list().length]).toEqual([2, 1]);
  });

  test('a capture that takes too long is a hardware failure', () => {
    const r = nominal(); r.camera.hold = true;
    const id = r.command(CAPTURE); r.step(CAPTURE_TIMEOUT_MS + 1000);
    expect(r.result(id)).toEqual([Stage.REJECTED, Reason.HARDWARE_FAILURE]); expect(r.core.captureState).toBe(3);
    r.camera.complete(); r.step(100); expect(r.images.list(), 'the late result is dropped').toEqual([]);
    r.camera.hold = false; const next = r.command(CAPTURE); r.step(100); expect(stages(r, next)).toEqual([1, 2]);
  });
});

describe('contact', () => {
  const pass: ScheduleOptions = { rate: 10, events: [[100, 'LOS'], [200, 'CAPTURE'], [400, 'AOS']] };

  test('records without contact, plays back in contact, and takes the scheduled picture', () => {
    const r = nominal(); r.schedule(pass);
    expect(r.texts.some((t) => t.includes('schedule_ack') && t.includes('m-1'))).toBe(true);
    r.step(25_000);
    between(r.all('housekeeping').length, 9, 11); expect(r.all('housekeeping').some((h) => h.playback)).toBe(false);
    between(r.core.recorderDepth, 13, 16); expect([r.core.contact, r.images.list().length]).toEqual([0, 1]);
    rejected(r, r.command(PING), Reason.NO_CONTACT);
    r.clear(); r.step(20_000);
    playedBack(r.all('housekeeping')); expect(r.core.recorderDepth).toBe(0);
    expect(r.all('housekeeping').some((h) => h.playback && h.imageCount === 1)).toBe(true);
    expect(stages(r, r.command(PING))).toEqual([1, 2]);
  });

  test('a scheduled capture with a slow camera', () => {
    const r = nominal(); r.camera.hold = true; r.schedule(pass); r.step(21_000);
    expect([r.camera.shots, r.core.captureState, r.images.list().length]).toEqual([1, 1, 0]);
    r.camera.complete(); r.step(100); expect([r.images.list().length, r.core.contact]).toEqual([1, 0]);
  });

  test('engineering mode sends without contact', () => {
    const r = flying({ linkMode: 'ENGINEERING', contact: false }); r.step(3000);
    expect([r.all('housekeeping').length, r.core.recorderDepth]).toEqual([3, 0]); expect(stages(r, r.command(PING))).toEqual([1, 2]);
  });

  test("the instructor's commands need no contact", () => {
    const r = flying({ contact: false }); expect(stages(r, r.command(SET_OVERRIDE, overrideArgs(4, 9, 10)))).toEqual([1, 2]);
  });

  test('an expired schedule makes the environment unknown, and PING still works', () => {
    const r = flying({ linkMode: 'ENGINEERING', rate: 100, validForS: 300 }); r.step(2000); expect(r.core.contact).toBe(1);
    r.step(2000); expect(r.last('housekeeping')).toMatchObject({ contact: 2, sun: 3 });
    const soc = r.core.modeledSocPct;
    rejected(r, r.command(LIST_IMAGES), Reason.ENVIRONMENT_UNKNOWN); expect(stages(r, r.command(PING))).toEqual([1, 2]);
    r.step(5000); expect(r.core.modeledSocPct, 'the model stands still').toBe(soc);
  });
});

describe('battery and sources', () => {
  const battery = (levelPct: number, volts: number | null, sampleMonoMs: number): BatterySample => ({ levelPct, volts, amps: null, tempC: 30, sampleMonoMs });
  const phone = (batteryDefaultPolicy: number) => {
    const provider = { value: null as BatterySample | null, sample: () => provider.value };
    return { provider, r: new Rig({ target: 'phone', batteryDefaultPolicy }, { battery: provider }) };
  };

  test('an override applies and ends while the measured value stays', () => {
    const { provider, r } = phone(Policy.AUTO), soc = () => channel(r, 0), override = (v: number, s: number) => r.command(SET_OVERRIDE, overrideArgs(0, v, s));
    provider.value = battery(61, 3.9, r.clock.mono); r.step(1000);
    expect(soc()).toMatchObject({ effective: 61, source: 1 });
    expect(stages(r, override(5, 3))).toEqual([1, 2]); r.step(1000);
    expect(soc()).toMatchObject({ effective: 5, source: 2, policy: Policy.OVERRIDE, physical: 61 });
    r.step(4000); // over, and the sample is too old, so AUTO takes the model
    expect(soc().physical).toBe(61); expect(soc().policy).not.toBe(Policy.OVERRIDE); expect([5, 61]).not.toContain(soc().effective);
    provider.value = battery(61, 3.9, r.clock.mono); r.step(1000); expect(soc().source).toBe(1);
    override(7, 100); r.step(1000); expect(soc().effective).toBe(7);
    r.command(CLEAR_OVERRIDE, [0]); r.step(1000); expect(soc().effective).toBe(61);
    rejected(r, override(5, 601), Reason.BAD_ARGUMENTS);
  });

  test('the physical policy keeps an old value with its age', () => {
    const { provider, r } = phone(Policy.PHYSICAL); r.step(1000); expect(channel(r, 0).quality).toBe(2);
    provider.value = battery(50, null, r.clock.mono); r.step(8000);
    expect(channel(r, 0)).toMatchObject({ effective: 50, quality: 1 }); expect(channel(r, 0).sampleAgeMs).toBeGreaterThan(5000);
    expect(channel(r, 1).quality, 'missing volts degrade only that channel').toBe(2);
  });

  test('the modeled charge over an eclipse', () => {
    const r = flying({ linkMode: 'ENGINEERING', rate: 60, events: [[600, 'ECLIPSE_ENTER'], [2400, 'ECLIPSE_EXIT']] });
    const near = (value: number, wanted: number, by: number) => expect(Math.abs(value - wanted), `${value}, wanted ${wanted}`).toBeLessThanOrEqual(by);
    r.step(100); near(r.core.modeledSocPct, 80, 0.1);
    r.step(9900); const before = r.core.modeledSocPct; near(before, 80 + ((1.6 * 600) / 3600 / 8.7) * 100, 0.1);
    r.step(31_000); const after = r.core.modeledSocPct; near(after, before - ((0.8 * 1800) / 3600 / 8.7) * 100, 0.45);
    expect(r.all('housekeeping').some((h) => h.sun === 0)).toBe(true); expect(r.core.sun).toBe(2);
    near(channel(r, 0).simulated, after, 0.6); near(channel(r, 4).simulated, 2.4, 0.01);
  });

  const LIMITS = { safeBelowPct: 30, nominalFromPct: 40 };
  const low = (lowBattery: FlightConfig['lowBattery'], schedule: ScheduleOptions = {}) => { const r = new Rig(lowBattery ? { lowBattery } : {}); r.schedule(schedule); r.step(1000); return r; };
  const charge = (r: Rig, pct: number) => { r.command(SET_OVERRIDE, overrideArgs(0, pct, 600)); r.step(1000); return r.core.mode; };

  test('a low battery puts the craft in SAFE, and it stays there', () => {
    const r = low(LIMITS); r.setMode(1); expect([r.core.mode, r.core.modeReason]).toEqual([1, ModeReason.COMMAND]);
    expect(charge(r, 30), 'at the limit is not below it').toBe(1);
    expect(charge(r, 29)).toBe(0); expect(r.core.modeReason).toBe(ModeReason.LOW_BATTERY);
    charge(r, 90); r.step(4000); expect(r.core.mode, 'only the ground returns it to NOMINAL').toBe(0);
    expect(r.result(r.setMode(1))).toEqual([2, 0]); expect(r.core.modeReason).toBe(ModeReason.COMMAND);
  });

  test('NOMINAL waits until the battery recovers', () => {
    const r = low(LIMITS); charge(r, 39);
    expect(r.result(r.setMode(1))).toEqual([Stage.REJECTED, Reason.LOW_BATTERY]); expect(r.core.mode).toBe(0);
    expect(r.result(r.setMode(0))[0]).toBe(2);
    charge(r, 40); expect(r.result(r.setMode(1))[0]).toBe(2);
  });

  test('it needs no contact for that, and without the rule only commands change the mode', () => {
    const r = low(LIMITS, { linkMode: 'ENGINEERING' }); r.setMode(1);
    r.schedule({ contact: false }); r.step(1000); expect(r.core.mode).toBe(1); expect(charge(r, 10)).toBe(0);
    const free = low(undefined); charge(free, 1); free.setMode(1); free.step(5000); expect(free.core.mode).toBe(1);
  });
});

describe('sensors', () => {
  const sample = (oldestMonoMs: number, lightLux: number | null = 100): SensorsSample =>
    ({ lightLux, pressureHpa: 1013, proximityCm: 5, accel: [0, 0, 9.8], gyro: [0.1, 0, 0], mag: [20, 5, -40], oldestMonoMs });

  test('once a second with the age of the oldest sample', () => {
    const sensors = { value: null as SensorsSample | null, sample: () => sensors.value }, r = new Rig({ sensorsSource: 1 }, { sensors });
    r.step(1000);
    expect(r.all('sensors')[0]).toMatchObject({ lightLux: NaN, accel: [NaN, NaN, NaN], source: 1 });
    r.clear(); sensors.value = sample(r.clock.mono - 400); r.step(5000);
    const all = r.all('sensors'); expect(all.length).toBe(5); expect(all.some((s) => s.playback)).toBe(false);
    expect(all[0].lightLux).toBe(100); expect(all[0].accel[2]).toBe(Math.fround(9.8));
    expect(all.map((s) => s.sampleAgeMs)).toEqual([500, 1500, 2500, 3500, 4500]);
    expect(new Set(all.map((s) => s.utcMs)).size, 'a held sample keeps its own time').toBe(1);
  });

  test('a missing sensor is NaN and the others stay', () => {
    const r = new Rig({}, { sensors: { sample: () => ({ lightLux: null, pressureHpa: 1000, proximityCm: null, accel: null, gyro: [1, 2, 3], mag: null, oldestMonoMs: START_MONO }) } });
    r.step(1000);
    const none = [NaN, NaN, NaN];
    expect(r.last('sensors')).toMatchObject({ lightLux: NaN, proximityCm: NaN, accel: none, mag: none, pressureHpa: 1000, gyro: [1, 2, 3] });
  });

  test('recorded without contact and played back', () => {
    const r: Rig = new Rig({}, { sensors: { sample: () => sample(r.clock.mono - 50) } });
    r.schedule({ rate: 10, events: [[100, 'LOS'], [400, 'AOS']] }); r.step(25_000);
    between(r.all('sensors').length, 9, 11); expect(r.all('sensors').some((s) => s.playback)).toBe(false);
    r.clear(); r.step(20_000); playedBack(r.all('sensors'));
  });

  test('600 frames of each kind are kept', () => {
    const r = new Rig({}, { sensors: { sample: () => null } }); r.schedule({ contact: false }); r.step(700_000, 1000);
    expect(r.core.recorderDepth).toBe(600); expect(r.all('housekeeping')).toEqual([]);
    r.schedule(); r.clear(); r.step(1000);
    for (const kind of ['sensors', 'housekeeping'] as const) expect(r.all(kind).filter((p) => p.playback).length).toBe(600);
  });
});

describe('sun sensor', () => {
  const SUN = 6, { SUNLIT_LX, ECLIPSE_LX } = { ...SunModel, ECLIPSE_LX: SunModel.illuminanceLx(0) };
  const now = (r: Rig) => [channel(r, SUN).effective, channel(r, 4).effective > 0];

  test('follows the Sun together with the panels', () => {
    const r = flying({ linkMode: 'ENGINEERING', rate: 60, events: [[600, 'PENUMBRA_ENTER'], [900, 'ECLIPSE_ENTER'], [2400, 'ECLIPSE_EXIT']] });
    r.step(1000); expect(now(r)).toEqual([SUNLIT_LX, true]); expect(channel(r, SUN)).toMatchObject({ source: 2, policy: Policy.SIMULATED, simulated: SUNLIT_LX });
    r.step(10_000); expect(now(r), 'penumbra counts as sunlit').toEqual([SUNLIT_LX, true]);
    r.step(5000); expect(now(r)).toEqual([ECLIPSE_LX, false]);
    r.step(30_000); expect(now(r)).toEqual([SUNLIT_LX, true]);
  });

  test('sunlit without a schedule and dark after one', () => {
    const r = new Rig(); r.step(1000); expect(now(r)).toEqual([SUNLIT_LX, true]);
    const over = flying({ linkMode: 'ENGINEERING', rate: 60, validForS: 120 }); over.step(5000);
    expect(over.core.sun).toBe(3); expect(now(over)).toEqual([0, false]);
  });

  test('override and clear', () => {
    const r = new Rig(); r.step(1000);
    expect(stages(r, r.command(SET_OVERRIDE, overrideArgs(SUN, 5000, 60)))).toEqual([1, 2]); r.step(1000);
    expect(channel(r, SUN)).toMatchObject({ effective: 5000, policy: Policy.OVERRIDE, simulated: SUNLIT_LX }); expect(now(r)[1], 'the panels do not follow it').toBe(true);
    r.command(CLEAR_OVERRIDE, [SUN]); r.step(1000); expect(channel(r, SUN)).toMatchObject({ effective: SUNLIT_LX, policy: Policy.SIMULATED });
    rejected(r, r.command(SET_OVERRIDE, overrideArgs(7, 1, 5)), Reason.BAD_ARGUMENTS);
  });

  test("a phone's light is the measured value, a simulator has none", () => {
    const sensors = { sample: () => sample(3) }, r = new Rig({ target: 'phone', sensorsSource: 1, capabilities: { light: true } }, { sensors });
    r.schedule({ linkMode: 'ENGINEERING' }); r.step(1000); expect(channel(r, SUN)).toMatchObject({ physical: 3, effective: SUNLIT_LX, source: 2 });
    r.core.setPolicy(SUN, Policy.PHYSICAL); r.step(1000); expect(channel(r, SUN)).toMatchObject({ effective: 3, source: 1 });
    expect(r.last('sensors').lightLux).toBe(3);
    const sim = new Rig({ sensorsSource: 2, capabilities: { light: true } }, { sensors }); sim.step(1000); expect(channel(sim, SUN).physical).toBeNaN();
  });
  const sample = (lightLux: number): SensorsSample => ({ lightLux, pressureHpa: null, proximityCm: null, accel: null, gyro: null, mag: null, oldestMonoMs: START_MONO });
});
