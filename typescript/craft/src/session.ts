import type { FlightCore, FlightState } from '@klsat/core';
import type { Craft, CraftState } from './craft.ts';

/** A running spacecraft: its flight software and its hardware. Safe to write as JSON. */
export interface Session { flight: FlightState; craft: CraftState }

export const saveSession = (core: FlightCore, craft: Craft): Session => ({ flight: core.save(), craft: craft.save() });

/** Go on from [session] in a new [core] and [craft] with the same profile and settings. See FlightCore.save for what it leaves out. */
export function restoreSession(core: FlightCore, craft: Craft, session: Session): void {
  craft.restore(session.craft); // first: the core may move the craft in time
  core.restore(session.flight);
}
