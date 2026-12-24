/** Fake hardware for the desktop simulator, with the same numbers as the Kotlin one. */
import { existsSync, readFileSync } from 'node:fs';
import { GpsState, NetPosState } from '@klsat/core';
import type {
  AttitudeProvider, AttitudeSample, CameraProvider, FlightClock, GpsProvider, GpsSample, NetPosProvider, NetPosSample, SensorsProvider, SensorsSample,
} from '@klsat/core';

const f = Math.fround;
/** Rotation rate in rad/s about the unit axis (0, AY, AZ). */
const RATE = 0.1, AY = 0.6, AZ = 0.8;

/** Slowly rotating attitude about a tilted axis, a pure function of elapsed monotonic time. */
export function attitudeAt(elapsedS: number, now = 0): AttitudeSample {
  const s = Math.sin(elapsedS * RATE / 2);
  return { q: [0, f(AY * s), f(AZ * s), f(Math.cos(elapsedS * RATE / 2))], sampleMonoMs: now };
}

export class SimAttitude implements AttitudeProvider {
  private readonly clock: FlightClock;
  private readonly start: number;
  constructor(clock: FlightClock) { this.clock = clock; this.start = clock.monoMs(); }
  sample(): AttitudeSample {
    const now = this.clock.monoMs();
    return attitudeAt((now - this.start) / 1000, now);
  }
}

/** Repeatable noise in -1..1 for a second and a channel, so that two runs see the same values. */
function noise(sec: number, k: number): number {
  const x = Math.sin(sec * 12.9898 + k * 78.233) * 43758.5453;
  return f((x - Math.floor(x)) * 2 - 1);
}

/** Rotate bench vector v into the body frame (inverse of the unit quaternion q). */
function toBody(q: number[], v: number[]): number[] {
  const x = -q[0], y = -q[1], z = -q[2], w = q[3];
  // v' = v + 2w(u x v) + 2 u x (u x v) with u = conjugate vector part
  const cx = y * v[2] - z * v[1], cy = z * v[0] - x * v[2], cz = x * v[1] - y * v[0];
  const dx = y * cz - z * cy, dy = z * cx - x * cz, dz = x * cy - y * cx;
  return [f(v[0] + 2 * w * cx + 2 * dx), f(v[1] + 2 * w * cy + 2 * dy), f(v[2] + 2 * w * cz + 2 * dz)];
}

const jitter = (v: number[], amount: number, sec: number, k: number): number[] => v.map((a, i) => f(a + f(f(amount) * noise(sec, k + i))));

/**
 * Simulated environment sensors, a pure function of elapsed monotonic time and the sun state of the schedule.
 * Light follows the sun (sunlit high, penumbra low, umbra near zero, unknown no sample); pressure is a steady sea-level
 * bench value; gyro, magnetometer and accelerometer agree with the rotation of [SimAttitude]: the gyro is that rate in the
 * body frame, mag and accel are fixed bench-frame vectors rotated into the body frame.
 */
export class SimSensors implements SensorsProvider {
  private readonly clock: FlightClock;
  private readonly sunState: () => number;
  private readonly start: number;
  constructor(clock: FlightClock, sunState: () => number) { this.clock = clock; this.sunState = sunState; this.start = clock.monoMs(); }
  sample(): SensorsSample {
    const now = this.clock.monoMs();
    const sec = Math.trunc((now - this.start) / 1000);
    const { q } = attitudeAt((now - this.start) / 1000);
    const light = (base: number, amount: number): number => f(f(base) + f(f(amount) * noise(sec, 1)));
    const sun = this.sunState();
    return {
      lightLux: sun === 2 ? light(12000, 400) : sun === 1 ? light(1500, 100) : sun === 0 ? light(0.4, 0.1) : null,
      pressureHpa: f(f(1013.25) + f(f(0.15) * noise(sec, 11))),
      proximityCm: 5,
      accel: jitter(toBody(q, [0, 0, 9.81]), 0.02, sec, 2),
      gyro: jitter([0, f(RATE * AY), f(RATE * AZ)], 0.002, sec, 8),
      mag: jitter(toBody(q, [22, 4, -42]), 0.3, sec, 5),
      oldestMonoMs: now,
    };
  }
}

/**
 * Fake phone receiver: a 3D fix with plausible satellite counts at fixed coordinates (0 N, 0 E, 10 m: the Gulf of Guinea,
 * obviously not a real home). It reports off while the core has it switched off.
 */
export class SimGps implements GpsProvider {
  private readonly clock: FlightClock;
  private readonly noFixFile: string;
  private readonly start: number;
  private active = false;
  constructor(clock: FlightClock, noFixFile = '.klsat-sim/gps-no-fix') { this.clock = clock; this.noFixFile = noFixFile; this.start = clock.monoMs(); }
  setActive(active: boolean): void { this.active = active; }
  sample(): GpsSample {
    const none = { meanCn0DbHz: null, hAccM: null, fixAgeMs: null, latDeg: null, lonDeg: null, altM: null };
    if (!this.active) return { state: GpsState.OFF, satsInView: 0, satsUsed: 0, ...none };
    // Test hook: while the file exists the fake receiver reports NO_FIX (as indoors), so the console's Wi-Fi position
    // fallback can be tested while the fake network position stays available.
    if (existsSync(this.noFixFile)) return { state: GpsState.NO_FIX, satsInView: 5, satsUsed: 0, ...none };
    const sec = Math.trunc((this.clock.monoMs() - this.start) / 1000);
    // Slow, bounded wiggle so the values visibly change on a plot; the coordinates stay fixed.
    return {
      state: GpsState.FIX_3D, satsInView: 14 + Math.trunc(sec / 7) % 3, satsUsed: 9 + Math.trunc(sec / 11) % 2,
      meanCn0DbHz: 36 + (sec % 5) * 0.5, hAccM: 4.5, fixAgeMs: 400, latDeg: 0, lonDeg: 0, altM: 10,
    };
  }
}

/**
 * Fake network (Wi-Fi) position: 0.01 N, 0.01 E, accuracy 25 m. It differs from the fake GPS (0, 0) so that a test can tell
 * which sensor a coordinate came from. Obviously not a real place.
 */
export class SimNetPos implements NetPosProvider {
  private readonly clock: FlightClock;
  private readonly start: number;
  private active = false;
  constructor(clock: FlightClock) { this.clock = clock; this.start = clock.monoMs(); }
  setActive(active: boolean): void { this.active = active; }
  sample(): NetPosSample {
    if (!this.active) return { state: NetPosState.OFF, accM: null, ageMs: null, latDeg: null, lonDeg: null, altM: null };
    return { state: NetPosState.POSITION, accM: 25, ageMs: (this.clock.monoMs() - this.start) % 30_000, latDeg: 0.01, lonDeg: 0.01, altM: 12 };
  }
}

/** Always returns the bundled 1280x720 test pattern, later and after [delayMs], like a slow real camera. */
export function testPattern(delayMs = 0): CameraProvider {
  const jpeg = new Uint8Array(readFileSync(new URL('../../../assets/test-pattern.jpg', import.meta.url)));
  const wait = Math.min(delayMs, 2 ** 31 - 1); // setTimeout fires at once for a longer one
  // Unref'd: a picture still in progress must not keep the program alive.
  return { capture: (done) => { setTimeout(() => done({ jpeg: jpeg.slice() }), wait).unref(); } };
}
