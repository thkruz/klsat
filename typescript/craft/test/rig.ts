import type { FlightConfig } from '@klsat/core';
import { expect } from 'vitest';
import { FakeClock, Rig } from '../../core/test/harness.ts';
import { bundledProfile, Craft, Orbit, sunPosition, Vehicle, visibleFraction } from '../src/index.ts';
import type { CraftOptions, CraftProfile, PictureSource, Vec3 } from '../src/index.ts';
import { angleBetween, norm, rotate, sub } from '../src/vectors.ts';

export const profile: CraftProfile = bundledProfile('klsat-2')!;
export const T0 = profile.epochUtcMs;
export const PICTURE = Uint8Array.of(1, 2);
const pictures: PictureSource = (_, done) => done({ jpeg: PICTURE });

export interface CraftRigOptions extends CraftOptions { profile?: CraftProfile; config?: Partial<FlightConfig>; clock?: FakeClock; host?: ConstructorParameters<typeof Rig>[1] }
/** A flight core that flies a craft. The clock starts at the epoch of the profile. */
export function craftRig(o: CraftRigOptions = {}): Rig & { craft: Craft } {
  const clock = o.clock ?? new FakeClock();
  const craft: Craft = new Craft(o.profile ?? profile, clock, () => rig.core.missionUtcMs(), { phone: o.phone, pictures: 'pictures' in o ? o.pictures : pictures });
  const rig: Rig = new Rig(craft.config(o.config), { ...o.host, ...craft.providers, clock });
  return Object.assign(rig, { craft });
}

/** A craft without flight software, released at the epoch. */
export function released(p: CraftProfile = profile, options: CraftOptions = {}): Craft {
  const craft = new Craft(p, { monoMs: () => 0, utcMs: () => T0 }, () => T0, options);
  craft.vehicle.reset(T0);
  return craft;
}

const orbit = new Orbit(T0, profile.initial), DEG = Math.PI / 180;
export const run = (v: Vehicle, seconds: number, mode = 1): void => v.advanceTo(v.utcMs + seconds * 1000, mode);
export const degS = (v: Vehicle): number => norm(v.rate) / DEG;
export const lit = (v: Vehicle): boolean => visibleFraction(orbit.at(v.utcMs).r, sunPosition(v.utcMs)) === 1;
/** The true angles, which the control itself never sees. */
export const sunAngle = (v: Vehicle): number => angleBetween(rotate(v.attitude, profile.control!.sunAxis), sub(sunPosition(v.utcMs), orbit.at(v.utcMs).r)) / DEG;
export const nadirAngle = (v: Vehicle): number =>
  angleBetween(rotate(v.attitude, profile.camera!.boresight), orbit.at(v.utcMs).r.map((x) => -x) as unknown as Vec3) / DEG;

export const near = (got: number, want: number, tolerance: number, what = ''): void => expect(Math.abs(got - want), `${what} ${got} against ${want}`).toBeLessThanOrEqual(tolerance);
export const nearVec = (got: Vec3, want: Vec3, tolerance: number): void => expect(norm(sub(got, want)), `${got} against ${want}`).toBeLessThan(tolerance);

/** Some orbits after the craft has settled on the Sun, with [faults] from their start. */
export function fly(faults: number[] = [], set: (v: Vehicle) => void = () => {}, orbits = 5) {
  const v = released().vehicle; v.advanceTo(T0 + 10_000_000, 1);
  for (const f of faults) expect(v.setFault(f, true)).toBe(true);
  set(v);
  const n = orbits * 570, r = { minC: 99, maxC: -99, worstSun: 0, energy: 0, rpm: 0, heater: 0, load: 0, soc: 0, v };
  for (let i = 0; i < n; i++) {
    run(v, 10); r.minC = Math.min(r.minC, v.batteryC); r.maxC = Math.max(r.maxC, v.batteryC); r.energy += v.generationW / n; r.load += v.loadW / n;
    r.rpm = Math.max(r.rpm, ...v.status().wheelRpm.map(Math.abs)); if (v.thermal.heaterOn) r.heater += 1 / n;
    if (lit(v)) r.worstSun = Math.max(r.worstSun, sunAngle(v));
  }
  r.soc = v.socPct;
  return r;
}
