import type { OrbitPosition } from '@klsat/core';
import { add, dot, norm, rotZ, scale } from './vectors.ts';
import type { Vec3 } from './vectors.ts';

/*
 * Frames. "Inertial" is the equator and equinox of date (TEME; the small differences between equinoxes are ignored).
 * Earth-fixed is that frame turned by Greenwich mean sidereal time. Polar motion and UT1-UTC are ignored.
 */

const A_KM = 6378.137;
const F = 1 / 298.257223563;

/** Days since J2000.0 (2000-01-01 12:00). */
export const daysJ2000 = (utcMs: number): number => (utcMs - 946_728_000_000) / 86_400_000;

/** Greenwich mean sidereal time in radians (IAU 1982). */
export function gmst(utcMs: number): number {
  const d = daysJ2000(utcMs), t = d / 36525;
  const deg = 280.46061837 + 360.98564736629 * d + 0.000387933 * t * t - (t * t * t) / 38_710_000;
  return ((deg % 360) * Math.PI) / 180;
}
export const toFixed = (v: Vec3, utcMs: number): Vec3 => rotZ(v, -gmst(utcMs));
export const toInertial = (v: Vec3, utcMs: number): Vec3 => rotZ(v, gmst(utcMs));

/** WGS 84 latitude and longitude in degrees and height in km of an Earth-fixed position. */
export function geodetic([x, y, z]: Vec3): { latDeg: number; lonDeg: number; altKm: number } {
  const e2 = F * (2 - F), rho = Math.hypot(x, y);
  let lat = Math.atan2(z, rho * (1 - e2)), n = A_KM;
  for (let i = 0; i < 8; i++) {
    n = A_KM / Math.sqrt(1 - e2 * Math.sin(lat) * Math.sin(lat));
    lat = Math.atan2(z + e2 * n * Math.sin(lat), rho);
  }
  return { latDeg: (lat * 180) / Math.PI, lonDeg: (Math.atan2(y, x) * 180) / Math.PI, altKm: rho * Math.cos(lat) + z * Math.sin(lat) - (A_KM * A_KM) / n };
}

/** Inertial position (km) and velocity (km/s). */
export interface OrbitState { r: Vec3; v: Vec3 }

export const MU = 398600.4415;
/** Earth radius of the gravity model, km. */
export const RE = 6378.1363;
const J2 = 1.0826267e-3, J3 = -2.5326565e-6, J4 = -1.6196216e-6;
const STEP_S = 10;
const KEEP_EVERY = 360;
/** About two years: a longer span means a wrong epoch or clock. */
const MAX_STEPS = 6_400_000;

export function acceleration(p: Vec3): Vec3 {
  const z = p[2], r2 = dot(p, p), r = Math.sqrt(r2), s = (z * z) / r2;
  const g = -MU / (r2 * r);
  const k2 = (-1.5 * J2 * MU * RE * RE) / (r2 * r2 * r);
  const k3 = (-2.5 * J3 * MU * RE * RE * RE) / (r2 * r2 * r2 * r);
  const k4 = (1.875 * J4 * MU * RE * RE * RE * RE) / (r2 * r2 * r2 * r);
  const xy = g + k2 * (1 - 5 * s) + k3 * z * (3 - 7 * s) + k4 * (1 - 14 * s + 21 * s * s);
  const az = z * (g + k2 * (3 - 5 * s) + k4 * (5 - (70 * s) / 3 + 21 * s * s)) + k3 * (6 * z * z - 7 * z * z * s - 0.6 * r2);
  return [p[0] * xy, p[1] * xy, az];
}

/** a + 2b + 2c + d */
const weighted = (a: Vec3, b: Vec3, c: Vec3, d: Vec3): Vec3 => add(add(add(a, scale(b, 2)), scale(c, 2)), d);

/** One fourth-order Runge-Kutta step of [h] seconds. */
export function orbitStep({ r, v }: OrbitState, h: number): OrbitState {
  const a1 = acceleration(r);
  const v2 = add(v, scale(a1, h / 2)), a2 = acceleration(add(r, scale(v, h / 2)));
  const v3 = add(v, scale(a2, h / 2)), a3 = acceleration(add(r, scale(v2, h / 2)));
  const v4 = add(v, scale(a3, h)), a4 = acceleration(add(r, scale(v3, h)));
  return { r: add(r, scale(weighted(v, v2, v3, v4), h / 6)), v: add(v, scale(weighted(a1, a2, a3, a4), h / 6)) };
}

/**
 * The craft's true orbit: numerical integration of Earth gravity with the zonal terms J2, J3 and J4. No drag, Moon, Sun
 * or tesseral terms yet. The ground predicts from its own elements, so its prediction drifts away from this.
 *
 * States lie on a fixed time grid counted from the epoch, so the answer for a time does not depend on which times were
 * asked for before. Works before and after the epoch.
 */
export class Orbit {
  private readonly epochUtcMs: number;
  private readonly kept: Map<number, OrbitState>;
  private lastIndex = 0;
  private last: OrbitState;

  constructor(epochUtcMs: number, initial: OrbitState) { this.epochUtcMs = epochUtcMs; this.last = initial; this.kept = new Map([[0, initial]]); }

  at(utcMs: number): OrbitState {
    const dt = (utcMs - this.epochUtcMs) / 1000, index = Math.trunc(dt / STEP_S); // toward the epoch, so the remainder has the sign of dt
    if (!(Math.abs(index) <= MAX_STEPS)) throw new RangeError('time is more than two years from the orbit epoch');
    return orbitStep(this.node(index), dt - index * STEP_S);
  }

  private node(index: number): OrbitState {
    const dir = index < 0 ? -1 : 1;
    // Continue from the last node when it lies between the epoch and the target; otherwise from the nearest kept one.
    const between = this.lastIndex * dir >= 0 && this.lastIndex * dir <= index * dir;
    let i = between ? this.lastIndex : index - (index % KEEP_EVERY);
    if (!between) while (!this.kept.has(i)) i -= dir * KEEP_EVERY;
    let s = between ? this.last : this.kept.get(i)!;
    while (i !== index) {
      s = orbitStep(s, dir * STEP_S); i += dir;
      if (i % KEEP_EVERY === 0) this.kept.set(i, s);
    }
    this.lastIndex = i; this.last = s;
    return s;
  }

  position(utcMs: number): OrbitPosition {
    const s = this.at(utcMs);
    return { ...geodetic(toFixed(s.r, utcMs)), speedKmS: norm(s.v) };
  }
}
