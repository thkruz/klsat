import type { AntennaSpec, LowBatteryRule, RadioSpec } from '@klsat/core';
import klsat2 from '../../../profiles/klsat-2.json' with { type: 'json' };
import type { ControlSpec } from './attitude-control.ts';
import type { CameraSpec } from './camera.ts';
import { RE } from './orbit.ts';
import type { OrbitState } from './orbit.ts';
import type { ThermalSpec } from './thermal.ts';
import { dot, norm, unit } from './vectors.ts';
import type { Vec3 } from './vectors.ts';
import type { VehicleSpec } from './vehicle.ts';

/**
 * Where the readings of a component come from.
 * - simulated: the physics model.
 * - phone: hardware of the host. When the host lacks it the component reports nothing; it never falls back to the model.
 * - auto: the hardware when the host has it, otherwise the model. Decided once, when the craft starts.
 * - none: the craft does not carry this component.
 */
export type Source = 'simulated' | 'phone' | 'auto' | 'none';
const SOURCES: readonly string[] = ['simulated', 'phone', 'auto', 'none'] satisfies Source[];

/** Components that both the model and the hardware of a host can supply. */
export const COMPONENTS = ['attitude', 'gyro', 'accelerometer', 'magnetometer', 'sunSensor', 'pressure', 'gps', 'camera', 'battery'] as const;
export type Component = (typeof COMPONENTS)[number];
export type Sources = Record<Component, Source>;

const EXTRAS = ['spareGyro', 'cameraCover'] as const;
/** Extra hardware to command. */
export type Extra = (typeof EXTRAS)[number];

/** What makes one simulated spacecraft different from another. */
export interface CraftProfile {
  id: string; displayName: string;
  epochUtcMs: number; initial: OrbitState;
  tumbleAxis: Vec3; tumbleDegS: number;
  sources: Sources;
  vehicle: VehicleSpec;
  /** Left out, the craft has no attitude control. */
  control?: ControlSpec;
  /** Battery charge under which the craft drops from NOMINAL to SAFE by itself, and the charge it needs to accept NOMINAL. */
  lowBattery?: LowBatteryRule;
  /** Left out, every frame comes through, as over a cable. */
  radio?: RadioSpec;
  /** Left out, the simulated camera has no direction. */
  camera?: CameraSpec;
  equipment: Extra[];
}

const component = (name: string): name is Component => (COMPONENTS as readonly string[]).includes(name);
const source = (name: unknown): name is Source => typeof name === 'string' && SOURCES.includes(name);

/**
 * [profile] with other sources: `camera=simulated,gyro=phone`, where `all` stands for every component the craft carries.
 * Later entries win. A component the profile leaves out (`none`) stays out unless it is named. Throws on an unknown name.
 */
export function withSources(profile: CraftProfile, list: string): CraftProfile {
  const sources = { ...profile.sources };
  for (const entry of list.split(',').map((e) => e.trim()).filter(Boolean)) {
    const at = entry.indexOf('='), name = (at < 0 ? entry : entry.slice(0, at)).trim(), value = at < 0 ? '' : entry.slice(at + 1).trim();
    if (!source(value)) throw new Error(`unknown source in "${entry}"`);
    if (name === 'all') { for (const c of COMPONENTS) if (profile.sources[c] !== 'none') sources[c] = value; }
    else if (component(name)) sources[name] = value;
    else throw new Error(`unknown component in "${entry}"`);
  }
  return { ...profile, sources };
}

const BUNDLED: ReadonlyMap<string, unknown> = new Map([['klsat-2', klsat2]]);
/** A profile shipped with the program, or null. */
export const bundledProfile = (id: string): CraftProfile | null => { const p = BUNDLED.get(id); return p === undefined ? null : parseProfile(p); };

type Obj = Record<string, unknown>;
const FACES = ['+X', '-X', '+Y', '-Y', '+Z', '-Z'];
function need(ok: boolean, message: string): asserts ok { if (!ok) throw new Error(message); }
function obj(v: unknown, name: string): Obj { need(typeof v === 'object' && v !== null && !Array.isArray(v), `${name} missing`); return v as Obj; }
function num(v: unknown, name: string): number { need(typeof v === 'number' && Number.isFinite(v), `${name} missing`); return v; }
function positive(v: unknown, name: string): number { const n = num(v, name); need(n > 0, `${name} must be above zero`); return n; }
function notNegative(v: unknown, name: string): number { const n = num(v, name); need(n >= 0, `${name} must not be negative`); return n; }
function share(v: unknown, name: string): number { const n = positive(v, name); need(n <= 1, `${name} must be at most 1`); return n; }
function vec(v: unknown, name: string): Vec3 {
  need(Array.isArray(v) && v.length === 3, `${name} needs three numbers`);
  return [num(v[0], name), num(v[1], name), num(v[2], name)];
}
function direction(v: unknown, name: string): Vec3 { const d = vec(v, name); need(norm(d) > 0, `${name} is zero`); return unit(d); }
/** JSON null counts as left out. */
const optional = <T>(v: unknown, name: string, read: (o: Obj) => T): T | undefined => (v == null ? undefined : read(obj(v, name)));

/** Reads a profile from JSON text or from what JSON.parse made of it. Throws with the reason when it is not valid. */
export function parseProfile(json: unknown): CraftProfile {
  const o = obj(typeof json === 'string' ? JSON.parse(json) : json, 'profile');
  need(o.schema === 'klsat.craft/1', `unknown profile schema ${o.schema}`);
  const orbit = obj(o.orbit, 'orbit'), tumble = obj(o.tumble, 'tumble'), given = obj(o.sources, 'sources');
  const unknown = Object.keys(given).filter((k) => !component(k));
  need(!unknown.length, `unknown components ${unknown}`);
  const sources = Object.fromEntries(COMPONENTS.map((c) => {
    const s = given[c];
    need(typeof s === 'string', `source for ${c} missing`); need(source(s), `unknown source ${s} for ${c}`);
    return [c, s];
  })) as Sources;
  const r = vec(orbit.positionKm, 'positionKm');
  need(norm(r) > RE, 'orbit starts inside the Earth');
  const equipment = o.equipment ?? [];
  need(Array.isArray(equipment), 'equipment must be a list');
  need(equipment.every((e) => EXTRAS.includes(e)), `unknown equipment ${equipment}`);
  need(typeof o.id === 'string', 'id missing');
  return {
    id: o.id, displayName: typeof o.displayName === 'string' ? o.displayName : o.id,
    epochUtcMs: Math.trunc(num(orbit.epochUtcMs, 'epochUtcMs')), initial: { r, v: vec(orbit.velocityKmS, 'velocityKmS') },
    tumbleAxis: direction(tumble.axis, 'tumble axis'), tumbleDegS: num(tumble.rateDegS, 'rateDegS'), sources, vehicle: vehicle(o),
    control: optional(o.control, 'control', control),
    lowBattery: optional(o.lowBattery, 'lowBattery', (c) => ({ safeBelowPct: num(c.safeBelowPct, 'safeBelowPct'), nominalFromPct: num(c.nominalFromPct, 'nominalFromPct') })),
    radio: optional(o.radio, 'radio', radio), camera: optional(o.camera, 'camera', camera), equipment,
  };
}

function vehicle(o: Obj): VehicleSpec {
  const body = obj(o.body, 'body'), wheels = obj(o.wheels, 'wheels'), power = obj(o.power, 'power'), areas = obj(power.panelAreaM2, 'panelAreaM2');
  const i = vec(body.inertiaKgM2, 'inertiaKgM2');
  need(i.every((v) => v > 0) && i[0] + i[1] >= i[2] && i[1] + i[2] >= i[0] && i[2] + i[0] >= i[1], 'inertiaKgM2 is not a possible body');
  const initialSocPct = notNegative(power.initialSocPct, 'initialSocPct');
  need(initialSocPct <= 100, 'initialSocPct must be at most 100');
  return {
    inertiaKgM2: i, residualDipoleAm2: vec(body.residualDipoleAm2, 'residualDipoleAm2'),
    wheelInertiaKgM2: positive(wheels.inertiaKgM2, 'wheel inertiaKgM2'), wheelMaxRpm: positive(wheels.maxRpm, 'maxRpm'),
    wheelMaxTorqueNm: positive(wheels.maxTorqueNm, 'maxTorqueNm'),
    torquerMaxDipoleAm2: notNegative(obj(o.torquers, 'torquers').maxDipoleAm2, 'maxDipoleAm2'),
    panelAreaM2: FACES.map((f) => notNegative(areas[f], `panelAreaM2 ${f}`)), panelEfficiency: share(power.panelEfficiency, 'panelEfficiency'),
    capacityWh: positive(power.capacityWh, 'capacityWh'), initialSocPct, chargeEfficiency: share(power.chargeEfficiency, 'chargeEfficiency'),
    loadSafeW: notNegative(power.loadSafeW, 'loadSafeW'), loadNominalW: notNegative(power.loadNominalW, 'loadNominalW'),
    thermal: thermal(obj(o.thermal, 'thermal')),
  };
}

function thermal(t: Obj): ThermalSpec {
  const area = obj(t.faceAreaM2, 'faceAreaM2'), heat = obj(t.faceJPerK, 'faceJPerK');
  const heaterOnC = num(t.heaterOnC, 'heaterOnC'), heaterOffC = num(t.heaterOffC, 'heaterOffC'), initialC = num(t.initialC, 'initialC');
  need(heaterOnC < heaterOffC, 'heaterOnC must be under heaterOffC'); need(initialC > -273.15, 'initialC is below absolute zero');
  return {
    faceAreaM2: FACES.map((f) => positive(area[f], `faceAreaM2 ${f}`)), faceJPerK: FACES.map((f) => positive(heat[f], `faceJPerK ${f}`)),
    insideJPerK: positive(t.insideJPerK, 'insideJPerK'), batteryJPerK: positive(t.batteryJPerK, 'batteryJPerK'),
    absorptivity: share(t.absorptivity, 'absorptivity'), emissivity: share(t.emissivity, 'emissivity'),
    faceToInsideWPerK: positive(t.faceToInsideWPerK, 'faceToInsideWPerK'), insideToBatteryWPerK: positive(t.insideToBatteryWPerK, 'insideToBatteryWPerK'),
    heaterW: positive(t.heaterW, 'heaterW'), heaterOnC, heaterOffC, initialC,
  };
}

function control(c: Obj): ControlSpec {
  const sunAxis = direction(c.sunAxis, 'sunAxis'), detumbleAboveDegS = positive(c.detumbleAboveDegS, 'detumbleAboveDegS');
  const pointBelowDegS = positive(c.pointBelowDegS, 'pointBelowDegS'), maxSlewDegS = positive(c.maxSlewDegS, 'maxSlewDegS');
  need(pointBelowDegS < detumbleAboveDegS && maxSlewDegS < detumbleAboveDegS, 'pointBelowDegS and maxSlewDegS must be under detumbleAboveDegS');
  return { sunAxis, detumbleAboveDegS, pointBelowDegS, maxSlewDegS };
}

function radio(r: Obj): RadioSpec {
  const down = obj(r.downlink, 'downlink'), up = obj(r.uplink, 'uplink');
  const antennas = (Array.isArray(r.antennas) ? r.antennas : []).map((a): AntennaSpec => {
    const o = obj(a, 'antenna'), boresight = [...direction(o.boresight, 'boresight')];
    const peakGainDbi = num(o.peakGainDbi, 'peakGainDbi'), floorGainDbi = num(o.floorGainDbi, 'floorGainDbi');
    need(floorGainDbi < peakGainDbi, 'floorGainDbi must be under peakGainDbi');
    const beamwidthDeg = positive(o.beamwidthDeg, 'beamwidthDeg');
    need(beamwidthDeg < 180, 'beamwidthDeg must be under 180');
    return { boresight, peakGainDbi, beamwidthDeg, floorGainDbi };
  });
  need(antennas.length > 0, 'a radio needs an antenna');
  const downlinkBps = positive(down.bitRateBps, 'downlink bitRateBps');
  const low = down.lowBitRateBps == null ? undefined : positive(down.lowBitRateBps, 'lowBitRateBps');
  need(low === undefined || low < downlinkBps, 'lowBitRateBps must be under bitRateBps');
  const relay = down.relayBitRateBps == null ? undefined : positive(down.relayBitRateBps, 'relayBitRateBps');
  need(relay === undefined || (low !== undefined && relay < low), 'relayBitRateBps needs a lowBitRateBps above it');
  return {
    downlinkHz: positive(down.frequencyHz, 'downlink frequencyHz'), transmitW: positive(down.powerW, 'powerW'), downlinkBps,
    downlinkRequiredEbN0Db: num(down.requiredEbN0Db, 'downlink requiredEbN0Db'),
    uplinkHz: positive(up.frequencyHz, 'uplink frequencyHz'), receiveNoiseK: positive(up.systemTemperatureK, 'systemTemperatureK'),
    uplinkBps: positive(up.bitRateBps, 'uplink bitRateBps'), uplinkRequiredEbN0Db: num(up.requiredEbN0Db, 'uplink requiredEbN0Db'),
    lineLossDb: notNegative(r.lineLossDb, 'lineLossDb'), antennas, downlinkLowBps: low, downlinkRelayBps: relay,
  };
}

function camera(c: Obj): CameraSpec {
  const pixels = (name: string): number => {
    const v = positive(c[name], name);
    need(Number.isInteger(v) && v >= 16 && v <= 4096, `${name} must be a whole number from 16 to 4096`);
    return v;
  };
  const boresight = direction(c.boresight, 'camera boresight'), up = direction(c.up, 'camera up');
  need(Math.abs(dot(boresight, up)) < 1e-6, 'camera up must be at a right angle to its boresight');
  const fovDeg = positive(c.fovDeg, 'fovDeg');
  need(fovDeg < 180, 'fovDeg must be under 180');
  return { boresight, up, fovDeg, widthPx: pixels('widthPx'), heightPx: pixels('heightPx') };
}
