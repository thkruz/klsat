import { concat } from '../bytes.ts';

/** Frame Error Control Field of TM and TC frames (132.0 4.1.6, 232.0 4.1.4): x^16+x^12+x^5+1, preset to all ones. */
export function crc16(data: Uint8Array, length = data.length): number {
  let crc = 0xffff;
  for (let i = 0; i < length; i++) {
    crc ^= data[i] << 8;
    for (let b = 0; b < 8; b++) crc = (crc & 0x8000 ? (crc << 1) ^ 0x1021 : crc << 1) & 0xffff;
  }
  return crc;
}

const ones = (v: number): number => { let n = 0; for (; v; v &= v - 1) n++; return n; };

// ---------------- telemetry: Reed-Solomon, randomizer, CADU ----------------

export const RS_N = 255;
export const RS_K = 223;
export const RS_DEPTH = 5;
const PARITY = RS_N - RS_K;
const EXP = new Uint8Array(510);
const LOG = new Uint8Array(256);
for (let i = 0, x = 1; i < 255; i++) {
  EXP[i] = EXP[i + 255] = x;
  LOG[x] = i;
  x <<= 1;
  if (x & 0x100) x ^= 0x187; // F(x) = x^8+x^7+x^2+x+1 (131.0 5.3.3)
}
const mul = (a: number, b: number): number => (a && b ? EXP[LOG[a] + LOG[b]] : 0);

/** Rows of the matrix of 131.0 annex F, for conventional bits u7 down to u0. */
const ROWS = [0x8d, 0xef, 0xec, 0x86, 0xfa, 0x99, 0xaf, 0x7b];
const TO_DUAL = Uint8Array.from({ length: 256 }, (_, u) => ROWS.reduce((v, row, i) => (u & (0x80 >> i) ? v ^ row : v), 0));
const FROM_DUAL = new Uint8Array(256);
TO_DUAL.forEach((d, u) => { FROM_DUAL[d] = u; });

/** Coefficients of g(x), lowest degree first (131.0 5.3.4). */
const GENERATOR = (() => {
  let g = [1];
  for (let j = 128 - PARITY / 2; j <= 127 + PARITY / 2; j++) {
    const root = EXP[(11 * j) % 255];
    const next = new Array<number>(g.length + 1).fill(0);
    g.forEach((c, i) => { next[i] ^= mul(c, root); next[i + 1] ^= c; });
    g = next;
  }
  return g;
})();

/**
 * Systematic (255,223) Reed-Solomon code, interleaving depth 5, dual basis (131.0 section 5): [info] (5 x 223 octets)
 * followed by the 160 interleaved check symbols. The craft only sends, so there is no decoder.
 */
export function rsEncode(info: Uint8Array): Uint8Array {
  if (info.length !== RS_K * RS_DEPTH) throw new RangeError(`Reed-Solomon needs ${RS_K * RS_DEPTH} octets, not ${info.length}`);
  const out = new Uint8Array(RS_N * RS_DEPTH);
  out.set(info);
  for (let c = 0; c < RS_DEPTH; c++) {
    const rem = new Uint8Array(PARITY); // highest degree first
    for (let i = 0; i < RS_K; i++) {
      const feedback = FROM_DUAL[info[i * RS_DEPTH + c]] ^ rem[0];
      for (let j = 0; j < PARITY - 1; j++) rem[j] = rem[j + 1] ^ mul(feedback, GENERATOR[PARITY - 1 - j]);
      rem[PARITY - 1] = mul(feedback, GENERATOR[0]);
    }
    for (let j = 0; j < PARITY; j++) out[(RS_K + j) * RS_DEPTH + c] = TO_DUAL[rem[j]];
  }
  return out;
}

/** The register preset 11000111000111000 of 131.0 10.4.3, in the order its bits leave the register. */
const TM_SEED = '00011100011100011';
const tmSequence = (octets: number): Uint8Array => {
  const bits = new Uint8Array(octets * 8);
  for (let i = 0; i < bits.length; i++) bits[i] = i < TM_SEED.length ? Number(TM_SEED[i]) : bits[i - 3] ^ bits[i - 17];
  return Uint8Array.from({ length: octets }, (_, o) => bits.subarray(o * 8, o * 8 + 8).reduce((v, b) => (v << 1) | b, 0));
};
const TM_SEQUENCE = tmSequence(RS_N * RS_DEPTH);

/** The 131071-bit pseudo-randomizer, h(x) = x^17+x^14+1 (131.0 10.4.1), restarted at every codeblock. Its own inverse. */
export function tmRandomize(data: Uint8Array): Uint8Array {
  const s = data.length <= TM_SEQUENCE.length ? TM_SEQUENCE : tmSequence(data.length);
  return data.map((v, i) => v ^ s[i]);
}

export const CADU_LENGTH = 4 + RS_N * RS_DEPTH;
/** Channel access data unit: sync marker, then the randomized Reed-Solomon codeblock (131.0 sections 9 and 10). */
export const encodeCadu = (frame: Uint8Array): Uint8Array => concat([0x1a, 0xcf, 0xfc, 0x1d], tmRandomize(rsEncode(frame)));

// ---------------- commands: BCH, randomizer, CLTU ----------------

const INFO = 7;
const BLOCK = 8;

/** Remainder of information(x) * x^7 by g(x) = x^7+x^6+x^2+1 (231.0 3.3). */
function bchParity(b: Uint8Array, at: number): number {
  let r = 0;
  for (let i = at; i < at + INFO; i++) for (let bit = 7; bit >= 0; bit--) {
    const feedback = ((b[i] >>> bit) ^ (r >>> 6)) & 1;
    r = (r << 1) & 0x7f;
    if (feedback) r ^= 0x45;
  }
  return r;
}

/** Syndrome of an error in each of the 63 code bits: 56 information bits, then 7 parity bits. */
const SYNDROMES = new Map(Array.from({ length: 63 }, (_, bit) => {
  if (bit >= 56) return [0x40 >>> (bit - 56), bit] as const;
  const one = new Uint8Array(INFO);
  one[bit >> 3] = 0x80 >>> (bit % 8);
  return [bchParity(one, 0), bit] as const;
}));

/** The Bit Transition Generator, h(x) = x^8+x^6+x^4+x^3+x^2+x+1, from all ones (231.0 6.2). Its own inverse. */
export function tcRandomize(data: Uint8Array): Uint8Array {
  let reg = 0xff; // bit 0 is the next output
  return data.map((d) => {
    let v = 0;
    for (let b = 0; b < 8; b++) {
      v = (v << 1) | (reg & 1);
      reg = (reg >>> 1) | ((ones(reg & 0x5f) & 1) << 7);
    }
    return d ^ v;
  });
}

/** The frame octets of one CLTU, fill included, and how many bits the BCH code corrected. */
export interface DecodedCltu { data: Uint8Array; correctedBits: number }

/**
 * Receiving end of the CLTU with BCH(63,56) in single error correcting mode (231.0 sections 3, 5 and 6).
 * Null when there is no start sequence, or not one codeword after it decodes.
 */
export function decodeCltu(bytes: Uint8Array): DecodedCltu | null {
  let at = -1;
  // One wrong bit in the start sequence is allowed in error correcting mode (table 5-2, note 1).
  for (let i = 0; i + 2 <= bytes.length && at < 0; i++) if (ones(((bytes[i] << 8) | bytes[i + 1]) ^ 0xeb90) <= 1) at = i + 2;
  if (at < 0) return null;
  const out = new Uint8Array(Math.floor((bytes.length - at) / BLOCK) * INFO);
  let length = 0, correctedBits = 0;
  for (; at + BLOCK <= bytes.length; at += BLOCK) {
    // Parity is sent complemented; the last bit is filler and carries nothing (3.2).
    const syndrome = bchParity(bytes, at) ^ ((~bytes[at + INFO] >>> 1) & 0x7f);
    const bad = syndrome === 0 ? -1 : SYNDROMES.get(syndrome);
    if (bad === undefined) break; // The tail sequence is made to be uncorrectable, so it ends here (5.2.4.1).
    out.set(bytes.subarray(at, at + INFO), length);
    if (bad >= 0) correctedBits++;
    if (bad >= 0 && bad < 56) out[length + (bad >> 3)] ^= 0x80 >>> (bad % 8);
    length += INFO;
  }
  // Derandomized after decoding, across the whole CLTU (6.3.3).
  return length === 0 ? null : { data: tcRandomize(out.slice(0, length)), correctedBits };
}
