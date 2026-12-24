import { Pointing } from '@klsat/core';
import { describe, expect, it } from 'vitest';
import { AttitudeControl, ControlMode, Orbit } from '../src/index.ts';
import type { Vec3 } from '../src/index.ts';
import { about, angleBetween, conjugate, fromPairs, norm, qMul, rotate, unit, ZERO } from '../src/vectors.ts';
import { degS, lit, nadirAngle, near, nearVec, profile, released, run, sunAngle, T0 } from './rig.ts';

const HOUR = 3_600_000;
const orbit = (): Orbit => new Orbit(T0, profile.initial);

describe('attitude control', () => {
  it.each([[[1, 0, 0]], [[0, 1, 0]], [[0, 0, 1]], [[-0.1, 0.5, -0.86]]] as [Vec3][])('aims the camera soon after a tumble about %j', (axis) => {
    const v = released({ ...profile, tumbleAxis: unit(axis), tumbleDegS: 0.8 }).vehicle; v.setPointing(Pointing.NADIR);
    let t = 0; while (nadirAngle(v) > 3 && t < 7200) { run(v, 10); t += 10; }
    expect(t).toBeLessThan(1200);
  });
  it('keeps the pointing and the charge through a move in time', () => {
    for (const target of [Pointing.NADIR, Pointing.SUN]) for (const hours of [-30, 0.8, 24]) {
      const v = released().vehicle, off = (): number => (target === Pointing.NADIR ? nadirAngle(v) : sunAngle(v));
      run(v, 9000); v.setPointing(target); run(v, 3000);
      const before = off(), soc = v.socPct, to = v.utcMs + Math.trunc(hours * HOUR);
      v.moveTo(to); expect([v.utcMs, v.socPct]).toEqual([to, soc]); near(off(), before, 0.1, `target ${target}, ${hours} h`);
      for (let i = 0; i < 20; i++) { run(v, 30); if (target === Pointing.NADIR || lit(v)) expect(off()).toBeLessThan(5); }
      expect(v.control!.mode).not.toBe(ControlMode.DETUMBLE);
    }
  });
  it('starts over when something spins it up', () => {
    const v = released().vehicle; run(v, 9000); const control = v.control!; expect(control.mode).not.toBe(ControlMode.DETUMBLE);
    v.control = null; v.wheelTorqueNm = [0.0002, 0, 0]; run(v, 3); v.control = control;
    expect(degS(v)).toBeGreaterThan(1.5); run(v, 2); expect(control.mode).toBe(ControlMode.DETUMBLE);
    run(v, 10_000); expect(control.mode).toBeGreaterThanOrEqual(ControlMode.SUN_POINTING); expect(degS(v)).toBeLessThan(0.5);
  });
  it('drifts with idle actuators when aiming is off', () => {
    const v = released().vehicle; run(v, 9000); const h = v.wheelMomentum; v.setPointing(Pointing.OFF); run(v, 60);
    expect(v.status()).toMatchObject({ controlMode: ControlMode.DRIFT, dipoleAm2: [0, 0, 0] }); nearVec(v.wheelMomentum, h, 1e-6);
    let away = 0; for (let i = 0; i < 1440; i++) { run(v, 60); away = Math.max(away, sunAngle(v)); } expect(away).toBeGreaterThan(30);
  });
  it('waits for the first sunlight before it points at the Earth', () => {
    const c = new AttitudeControl(profile.control!, profile.vehicle.inertiaKgM2, () => ({ rate: ZERO, fieldT: [2e-5, 0, 0], sunFaces: [0, 0, 0, 0, 0, 0] }),
      { face: profile.camera!.boresight, along: profile.camera!.up }, () => ({ toSun: [1, 0, 0], field: [0, 1, 0], orbit: orbit().at(T0) }));
    const v = released().vehicle; expect(c.aim(Pointing.NADIR)).toBe(true); c.step(v, 1);
    expect([c.mode, c.nadirAngleDeg, norm(v.wheelTorqueNm)]).toEqual([ControlMode.NO_SUN, null, 0]);
  });
  it('takes only targets it can hold, and stops with a real or missing sensor in the loop', () => {
    const v = released().vehicle; expect([3, -1].map((t) => v.setPointing(t))).toEqual([false, false]); expect(v.control!.target).toBe(Pointing.SUN);
    const blind = released({ ...profile, camera: undefined }).vehicle; expect([blind.setPointing(Pointing.NADIR), blind.setPointing(Pointing.OFF)]).toEqual([false, true]);
    for (const c of ['attitude', 'gyro', 'magnetometer', 'sunSensor']) {
      const s = released({ ...profile, sources: { ...profile.sources, [c]: 'none' } }).vehicle;
      expect([s.canPoint, s.setPointing(Pointing.SUN), s.status().controlMode], c).toEqual([false, false, 0]);
    }
  });
  it('finds a rotation from two directions', () => {
    const a = unit([0.3, -0.5, 0.8]), b: Vec3 = [1, 0.2, -0.1];
    for (let k = 0; k <= 40; k++) {
      const q = about([Math.sin(k * 1.3), Math.cos(k * 0.7), Math.sin(k * 2.1 + 1)], k * 0.16);
      near(Math.abs(qMul(conjugate(q), fromPairs(a, b, rotate(q, a), rotate(q, b)))[3]), 1, 1e-9, `turn ${k}`);
    }
    near(angleBetween([1, 0, 0], [0, 2, 0]), Math.PI / 2, 1e-12);
  });
});
