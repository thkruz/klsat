import { FlightCore } from '@klsat/core';
import { expect, it } from 'vitest';
import { flightCases, runCase } from '../../core/test/flight-run.ts';
import type { WithCraft } from '../../core/test/flight-run.ts';
import { bundledProfile, Craft } from '../src/index.ts';

/** The camera of a case takes the place of the picture source, as in the Kotlin port. */
const withCraft: WithCraft = (id, host) => {
  const craft = new Craft(bundledProfile(id)!, host.clock, () => core.missionUtcMs(), { pictures: (_, done) => host.camera.capture(done) });
  const core: FlightCore = new FlightCore(craft.config(), { ...host, ...craft.providers, camera: host.camera });
  return core;
};
const cases = ['commands', 'schedule', 'battery'].flatMap(flightCases).filter((c) => c.craft !== undefined);
it('has cases with a craft', () => expect(cases.length).toBe(3));
it.each(cases.map((c) => [`${c.file}: ${c.name}`, c] as const))('%s', (_, c) => runCase(c, withCraft));
