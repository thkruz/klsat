import { bytesToUtf8, utf8ToBytes } from '@noble/ciphers/utils.js';

/** Octet helpers. All fields are big endian. */

export function concat(...parts: ArrayLike<number>[]): Uint8Array {
  const out = new Uint8Array(parts.reduce((n, p) => n + p.length, 0));
  let at = 0;
  for (const p of parts) { out.set(p, at); at += p.length; }
  return out;
}

export function toHex(b: Uint8Array): string {
  let s = '';
  for (const v of b) s += v.toString(16).padStart(2, '0');
  return s;
}

/** Null when [s] is not hex with a whole number of octets. */
export function hexOrNull(s: string): Uint8Array | null {
  if (s.length % 2 !== 0 || !/^[0-9a-fA-F]*$/.test(s)) return null;
  return Uint8Array.from({ length: s.length / 2 }, (_, i) => parseInt(s.slice(i * 2, i * 2 + 2), 16));
}

export function hex(s: string): Uint8Array {
  const b = hexOrNull(s);
  if (!b) throw new Error('not hex');
  return b;
}

export const equalBytes = (a: Uint8Array, b: Uint8Array): boolean => a.length === b.length && a.every((v, i) => v === b[i]);

/** Takes the same time wherever the first difference is. */
export function equalSecret(a: Uint8Array, b: Uint8Array): boolean {
  if (a.length !== b.length) return false;
  let d = 0;
  for (let i = 0; i < a.length; i++) d |= a[i] ^ b[i];
  return d === 0;
}

/** Unsigned field of up to 6 octets. */
export function uint(b: Uint8Array, at: number, octets: number): number {
  let v = 0;
  for (let i = at; i < at + octets; i++) v = v * 256 + b[i];
  return v;
}

/** Unsigned field of any length. */
export function uintBig(b: Uint8Array, at: number, octets: number): bigint {
  let v = 0n;
  for (let i = at; i < at + octets; i++) v = (v << 8n) | BigInt(b[i]);
  return v;
}

export function bytesOf(v: number | bigint, octets: number): Uint8Array {
  const out = new Uint8Array(octets);
  let rest = BigInt(v);
  for (let i = octets - 1; i >= 0; i--) { out[i] = Number(rest & 0xffn); rest >>= 8n; }
  return out;
}

export const textBytes = (s: string): Uint8Array => utf8ToBytes(s);
export const bytesText = (b: Uint8Array): string => bytesToUtf8(b);

/** Writes the fields of a packet one after the other. */
export class Writer {
  private buf = new Uint8Array(256);
  private view = new DataView(this.buf.buffer);
  private at = 0;

  /** Makes room and says where. Call it before taking [buf] or [view], which it may replace. */
  private room(n: number): number {
    if (this.at + n > this.buf.length) {
      const next = new Uint8Array(Math.max(this.buf.length * 2, this.at + n));
      next.set(this.buf);
      this.buf = next;
      this.view = new DataView(next.buffer);
    }
    const at = this.at;
    this.at += n;
    return at;
  }
  u8(v: number): this { const at = this.room(1); this.view.setUint8(at, v); return this; }
  u16(v: number): this { const at = this.room(2); this.view.setUint16(at, v); return this; }
  u32(v: number): this { const at = this.room(4); this.view.setUint32(at, v); return this; }
  u64(v: number): this { const at = this.room(8); this.view.setBigInt64(at, BigInt(v)); return this; }
  f32(...v: number[]): this { for (const x of v) { const at = this.room(4); this.view.setFloat32(at, x); } return this; }
  bytes(b: Uint8Array): this { const at = this.room(b.length); this.buf.set(b, at); return this; }
  done(): Uint8Array { return this.buf.slice(0, this.at); }
}

/** Reads fields one after the other. The caller checks [left] first. */
export class Reader {
  private readonly view: DataView;
  private at = 0;
  private readonly b: Uint8Array;
  constructor(b: Uint8Array) { this.b = b; this.view = new DataView(b.buffer, b.byteOffset, b.length); }

  get left(): number { return this.b.length - this.at; }
  private step(n: number): number { const at = this.at; this.at += n; return at; }
  u8(): number { return this.view.getUint8(this.step(1)); }
  u16(): number { return this.view.getUint16(this.step(2)); }
  u32(): number { return this.view.getUint32(this.step(4)); }
  u64(): number { return Number(this.view.getBigInt64(this.step(8))); }
  f32(): number { return this.view.getFloat32(this.step(4)); }
  f32s(n: number): number[] { return Array.from({ length: n }, () => this.f32()); }
  u8s(n: number): number[] { return Array.from({ length: n }, () => this.u8()); }
  rest(): Uint8Array { return this.b.slice(this.step(this.left)); }
}
