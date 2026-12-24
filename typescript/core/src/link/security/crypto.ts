import { cmac as nobleCmac, gcm } from '@noble/ciphers/aes.js';
import { sha256 as nobleSha256 } from '@noble/hashes/sha2.js';

// The library works without waiting, in a browser and in Node. The browser's own crypto only answers later, and a craft
// that moves in fixed steps cannot wait inside one.

/** AES-256 as used by the SDLS baseline modes (355.0 annex E). */
export const KEY_BYTES = 32;
export const MAC_BYTES = 16;
export const IV_BYTES = 12;

const check = (key: Uint8Array, iv?: Uint8Array): void => {
  if (key.length !== KEY_BYTES) throw new RangeError('AES-256 key length');
  if (iv && iv.length !== IV_BYTES) throw new RangeError('IV length');
};

/** CMAC, NIST SP 800-38B section 6. */
export function cmac(key: Uint8Array, message: Uint8Array): Uint8Array { check(key); return nobleCmac(message, key); }

/** Ciphertext followed by the 128-bit tag. */
export function gcmSeal(key: Uint8Array, iv: Uint8Array, plain: Uint8Array, aad: Uint8Array = new Uint8Array(0)): Uint8Array {
  check(key, iv);
  return gcm(key, iv, aad).encrypt(plain);
}

/** Null if the tag does not verify. */
export function gcmOpen(key: Uint8Array, iv: Uint8Array, sealed: Uint8Array, aad: Uint8Array = new Uint8Array(0)): Uint8Array | null {
  check(key, iv);
  try { return gcm(key, iv, aad).decrypt(sealed); } catch { return null; }
}

export const sha256 = (data: Uint8Array): Uint8Array => nobleSha256(data);
