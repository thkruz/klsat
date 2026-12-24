#!/usr/bin/env node
import { BadOption, parseOptions } from './options.ts';
import { createSimulator } from './simulator.ts';
import type { Simulator } from './simulator.ts';
import { StateInUse, StateUnreadable } from './state-files.ts';

/** The desktop simulator: one spacecraft that connects to a ground station until it is stopped. */
function open(): Simulator {
  try { return createSimulator(parseOptions(process.argv.slice(2), process.env), (text) => console.log(`[sim] ${text}`)); }
  catch (e) {
    if (!(e instanceof BadOption || e instanceof StateInUse || e instanceof StateUnreadable)) throw e;
    console.error(e.message);
    process.exit(2);
  }
}
const simulator = open();
let stopping = false;
for (const signal of ['SIGINT', 'SIGTERM', 'SIGHUP', 'SIGBREAK'] as const) process.on(signal, () => {
  if (stopping) return;
  stopping = true;
  void simulator.stop().finally(() => process.exit(0));
});
simulator.start();
