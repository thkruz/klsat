import { bytesOf, concat, equalSecret, hexOrNull, textBytes, toHex } from '../../bytes.ts';
import { KEY_BYTES, sha256 } from './crypto.ts';

/** Key lifecycle of 355.1 section 5.4.1.2 (no suspended or compromised state). */
export type KeyState = 'pre-active' | 'active' | 'deactivated' | 'destroyed';
const STATES: readonly unknown[] = ['pre-active', 'active', 'deactivated', 'destroyed'] satisfies KeyState[];
export const isKeyState = (v: unknown): v is KeyState => STATES.includes(v);

/** Design: IDs 0 to 127 are master keys, from 128 session keys. */
export const FIRST_SESSION_KEY = 128;

export class Key {
  readonly id: number;
  state: KeyState;
  /** Private, so that printing a key shows no key bytes. */
  #bytes: Uint8Array;
  /** One way, and never in telemetry or a log. Identifies the key material, so IV use follows the bytes and not the ID. */
  readonly fingerprint: string;

  constructor(id: number, state: KeyState, bytes: Uint8Array) {
    this.id = id;
    this.state = state;
    this.#bytes = bytes.slice();
    this.fingerprint = bytes.length ? toHex(sha256(bytes)) : '';
  }

  get bytes(): Uint8Array { return this.#bytes; }
  get master(): boolean { return this.id < FIRST_SESSION_KEY; }
  sameBytes(other: Key): boolean { return equalSecret(this.#bytes, other.#bytes); }
  destroy(): void {
    this.#bytes.fill(0);
    this.#bytes = new Uint8Array(0);
    this.state = 'destroyed';
  }
}

export class KeyStore {
  private readonly keys = new Map<number, Key>();

  get(id: number | null): Key | undefined { return id === null ? undefined : this.keys.get(id); }
  all(): Key[] { return [...this.keys.values()].sort((a, b) => a.id - b.id); }
  put(key: Key): void { this.keys.set(key.id, key); }
  clear(): void { this.keys.clear(); }
  isActive(id: number | null): boolean { return this.get(id)?.state === 'active'; }
  activate(id: number): boolean { return this.move(id, 'pre-active', 'active'); }
  deactivate(id: number): boolean { return this.move(id, 'active', 'deactivated'); }

  /** Not reachable by PDU: the baseline mode has no Key Destruction (355.1 D4.1). */
  destroy(id: number): boolean {
    const k = this.keys.get(id);
    if (k?.state !== 'deactivated') return false;
    k.destroy();
    return true;
  }

  private move(id: number, from: KeyState, to: KeyState): boolean {
    const k = this.keys.get(id);
    if (k?.state !== from) return false;
    k.state = to;
    return true;
  }
}

const REQUIRED = [1, 128, 129, 130, 131, 132, 133];

/** The first keys, from the training key file. */
export class KeyFile {
  readonly keys: readonly Key[];
  readonly publicTraining: boolean;
  constructor(keys: readonly Key[], publicTraining: boolean) { this.keys = keys; this.publicTraining = publicTraining; }

  /** The public training keys of one craft, so that no two craft start with the same key and IV. */
  forCraft(scid: number): KeyFile {
    const label = textBytes('KLGS-PUBLIC-TRAINING-KEY');
    return new KeyFile(
      this.keys.map((k) => new Key(k.id, k.state, sha256(concat(label, bytesOf(scid, 2), bytesOf(k.id, 2), k.bytes)))),
      this.publicTraining,
    );
  }

  static parse(text: string): KeyFile {
    let root: unknown = null;
    try { root = JSON.parse(text); } catch { /* the message would quote the text, which holds key bytes */ }
    return KeyFile.from(root);
  }

  /** Error messages never quote a key. */
  static from(value: unknown): KeyFile {
    const bad = (what: string): never => { throw new Error(`key file: ${what}`); };
    const object = (v: unknown, what: string): Record<string, unknown> =>
      (typeof v === 'object' && v !== null && !Array.isArray(v) ? v as Record<string, unknown> : bad(what));
    const root = object(value, 'not a JSON object');
    if (root.format !== 'klgs-link-keys') bad('unknown format');
    if (root.version !== 1) bad('unknown version');
    if (!Array.isArray(root.keys)) bad('no key list');
    const keys = (root.keys as unknown[]).map((entry) => {
      const { id, state, kind, hex } = object(entry, 'key entry');
      if (typeof id !== 'number' || !Number.isInteger(id) || id < 0 || id > 0xffff) return bad('key id');
      if (!isKeyState(state) || state === 'destroyed') return bad(`state of key ${id}`);
      if (kind !== (id < FIRST_SESSION_KEY ? 'master' : 'session')) bad(`kind of key ${id}`);
      if (REQUIRED.includes(id) && id >= FIRST_SESSION_KEY && state !== 'active') bad(`key ${id} is not active`);
      const bytes = typeof hex === 'string' ? hexOrNull(hex) : null;
      if (bytes?.length !== KEY_BYTES) return bad(`value of key ${id}`);
      return new Key(id, state, bytes);
    });
    if (new Set(keys.map((k) => k.id)).size !== keys.length) bad('repeated key id');
    if (new Set(keys.map((k) => k.fingerprint)).size !== keys.length) bad('repeated key');
    const missing = REQUIRED.filter((id) => !keys.some((k) => k.id === id));
    if (missing.length) bad(`missing keys ${missing.join(', ')}`);
    return new KeyFile(keys, root.publicTraining === true);
  }
}
