import { it } from 'vitest';
import { flightCases, runCase } from './flight-run.ts';

// The cases with a craft model are run by the tests of the craft package.
for (const c of ['commands', 'schedule', 'battery'].flatMap(flightCases)) if (c.craft === undefined) it(`${c.file}: ${c.name}`, () => runCase(c));
