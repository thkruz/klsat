import { mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { afterAll, describe, expect, it } from 'vitest';
import { GpsState, NetPosState } from '@klsat/core';
import type { CaptureResult, FlightClock } from '@klsat/core';
import { attitudeAt, SimAttitude, SimGps, SimNetPos, SimSensors, testPattern } from '../src/bench.ts';

function clock(): FlightClock & { now: number } {
  const c = { now: 5000, monoMs: () => c.now, utcMs: () => 1_797_638_400_000 + c.now };
  return c;
}

/** v turned from body into bench axes by q (x, y, z, w). */
function toBench(q: number[], v: number[]): number[] {
  const [x, y, z, w] = q;
  const cross = (a: number[], b: number[]): number[] => [a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0]];
  const c = cross([x, y, z], v), d = cross([x, y, z], c);
  return v.map((a, i) => a + 2 * w * c[i] + 2 * d[i]);
}

const near = (actual: number[], expected: number[], tolerance: number): void =>
  actual.forEach((a, i) => expect(Math.abs(a - expected[i]), `axis ${i}: ${a} vs ${expected[i]}`).toBeLessThanOrEqual(tolerance));

const dir = mkdtempSync(join(tmpdir(), 'klsat-bench-'));
afterAll(() => rmSync(dir, { recursive: true, force: true }));

describe('bench simulators', () => {
  it('attitude starts at identity, advances with monotonic time and stays a unit quaternion', () => {
    const c = clock(), attitude = new SimAttitude(c);
    expect(attitude.sample().q).toEqual([0, 0, 0, 1]);
    c.now += 10_000;
    const s = attitude.sample();
    expect(s).toEqual(attitudeAt(10, 15_000));
    expect(Math.hypot(...s.q)).toBeCloseTo(1, 6);
    expect(s.q.every((v) => v === Math.fround(v))).toBe(true);
  });

  it('gyro is the body rate of the attitude', () => {
    const c = clock(), sensors = new SimSensors(c, () => 2);
    c.now += 20_000;
    const h = 0.5, a = attitudeAt(20 - h).q, b = attitudeAt(20 + h).q, [x, y, z, w] = attitudeAt(20).q;
    const [dx, dy, dz, dw] = b.map((v, i) => (v - a[i]) / (2 * h));
    // omega = 2 * conj(q) * dq/dt, vector part
    const rate = [w * dx - x * dw - y * dz + z * dy, w * dy - y * dw - z * dx + x * dz, w * dz - z * dw - x * dy + y * dx].map((v) => 2 * v);
    near(sensors.sample().gyro!, rate, 0.0022);
  });

  it('accel and mag are fixed bench vectors seen from the rotating body', () => {
    const c = clock(), sensors = new SimSensors(c, () => 2);
    for (const t of [0, 7, 31, 100]) {
      c.now = 5000 + t * 1000;
      const s = sensors.sample();
      near(toBench(attitudeAt(t).q, s.accel!), [0, 0, 9.81], 0.04);
      near(toBench(attitudeAt(t).q, s.mag!), [22, 4, -42], 0.6);
      expect(s.oldestMonoMs).toBe(c.now);
      expect(s.proximityCm).toBe(5);
      expect(Math.abs(s.pressureHpa! - 1013.25)).toBeLessThanOrEqual(0.151);
    }
  });

  it('light follows the sun state', () => {
    let sun = 2;
    const sensors = new SimSensors(clock(), () => sun);
    const lux = (): number | null => sensors.sample().lightLux;
    expect(Math.abs(lux()! - 12000)).toBeLessThanOrEqual(400);
    sun = 1;
    expect(Math.abs(lux()! - 1500)).toBeLessThanOrEqual(100);
    sun = 0;
    expect(Math.abs(lux()! - 0.4)).toBeLessThanOrEqual(0.101);
    sun = -1;
    expect(lux()).toBeNull();
  });

  it('GPS is off until switched on, and has no fix while the file exists', () => {
    const c = clock(), file = join(dir, 'gps-no-fix'), gps = new SimGps(c, file);
    expect(gps.sample()).toMatchObject({ state: GpsState.OFF, satsInView: 0, latDeg: null });
    gps.setActive(true);
    c.now += 14_000;
    expect(gps.sample()).toEqual({
      state: GpsState.FIX_3D, satsInView: 16, satsUsed: 10, meanCn0DbHz: 38, hAccM: 4.5, fixAgeMs: 400, latDeg: 0, lonDeg: 0, altM: 10,
    });
    writeFileSync(file, '');
    expect(gps.sample()).toMatchObject({ state: GpsState.NO_FIX, satsInView: 5, satsUsed: 0, latDeg: null });
    gps.setActive(false);
    expect(gps.sample().state).toBe(GpsState.OFF);
  });

  it('network position is its own made-up place', () => {
    const c = clock(), net = new SimNetPos(c);
    expect(net.sample()).toMatchObject({ state: NetPosState.OFF, ageMs: null, latDeg: null });
    net.setActive(true);
    c.now += 31_000;
    expect(net.sample()).toEqual({ state: NetPosState.POSITION, accM: 25, ageMs: 1000, latDeg: 0.01, lonDeg: 0.01, altM: 12 });
  });

  it('the camera answers later with its own copy of the test pattern', async () => {
    const camera = testPattern(1);
    const take = (): Promise<CaptureResult> => {
      let early = true;
      return new Promise((resolve) => { camera.capture((r) => { expect(early).toBe(false); resolve(r); }); early = false; });
    };
    // The camera's own timer does not keep a program alive, so hold the test open.
    const hold = setInterval(() => {}, 100);
    const first = await take(), second = await take();
    clearInterval(hold);
    if (!('jpeg' in first) || !('jpeg' in second)) throw new Error('no picture');
    expect([...first.jpeg.subarray(0, 2)]).toEqual([0xff, 0xd8]);
    expect(second.jpeg).toEqual(first.jpeg);
    expect(second.jpeg).not.toBe(first.jpeg);
  });
});
