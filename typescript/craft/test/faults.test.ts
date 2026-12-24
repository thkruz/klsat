import { describe, expect, it } from 'vitest';
import { Fault } from '../src/index.ts';
import { fly, near, profile, released, T0 } from './rig.ts';

describe('failures', () => {
  const healthy = fly();

  it('leave a healthy craft inside its limits', () => {
    expect(healthy.minC).toBeGreaterThan(5); expect(healthy.maxC).toBeLessThan(40); expect(healthy.worstSun).toBeLessThan(1);
    expect(healthy.heater).toBeGreaterThan(0.05); expect(healthy.heater).toBeLessThan(0.6);
  });
  it('fill the wheels without torquers', () => { const s = fly([Fault.TORQUERS]); expect(s.rpm).toBeGreaterThan(5 * healthy.rpm); expect(s.v.status().dipoleAm2).toEqual([0, 0, 0]); });
  it('take the power of a dead panel but not its view of the Sun', () => {
    const s = fly([Fault.PANEL_PX]); near(s.energy, healthy.energy / 2, 0.1 * healthy.energy); expect(s.worstSun).toBeLessThan(1); expect(s.v.status().panelW[0]).toBe(0);
  });
  it('hold the heater off or on, whatever is commanded', () => {
    const off = fly([Fault.HEATER_STUCK_OFF], (v) => v.setEquipment(1, 1)), on = fly([Fault.HEATER_STUCK_ON], (v) => v.setEquipment(1, 2));
    expect(off.heater).toBe(0); expect(off.minC).toBeLessThan(0); near(on.heater, 1, 1e-9); expect(on.maxC).toBeGreaterThan(healthy.maxC + 10);
  });
  it('drain the battery with a power leak', () => expect(fly([Fault.POWER_LEAK]).soc).toBeLessThan(healthy.soc - 5));
  it('leave the heater to its command when nothing is broken', () => {
    const on = fly([], (v) => v.setEquipment(1, 1), 2), off = fly([], (v) => v.setEquipment(1, 2), 2);
    near(on.heater, 1, 1e-9); expect(off.heater).toBe(0); near(on.load - off.load, profile.vehicle.thermal.heaterW, 0.01);
  });
  it('stay through a reset and can be repaired', () => {
    const v = released().vehicle; v.setFault(Fault.PANEL_PX, true); v.reset(T0); expect(v.has(Fault.PANEL_PX)).toBe(true);
    v.setFault(Fault.PANEL_PX, false); expect(v.has(Fault.PANEL_PX)).toBe(false); expect([99, 0].map((f) => v.setFault(f, true))).toEqual([false, false]);
  });
});
