import { readFileSync } from 'node:fs';
import { bytesOf, concat, hex, toHex } from '../src/bytes.ts';
import { crc16 } from '../src/link/coding.ts';
import { cmac, gcmSeal } from '../src/link/security/crypto.ts';
import { KeyFile } from '../src/link/security/keys.ts';

/** What only the ground does, written for the tests from the books. */

const ROOT = new URL('../../../', import.meta.url);
/** A shared file of the repository, by its path from the root. */
export const shared = (path: string): any => JSON.parse(readFileSync(new URL(path, ROOT), 'utf8'));

export const SCID = 0x0a1;
export const u16 = (v: number): Uint8Array => bytesOf(v, 2);
/** Every octet of a test key is its ID. */
export const testKey = (id: number): Uint8Array => new Uint8Array(32).fill(id);
export const KEY_IDS = [1, 128, 129, 130, 131, 132, 133];
export const testKeyText = (offset = 0): string => JSON.stringify({
  format: 'klgs-link-keys', version: 1, publicTraining: true,
  keys: KEY_IDS.map((id) => ({ id, kind: id < 128 ? 'master' : 'session', state: 'active', hex: toHex(testKey(id + offset)) })),
});
export const testKeys = (offset = 0): KeyFile => KeyFile.parse(testKeyText(offset));

/** A command PDU of the extended procedures: tag, length in bits, data. */
export const pdu = (tag: number, ...data: ArrayLike<number>[]): Uint8Array => {
  const all = concat(...data);
  return concat([tag], u16(all.length * 8), all);
};
/** OTAR of (ID, key) pairs under master key 1 (355.1 figure D-1). */
export const otar = (...keys: [number, Uint8Array][]): Uint8Array => {
  const iv = new Uint8Array(12).fill(3);
  return pdu(0x01, u16(1), iv, gcmSeal(testKey(1), iv, concat(...keys.flatMap(([id, k]) => [u16(id), k]))));
};

/** A TC frame without its FECF, as the ground would protect it (355.0 sections 4.1 and 4.2.2.6.2). */
export function tcFrame(o: {
  spi: number; key: Uint8Array; number: number; data?: ArrayLike<number>; vc?: number; map?: number; scid?: number; bypass?: boolean; flags?: number; ns?: number;
}): Uint8Array {
  const { spi, key, number, data = [1, 2, 3], vc = 0, map = 0, scid = SCID, bypass = false, flags = 3, ns = 9 } = o;
  const length = 5 + 1 + 6 + data.length + 16 + 2 - 1;
  const primary = [(bypass ? 0x20 : 0) | (scid >>> 8), scid & 0xff, (vc << 2) | (length >>> 8), length & 0xff, ns];
  const rest = concat([(flags << 6) | map], u16(spi), bytesOf(number, 4), data);
  return concat(primary, rest, cmac(key, concat([0, 0, vc << 2, 0, 0], rest)));
}
export const closed = (octets: Uint8Array): Uint8Array => concat(octets, u16(crc16(octets)));

/** Long division of the information bits, shifted by 7, by x^7+x^6+x^2+1. */
export function codeword(info: Uint8Array): Uint8Array {
  let r = BigInt(`0x${toHex(info)}`) << 7n;
  for (let n = r.toString(2).length; r > 0x7fn; n = r.toString(2).length) r ^= 0b11000101n << BigInt(n - 8);
  return concat(info, [((Number(r) ^ 0x7f) << 1) & 0xff]);
}
/** x^8+x^6+x^4+x^3+x^2+x+1 as a recurrence on the output bits, from eight ones. */
export function randomize(data: Uint8Array): Uint8Array {
  const bits: number[] = new Array(8).fill(1);
  for (let n = 8; n < data.length * 8 + 8; n++) bits.push([0, 1, 2, 3, 4, 6].reduce((v, k) => v ^ bits[n - 8 + k], 0));
  return data.map((d, i) => d ^ parseInt(bits.slice(i * 8, i * 8 + 8).join(''), 2));
}
export function encodeCltu(data: Uint8Array, randomized = true): Uint8Array {
  const filled = concat(randomized ? randomize(data) : data, new Uint8Array((7 - (data.length % 7)) % 7).fill(0x55));
  const words = Array.from({ length: filled.length / 7 }, (_, i) => codeword(filled.slice(i * 7, i * 7 + 7)));
  return concat(hex('eb90'), ...words, hex('c5c5c5c5c5c5c579'));
}
export const flip = (b: Uint8Array, ...bits: number[]): Uint8Array => {
  const out = b.slice();
  for (const bit of bits) out[bit >> 3] ^= 0x80 >>> (bit % 8);
  return out;
};

/** Repeatable random numbers from 0 to 1. */
export function random(seed: number): () => number {
  let a = seed >>> 0;
  return () => {
    a = (a + 0x6d2b79f5) >>> 0;
    let t = Math.imul(a ^ (a >>> 15), a | 1);
    t ^= t + Math.imul(t ^ (t >>> 7), t | 61);
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
  };
}
