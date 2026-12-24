import { Equipment, GpsState, MAX_CHUNK, Mode, ModeReason, Opcode, Pointing } from '@klsat/core';
import type { SensorsSample } from '@klsat/core';
import { describe, expect, it } from 'vitest';
import { overrideArgs } from '../../core/test/harness.ts';
import type { Rig, ScheduleOptions } from '../../core/test/harness.ts';
import { bundledProfile, Craft, darkJpeg, Fault, geodetic, GYRO_DRIFT_RAD_S, Orbit, parseProfile, toInertial, withSources } from '../src/index.ts';
import type { CameraView, Component, CraftProfile, PhoneHardware, Source } from '../src/index.ts';
import { conjugate, dot, norm, rotate } from '../src/vectors.ts';
import { craftRig, near, nearVec, PICTURE, profile, released, T0 } from './rig.ts';
import { json, merged } from './setup.ts';
import { simLink } from '../../core/test/link-rig.ts';

const OK = [2, 0], BAD = [3, 2], LOW = [3, 10];
const IN_SENSORS: Component[] = ['gyro', 'accelerometer', 'magnetometer', 'sunSensor', 'pressure'];
const measured: SensorsSample = { lightLux: 300, pressureHpa: 1009, proximityCm: 5, accel: [0, 0, 9.81], gyro: [1, 2, 3], mag: [20, 0, -40], oldestMonoMs: 0 };
const phone = (sensorComponents: Component[] = IN_SENSORS): PhoneHardware =>
  ({ attitude: { sample: () => ({ q: [1, 0, 0, 0], sampleMonoMs: 0 }) }, sensors: { sample: () => measured }, sensorComponents });
const using = (s: Partial<Record<Component, Source>>): CraftProfile => ({ ...profile, sources: { ...profile.sources, ...s } });
/** The schedule claims sunlight throughout: the light must come from the craft. */
const plan = (rate: number, o: ScheduleOptions = {}): ScheduleOptions => ({ linkMode: 'ENGINEERING', rate, validForS: 600_000, events: [[5, 'ECLIPSE_EXIT']], ...o });
type CraftRig = ReturnType<typeof craftRig>;
const send = (r: Rig, op: number, ...args: number[]): number[] => r.result(r.command(op, args));
const set = (r: Rig, item: number, setting: number): number[] => send(r, Opcode.SET_EQUIPMENT, item, setting);
const status = (r: Rig) => { r.step(1100); return r.last('craftStatus'); };
const soc = (r: Rig, pct: number): void => { r.command(Opcode.SET_OVERRIDE, overrideArgs(0, pct, 600)); r.step(200); };
const capabilities = (r: Rig): any => JSON.parse(r.core.helloJson()).capabilities;
const states = (r: Rig): any[] => r.texts.map((t) => JSON.parse(t)).filter((t) => t.type === 'sim_state');

describe('hardware or model', () => {
  it('uses the model without a phone, and the phone when there is one', () => {
    expect(released().inUse.gyro).toBe('simulated');
    const c = released(profile, { phone: phone() }), s = c.sensors!.sample()!;
    expect([c.inUse.gyro, c.inUse.attitude]).toEqual(['phone', 'phone']); expect(c.config()).toMatchObject({ sensorsSource: 1, attitudeSource: 1 });
    expect(s.gyro).toEqual([1, 2, 3]); expect(s.pressureHpa, 'the profile carries no pressure sensor').toBeNull();
  });
  it('stays simulated with a phone when the profile says so', () => {
    const c = released(using(Object.fromEntries(IN_SENSORS.map((k) => [k, 'simulated']))), { phone: phone() });
    expect(c.config().sensorsSource).toBe(2); near(c.sensors!.sample()!.gyro![0], 0, 0.01);
  });
  it('reports nothing for a phone part that is not there', () => {
    const c = released(using({ attitude: 'phone' }));
    expect([c.inUse.attitude, c.attitude, c.config().capabilities!.rotation]).toEqual(['none', undefined, false]);
  });
  it('marks measured and modeled fields of one packet', () => {
    const c = released(using({ magnetometer: 'simulated' }), { phone: phone(['gyro']) }), s = c.sensors!.sample()!;
    expect(s.gyro).toEqual([1, 2, 3]); expect(s.mag![0]).not.toBe(20); expect(s.pressureHpa).toBeNull();
    // Light, pressure, proximity, accel, gyro, mag. An older ground must not take the packet for measured.
    expect(c.config()).toMatchObject({ sensorSources: [2, 0, 0, 2, 1, 2], sensorsSource: 2 });
  });
  it('changes sources at the start', () => {
    const p = withSources(profile, 'all=simulated, gyro=phone');
    expect([p.sources.gyro, p.sources.attitude, p.sources.pressure]).toEqual(['phone', 'simulated', 'none']);
    expect(withSources(profile, 'pressure=phone').sources.pressure).toBe('phone'); expect(withSources(profile, '')).toEqual(profile);
    for (const bad of ['gyro', 'gyro=real', 'engine=phone']) expect(() => withSources(profile, bad), bad).toThrow();
  });
  it('senses free fall, the magnetic field and the Sun', () => {
    const c = released({ ...profile, control: undefined });
    const read = (s: number): SensorsSample => { c.vehicle.advanceTo(T0 + s * 1000, 0); return c.sensors!.sample()!; };
    expect(read(100).lightLux, 'dark in umbra').toBe(0);
    const day = Array.from({ length: 73 }, (_, i) => read(2000 + 10 * i));
    expect(Math.hypot(...day[0].accel!)).toBeLessThan(0.05); near(Math.hypot(...day[0].mag!), 37.5, 22.5);
    expect(Math.max(...day.map((s) => s.lightLux!))).toBeGreaterThan(30_000);
  });
  it('has a drifting main gyro and a good spare one', () => {
    const c = released(); c.vehicle.setFault(Fault.GYRO_DRIFT, true);
    const error = (): number => c.sensors!.sample()!.gyro![0] - c.vehicle.rate[0];
    near(error(), GYRO_DRIFT_RAD_S, 0.0003); c.vehicle.setEquipment(Equipment.GYRO, Equipment.GYRO_SPARE); near(error(), 0, 0.0003);
    expect(released(profile, { phone: phone(['gyro']) }).vehicle.setting(Equipment.GYRO)).toBe(Equipment.NOT_FITTED);
  });
});

describe('profiles', () => {
  it.each([
    ['up not square', { camera: { up: [0, 1, 1] } }], ['no up', { camera: { up: [0, 0, 0] } }], ['too wide', { camera: { fovDeg: 180 } }],
    ['half a pixel', { camera: { widthPx: 1280.5 } }], ['too many pixels', { camera: { heightPx: 9000 } }],
    ['unknown equipment', { equipment: ['spareWheel'] }], ['equipment not a list', { equipment: 'spareGyro' }],
    ['low rate above the high one', { radio: { downlink: { lowBitRateBps: 2_000_000 } } }], ['relay rate above the low one', { radio: { downlink: { relayBitRateBps: 125_000 } } }], ['relay rate without a low one', { radio: { downlink: { lowBitRateBps: null } } }], ['another schema', { schema: 'other' }],
  ])('refuses one with %s', (_, change) => expect(() => merged(change)).toThrow());
  it('refuses an empty one, and knows only its own names', () => {
    expect(() => parseProfile('{"schema":"klsat.craft/1"}')).toThrow(); expect(bundledProfile('nope')).toBeNull(); expect(bundledProfile('../klsat-2')).toBeNull();
  });
});

describe('the camera', () => {
  const at = (utcMs: number, p = profile, pictures?: (v: CameraView | null) => void): Craft => {
    const c = new Craft(p, { monoMs: () => 0, utcMs: () => utcMs }, () => utcMs, { pictures: (v, done) => { pictures?.(v); done({ jpeg: PICTURE }); } });
    c.vehicle.reset(utcMs);
    return c;
  };
  it('looks from the orbit position, and turns with the body and the Earth', () => {
    for (const t of [0, 600_000, 5_000_000]) {
      const c = at(T0 + t), v = c.cameraView()!, p = c.environment.position(T0 + t)!, g = geodetic(v.positionKm);
      near(g.latDeg, p.latDeg, 1e-9); near(g.lonDeg, p.lonDeg, 1e-9); near(g.altKm, p.altKm, 1e-6); expect(v.utcMs).toBe(T0 + t);
      near(norm(v.look), 1, 1e-12); near(dot(v.look, v.up), 0, 1e-12);
      nearVec(rotate(conjugate(c.vehicle.attitude), toInertial(v.look, T0 + t)), [0, -1, 0], 1e-12);
    }
  });
  it('gives a picture the view of the moment it was asked for', () => {
    let seen: CameraView | null = null;
    const c = at(T0, profile, (v) => { seen = v; }); c.camera!.capture(() => {});
    expect(seen).toEqual(c.cameraView()); expect(seen).toMatchObject({ widthPx: 1280, fovDeg: 37 });
  });
  it('works without a camera block, but has no view', () => {
    const c = at(T0, { ...profile, camera: undefined }); expect(c.cameraView()).toBeNull(); expect(c.camera).toBeDefined();
    expect(at(T0, using({ camera: 'none' })).camera).toBeUndefined();
  });
  it('makes dark pictures with a closed cover', () => {
    const r = craftRig(); r.schedule(plan(60)); r.setMode(Mode.NOMINAL);
    const shot = (): Uint8Array => { r.command(Opcode.CAPTURE); r.step(300); return r.images.load(r.images.list().at(-1)!.id)!; };
    expect(shot()).toEqual(PICTURE); expect(set(r, Equipment.CAMERA_COVER, 1)).toEqual(OK); expect(shot()).toEqual(darkJpeg(1280, 720));
    expect(set(r, Equipment.CAMERA_COVER, 0)).toEqual(OK); expect(shot()).toEqual(PICTURE);
  });
});

describe('a craft with flight software', () => {
  it('follows its own light and orbit and not the schedule', () => {
    const r = craftRig(); r.schedule(plan(60, { validForS: 20_000 })); r.step(5000);
    expect(r.last('housekeeping')).toMatchObject({ sun: 0 }); expect(r.last('housekeeping').channels[4].simulated).toBe(0); // 300 s: umbra
    r.step(10_000); const gen = r.last('housekeeping').channels[4].simulated, g = r.last('gps');
    expect(r.last('housekeeping').sun).toBe(2); expect(gen).toBeGreaterThan(0.5); expect(gen).toBeLessThan(7);
    near(gen, r.last('craftStatus').panelW.reduce((a, b) => a + b, 0), 0.01);
    const p = r.craft.environment.position(T0 + (g.utcMs - T0) * 60)!; near(g.simLatDeg, p.latDeg, 0.001); near(g.simLonDeg, p.lonDeg, 0.001);
    expect(g).toMatchObject({ receiverState: GpsState.FIX_3D, receiverSimulated: true }); expect(g.net).toBeUndefined();
    expect(JSON.parse(r.core.helloJson()).craft.attitudeReference).toBe('inertial');
  });
  it('shows the attitude at the mission time of the packet', () => {
    const r = craftRig(); r.schedule(plan(60)); r.step(3000);
    const p = r.last('attitude'), alone = released().vehicle; alone.advanceTo(T0 + (p.utcMs - T0) * 60, 0);
    near(p.q[3], alone.attitude[3], 0.002); near(p.q[0], alone.attitude[0], 0.002);
  });
  it('has the same power with short and long ticks', () => {
    const [a, b] = [50, 100_000].map((tick) => { const r = craftRig(); r.schedule(plan(60)); r.step(100_000, tick); return r.core.modeledSocPct; });
    near(a, b, 0.1);
  });
  it('stays in orbit after the schedule expires, and before there is one', () => {
    const r = craftRig(); r.schedule(plan(60, { validForS: 300 })); r.step(10_000); expect(r.last('housekeeping')).toMatchObject({ contact: 2, sun: 0 });
    r.step(3000); expect(r.last('housekeeping').sun).toBe(2);
    const free = craftRig(); free.step(600_000, 1000); expect(free.last('housekeeping').sun).toBe(0); free.step(120_000, 1000); expect(free.last('housekeeping').sun).toBe(2);
  });
  it('moves only the time with a schedule that keeps the state', () => {
    const r = craftRig(); r.schedule(plan(600)); r.step(20_000); const v = r.craft.vehicle, charge = v.socPct, later = T0 + 40_000_000;
    r.core.onText(JSON.stringify({ type: 'schedule', missionId: 'm', linkMode: 'ENGINEERING', startUtcMs: later, rate: 600, validForS: 600_000, initial: { contact: true, sun: 2 }, events: [], keepState: true }));
    expect([v.utcMs, v.socPct]).toEqual([later, charge]); expect(v.control!.mode).not.toBe(1);
    r.schedule(plan(600)); expect([v.utcMs, v.control!.mode]).toEqual([T0, 1]);
  });
  it('acts on faults and does not report them', () => {
    const r = craftRig(); r.schedule(plan(600)); r.step(3000);
    expect(send(r, Opcode.SET_FAULT, Fault.HEATER_STUCK_ON, 1)).toEqual(OK); r.step(3000);
    const t = r.last('craftStatus').thermal!; expect(t.heaterOn).toBe(true); expect(t.tempC.every((c) => c > -60 && c < 80)).toBe(true);
    r.step(100); // a frame is due now, and at 600 times the speed an old one is minutes behind
    near(r.last('housekeeping').channels[3].simulated, r.craft.vehicle.batteryC, 0.001);
    expect(send(r, Opcode.SET_FAULT, Fault.HEATER_STUCK_ON, 0)).toEqual(OK); expect(r.craft.vehicle.has(Fault.HEATER_STUCK_ON)).toBe(false);
    for (const bad of [[0, 1], [12, 1], [1, 2], [1]]) expect(send(r, Opcode.SET_FAULT, ...bad), `${bad}`).toEqual(BAD);
  });
  it('turns on command, and a low battery turns it back', () => {
    const r = craftRig(); r.schedule(plan(600)); r.step(3000); expect(r.last('craftStatus').pointing!.target).toBe(Pointing.SUN);
    for (const t of [0, 1, 2]) { expect(send(r, Opcode.SET_POINTING, t)).toEqual(OK); expect(status(r).pointing!.target).toBe(t); }
    for (const bad of [[], [3], [1, 0]]) expect(send(r, Opcode.SET_POINTING, ...bad)).toEqual(BAD);
    r.schedule(plan(600)); expect(status(r).pointing!.target, 'a new schedule keeps the target').toBe(Pointing.NADIR);
    r.setMode(Mode.NOMINAL); soc(r, 20); const s = status(r);
    expect([s.control!.modeReason, s.pointing!.target]).toEqual([ModeReason.LOW_BATTERY, Pointing.SUN]);
    expect([0, 2, 1].map((t) => send(r, Opcode.SET_POINTING, t))).toEqual([LOW, LOW, OK]);
    send(r, Opcode.CLEAR_OVERRIDE, 0); expect(send(r, Opcode.SET_POINTING, 2)).toEqual(OK);
  });
  it('offers pointing only when it can turn', () => {
    expect(capabilities(craftRig()).pointing).toBe(true);
    const r = craftRig({ profile: { ...profile, control: undefined } }); expect(capabilities(r).pointing).toBe(false); expect(send(r, Opcode.SET_POINTING, 1)).toEqual([3, 1]);
  });
});

describe('the hello and the simulator state', () => {
  const fixtures: any[] = json('protocol/hello-fixtures.json');
  it('carry the radio and the link of the shared fixtures', () => {
    const withCraft = JSON.parse(fixtures.find((f) => f.name === 'hello-sim-klsat-2-relay-rate').text), linked = fixtures.find((f) => f.name === 'hello-sim-link');
    const r = craftRig({ config: { link: simLink() } }); r.core.sendHello();
    expect(JSON.parse(r.texts[0]).craft).toEqual(withCraft.craft); expect(JSON.parse(r.texts[1]).type, 'the state follows at once').toBe('sim_state');
    expect(capabilities(r)).toMatchObject({ link: linked.link, files: linked.files });
    expect(capabilities(craftRig({ profile: { ...profile, id: 'other' }, config: { link: simLink() } })).link.scid).toBe(0x0a0);
    expect(capabilities(craftRig()).link).toBeUndefined();
  });
  it('give the true orbit, out of contact too', () => {
    const r = craftRig(); r.schedule(plan(12, { linkMode: 'MISSION', events: [[36, 'LOS']] })); r.step(2500); expect(states(r).every((s) => s.transmitting)).toBe(true);
    r.clear(); r.step(1000); expect(states(r).some((s) => !s.transmitting)).toBe(true);
    r.clear(); r.step(5000); expect(r.packets, 'silent out of contact').toEqual([]);
    const all = states(r), m = all.at(-1), truth = new Orbit(T0, profile.initial).at(m.utcMs);
    expect(all.length).toBeGreaterThanOrEqual(9); expect(all.length).toBeLessThanOrEqual(11); expect(m).toMatchObject({ rate: 12, linkMode: 'MISSION' });
    nearVec(m.rKm, truth.r, 1e-6); nearVec(m.vKmS, truth.v, 1e-9); near(Math.hypot(...m.q), 1, 1e-9);
  });
  it('are without a state when the craft has no radio', () => {
    const r = craftRig({ profile: { ...profile, radio: undefined } }); r.core.sendHello(); r.step(2000);
    expect(states(r)).toEqual([]); expect(JSON.parse(r.core.helloJson()).craft.radio).toBeUndefined();
  });
});

describe('equipment', () => {
  const rig = (o: ScheduleOptions = {}, p = profile): CraftRig => { const r = craftRig({ profile: p }); r.schedule(plan(60, { events: [], ...o })); r.step(1100); return r; };
  it('reports what was set and keeps it through a new schedule', () => {
    const r = rig(); expect(status(r).equipment).toEqual([0, 0, 0, 0]); expect(capabilities(r).equipment).toEqual([1, 2, 3, 4]);
    for (const s of [1, 2, 0, 2]) { expect(set(r, Equipment.HEATER, s)).toEqual(OK); expect(status(r).equipment![0]).toBe(s); }
    set(r, Equipment.GYRO, 1); set(r, Equipment.CAMERA_COVER, 1); r.schedule(plan(60)); expect(status(r).equipment).toEqual([2, 1, 0, 1]);
  });
  it('refuses what the craft does not have or know', () => {
    const r = rig();
    for (const a of [[], [1], [1, 0, 0], [0, 0], [5, 0], [255, 0], [1, 3], [2, 2], [3, 3], [4, 2], [4, 255]]) expect(send(r, Opcode.SET_EQUIPMENT, ...a), `${a}`).toEqual(BAD);
    const plain = rig({}, { ...profile, equipment: [], radio: { ...profile.radio!, downlinkLowBps: undefined } });
    expect(capabilities(plain).equipment).toEqual([1]); expect([2, 3, 4, 1].map((i) => set(plain, i, 1))).toEqual([BAD, BAD, BAD, OK]);
    const twoRates = rig({}, { ...profile, radio: { ...profile.radio!, downlinkRelayBps: undefined } }); expect([1, 2].map((s) => set(twoRates, 3, s))).toEqual([OK, BAD]);
    expect(capabilities(craftRig({ pictures: undefined })).equipment, 'no camera, no cover').toEqual([1, 2, 3]);
    expect(set(rig({ linkMode: 'MISSION', contact: false }), 1, 1)).toEqual([3, 4]);
  });
  it('gives the heater back to its thermostat when the battery is low, in every mode', () => {
    for (const mode of [0, 1, 2]) {
      const r = rig(); expect(r.result(r.setMode(mode))).toEqual(OK); set(r, Equipment.HEATER, 1); set(r, Equipment.GYRO, 1); send(r, Opcode.SET_POINTING, Pointing.NADIR);
      soc(r, 35); expect(status(r).equipment![0], 'between the limits nothing happens').toBe(1);
      soc(r, 20); const s = status(r); expect(s.equipment, 'only the heater goes back').toEqual([0, 1, 0, 0]); expect(s.pointing!.target).toBe(Pointing.SUN);
      expect(s.control!.modeReason).toBe(mode === 1 ? ModeReason.LOW_BATTERY : ModeReason.COMMAND);
      expect([set(r, 1, 1), set(r, 1, 2), set(r, 1, 0)]).toEqual([LOW, OK, OK]);
      r.setMode(0); expect(set(r, 1, 1), 'commanding SAFE does not lift the protection').toEqual(LOW);
      soc(r, 35); expect(set(r, 1, 1), 'not before the upper limit').toEqual(LOW); soc(r, 45); expect(set(r, 1, 1)).toEqual(OK);
    }
  });

  const store = (r: Rig): number => r.images.save(new Uint8Array(40 * MAX_CHUNK).fill(5), 0);
  const chunks = (r: Rig) => r.all('imageChunk');
  /** 40 chunks: 1.31 s at the high rate and 10.5 s at the low one. */
  const secondsFor = (r: Rig, image: number): number => {
    const from = r.clock.mono, id = r.command(Opcode.GET_IMAGE, [0, image]);
    while (r.result(id)[0] === 1 && r.clock.mono - from < 60_000) r.step(100);
    return (r.clock.mono - from) / 1000;
  };
  it('sends pictures at the rate of the radio, and tells the ground the low one', () => {
    const r = rig({ linkMode: 'MISSION' }), image = store(r); near(secondsFor(r, image), 1.31, 0.11);
    expect(chunks(r).map((c) => c.chunkIndex)).toEqual(Array.from({ length: 40 }, (_, i) => i)); expect(states(r).at(-1).downlinkBitRateBps).toBeUndefined();
    set(r, Equipment.DOWNLINK_RATE, 1); expect(states(r).at(-1).downlinkBitRateBps).toBe(125_000); near(secondsFor(r, image), 10.49, 0.11);
    expect(chunks(r).length).toBe(80); set(r, Equipment.DOWNLINK_RATE, 0); expect(states(r).at(-1).downlinkBitRateBps).toBeUndefined();
  });
  it('changes the rate of a picture on its way, and sends all at once over a cable', () => {
    const r = rig({ linkMode: 'MISSION' }), image = store(r); set(r, Equipment.DOWNLINK_RATE, 1); r.command(Opcode.GET_IMAGE, [0, image]); r.step(5000);
    near(chunks(r).length, 19.5, 1.5); set(r, Equipment.DOWNLINK_RATE, 0); r.step(1100); expect(chunks(r).length).toBe(40);
    const cable = rig(), id = store(cable); set(cable, Equipment.DOWNLINK_RATE, 1); expect(send(cable, Opcode.GET_IMAGE, 0, id)).toEqual(OK); expect(chunks(cable).length).toBe(40);
  });
  it('sends pictures one after another, up to a limit', () => {
    const r = rig({ linkMode: 'MISSION' }), a = store(r), b = store(r);
    expect([a, b, b, b, b].map((i) => send(r, Opcode.GET_IMAGE, 0, i))).toEqual([[1, 0], [1, 0], [1, 0], [1, 0], [3, 6]]);
    r.step(8000); expect(chunks(r).map((c) => c.imageId)).toEqual([...Array(40).fill(a), ...Array(120).fill(b)]);
  });
  it('ends a transfer when contact or the connection is lost', () => {
    const r = rig({ linkMode: 'MISSION' }), id = r.command(Opcode.GET_IMAGE, [0, store(r)]); r.step(400); const sent = chunks(r).length; expect(sent).toBeLessThan(40);
    r.schedule(plan(60, { linkMode: 'MISSION', contact: false })); r.step(3000); expect(r.result(id)).toEqual([3, 4]); expect(chunks(r).length).toBe(sent);
    const c = rig({ linkMode: 'MISSION' }); c.core.linkOpened('a'); set(c, Equipment.DOWNLINK_RATE, 1); const image = store(c), get = c.command(Opcode.GET_IMAGE, [0, image]);
    c.step(2000); const before = chunks(c).length; c.core.linkOpened('b'); c.step(12_000); expect(chunks(c).length).toBe(before); expect(c.result(get)[0]).toBe(1);
    c.command(Opcode.GET_IMAGE, [0, image], get); c.step(12_000); expect(chunks(c).length).toBe(before + 40); expect(c.result(get)).toEqual(OK);
  });
});
