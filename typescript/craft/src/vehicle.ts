import { Equipment, Pointing, SunModel, vehicleStatus } from '@klsat/core';
import type { AttitudeProvider, VehicleModel, VehicleStatus } from '@klsat/core';
import type { AttitudeControl, ControlState } from './attitude-control.ts';
import { ControlMode } from './attitude-control.ts';
import { fieldInertial } from './magnetic-field.ts';
import { RE } from './orbit.ts';
import type { Orbit } from './orbit.ts';
import type { CraftProfile } from './profile.ts';
import { AU_KM, sunPosition, visibleFraction } from './sun.ts';
import { ALBEDO, Thermal } from './thermal.ts';
import type { ThermalSpec, ThermalState } from './thermal.ts';
import {
  add, alongFaces, clamp, clampAxes, conjugate, cross, dot, floats, fromPairs, IDENTITY, norm, qAdd, qMul, qNorm, qScale, qUnit, rotate, scale, sub, times, unit, ZERO,
} from './vectors.ts';
import type { Quat, Vec3 } from './vectors.ts';

/** Failures that the instructor can switch on and off. The craft does not report them: the ground has to find them in the telemetry. */
export const Fault = {
  /** The motor gives no torque; the wheel keeps the speed it has. */
  WHEEL_X: 1, WHEEL_Y: 2, WHEEL_Z: 3,
  TORQUERS: 4, PANEL_PX: 5, PANEL_PY: 6, HEATER_STUCK_OFF: 7, HEATER_STUCK_ON: 8,
  /** The main gyro reads a constant rate too much about body x. The spare one is not affected. */
  GYRO_DRIFT: 9,
  /** Half of the cells are lost, with their charge. */
  BATTERY_HALF: 10,
  /** Something draws more power than it should. */
  POWER_LEAK: 11,
} as const;
export const GYRO_DRIFT_RAD_S = 0.0035;
export const POWER_LEAK_W = 2.5;

/** Body, actuators and power system of a spacecraft. Axes are body axes, and the inertia tensor is diagonal in them. */
export interface VehicleSpec {
  inertiaKgM2: Vec3; residualDipoleAm2: Vec3;
  /** One wheel per axis: rotor inertia and its limits. */
  wheelInertiaKgM2: number; wheelMaxRpm: number; wheelMaxTorqueNm: number;
  torquerMaxDipoleAm2: number;
  /** Cell area on +X, -X, +Y, -Y, +Z and -Z. */
  panelAreaM2: number[];
  /** From sunlight on the cells to power at the bus. */
  panelEfficiency: number;
  capacityWh: number; initialSocPct: number; chargeEfficiency: number;
  loadSafeW: number; loadNominalW: number;
  thermal: ThermalSpec;
}

export const STEP_MS = 250;
/** Orbit, Sun and field are refreshed once per this many steps. */
const ENV_STEPS = 4;
const MU = 398_600.4418;
/** Sunlight at one astronomical unit, W/m^2. */
export const SOLAR_W_M2 = 1361;
const BATTERY_OHM = 0.05;
/** The battery takes no charge below this temperature; charging a frozen lithium cell ruins it. */
export const CHARGE_ABOVE_C = 0;

/** Gravity gradient torque in N m, for the position [rBody] in km from the Earth's center, in body axes. */
export function gravityGradient(rBody: Vec3, inertia: Vec3): Vec3 {
  const u = unit(rBody), d = norm(rBody);
  return scale(cross(u, times(inertia, u)), (3 * MU) / (d * d * d));
}
/** Panel power per face (+X, -X, +Y, -Y, +Z, -Z) for the unit vector to the Sun in body axes and sunlight in W/m^2. */
export const panelPower = (toSunBody: Vec3, sunlightWm2: number, areaM2: readonly number[], efficiency: number): number[] =>
  alongFaces(toSunBody).map((c, i) => Math.max(c, 0) * areaM2[i] * sunlightWm2 * efficiency);

/** All that changes in a [Vehicle]. Arrays are replaced and never changed in place, so a copy of this object is a full copy. */
interface Motion {
  /** Mission time of the state. */
  utcMs: number; steps: number;
  /** Body to inertial. */
  attitude: Quat;
  /** Body rate in body axes, rad/s. */
  rate: Vec3;
  /** Wheel momentum in body axes, N m s. */
  wheelMomentum: Vec3;
  wheelTorqueNm: Vec3; dipoleAm2: Vec3;
  socWh: number; batteryW: number; generationW: number; loadW: number; baseLoadW: number;
  panels: readonly number[];
  /** Panel power before faults. */
  light: readonly number[];
  /** Surroundings at the last refresh. */
  position: Vec3; fieldT: Vec3; toSun: Vec3; sunFraction: number; sunlightWm2: number;
  faults: readonly number[];
  /** Setting per item of [Equipment]. */
  equipment: readonly number[];
}
/** A saved [Vehicle], safe to write as JSON. */
export interface VehicleState { motion: Motion; started: boolean; thermal: ThermalState; control: ControlState | null }

/**
 * Attitude dynamics, power and temperatures, integrated together because the attitude decides what the panels give and
 * which faces are warm.
 *
 * It moves in fixed steps from [reset], so the result does not depend on how often it is asked. Disturbances are the
 * gravity gradient and the residual magnetic dipole; there is no drag or solar pressure. With [phoneAttitude] the
 * orientation of a phone is the attitude, and the dynamics and actuators do not turn the body.
 */
export class Vehicle implements VehicleModel {
  /** The onboard control, called once a second of mission time; null leaves the actuators to the caller. */
  control: AttitudeControl | null = null;
  readonly thermal: Thermal;
  private readonly profile: CraftProfile;
  private readonly spec: VehicleSpec;
  private readonly orbit: Orbit;
  private readonly phoneAttitude: AttitudeProvider | null;
  private readonly maxWheelMomentum: number;
  private started = false;
  /** Time of the last orientation taken from the phone, by the host's clock. Not saved. */
  private phoneMono = 0;
  private s: Motion = {
    utcMs: 0, steps: 0, attitude: IDENTITY, rate: ZERO, wheelMomentum: ZERO, wheelTorqueNm: ZERO, dipoleAm2: ZERO,
    socWh: 0, batteryW: 0, generationW: 0, loadW: 0, baseLoadW: 0, panels: Array(6).fill(0), light: Array(6).fill(0),
    position: ZERO, fieldT: ZERO, toSun: ZERO, sunFraction: 0, sunlightWm2: 0, faults: [],
    // Every craft with a thermal model has the heater; [fit] adds the rest. Settings stay through [reset], like the pointing target.
    equipment: Array.from({ length: Equipment.COUNT }, (_, i) => (i + 1 === Equipment.HEATER ? Equipment.HEATER_AUTO : Equipment.NOT_FITTED)),
  };

  constructor(profile: CraftProfile, orbit: Orbit, phoneAttitude: AttitudeProvider | null = null) {
    this.profile = profile; this.spec = profile.vehicle; this.orbit = orbit; this.phoneAttitude = phoneAttitude;
    this.thermal = new Thermal(this.spec.thermal);
    this.maxWheelMomentum = (this.spec.wheelInertiaKgM2 * this.spec.wheelMaxRpm * 2 * Math.PI) / 60;
  }

  /** The state to go on from later, with the same profile. */
  save(): VehicleState { return { motion: { ...this.s }, started: this.started, thermal: this.thermal.save(), control: this.control?.save() ?? null }; }
  restore(state: VehicleState): void {
    if ((state.control === null) !== (this.control === null)) throw new Error('the saved craft and this one differ in attitude control');
    if (state.motion.equipment.some((v, i) => (v === Equipment.NOT_FITTED) !== (this.s.equipment[i] === Equipment.NOT_FITTED))) {
      throw new Error('the saved craft and this one differ in equipment');
    }
    this.s = { ...state.motion }; this.started = state.started; this.phoneMono = 0;
    this.thermal.restore(state.thermal);
    if (state.control) this.control?.restore(state.control);
  }

  get utcMs(): number { return this.s.utcMs; }
  get attitude(): Quat { return this.s.attitude; }
  get rate(): Vec3 { return this.s.rate; }
  get wheelMomentum(): Vec3 { return this.s.wheelMomentum; }
  /** Commanded motor torque on the wheels, N m; the body feels the opposite. Held until changed. */
  get wheelTorqueNm(): Vec3 { return this.s.wheelTorqueNm; }
  set wheelTorqueNm(v: Vec3) { this.s.wheelTorqueNm = clampAxes(v, this.spec.wheelMaxTorqueNm); }
  /** Commanded magnetorquer dipole, A m^2. Held until changed. */
  get dipoleAm2(): Vec3 { return this.s.dipoleAm2; }
  set dipoleAm2(v: Vec3) { this.s.dipoleAm2 = clampAxes(v, this.spec.torquerMaxDipoleAm2); }

  has(fault: number): boolean { return this.s.faults.includes(fault); }
  /** Faults belong to the hardware, so they stay through [reset]. */
  setFault(id: number, active: boolean): boolean {
    if (!(Object.values(Fault) as number[]).includes(id)) return false;
    if (active === this.has(id)) return true;
    if (id === Fault.BATTERY_HALF) this.s.socWh *= active ? 0.5 : 2;
    this.s.faults = active ? [...this.s.faults, id] : this.s.faults.filter((f) => f !== id);
    return true;
  }
  get canPoint(): boolean { return this.control !== null; }
  setPointing(target: number): boolean { return this.control?.aim(target) ?? false; }

  get equipment(): number[] { return [...this.s.equipment]; }
  setting(item: number): number { return this.s.equipment[item - 1]; }
  private set(item: number, setting: number): void { this.s.equipment = this.s.equipment.with(item - 1, setting); }
  /** Add equipment that this craft carries. */
  fit(item: number): void { this.set(item, 0); }
  setEquipment(item: number, setting: number): boolean {
    const settings = Equipment.SETTINGS[item - 1];
    if (settings === undefined || this.setting(item) === Equipment.NOT_FITTED || !Number.isInteger(setting) || setting < 0 || setting >= settings) return false;
    if (item === Equipment.DOWNLINK_RATE && setting === Equipment.RATE_RELAY && this.profile.radio?.downlinkRelayBps === undefined) return false;
    this.set(item, setting);
    return true;
  }
  private get capacityWh(): number { return this.has(Fault.BATTERY_HALF) ? this.spec.capacityWh / 2 : this.spec.capacityWh; }

  reset(utcMs: number): void {
    const { spec, profile } = this;
    this.started = true; this.phoneMono = 0;
    Object.assign(this.s, {
      utcMs, steps: 0, attitude: IDENTITY, rate: scale(profile.tumbleAxis, (profile.tumbleDegS * Math.PI) / 180), wheelMomentum: ZERO,
      wheelTorqueNm: ZERO, dipoleAm2: ZERO, socWh: (spec.initialSocPct / 100) * this.capacityWh, baseLoadW: spec.loadSafeW,
    } satisfies Partial<Motion>);
    this.thermal.reset();
    this.followPhone(); this.refreshSurroundings(); this.updatePower(0); this.control?.reset();
  }

  /**
   * Battery, heat, wheels and body rate stay. The attitude stays the same relative to what the craft points at: to the
   * Earth and the flight direction, or to the Sun and the orbit plane. So a craft that was pointing still points.
   */
  moveTo(utcMs: number): void {
    if (!this.started) return this.reset(utcMs);
    const { s } = this, before = this.pointingFrame(s.utcMs);
    s.utcMs = utcMs; this.refreshSurroundings();
    if (!this.phoneAttitude) {
      const turn = qMul(this.pointingFrame(utcMs), conjugate(before));
      s.attitude = qUnit(qMul(turn, s.attitude));
      this.control?.moved(turn, this.toBody(s.toSun));
    }
    this.followPhone(); this.updatePower(0);
  }

  private pointingFrame(utcMs: number): Quat {
    const o = this.orbit.at(utcMs), x: Vec3 = [1, 0, 0], y: Vec3 = [0, 1, 0];
    return this.control?.target === Pointing.NADIR ? fromPairs(x, y, scale(o.r, -1), o.v) : fromPairs(x, y, sub(sunPosition(utcMs), o.r), cross(o.r, o.v));
  }

  advanceTo(utcMs: number, mode: number): void {
    if (!this.started) this.reset(utcMs);
    const { s, spec } = this, dt = STEP_MS / 1000;
    s.baseLoadW = mode === 1 ? spec.loadNominalW : spec.loadSafeW;
    this.followPhone();
    while (s.utcMs + STEP_MS <= utcMs) {
      if (s.steps % ENV_STEPS === 0) { this.refreshSurroundings(); this.updatePower(0); this.updateHeat(ENV_STEPS * dt); this.control?.step(this, ENV_STEPS * dt); }
      if (!this.phoneAttitude) this.turn(dt);
      this.updatePower(dt);
      s.steps++; s.utcMs += STEP_MS;
    }
    this.updatePower(0);
  }

  private toBody(v: Vec3): Vec3 { return rotate(conjugate(this.s.attitude), v); }

  private refreshSurroundings(): void {
    const { s } = this, sun = sunPosition(s.utcMs);
    s.position = this.orbit.at(s.utcMs).r; s.fieldT = scale(fieldInertial(s.position, s.utcMs), 1e-9);
    const d = sub(sun, s.position), au = AU_KM / norm(d);
    s.toSun = unit(d); s.sunFraction = visibleFraction(s.position, sun); s.sunlightWm2 = SOLAR_W_M2 * s.sunFraction * au * au;
  }

  /** Take the phone's orientation, with the body rate from its last two samples. */
  private followPhone(): void {
    const sample = this.phoneAttitude?.sample();
    if (!sample) return;
    const { s, phoneMono: last } = this, q = sample.q as unknown as Quat, at = sample.sampleMonoMs;
    if (!(qNorm(q) >= 0.5) || at === last) return;
    const dt = (at - last) / 1000, now = qUnit(q);
    if (last === 0 || dt <= 0 || dt > 5) s.rate = ZERO;
    else { const d = qMul(conjugate(s.attitude), now); s.rate = scale([d[0], d[1], d[2]], (d[3] < 0 ? -2 : 2) / dt); }
    s.attitude = now; this.phoneMono = at;
  }

  private turn(dt: number): void {
    const { s, spec } = this, i = spec.inertiaKgM2, inverse: Vec3 = [1 / i[0], 1 / i[1], 1 / i[2]];
    // A wheel at its speed limit takes no more torque in that direction, and a failed one none at all.
    const motor = (axis: 0 | 1 | 2): number => {
      const torque = s.wheelTorqueNm[axis], h = s.wheelMomentum[axis];
      return this.has(Fault.WHEEL_X + axis) || (Math.abs(h) >= this.maxWheelMomentum && torque * h > 0) ? 0 : torque;
    };
    const hDot: Vec3 = [motor(0), motor(1), motor(2)], dipole = add(this.coilDipole, spec.residualDipoleAm2);
    interface Turning { q: Quat; w: Vec3; h: Vec3 }
    const rates = ({ q, w, h }: Turning): Turning => {
      const back = conjugate(q);
      const outside = add(gravityGradient(rotate(back, s.position), i), cross(dipole, rotate(back, s.fieldT)));
      const torque = sub(sub(outside, hDot), cross(w, add(times(i, w), h)));
      return { q: qMul(q, [w[0] / 2, w[1] / 2, w[2] / 2, 0]), w: times(torque, inverse), h: hDot };
    };
    const now: Turning = { q: s.attitude, w: s.rate, h: s.wheelMomentum };
    const ahead = (k: Turning, f: number): Turning => ({ q: qAdd(now.q, qScale(k.q, f)), w: add(now.w, scale(k.w, f)), h: add(now.h, scale(k.h, f)) });
    const a = rates(now), b = rates(ahead(a, dt / 2)), c = rates(ahead(b, dt / 2)), d = rates(ahead(c, dt));
    s.attitude = qUnit(qAdd(now.q, qScale(qAdd(qAdd(qAdd(a.q, qScale(b.q, 2)), qScale(c.q, 2)), d.q), dt / 6)));
    s.rate = add(now.w, scale(add(add(add(a.w, scale(b.w, 2)), scale(c.w, 2)), d.w), dt / 6));
    s.wheelMomentum = clampAxes(add(now.h, scale(hDot, dt)), this.maxWheelMomentum);
  }

  /** What the torquers really give. */
  private get coilDipole(): Vec3 { return this.has(Fault.TORQUERS) ? ZERO : this.s.dipoleAm2; }

  private updateHeat(dt: number): void {
    const { s, spec, amps } = this, up = unit(s.position);
    const around = {
      toSun: this.toBody(s.toSun), sunlightWm2: s.sunlightWm2, toEarth: this.toBody(scale(up, -1)), earthDistance: norm(s.position) / RE,
      albedoWm2: ALBEDO * SOLAR_W_M2 * Math.max(dot(up, s.toSun), 0),
    };
    // Power that nobody takes stays in the panels as heat.
    const used = s.generationW > 0 ? clamp((s.loadW + s.batteryW) / s.generationW, 0, 1) : 0;
    const lost = s.batteryW > 0 ? s.batteryW * (1 - spec.chargeEfficiency) : amps * amps * BATTERY_OHM;
    this.thermal.step(dt, around, s.panels.map((w) => w * used), s.loadW - this.heaterW, lost);
    // A failed switch does not follow the command.
    const command = this.setting(Equipment.HEATER);
    this.thermal.switchHeater(this.has(Fault.HEATER_STUCK_OFF) ? false : this.has(Fault.HEATER_STUCK_ON) ? true
      : command === Equipment.HEATER_AUTO ? null : command === Equipment.HEATER_ON);
  }
  private get heaterW(): number { return this.thermal.heaterOn ? this.spec.thermal.heaterW : 0; }

  private updatePower(dt: number): void {
    const { s, spec, capacityWh } = this;
    s.loadW = s.baseLoadW + this.heaterW + (this.has(Fault.POWER_LEAK) ? POWER_LEAK_W : 0);
    s.light = panelPower(this.toBody(s.toSun), s.sunlightWm2, spec.panelAreaM2, spec.panelEfficiency);
    s.panels = s.light.map((w, i) => ((i === 0 && this.has(Fault.PANEL_PX)) || (i === 2 && this.has(Fault.PANEL_PY)) ? 0 : w));
    s.generationW = s.panels.reduce((a, b) => a + b, 0);
    const net = s.generationW - s.loadW;
    // A full or frozen battery takes no charge: the panels then give only what the loads use.
    const refused = net > 0 ? s.socWh >= capacityWh || this.batteryC < CHARGE_ABOVE_C : s.socWh <= 0;
    s.batteryW = refused ? 0 : net;
    s.socWh = clamp(s.socWh + (s.batteryW * (s.batteryW > 0 ? spec.chargeEfficiency : 1) * dt) / 3600, 0, capacityWh);
  }

  get generationW(): number { return this.s.generationW; }
  get loadW(): number { return this.s.loadW; }
  get socPct(): number { return (this.s.socWh / this.capacityWh) * 100; }
  get batteryC(): number { return this.thermal.batteryC; }
  private get openCircuitV(): number { return 3.4 + (0.8 * this.socPct) / 100; }
  get amps(): number { return this.s.batteryW / this.openCircuitV; }
  get volts(): number { return this.openCircuitV + this.amps * BATTERY_OHM; }
  /** The sensor looks along +Z. */
  get sunSensorLux(): number { return SunModel.SUNLIT_LX * this.s.sunFraction * Math.max(this.toBody(this.s.toSun)[2], 0); }

  /** Light sensors beside the cells, relative to a face square to full sunlight: +X, -X, +Y, -Y, +Z, -Z. Zero for a face without cells. */
  get panelLight(): number[] {
    const { panelAreaM2: area, panelEfficiency } = this.spec;
    return this.s.light.map((w, i) => (area[i] > 0 ? w / (area[i] * panelEfficiency * SOLAR_W_M2) : 0));
  }
  /** Magnetic field in body axes, microtesla. */
  get fieldBodyUt(): Vec3 { return scale(this.toBody(this.s.fieldT), 1e6); }

  status(): VehicleStatus {
    const { control, thermal } = this;
    return vehicleStatus({
      wheelRpm: floats(scale(this.s.wheelMomentum, 60 / (2 * Math.PI) / this.spec.wheelInertiaKgM2)), dipoleAm2: floats(this.coilDipole),
      panelW: floats(this.s.panels), controlMode: control?.mode ?? ControlMode.OFF, sunAngleDeg: Math.fround(control?.sunAngleDeg ?? NaN),
      tempC: floats([...thermal.facesC, thermal.insideC]), heaterOn: thermal.heaterOn,
      pointing: control?.target ?? Pointing.OFF, nadirAngleDeg: Math.fround(control?.nadirAngleDeg ?? NaN),
    });
  }
}
