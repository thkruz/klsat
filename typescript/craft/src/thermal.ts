import { alongFaces, clamp } from './vectors.ts';
import type { Vec3 } from './vectors.ts';

/** Heat paths and the battery heater. Faces are +X, -X, +Y, -Y, +Z and -Z. */
export interface ThermalSpec {
  faceAreaM2: number[]; faceJPerK: number[]; insideJPerK: number; batteryJPerK: number;
  /** Average over cells and bare surface. */
  absorptivity: number; emissivity: number;
  faceToInsideWPerK: number; insideToBatteryWPerK: number;
  heaterW: number; heaterOnC: number; heaterOffC: number; initialC: number;
}

/** Sunlight, reflected sunlight and heat of the Earth around the craft. Directions are unit vectors in body axes. */
export interface ThermalSurroundings {
  toSun: Vec3; sunlightWm2: number; toEarth: Vec3;
  /** Distance from the center of the Earth in Earth radii. */
  earthDistance: number;
  /** Sunlight reflected by the Earth below, W/m^2. */
  albedoWm2: number;
}

const SIGMA = 5.670374e-8;
const KELVIN = 273.15;
/** Mean infrared heat that the Earth gives off, and the part of sunlight that it reflects. */
export const EARTH_IR_W_M2 = 237;
export const ALBEDO = 0.3;

/** Share of a flat plate's view that the Earth fills. [cosAngle] is between the plate's normal and the Earth's center. */
export function earthView(cosAngle: number, distance: number): number {
  const c = clamp(cosAngle, -1, 1), h = distance, sin = Math.sqrt(1 - c * c);
  const edge = 1 / h; // sine of the Earth's angular radius
  if (c >= edge) return c / (h * h); // all of the Earth is in front of the plate
  if (c <= -edge) return 0;
  const b = Math.sqrt(h * h - 1);
  return 0.5 - Math.asin(Math.min(b / (h * sin), 1)) / Math.PI +
    (c * Math.acos(clamp((-b * c) / sin, -1, 1)) - b * Math.sqrt(Math.max(1 - h * h * c * c, 0))) / (Math.PI * h * h);
}

export interface ThermalState { facesC: number[]; insideC: number; batteryC: number; heaterOn: boolean }

/**
 * Temperatures of the six faces, the inside and the battery, one value each. Faces take sunlight and the Earth's heat and
 * radiate to space; they exchange heat only through the inside.
 */
export class Thermal {
  private readonly spec: ThermalSpec;
  private state: ThermalState;
  constructor(spec: ThermalSpec) { this.spec = spec; this.state = this.start(); }
  private start(): ThermalState { const t = this.spec.initialC; return { facesC: Array(6).fill(t), insideC: t, batteryC: t, heaterOn: false }; }

  get facesC(): readonly number[] { return this.state.facesC; }
  get insideC(): number { return this.state.insideC; }
  get batteryC(): number { return this.state.batteryC; }
  get heaterOn(): boolean { return this.state.heaterOn; }

  reset(): void { this.state = this.start(); }
  save(): ThermalState { return copyOf(this.state); }
  restore(state: ThermalState): void { this.state = copyOf(state); }

  /** Thermostat of the battery heater. [forced] is a commanded or a failed switch, null leaves it to the thermostat. */
  switchHeater(forced: boolean | null): void {
    const { state: s, spec } = this;
    s.heaterOn = forced ?? (s.batteryC < spec.heaterOnC || (s.heaterOn && s.batteryC < spec.heaterOffC));
  }

  /** Moves on by [dt] seconds. [electricW] leaves each face as power; [insideW] and [batteryW] are given off as heat, the heater apart. */
  step(dt: number, around: ThermalSurroundings, electricW: readonly number[], insideW: number, batteryW: number): void {
    const { spec, state: s } = this, facing = alongFaces(around.toSun), earth = alongFaces(around.toEarth);
    const inward = s.facesC.map((t) => (t - s.insideC) * spec.faceToInsideWPerK), toBattery = (s.insideC - s.batteryC) * spec.insideToBatteryWPerK;
    s.facesC = s.facesC.map((t, i) => {
      const view = earthView(earth[i], around.earthDistance), k = t + KELVIN;
      const absorbed = spec.absorptivity * (Math.max(facing[i], 0) * around.sunlightWm2 + view * around.albedoWm2) + spec.emissivity * view * EARTH_IR_W_M2;
      return t + (dt * (spec.faceAreaM2[i] * (absorbed - spec.emissivity * SIGMA * k * k * k * k) - electricW[i] - inward[i])) / spec.faceJPerK[i];
    });
    s.insideC += (dt * (inward.reduce((a, b) => a + b, 0) + insideW - toBattery)) / spec.insideJPerK;
    s.batteryC += (dt * (toBattery + batteryW + (s.heaterOn ? spec.heaterW : 0))) / spec.batteryJPerK;
  }
}
const copyOf = (s: ThermalState): ThermalState => ({ ...s, facesC: [...s.facesC] });
