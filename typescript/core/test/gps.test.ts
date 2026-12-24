import { expect, test } from 'vitest';
import { Opcode, Stage } from '../src/codec.ts';
import { GpsState, NetPosState } from '../src/providers.ts';
import { GroundTrack } from '../src/schedule.ts';
import { Rig } from './harness.ts';

const { SET_GPS } = Opcode;
/** Invented coordinates only, and different ones for the two providers. */
class FakeGps {
  on = false; state: number;
  constructor(state: number = GpsState.FIX_3D) { this.state = state; }
  setActive(active: boolean): void { this.on = active; }
  sample() { return { state: this.state, satsInView: 12, satsUsed: 8, meanCn0DbHz: 33.5, hAccM: 5, fixAgeMs: 500, latDeg: 1.25, lonDeg: 2.5, altM: 30 }; }
}
class FakeNetPos {
  on = false; state: number;
  constructor(state: number = NetPosState.POSITION) { this.state = state; }
  setActive(active: boolean): void { this.on = active; }
  sample() { return { state: this.state, accM: 25, ageMs: 7000, latDeg: 0.5, lonDeg: 0.75, altM: 12 }; }
}
const track = { stepS: 10, samples: [[0, 170, 400, 7.5], [10, -170, 410, 7.6], [20, -160, 420, 7.7]] };
const rig = (gps?: FakeGps, netPos?: FakeNetPos) => { const r = new Rig({ target: 'phone', capabilities: { gps: true } }, { ...(gps && { gps }), ...(netPos && { netPos }) }); r.schedule({ track }); return r; };
const NONE = { realLatDeg: NaN, realLonDeg: NaN, realAltM: NaN }, REAL = { realLatDeg: 1.25, realLonDeg: 2.5, realAltM: 30 };

test('the track is interpolated across the antimeridian', () => {
  const t = GroundTrack.fromJson({ ...track, samples: track.samples.slice(0, 2) }), p = t.at(5)!;
  expect(p.latDeg).toBeCloseTo(5, 9); expect(p.lonDeg).toBeCloseTo(-180, 9); expect(p.altKm).toBeCloseTo(405, 9);
  expect([t.at(-1), t.at(11)]).toEqual([null, null]); expect(t.at(2.5)!.lonDeg).toBeCloseTo(175, 9);
});

test('the simulated position needs no receiver', () => {
  const r = rig(); r.step(6000); const g = r.last('gps');
  expect(g).toMatchObject({ receiverState: GpsState.OFF, ...NONE }); expect(g.simLatDeg).toBeGreaterThan(0); expect(g.simAltKm >= 400 && g.simAltKm <= 420).toBe(true);
});

test('real coordinates only with the switch on', () => {
  const r = rig(new FakeGps()); r.step(6000);
  expect(r.last('gps')).toMatchObject({ receiverState: GpsState.FIX_3D, realSent: false, receiverEnabled: true, satsInView: 12, satsUsed: 8, ...NONE });
  expect(r.result(r.command(SET_GPS, [1, 1]))[0]).toBe(Stage.COMPLETED); r.step(5000);
  expect(r.last('gps')).toMatchObject({ realSent: true, ...REAL });
  const noFix = rig(new FakeGps(GpsState.NO_FIX)); noFix.command(SET_GPS, [1, 1]); noFix.step(6000);
  expect(noFix.last('gps'), 'none are invented without a fix').toMatchObject({ realSent: true, ...NONE });
});

test('the switches persist, and bad arguments are refused', () => {
  const switches = (r: Rig) => [r.core.gpsReceiverEnabled, r.core.gpsRealCoordinates], r = rig(); r.command(SET_GPS, [0, 1]);
  expect(switches(new Rig({}, { store: r.store }))).toEqual([false, true]); expect(switches(new Rig())).toEqual([true, false]);
  for (const bad of [[1], [2, 0]]) expect(r.result(r.command(SET_GPS, bad))[0]).toBe(Stage.REJECTED);
});

test('the network position has its own gated block', () => {
  const none = { latDeg: NaN, lonDeg: NaN, altM: NaN }, r = rig(new FakeGps(), new FakeNetPos()); r.step(6000);
  expect(r.last('gps')).toMatchObject({ net: { state: NetPosState.POSITION, accM: 25, ageS: 7, ...none }, ...NONE });
  r.command(SET_GPS, [1, 1]); r.step(5000);
  expect(r.last('gps')).toMatchObject({ net: { latDeg: 0.5, lonDeg: 0.75, altM: 12 }, ...REAL });
  const lost = rig(new FakeGps(), new FakeNetPos(NetPosState.NO_POSITION)); lost.command(SET_GPS, [1, 1]); lost.step(6000);
  expect(lost.last('gps').net).toMatchObject({ state: NetPosState.NO_POSITION, ...none });
});

test('both follow contact, the switch and the release', () => {
  const gps = new FakeGps(), net = new FakeNetPos(), on = () => [gps.on, net.on], ON = [true, true], OFF = [false, false];
  const pass = rig(gps, net); pass.schedule({ events: [[10, 'LOS']] });
  pass.step(5000); expect(on()).toEqual(ON); pass.step(8000); expect(on(), 'out of contact').toEqual(OFF);
  const r = rig(gps, net); r.step(2000); expect(on()).toEqual(ON);
  r.command(SET_GPS, [0, 0]); r.step(1000); expect(on()).toEqual(OFF);
  const sent = r.all('gps').length; r.step(6000);
  expect(r.last('gps')).toMatchObject({ receiverState: GpsState.OFF, net: { state: NetPosState.OFF } }); expect(r.all('gps').length).toBeGreaterThan(sent);
  r.command(SET_GPS, [1, 0]); r.step(1000); expect(on()).toEqual(ON);
  r.core.releaseGps(); expect(on()).toEqual(OFF);
});
