import { Pointing } from '@klsat/core';
import type { OrbitState } from './orbit.ts';
import { about, add, angleBetween, clamp, conjugate, cross, dot, fromPairs, norm, qMul, qUnit, rotate, scale, sub, times, unit, ZERO } from './vectors.ts';
import type { Quat, Vec3 } from './vectors.ts';

/** Settings of the onboard attitude control. */
export interface ControlSpec {
  /** Body direction to hold toward the Sun, unit length. */
  sunAxis: Vec3;
  /** Above this rate the craft goes back to detumbling; below the other one it starts to point. */
  detumbleAboveDegS: number; pointBelowDegS: number;
  maxSlewDegS: number;
}
/** What the onboard software can know: its sensors, in body axes. [sunFaces] is relative sunlight on +X, -X, +Y, -Y, +Z and -Z. */
export interface ControlInputs { rate: Vec3; fieldT: Vec3; sunFaces: readonly number[] }
/** What the onboard software computes from its clock and the orbit it carries, in inertial axes: directions to the Sun and along the magnetic field, and its own position and velocity. */
export interface OnboardModel { toSun: Vec3; field: Vec3; orbit: OrbitState }
/** The face to turn to the Earth, and the body direction to hold along the flight direction; at a right angle to each other. */
export interface NadirSpec { face: Vec3; along: Vec3 }
/** What the control acts on. Commands are held until the next ones. */
export interface Actuators { wheelTorqueNm: Vec3; dipoleAm2: Vec3; readonly wheelMomentum: Vec3 }

export const ControlMode = {
  OFF: 0, DETUMBLE: 1, SUN_POINTING: 2,
  /** Turning is stopped, or the last known direction is held, until there is sunlight. */
  NO_SUN: 3,
  NADIR_POINTING: 4,
  /** Commanded off: the craft drifts, and only a fast tumble is stopped. */
  DRIFT: 5,
} as const;

/** Response of the magnetic damping, of the body rate and of the pointing angle, 1/s. */
const DAMP = 0.01, RATE = 0.1, ANGLE = 0.02, UNLOAD = 0.002;
/** Less light than this on the brightest face is darkness. */
const DARK = 0.05;
/** Share of the difference to the measured magnetic field that is corrected per second in shadow. */
const FIELD_GAIN = 0.02;
/** Sine of the smallest angle between the Sun and the field that still gives an attitude. */
const APART = 0.2;
const DEG = Math.PI / 180;

export interface ControlState {
  mode: number;
  /** Direction to the Sun in body axes as the craft knows it, or null before it has seen the Sun. */
  sun: Vec3 | null;
  target: number; attitude: Quat | null; nadirAngleDeg: number | null;
}

/**
 * Onboard attitude control. It works from the sensors alone and never sees the true attitude.
 *
 * Detumbling uses only the magnetorquers. Pointing turns [ControlSpec.sunAxis] to the Sun with the reaction wheels, and
 * the magnetorquers then take momentum out of the wheels. In shadow the last seen direction of the Sun is carried on with
 * the gyro.
 *
 * Pointing at the Earth needs the whole attitude. It comes from the directions of the Sun and the magnetic field, measured
 * and computed, and in shadow from the gyro with the magnetic field to correct it.
 */
export class AttitudeControl {
  private readonly spec: ControlSpec;
  private readonly inertiaKgM2: Vec3;
  private readonly read: () => ControlInputs;
  private readonly nadir: NadirSpec | null;
  private readonly model: (() => OnboardModel) | null;
  private state: ControlState = { mode: ControlMode.DETUMBLE, sun: null, target: Pointing.SUN, attitude: null, nadirAngleDeg: null };

  constructor(spec: ControlSpec, inertiaKgM2: Vec3, read: () => ControlInputs, nadir: NadirSpec | null = null, model: (() => OnboardModel) | null = null) {
    this.spec = spec; this.inertiaKgM2 = inertiaKgM2; this.read = read; this.nadir = nadir; this.model = model;
  }

  get mode(): number { return this.state.mode; }
  /** What to point at, one of [Pointing]. It stays through [reset]. */
  get target(): number { return this.state.target; }
  /** Body to inertial as the craft works it out, or null before it has seen the Sun. */
  get attitude(): Quat | null { return this.state.attitude; }
  /** Angle between the Earth-facing side and the center of the Earth as the craft knows it. */
  get nadirAngleDeg(): number | null { return this.state.nadirAngleDeg; }
  /** Angle between the pointing axis and the Sun as the craft knows it, or null before it has seen the Sun. */
  get sunAngleDeg(): number | null { return this.state.sun && Math.acos(clamp(dot(this.state.sun, this.spec.sunAxis), -1, 1)) / DEG; }

  /** False when this craft cannot point there. */
  aim(at: number): boolean {
    if (!(Object.values(Pointing) as number[]).includes(at) || (at === Pointing.NADIR && !(this.nadir && this.model))) return false;
    this.state.target = at;
    return true;
  }

  /** The craft goes on at another time: what it knew of its attitude and of the Sun ([toSun], body axes) is carried over. */
  moved(turn: Quat, toSun: Vec3): void {
    const s = this.state;
    s.attitude &&= qUnit(qMul(turn, s.attitude));
    s.sun &&= toSun;
  }
  reset(): void { this.state = { mode: ControlMode.DETUMBLE, sun: null, target: this.state.target, attitude: null, nadirAngleDeg: null }; }
  save(): ControlState { return { ...this.state }; }
  restore(state: ControlState): void { this.state = { ...state }; }

  /** One control cycle of [dt] seconds. */
  step(vehicle: Actuators, dt: number): void {
    const { spec, state } = this, s = this.read(), w = s.rate, f = s.sunFaces;
    const lit = Math.max(...f) > DARK;
    if (lit) state.sun = unit([f[0] - f[1], f[2] - f[3], f[4] - f[5]]);
    else state.sun &&= unit(sub(state.sun, scale(cross(w, state.sun), dt)));

    const m = this.model?.() ?? null;
    if (m) {
      const q = state.attitude = this.estimate(s, m, lit, dt);
      state.nadirAngleDeg = q && this.nadir && angleBetween(rotate(q, this.nadir.face), scale(m.orbit.r, -1)) / DEG;
    }

    const degS = norm(w) / DEG;
    if (degS > spec.detumbleAboveDegS) state.mode = ControlMode.DETUMBLE;
    else if (state.mode !== ControlMode.DETUMBLE || degS < spec.pointBelowDegS) {
      if (state.target === Pointing.OFF) state.mode = ControlMode.DRIFT;
      else if (state.target === Pointing.NADIR) state.mode = state.attitude ? ControlMode.NADIR_POINTING : ControlMode.NO_SUN;
      else state.mode = lit ? ControlMode.SUN_POINTING : ControlMode.NO_SUN;
    }

    if (state.mode === ControlMode.DETUMBLE) {
      vehicle.wheelTorqueNm = ZERO;
      vehicle.dipoleAm2 = magnetic(scale(times(w, this.inertiaKgM2), -DAMP), s.fieldT);
    } else if (state.mode === ControlMode.DRIFT) {
      vehicle.wheelTorqueNm = ZERO; vehicle.dipoleAm2 = ZERO;
    } else {
      const turn = state.target !== Pointing.NADIR ? this.turnRate() : state.attitude ? this.nadirRate(state.attitude, m!.orbit) : ZERO;
      const wanted = scale(times(sub(turn, w), this.inertiaKgM2), RATE);
      vehicle.wheelTorqueNm = scale(wanted, -1); // the body feels the opposite of the motor torque
      vehicle.dipoleAm2 = magnetic(scale(vehicle.wheelMomentum, -UNLOAD), s.fieldT);
    }
  }

  /** The attitude after [dt] more seconds, from the sensors in [s] and the directions in [m]. */
  private estimate(s: ControlInputs, m: OnboardModel, lit: boolean, dt: number): Quat | null {
    const field = unit(s.fieldT), { sun, attitude: old } = this.state;
    if (sun && lit && norm(cross(sun, field)) > APART) return fromPairs(sun, field, m.toSun, m.field);
    if (!old) return null;
    const rate = norm(s.rate), moved = rate < 1e-12 ? old : qUnit(qMul(old, about(s.rate, rate * dt)));
    // Turn a little toward the attitude in which the computed field lies along the measured one.
    const off = cross(rotate(moved, field), unit(m.field));
    return norm(off) < 1e-9 ? moved : qUnit(qMul(about(off, norm(off) * FIELD_GAIN * dt), moved));
  }

  /** Body rate that turns the craft to the Earth and then keeps up with the orbit. */
  private nadirRate(q: Quat, o: OrbitState): Vec3 {
    const n = this.nadir!, back = conjugate(q);
    const e = qMul(back, fromPairs(n.face, n.along, scale(o.r, -1), o.v));
    const sign = e[3] < 0 ? -1 : 1, v = scale([e[0], e[1], e[2]], sign), left = 2 * Math.atan2(norm(v), e[3] * sign);
    const follow = rotate(back, scale(cross(o.r, o.v), 1 / dot(o.r, o.r)));
    return norm(v) < 1e-9 ? follow : add(scale(unit(v), Math.min(ANGLE * left, this.spec.maxSlewDegS * DEG)), follow);
  }

  /** Body rate that brings the pointing axis to the Sun by the shortest way. */
  private turnRate(): Vec3 {
    const to = this.state.sun, p = this.spec.sunAxis;
    if (!to) return ZERO;
    const across = cross(p, to), angle = Math.acos(clamp(dot(p, to), -1, 1));
    const aligned = norm(across) <= 1e-6;
    if (aligned && angle < 1) return ZERO;
    // Turning the body by +e moves a direction fixed in space by -e in body axes, so the axis follows p x sun.
    const axis = unit(aligned ? cross(p, Math.abs(p[0]) < 0.9 ? [1, 0, 0] : [0, 1, 0]) : across);
    return scale(axis, Math.min(ANGLE * angle, this.spec.maxSlewDegS * DEG));
  }
}

/** Dipole whose torque in [field] is the part of [torque] across the field; nothing can turn the body about the field. */
function magnetic(torque: Vec3, field: Vec3): Vec3 {
  const b2 = dot(field, field);
  return b2 < 1e-14 ? ZERO : scale(cross(field, torque), 1 / b2);
}
