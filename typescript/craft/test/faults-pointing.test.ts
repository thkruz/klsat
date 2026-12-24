import { describe, expect, it } from 'vitest';
import { Fault } from '../src/index.ts';
import { fly } from './rig.ts';

describe('failures', () => {
  it.each([['x', Fault.WHEEL_X], ['y', Fault.WHEEL_Y], ['z', Fault.WHEEL_Z]] as const)('lose the Sun with a dead wheel %s', (_, f) => expect(fly([f]).worstSun).toBeGreaterThan(10));
  it('spoil the pointing with a drifting gyro, until the spare one takes over', () => {
    expect(fly([Fault.GYRO_DRIFT]).worstSun).toBeGreaterThan(5); expect(fly([Fault.GYRO_DRIFT], (v) => v.setEquipment(2, 1), 2).worstSun).toBeLessThan(1);
  });
});
