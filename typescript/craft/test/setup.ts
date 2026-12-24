import { shared } from '../../core/test/ground.ts';
import { parseProfile } from '../src/index.ts';
import type { CraftProfile } from '../src/index.ts';

export const json = shared;
const isObject = (v: unknown): v is Record<string, unknown> => typeof v === 'object' && v !== null && !Array.isArray(v);
function merge(a: unknown, b: unknown): unknown {
  if (!isObject(a) || !isObject(b)) return b;
  return { ...a, ...Object.fromEntries(Object.entries(b).map(([k, v]) => [k, merge(a[k], v)])) };
}
/** The profile of KLSAT-2 with [change] merged into its JSON. */
export const merged = (change: unknown): CraftProfile => parseProfile(merge(json('profiles/klsat-2.json'), change ?? {}));
