import { Equipment, GpsState, Policy, scidOf, SunModel } from '@klsat/core';
import type {
  AttitudeProvider, BatteryProvider, CameraProvider, EnvironmentProvider, FlightClock, FlightConfig, FlightHost, GpsProvider, NetPosProvider, SensorsProvider, SensorsSample,
} from '@klsat/core';
import { AttitudeControl } from './attitude-control.ts';
import type { OnboardModel } from './attitude-control.ts';
import type { CameraView, PictureSource } from './camera.ts';
import { darkJpeg } from './dark-picture.ts';
import { fieldInertial } from './magnetic-field.ts';
import { Orbit, toFixed } from './orbit.ts';
import { COMPONENTS } from './profile.ts';
import type { Component, CraftProfile, Source } from './profile.ts';
import { sunPosition, visibleFraction } from './sun.ts';
import { add, floats, rotate, scale, sub, ZERO } from './vectors.ts';
import type { Vec3 } from './vectors.ts';
import { Fault, GYRO_DRIFT_RAD_S, Vehicle } from './vehicle.ts';
import type { VehicleState } from './vehicle.ts';

/** Real hardware that a host offers. Leave out what it does not have. */
export interface PhoneHardware {
  attitude?: AttitudeProvider; sensors?: SensorsProvider;
  /** The components of the Sensors packet that the host really has. */
  sensorComponents?: readonly Component[];
  gps?: GpsProvider; netPos?: NetPosProvider; camera?: CameraProvider; battery?: BatteryProvider;
}
export interface CraftOptions { phone?: PhoneHardware; pictures?: PictureSource }

/** A saved [Craft], safe to write as JSON. */
export interface CraftState { craft: string; vehicle: VehicleState }

/** Fields of the Sensors packet in its order; no spacecraft component is a proximity sensor. */
const SENSOR_FIELDS = [
  ['lightLux', 'sunSensor'], ['pressureHpa', 'pressure'], ['proximityCm', null], ['accel', 'accelerometer'], ['gyro', 'gyro'], ['mag', 'magnetometer'],
] as const;

/** Repeatable noise between -1 and 1 that changes once per mission second. */
function noise(utcMs: number, k: number): number {
  const x = Math.sin((Math.trunc(utcMs / 1000) % 100_000) * 12.9898 + k * 78.233) * 43758.5453;
  return (x - Math.floor(x)) * 2 - 1;
}

/**
 * A spacecraft built from a [CraftProfile]: its environment, and for every component an adapter to the model or to the
 * hardware of the host. The flight core sees only the ordinary provider interfaces and the source codes in [config].
 *
 * [missionUtcMs] is the mission clock (FlightCore.missionUtcMs). Everything simulated here is a function of it, so the
 * orbit, the attitude and the sensors stay consistent at any schedule rate.
 */
export class Craft {
  readonly profile: CraftProfile;
  /** The source in use per component after `auto` is settled. */
  readonly inUse: Readonly<Record<Component, Exclude<Source, 'auto'>>>;
  readonly environment: EnvironmentProvider;
  /** Attitude dynamics and power, moved on by the flight core. */
  readonly vehicle: Vehicle;
  readonly attitude?: AttitudeProvider;
  readonly sensors?: SensorsProvider;
  readonly gps?: GpsProvider;
  /** Wi-Fi positioning comes only with the phone's receiver. */
  readonly netPos?: NetPosProvider;
  readonly camera?: CameraProvider;
  /** Left out for the modeled battery, which is part of the flight core. */
  readonly battery?: BatteryProvider;
  private readonly clock: FlightClock;
  private readonly missionUtcMs: () => number;
  private readonly orbit: Orbit;
  /** Source code per field of the Sensors packet: 0 none, 1 phone, 2 simulated. */
  private readonly sensorSources: number[];

  constructor(profile: CraftProfile, clock: FlightClock, missionUtcMs: () => number, { phone = {}, pictures }: CraftOptions = {}) {
    this.profile = profile; this.clock = clock; this.missionUtcMs = missionUtcMs;
    const settle = (c: Component): Exclude<Source, 'auto'> => {
      const onPhone = c === 'attitude' || c === 'gps' || c === 'camera' || c === 'battery' ? !!phone[c] : !!phone.sensors && !!phone.sensorComponents?.includes(c);
      const wanted = profile.sources[c];
      return wanted === 'auto' ? (onPhone ? 'phone' : 'simulated') : wanted === 'phone' && !onPhone ? 'none' : wanted;
    };
    const inUse = this.inUse = Object.fromEntries(COMPONENTS.map((c) => [c, settle(c)])) as Record<Component, Exclude<Source, 'auto'>>;
    const orbit = this.orbit = new Orbit(profile.epochUtcMs, profile.initial);
    const vehicle = this.vehicle = new Vehicle(profile, orbit, inUse.attitude === 'phone' ? phone.attitude : null);

    this.environment = {
      position: (utcMs) => orbit.position(utcMs),
      sun: (utcMs) => { const f = visibleFraction(orbit.at(utcMs).r, sunPosition(utcMs)); return f <= 0 ? 0 : f < 1 ? 1 : 2; },
      simState: (utcMs) => { const s = orbit.at(utcMs); return { rKm: [...s.r], vKmS: [...s.v], q: [...vehicle.attitude] }; },
    };

    if (inUse.attitude === 'phone') this.attitude = phone.attitude;
    else if (inUse.attitude === 'simulated') this.attitude = { sample: () => ({ q: floats(vehicle.attitude), sampleMonoMs: clock.monoMs() }) };

    this.fitEquipment(!!pictures);

    this.sensorSources = SENSOR_FIELDS.map(([, c]) => (c === null || inUse[c] === 'none' ? 0 : inUse[c] === 'phone' ? 1 : 2));
    if (this.sensorSources.some((s) => s !== 0)) this.sensors = { sample: () => this.readSensors(phone.sensors) };

    if (inUse.gps === 'phone') { this.gps = phone.gps; this.netPos = phone.netPos; }
    else if (inUse.gps === 'simulated') this.gps = this.simulatedGps();

    if (inUse.camera === 'phone') this.camera = phone.camera;
    else if (inUse.camera === 'simulated' && pictures) {
      this.camera = {
        capture: (done) => {
          if (vehicle.setting(Equipment.CAMERA_COVER) !== Equipment.COVER_CLOSED) return pictures(this.cameraView(), done);
          done({ jpeg: darkJpeg(profile.camera?.widthPx ?? 640, profile.camera?.heightPx ?? 480) });
        },
      };
    }
    if (inUse.battery === 'phone') this.battery = phone.battery;
  }

  /** The state to go on from later. A picture on its way, and readings of a phone, are not part of it. */
  save(): CraftState { return { craft: this.profile.id, vehicle: this.vehicle.save() }; }
  /** Go on from [state], saved by a craft with the same profile and sources. */
  restore(state: CraftState): void {
    if (state.craft !== this.profile.id) throw new Error(`the saved craft is ${state.craft}, not ${this.profile.id}`);
    this.vehicle.restore(state.vehicle);
  }

  private fitEquipment(pictures: boolean): void {
    const { profile, inUse, vehicle } = this;
    // A phone has neither a second gyro nor a cover.
    if (profile.equipment.includes('spareGyro') && inUse.gyro === 'simulated') vehicle.fit(Equipment.GYRO);
    if (profile.equipment.includes('cameraCover') && inUse.camera === 'simulated' && pictures) vehicle.fit(Equipment.CAMERA_COVER);
    if (profile.radio?.downlinkLowBps !== undefined) vehicle.fit(Equipment.DOWNLINK_RATE);
    /*
     * The control turns a simulated body, so it runs only while the attitude and every sensor it works from are simulated
     * too: a phone's readings say nothing about that body, and a phone cannot be turned by simulated wheels.
     */
    if (!profile.control || !(['attitude', 'gyro', 'magnetometer', 'sunSensor'] as const).every((c) => inUse[c] === 'simulated')) return;
    const nadir = profile.camera ? { face: profile.camera.boresight, along: profile.camera.up } : null;
    vehicle.control = new AttitudeControl(profile.control, profile.vehicle.inertiaKgM2, () => {
      const s = this.simulatedSensors(), sunFaces = vehicle.panelLight;
      // The sun sensor covers the face without cells.
      if (profile.vehicle.panelAreaM2[4] === 0) sunFaces[4] = s.lightLux / SunModel.SUNLIT_LX;
      return { rate: s.gyro, fieldT: scale(s.mag, 1e-6), sunFaces };
    }, nadir, () => this.onboardModel());
  }

  private onboardModel(): OnboardModel {
    const t = this.vehicle.utcMs, orbit = this.orbit.at(t);
    return { toSun: sub(sunPosition(t), orbit.r), field: fieldInertial(orbit.r, t), orbit };
  }

  /** What the model's sensors read now, in the body frame, the units and the single precision of the Sensors packet. */
  simulatedSensors(): { lightLux: number; pressureHpa: number; accel: Vec3; gyro: Vec3; mag: Vec3; oldestMonoMs: number } {
    const { vehicle } = this, t = vehicle.utcMs;
    const read = (v: Vec3, amount: number, k: number): Vec3 => floats(add(v, scale([noise(t, k), noise(t, k + 1), noise(t, k + 2)], amount))) as unknown as Vec3;
    const drifts = vehicle.has(Fault.GYRO_DRIFT) && vehicle.setting(Equipment.GYRO) !== Equipment.GYRO_SPARE;
    return {
      lightLux: Math.fround(vehicle.sunSensorLux), pressureHpa: 0,
      accel: read(ZERO, 0.02, 2), // free fall: noise only
      gyro: read(drifts ? add(vehicle.rate, [GYRO_DRIFT_RAD_S, 0, 0]) : vehicle.rate, 0.0002, 8), mag: read(vehicle.fieldBodyUt, 0.1, 5),
      oldestMonoMs: this.clock.monoMs(),
    };
  }

  private readSensors(phone: SensorsProvider | undefined): SensorsSample {
    const real = this.sensorSources.includes(1) ? phone?.sample() ?? null : null;
    const model: SensorsSample = { ...this.simulatedSensors(), proximityCm: null } as unknown as SensorsSample;
    const fields = SENSOR_FIELDS.map(([name], i) => [name, (this.sensorSources[i] === 1 ? real?.[name] : this.sensorSources[i] === 2 ? model[name] : null) ?? null]);
    return { ...Object.fromEntries(fields), oldestMonoMs: (real ?? model).oldestMonoMs };
  }

  private simulatedGps(): GpsProvider {
    let active = false;
    return {
      setActive: (on) => { active = on; },
      sample: () => {
        const none = { meanCn0DbHz: null, hAccM: null, fixAgeMs: null, latDeg: null, lonDeg: null, altM: null };
        if (!active) return { state: GpsState.OFF, satsInView: 0, satsUsed: 0, ...none };
        const { latDeg, lonDeg, altKm } = this.orbit.position(this.missionUtcMs());
        return { state: GpsState.FIX_3D, satsInView: 12, satsUsed: 9, meanCn0DbHz: 40, hAccM: 5, fixAgeMs: 0, latDeg, lonDeg, altM: altKm * 1000 };
      },
    };
  }

  /** What the simulated camera sees now, or null when the profile describes none. */
  cameraView(): CameraView | null {
    const c = this.profile.camera, utcMs = this.missionUtcMs(), q = this.vehicle.attitude;
    return c ? {
      utcMs, positionKm: toFixed(this.orbit.at(utcMs).r, utcMs), look: toFixed(rotate(q, c.boresight), utcMs), up: toFixed(rotate(q, c.up), utcMs),
      fovDeg: c.fovDeg, widthPx: c.widthPx, heightPx: c.heightPx,
    } : null;
  }

  /** [base] with the capabilities and source codes of this craft. */
  config(base: Partial<FlightConfig> = {}): Partial<FlightConfig> {
    const { inUse, profile, sensorSources } = this, has = (c: Component): boolean => inUse[c] !== 'none';
    return {
      ...base,
      capabilities: {
        ...base.capabilities, rotation: !!this.attitude, camera: !!this.camera, gps: !!this.gps, battery: !!this.battery,
        batteryCurrent: !!this.battery && !!base.capabilities?.batteryCurrent,
        light: has('sunSensor'), pressure: has('pressure'), proximity: false, accel: has('accelerometer'), gyro: has('gyro'), mag: has('magnetometer'),
      },
      batteryDefaultPolicy: inUse.battery === 'simulated' ? Policy.SIMULATED : Policy.PHYSICAL,
      attitudeSource: inUse.attitude === 'phone' ? 1 : 2,
      // One simulated field is enough to stop an older ground from taking the packet for measured.
      sensorsSource: sensorSources.includes(1) && !sensorSources.includes(2) ? 1 : 2, sensorSources,
      gpsSource: inUse.gps === 'phone' ? 1 : 2,
      link: base.link && { ...base.link, scid: scidOf(profile.id) },
      lowBattery: profile.lowBattery, radio: profile.radio, craft: { id: profile.id, name: profile.displayName },
    };
  }
  /** What the flight core takes from this craft. */
  get providers(): Pick<FlightHost, 'attitude' | 'sensors' | 'gps' | 'netPos' | 'camera' | 'battery' | 'environment' | 'vehicle'> {
    const { attitude, sensors, gps, netPos, camera, battery, environment, vehicle } = this;
    return { attitude, sensors, gps, netPos, camera, battery, environment, vehicle };
  }
}
