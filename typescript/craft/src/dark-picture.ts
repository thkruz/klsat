/** What a camera sees behind a closed cover: an evenly black grayscale JPEG of the camera's own size. */
export function darkJpeg(widthPx: number, heightPx: number): Uint8Array {
  const possible = (v: number): boolean => Number.isInteger(v) && v >= 1 && v <= 65535;
  if (!possible(widthPx) || !possible(heightPx)) throw new RangeError('impossible picture size');
  const size = (v: number): number[] => [v >> 8, v & 0xff], zeros = (n: number): number[] => Array(n).fill(0);
  const head = [
    0xff, 0xd8,
    // One quantization table, 16 everywhere.
    0xff, 0xdb, 0, 67, 0, ...Array<number>(64).fill(16),
    0xff, 0xc0, 0, 11, 8, ...size(heightPx), ...size(widthPx), 1, 1, 0x11, 0,
    // DC table: '0' = no change, '10' = a 7 bit change. AC table: '0' = end of block.
    0xff, 0xc4, 0, 21, 0x00, 1, 1, ...zeros(14), 0, 7,
    0xff, 0xc4, 0, 20, 0x10, 1, ...zeros(15), 0,
    0xff, 0xda, 0, 8, 1, 1, 0x00, 0, 63, 0,
  ];
  // The first block goes from middle gray to black (-64 x 16 / 8 = -128); every later one is the same, two zero bits.
  const blocks = Math.ceil(widthPx / 8) * Math.ceil(heightPx / 8), bits = 10 + 2 * (blocks - 1);
  const data = new Uint8Array(Math.ceil(bits / 8));
  data[0] = 0b10011111; data[1] = 0b10000000;
  data[data.length - 1] |= (1 << (data.length * 8 - bits)) - 1;
  const out = new Uint8Array(head.length + data.length + 2);
  out.set(head); out.set(data, head.length); out.set([0xff, 0xd9], head.length + data.length);
  return out;
}
