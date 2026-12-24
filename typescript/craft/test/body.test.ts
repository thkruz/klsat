import { readFileSync } from 'node:fs';
import { describe, expect, it } from 'vitest';
import { earthView, gravityGradient, Orbit, panelPower, Thermal, Vehicle } from '../src/index.ts';
import type { CraftProfile, Vec3 } from '../src/index.ts';
import { IGRF14 } from '../src/igrf14.ts';
import { add, cross, dot, norm, rotate, scale, times, unit, ZERO } from '../src/vectors.ts';
import { degS, near, nearVec, profile, released, run, T0 } from './rig.ts';

const HOUR = 3_600_000, DEG = Math.PI / 180;
const orbit = (): Orbit => new Orbit(T0, profile.initial);

/** What the shared cases of `conformance/craft` do not cover. */
describe('orbit and field', () => {
  it('do not depend on the order of questions', () => {
    const one = orbit();
    for (const t of [30 * HOUR + 1234, -5 * HOUR - 77, 12, 29 * HOUR, -5 * HOUR + 3, 0, -49 * HOUR, 30 * HOUR + 1234]) expect(one.at(T0 + t)).toEqual(orbit().at(T0 + t));
  });
  it('run back through the epoch', () => {
    nearVec(new Orbit(T0 + 24 * HOUR, orbit().at(T0 + 24 * HOUR)).at(T0).r, profile.initial.r, 1e-3);
  });
  it('use the same field coefficients as the Kotlin port', () => {
    const file = readFileSync(new URL('../../../kotlin/craft/src/main/resources/space/klsat/craft/igrf14-2025.txt', import.meta.url), 'utf8');
    const rows = file.split(/\r?\n/).filter((l) => l && !l.startsWith('#')).map((l) => l.trim().split(/\s+/)).map(([type, ...n]) => [type, ...n.map(Number)]);
    expect(IGRF14).toEqual(rows); expect(rows.length).toBe(195);
  });
});

describe('heat', () => {
  const spec = profile.vehicle.thermal;
  it('sees the Earth as adding up its visible disk does', () => {
    for (const h of [1.05, 1.0785, 1.3, 2]) for (let deg = 0; deg <= 180; deg += 10) {
      const a = deg * DEG, normal: Vec3 = [Math.sin(a), 0, Math.cos(a)], rim = Math.asin(1 / h), n = 200;
      let sum = 0;
      for (let i = 0; i < n; i++) for (let j = 0; j < n; j++) {
        const t = ((i + 0.5) * rim) / n, p = ((j + 0.5) * 2 * Math.PI) / n;
        sum += (Math.max(0, normal[0] * Math.sin(t) * Math.cos(p) + normal[2] * Math.cos(t)) * Math.sin(t) * (rim / n) * ((2 * Math.PI) / n)) / Math.PI;
      }
      near(earthView(Math.cos(a), h), sum, 1e-3, `distance ${h}, ${deg} deg`);
    }
  });
  it('settles where radiation balances the heat', () => {
    // With the faces tied together the body has one temperature, which the balance gives directly.
    const s = { ...spec, faceToInsideWPerK: 20, insideToBatteryWPerK: 20 }, t = new Thermal(s);
    const around = { toSun: [1, 0, 0] as Vec3, sunlightWm2: 1361, toEarth: [0, 0, -1] as Vec3, earthDistance: 1e6, albedoWm2: 0 };
    for (let i = 0; i < 400_000; i++) t.step(0.5, around, [0, 0, 0, 0, 0, 0], 2, 0.5);
    const area = s.faceAreaM2.reduce((a, b) => a + b, 0);
    const expected = ((s.absorptivity * 1361 * s.faceAreaM2[0] + 2.5) / (s.emissivity * 5.670374e-8 * area)) ** 0.25 - 273.15;
    near(t.facesC.reduce((sum, c, i) => sum + c * s.faceAreaM2[i], 0) / area, expected, 0.5);
  });
  it('switches the heater between its limits', () => {
    const t = new Thermal({ ...spec, initialC: 9 }), cold = new Thermal({ ...spec, initialC: 7 });
    t.switchHeater(null); cold.switchHeater(null); expect([t.heaterOn, cold.heaterOn]).toEqual([false, true]);
    cold.switchHeater(false); t.switchHeater(true); expect([t.heaterOn, cold.heaterOn]).toEqual([true, false]);
    t.switchHeater(null); expect(t.heaterOn, 'between the limits it stays as it is').toBe(true);
  });
});

describe('body and power', () => {
  const BALL: Vec3 = [0.01, 0.01, 0.01];
  /** Equal inertia feels no gravity gradient, so nothing outside acts on this body. */
  const ball = { ...profile.vehicle, residualDipoleAm2: ZERO, inertiaKgM2: BALL };
  const vehicle = (change: Partial<CraftProfile> = {}): Vehicle => { const v = new Vehicle({ ...profile, ...change }, orbit()); v.reset(T0); return v; };

  it('keeps its momentum in space while the wheels turn', () => {
    const v = vehicle({ vehicle: ball, tumbleDegS: 10 }); v.wheelTorqueNm = [1e-5, -2e-5, 5e-6];
    const momentum = (): Vec3 => rotate(v.attitude, add(times(v.rate, BALL), v.wheelMomentum)), before = momentum();
    run(v, 60, 0);
    expect(norm(v.wheelMomentum)).toBeGreaterThan(1e-3); nearVec(momentum(), before, 1e-6 * norm(before));
  });
  it('stops the wheels at their speed limit', () => {
    const v = vehicle({ vehicle: ball }); v.wheelTorqueNm = [1, 0, 0]; expect(v.wheelTorqueNm[0]).toBe(ball.wheelMaxTorqueNm);
    run(v, 60, 0); near(v.status().wheelRpm[0], 8000, 200);
    const rate = v.rate[0]; run(v, 60, 0); near(v.rate[0], rate, 1e-3 * Math.abs(rate));
  });
  it('feels the gravity gradient of the formula', () => {
    const i: Vec3 = [0.0111, 0.0111, 0.0044], r = 6880, n2 = 398600.4418 / r ** 3;
    for (const deg of [0, 10, 45, 80, 90]) {
      const a = deg * DEG, t = gravityGradient(scale([Math.sin(a), 0, Math.cos(a)], r), i);
      near(t[1], 1.5 * n2 * (i[0] - i[2]) * Math.sin(2 * a), 1e-15); near(t[0], 0, 1e-20);
    }
  });
  it('turns across the magnetic field', () => {
    const v = vehicle({ vehicle: ball, tumbleDegS: 0 }), b = scale(v.fieldBodyUt, 1e-6);
    v.dipoleAm2 = [0.1, 0, 0]; run(v, 1, 0);
    const expected = scale(cross([0.1, 0, 0], b), 100);
    nearVec(v.rate, expected, 0.01 * norm(expected)); near(dot(v.rate, unit(b)), 0, 0.01 * norm(v.rate));
  });
  it('gets a quarter of the panel area on average', () => {
    const a = profile.vehicle.panelAreaM2, n = 20_000; let sum = 0;
    for (let k = 0; k < n; k++) {
      const z = 1 - (2 * k + 1) / n, phi = k * Math.PI * (3 - Math.sqrt(5)), s = Math.sqrt(1 - z * z);
      sum += panelPower([s * Math.cos(phi), s * Math.sin(phi), z], 1361, a, 0.265).reduce((x, y) => x + y, 0);
    }
    near(sum / n, (1361 * 0.265 * a.reduce((x, y) => x + y, 0)) / 4, 0.001);
  });
  it('stops the battery at full and empty', () => {
    const full = vehicle({ vehicle: { ...profile.vehicle, initialSocPct: 100 } }); run(full, 700, 0); run(full, 2000, 0);
    near(full.socPct, 100, 0.1); expect(full.generationW).toBeGreaterThan(0);
    const empty = vehicle({ vehicle: { ...profile.vehicle, initialSocPct: 0 } }); run(empty, 300); expect([empty.socPct, empty.amps]).toEqual([0, 0]);
  });
  it('stays bounded through a day without control', () => {
    const v = vehicle(); let fastest = 0, lowest = 100;
    for (let i = 0; i < 1440; i++) { run(v, 60); fastest = Math.max(fastest, degS(v)); lowest = Math.min(lowest, v.socPct); }
    expect(fastest).toBeLessThan(5); expect(lowest).toBeGreaterThan(40); near(Math.hypot(...v.attitude), 1, 1e-9);
  });
  it('does not depend on how often it is asked', () => {
    const a = released().vehicle, b = released().vehicle; a.advanceTo(T0 + 6_000_000, 1);
    for (let t = T0; t < T0 + 6_000_000;) b.advanceTo(t = Math.min(t + 1370, T0 + 6_000_000), 1);
    expect(b.save()).toEqual(a.save());
  });
  it('turns the panels with a phone that supplies the attitude', () => {
    let sample = { q: [0, 0, 0, 1], sampleMonoMs: 1000 };
    const v = new Vehicle(profile, orbit(), { sample: () => sample }); v.reset(T0); expect(v.attitude).toEqual([0, 0, 0, 1]);
    // A tenth of a radian about x in half a second.
    sample = { q: [Math.sin(0.05), 0, 0, Math.cos(0.05)], sampleMonoMs: 1500 }; run(v, 1, 0);
    near(v.rate[0], 0.2, 0.001); near(v.attitude[0], Math.sin(0.05), 1e-6);
    run(v, 2000, 0); const before = v.status().panelW;
    sample = { q: [1, 0, 0, 0], sampleMonoMs: 1600 }; run(v, 0.25, 0); const after = v.status().panelW;
    near(after[3], before[2], 0.6); near(after[2], before[3], 0.6); // half a turn about x swaps +Y and -Y
  });
});
