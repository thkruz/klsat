import { describe, expect, it } from 'vitest';
import type { OrbitState } from '../src/index.ts';
import {
  bundledProfile, Craft, earthView, fieldSpherical, geodetic, gmst, Orbit, parseProfile, sunPosition, Thermal, Vehicle, visibleFraction,
} from '../src/index.ts';
import type { CraftProfile, Vec3 } from '../src/index.ts';
import { angleBetween, norm, rotate, scale, sub } from '../src/vectors.ts';
import { json, merged } from './setup.ts';

/** The shared physics cases of `conformance/craft`. The format is in `conformance/README.md`. */
const DEG = 180 / Math.PI;
const profile = bundledProfile('klsat-2')!, t0 = profile.epochUtcMs, orbit = new Orbit(t0, profile.initial);
const environment = json('conformance/craft/environment.json'), thermal = json('conformance/craft/thermal.json');

const near = (want: number, got: number, tolerance: number, what: string): void =>
  expect(Math.abs(want - got) <= tolerance, `${what}: expected ${want} within ${tolerance}, got ${got}`).toBe(true);
const nearVec = (want: Vec3, got: Vec3, tolerance: number, what: string): void =>
  expect(norm(sub(want, got)) <= tolerance, `${what}: expected ${want} within ${tolerance}, got ${got}`).toBe(true);
function group(file: any, name: string, check: (c: any, tolerance: number) => void): void {
  const g = file[name];
  expect(g.cases.length).toBeGreaterThan(0);
  for (const c of g.cases) check(c, g.tolerance ?? g.toleranceDeg ?? g.toleranceS);
}

describe('environment cases', () => {
  it.each(['orbit', 'orbitAgainstOotk'])('%s', (name) => group(environment, name, (c, tolerance) => {
    const s: OrbitState = orbit.at(t0 + c.afterS * 1000);
    nearVec(c.positionKm, s.r, tolerance, `after ${c.afterS} s`);
    if (c.velocityKmS) nearVec(c.velocityKmS, s.v, environment.orbit.velocityTolerance, `velocity after ${c.afterS} s`);
  }));
  it('sidereal time', () => group(environment, 'siderealTime', (c, tolerance) => {
    const off = gmst(c.utcMs) * DEG - c.deg;
    near(0, off - 360 * Math.round(off / 360), tolerance, `at ${c.utcMs}`);
  }));
  it('geodetic', () => group(environment, 'geodetic', (c, tolerance) => {
    const g = geodetic(c.fixedKm);
    near(c.latDeg, g.latDeg, tolerance, 'latitude'); near(c.lonDeg, g.lonDeg, tolerance, 'longitude'); near(c.altKm, g.altKm, tolerance, 'height');
  }));
  it('Sun', () => {
    group(environment, 'sunDirection', (c, tolerance) => near(0, angleBetween(c.direction, sunPosition(c.utcMs)) * DEG, tolerance, `direction at ${c.utcMs}`));
    group(environment, 'sunDistance', (c, tolerance) => near(c.au, norm(sunPosition(c.utcMs)) / 149_597_870.7, tolerance, `distance at ${c.utcMs}`));
    group(environment, 'sunlight', (c, tolerance) => near(c.fraction, visibleFraction(c.craftKm, c.sunKm), tolerance, `at ${c.craftKm}`));
  });
  it('eclipse', () => {
    const changes: [number, number][] = [];
    for (let s = 0; s <= 13_000; s++) {
      const t = t0 + s * 1000, f = visibleFraction(orbit.at(t).r, sunPosition(t)), now = f <= 0 ? 0 : f < 1 ? 1 : 2;
      if (changes.at(-1)?.[1] !== now) changes.push([s, now]);
    }
    expect(changes.map((c) => c[1])).toEqual(environment.eclipse.cases.map((c: any) => c.sun));
    let i = 0;
    group(environment, 'eclipse', (c, tolerance) => near(c.afterS, changes[i++][0], tolerance, `change to ${c.sun}`));
  });
  it('magnetic field', () => group(environment, 'magneticField', (c, tolerance) =>
    nearVec(c.fieldNt, fieldSpherical(c.radiusKm, (90 - c.latDeg) / DEG, c.lonDeg / DEG, c.utcMs), tolerance, `at ${c.latDeg}, ${c.lonDeg}`)));
});

describe('thermal cases', () => {
  it('view of the Earth', () => group(thermal, 'earthView', (c, tolerance) =>
    near(c.share, earthView(Math.cos(c.angleDeg / DEG), c.distanceEarthRadii), tolerance, `${c.distanceEarthRadii} radii, ${c.angleDeg} deg`)));
  it('balance', () => group(thermal, 'balance', (c, tolerance) => {
    const spec = merged(c.change).vehicle.thermal, t = new Thermal(spec), sum = (a: readonly number[]): number => a.reduce((x, y) => x + y, 0);
    const around = { toSun: c.toSun, sunlightWm2: c.sunlightWm2, toEarth: [0, 0, -1] as const, earthDistance: 1e6, albedoWm2: 0 };
    for (let i = 0; i < c.steps; i++) t.step(c.stepS, around, [0, 0, 0, 0, 0, 0], c.insideW, c.batteryW);
    near(c.meanFaceC, sum(t.facesC.map((f, i) => f * spec.faceAreaM2[i])) / sum(spec.faceAreaM2), tolerance, 'mean face temperature');
  }));
});

/** A flight of the vehicle, with or without its onboard control. */
class Run {
  private readonly p: CraftProfile;
  private readonly path: Orbit;
  private readonly v: Vehicle;
  constructor(p: CraftProfile, controlled: boolean) {
    this.p = p; this.path = new Orbit(p.epochUtcMs, p.initial);
    const now = (): number => p.epochUtcMs;
    this.v = controlled ? new Craft(p, { monoMs: () => 0, utcMs: now }, now).vehicle : new Vehicle(p, this.path);
    this.v.reset(p.epochUtcMs);
  }

  move(step: any): void {
    for (const f of step.faults ?? []) expect(this.v.setFault(f, true)).toBe(true);
    if (step.wheelTorqueNm) this.v.wheelTorqueNm = step.wheelTorqueNm;
    if (step.pointing !== undefined) expect(this.v.setPointing(step.pointing)).toBe(true);
    this.v.advanceTo(this.v.utcMs + step.runS * 1000, step.mode);
  }
  private lit(): boolean { return visibleFraction(this.path.at(this.v.utcMs).r, sunPosition(this.v.utcMs)) === 1; }
  /** Angles are of the true attitude, not what the craft believes. */
  private value(name: string): readonly number[] {
    const { v, p } = this, r = this.path.at(v.utcMs).r;
    switch (name) {
      case 'attitude': return v.attitude;
      case 'rateRadS': return v.rate;
      case 'rateDegS': return [norm(v.rate) * DEG];
      case 'wheelRpm': return v.wheelMomentum.map((h) => ((h / p.vehicle.wheelInertiaKgM2) * 30) / Math.PI);
      case 'dipoleAm2': return v.dipoleAm2;
      case 'socPct': case 'loadW': case 'generationW': case 'batteryC': return [v[name]];
      case 'panelW': return v.status().panelW;
      case 'faceC': return v.thermal.facesC;
      case 'sunAngleDeg': return [angleBetween(rotate(v.attitude, p.control!.sunAxis), sub(sunPosition(v.utcMs), r)) * DEG];
      case 'nadirAngleDeg': return [angleBetween(rotate(v.attitude, p.camera!.boresight), scale(r, -1)) * DEG];
      default: throw new Error(`unknown value "${name}"`);
    }
  }
  check(step: any, tolerances: any, what: string): void {
    for (const [name, value] of Object.entries(step.expect ?? {})) {
      const want = [value].flat() as number[], got = this.value(name);
      expect(got.length, name).toBe(want.length);
      const off = (sign: number): number => Math.max(...want.map((w, i) => Math.abs(w - sign * got[i])));
      // q and -q are the same attitude.
      expect(name === 'attitude' ? Math.min(off(1), off(-1)) : off(1), `${what}: ${name} expected ${want}, got ${got}`).toBeLessThanOrEqual(tolerances[name]);
    }
    for (const [name, most] of Object.entries({ ...step.atMost, ...(step.whileLit && this.lit() ? step.whileLit : {}) })) {
      expect(this.value(name)[0], `${what}: ${name}`).toBeLessThanOrEqual(most as number);
    }
  }
}

const vehicle = json('conformance/craft/vehicle.json');
for (const [name, flights, controlled] of [
  ['vehicle', vehicle.cases, false], ['control', vehicle.control, true], ['trace', json('conformance/craft/trace.json'), true],
] as const) {
  describe(`${name} cases`, () => {
    it.each(flights.cases as any[])('$name', (c) => {
      const run = new Run(merged(c.change), controlled);
      c.steps.forEach((s: any, i: number) => {
        for (let n = 1; n <= (s.repeat ?? 1); n++) { run.move(s); run.check(s, flights.tolerance ?? {}, `step ${i + 1}.${n}`); }
      });
    });
  });
}
it('uses the profile file that the Kotlin port ships', () => expect(parseProfile(json('profiles/klsat-2.json'))).toEqual(profile));
