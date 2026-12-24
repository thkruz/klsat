import { expect, test } from 'vitest';
import { uint } from '../../src/bytes.ts';
import { LINK_STATE, LinkSecurity } from '../../src/link/security/link-security.ts';
import { MemoryStore } from '../../src/store.ts';
import { random, SCID, testKeys } from '../ground.ts';

class Flaky extends MemoryStore {
  fails = false;
  /** The IV bound on disk. */
  bound = 0;
  override putString(key: string, value: string): void {
    if (this.fails) throw new Error('disk');
    super.putString(key, value);
    if (key === LINK_STATE) this.bound = Number(Object.values(JSON.parse(value).iv)[0] ?? 0);
  }
}
const HEADER = Uint8Array.of(0x0a, 0x11, 7, 7, 0x18, 0), DATA = new Uint8Array(1);

/** No IV repeats, however saves fail and the craft restarts. The seeds are split over files, which run at the same time. */
export function checkSeeds(from: number, to: number): void {
  test.each(Array.from({ length: to - from + 1 }, (_, i) => from + i))('no IV repeats, seed %i', (seed) => {
    const r = random(seed), int = (a: number, b: number) => a + Math.floor(r() * (b - a)), store = new Flaky();
    const start = () => new LinkSecurity(SCID, store, testKeys());
    let link = start(), highest = 0;
    const seen = new Set<number>();
    for (let i = 0; i < 300; i++) {
      switch (int(0, 8)) {
        case 0: link = start(); break;
        case 1: store.fails = !store.fails; break;
        case 2: link.save(); break;
        case 3: link.canSend(0, int(1, 200)); break;
        default: for (let n = int(1, 900); n > 0; n--) {
          const f = link.applyTm(HEADER, DATA);
          if (!f) continue;
          const iv = uint(f.header, 6, 8);
          if (seen.has(iv)) throw new Error(`${iv} twice`);
          if (iv > store.bound) throw new Error(`${iv} is past the bound on disk`);
          seen.add(iv);
        }
      }
      if (store.bound < highest) throw new Error('the bound went back');
      highest = store.bound;
    }
    expect(seen.size).toBeGreaterThan(4096);
  });
}
