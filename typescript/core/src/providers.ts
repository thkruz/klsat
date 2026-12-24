import { crc32, Pointing } from './codec.ts';
import type { OrbitPosition } from './schedule.ts';

/** Time source. The host owns it, so it may run faster than real time, stop, or go on from a saved value. */
export interface FlightClock {
  /** Monotonic milliseconds (never jumps with wall-clock changes). */
  monoMs(): number;
  /** UTC Unix epoch milliseconds. */
  utcMs(): number;
}

/**
 * One reading of a battery. A field is null when the sensor is missing. [sampleMonoMs] is the monotonic time the values
 * were measured, so that the core can compute their age. The core keeps the last value of each field.
 */
export interface BatterySample { levelPct: number | null; volts: number | null; amps: number | null; tempC: number | null; sampleMonoMs: number }
/** Physical battery. Amps: positive = charging. Read every tick; an old sample may be repeated. */
export interface BatteryProvider { sample(): BatterySample | null }

/** Body-to-bench or body-to-inertial unit quaternion x, y, z, w. */
export interface AttitudeSample { q: number[]; sampleMonoMs: number }
export interface AttitudeProvider { sample(): AttitudeSample | null }

/**
 * One reading of the environment sensors. A field is null when that sensor is absent or has not reported. Vectors are
 * x, y, z: accel m/s^2, gyro rad/s, mag microtesla. [oldestMonoMs] is the time of the oldest field that has a value.
 */
export interface SensorsSample {
  lightLux: number | null; pressureHpa: number | null; proximityCm: number | null;
  accel: number[] | null; gyro: number[] | null; mag: number[] | null; oldestMonoMs: number | null;
}
export interface SensorsProvider { sample(): SensorsSample | null }

/** Receiver state in the GPS packet. */
export const GpsState = { OFF: 0, PERMISSION_DENIED: 1, NO_FIX: 2, FIX_2D: 3, FIX_3D: 4 } as const;
/**
 * One reading of a GNSS receiver. Fields are null when the receiver has nothing to report. The coordinates are those of
 * the last fix and are kept after the fix is lost; [state] says whether it is current.
 */
export interface GpsSample {
  state: number; satsInView: number; satsUsed: number; meanCn0DbHz: number | null; hAccM: number | null; fixAgeMs: number | null;
  latDeg: number | null; lonDeg: number | null; altM: number | null;
}
export interface GpsProvider {
  sample(): GpsSample | null;
  /** Switch the receiver on or off. May be called often with the same value. */
  setActive(active: boolean): void;
}

/** Network (Wi-Fi) position state in the GPS packet. */
export const NetPosState = { OFF: 0, NO_POSITION: 1, POSITION: 2, PERMISSION_DENIED: 3, UNAVAILABLE: 4 } as const;
export interface NetPosSample { state: number; accM: number | null; ageMs: number | null; latDeg: number | null; lonDeg: number | null; altM: number | null }
export interface NetPosProvider { sample(): NetPosSample | null; setActive(active: boolean): void }

/**
 * The craft's own surroundings, for a simulated spacecraft that owns its orbit. With one, the core takes position and
 * sunlight from here; the ground track and the eclipse events of the schedule, which are the ground's prediction, are
 * ignored. Times are mission time, UTC milliseconds.
 */
export interface EnvironmentProvider {
  position(utcMs: number): OrbitPosition;
  /** 0 umbra, 1 penumbra, 2 sunlit. */
  sun(utcMs: number): number;
  /** True state for the ground's radio model (`sim_state`), or null when there is none. */
  simState?(utcMs: number): SimState | null;
}
/** Inertial position (km), velocity (km/s) and the body-to-inertial quaternion x, y, z, w. */
export interface SimState { rKm: number[]; vKmS: number[]; q: number[] }

/** One antenna of the simulated radio: [boresight] in body axes, peak gain, full half-power beamwidth, and the gain far off the beam. */
export interface AntennaSpec { boresight: number[]; peakGainDbi: number; beamwidthDeg: number; floorGainDbi: number }
/**
 * The radio of a simulated spacecraft as the ground's link model needs it. Power is at the transmitter output, noise
 * temperature at the receiver input; [lineLossDb] lies between either one and the antennas. Eb/N0 values are what the
 * decoder needs, losses of the real receiver included.
 */
export interface RadioSpec {
  downlinkHz: number; transmitW: number; downlinkBps: number; downlinkRequiredEbN0Db: number;
  uplinkHz: number; receiveNoiseK: number; uplinkBps: number; uplinkRequiredEbN0Db: number;
  lineLossDb: number; antennas: AntennaSpec[];
  /** The slower downlink rate that Equipment.DOWNLINK_RATE can choose; left out for a radio with one rate. */
  downlinkLowBps?: number;
  /** A still slower rate for the way over a relay satellite, for a radio that also has [downlinkLowBps]. */
  downlinkRelayBps?: number;
}
/** The `radio` object of the hello. */
export const radioJson = (r: RadioSpec): object => ({
  downlink: { frequencyHz: r.downlinkHz, powerW: r.transmitW, bitRateBps: r.downlinkBps, requiredEbN0Db: r.downlinkRequiredEbN0Db, lowBitRateBps: r.downlinkLowBps, relayBitRateBps: r.downlinkRelayBps },
  uplink: { frequencyHz: r.uplinkHz, systemTemperatureK: r.receiveNoiseK, bitRateBps: r.uplinkBps, requiredEbN0Db: r.uplinkRequiredEbN0Db },
  lineLossDb: r.lineLossDb,
  antennas: r.antennas.map(({ boresight, peakGainDbi, beamwidthDeg, floorGainDbi }) => ({ boresight, peakGainDbi, beamwidthDeg, floorGainDbi })),
});

export type CaptureResult = { jpeg: Uint8Array } | { failure: string };
/** Starts one picture and returns at once. [done] is called once, now or later; if it never comes the core times out. */
export interface CameraProvider { capture(done: (result: CaptureResult) => void): void }

export interface ImageInfo { id: number; length: number; crc32: number; capturedUtcMs: number }
export interface ImageStore {
  /** Stores a picture and returns its new image ID (1 to 65535, never used again). */
  save(jpeg: Uint8Array, capturedUtcMs: number): number;
  /** All stored images, ascending ID. */
  list(): ImageInfo[];
  load(id: number): Uint8Array | null;
}
export class MemoryImageStore implements ImageStore {
  readonly images = new Map<number, { jpeg: Uint8Array; info: ImageInfo }>();
  private nextId = 1;
  save(jpeg: Uint8Array, capturedUtcMs: number): number {
    const id = this.nextId++;
    this.images.set(id, { jpeg, info: { id, length: jpeg.length, crc32: crc32(jpeg), capturedUtcMs } });
    return id;
  }
  list(): ImageInfo[] { return [...this.images.values()].map((i) => i.info); }
  load(id: number): Uint8Array | null { return this.images.get(id)?.jpeg ?? null; }
}

/** Where the core sends output. Implementations drop silently when the link is down. */
export interface FlightSink {
  /** Bytes queued for the ground and not yet written out. */
  backlog?(): number;
  sendText(json: string): void;
  sendBinary(packet: Uint8Array): void;
}

/** Readings of the simulated actuators and panels for APID 11. Vectors are body x, y, z; panels are +X, -X, +Y, -Y, +Z, -Z. */
export interface VehicleStatus {
  wheelRpm: number[]; dipoleAm2: number[]; panelW: number[];
  /** Onboard attitude control, as in APID 11. */
  controlMode: number;
  /** Angle between the pointing axis and the Sun as the craft knows it; NaN when it does not. */
  sunAngleDeg: number;
  /** Faces +X, -X, +Y, -Y, +Z, -Z and the inside, degC; null for a craft without a thermal model. */
  tempC: number[] | null; heaterOn: boolean;
  /** What the craft was told to point at, one of [Pointing]. */
  pointing: number;
  /** Angle between the Earth-facing side and the center of the Earth as the craft knows it; NaN when it does not. */
  nadirAngleDeg: number;
}
export const vehicleStatus = (s: Pick<VehicleStatus, 'wheelRpm' | 'dipoleAm2' | 'panelW'> & Partial<VehicleStatus>): VehicleStatus =>
  ({ controlMode: 0, sunAngleDeg: NaN, tempC: null, heaterOn: false, pointing: Pointing.OFF, nadirAngleDeg: NaN, ...s });

/** Attitude dynamics and power of a simulated spacecraft. It replaces the core's simple power model and needs an [EnvironmentProvider]. */
export interface VehicleModel {
  /** Start again from the initial state at this mission time. */
  reset(utcMs: number): void;
  /** Go on at another time with the state the craft has now. */
  moveTo(utcMs: number): void;
  /** Move on to this mission time in the given operating mode. */
  advanceTo(utcMs: number, mode: number): void;
  readonly socPct: number;
  readonly volts: number;
  /** Positive while charging. */
  readonly amps: number;
  readonly generationW: number;
  readonly loadW: number;
  readonly sunSensorLux: number;
  readonly batteryC: number;
  /** Whether this craft can turn itself. */
  readonly canPoint: boolean;
  /** Setting per item of Equipment, NOT_FITTED for what is missing; null for a craft without commanded equipment. */
  readonly equipment: number[] | null;
  /** Switch a simulated failure on or off; false for an ID this craft does not know. */
  setFault(id: number, active: boolean): boolean;
  /** Choose what to point at, one of [Pointing]; false for a target this craft cannot hold. */
  setPointing(target: number): boolean;
  /** Set one item of Equipment; false for an item this craft does not have or a setting it does not know. */
  setEquipment(item: number, setting: number): boolean;
  status(): VehicleStatus;
}
