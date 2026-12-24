import { Pointing } from '@klsat/core';
import { expect, it } from 'vitest';
import { ControlMode } from '../src/index.ts';
import { lit, nadirAngle, near, released, run, sunAngle } from './rig.ts';

it('holds the Sun for a day', () => {
  const v = released().vehicle; let t = 0;
  while (v.control!.mode !== ControlMode.SUN_POINTING && t < 10_800) { run(v, 10); t += 10; }
  expect(t).toBeLessThan(10_800); run(v, 1800);
  let worst = 0, wheel = 0, lowest = 100;
  for (let i = 0; i < 1440; i++) {
    run(v, 60); if (lit(v)) worst = Math.max(worst, sunAngle(v));
    wheel = Math.max(wheel, ...v.status().wheelRpm.map(Math.abs)); lowest = Math.min(lowest, v.socPct);
  }
  expect(worst).toBeLessThan(5); expect(wheel).toBeLessThan(4000); expect(lowest).toBeGreaterThan(60); near(v.control!.sunAngleDeg!, sunAngle(v), 3);
});
it('holds the camera on the Earth through sunlight and shadow', () => {
  const v = released().vehicle; run(v, 9000); expect(v.setPointing(Pointing.NADIR)).toBe(true); run(v, 1800);
  let worst = 0, shadow = 0;
  for (let i = 0; i < 1440; i++) { run(v, 60); worst = Math.max(worst, nadirAngle(v)); if (!lit(v)) shadow++; }
  expect(shadow).toBeGreaterThan(100); expect(worst).toBeLessThan(2);
  expect(v.status()).toMatchObject({ controlMode: ControlMode.NADIR_POINTING, pointing: Pointing.NADIR }); near(v.status().nadirAngleDeg, nadirAngle(v), 1);
});
