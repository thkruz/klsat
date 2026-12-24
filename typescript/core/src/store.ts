/** Small persistent values. Both calls may throw when the store does not work. Writes must be on disk when they return. */
export interface KeyValueStore {
  getString(key: string): string | null;
  putString(key: string, value: string): void;
}

/** Holds values in memory. The host may save [values] with its own state. */
export class MemoryStore implements KeyValueStore {
  readonly values: Map<string, string>;
  constructor(values: Iterable<readonly [string, string]> = []) { this.values = new Map(values); }
  getString(key: string): string | null { return this.values.get(key) ?? null; }
  putString(key: string, value: string): void { this.values.set(key, value); }
}
