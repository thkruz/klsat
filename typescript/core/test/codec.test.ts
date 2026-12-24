import { expect, test } from 'vitest';
import { hex, Reader, toHex } from '../src/bytes.ts';
import { decodePacket, encodePacket, Opcode, PacketError, SequenceCounters, Stage } from '../src/codec.ts';
import type { Packet } from '../src/codec.ts';
import { shared } from './ground.ts';

/** A packet in the notation of protocol/fixtures.json, whose flight code names some fields in another way. */
const plain = (v: unknown): unknown => {
  if (typeof v === 'number') return Number.isNaN(v) ? null : v;
  if (v instanceof Uint8Array) return toHex(v);
  if (Array.isArray(v)) return v.map(plain);
  if (typeof v === 'object' && v !== null) return Object.fromEntries(Object.entries(v).map(([k, x]) => [k, plain(x)]));
  return v;
};
/** Every value of the case must be somewhere in the packet under the same name, one level of blocks apart. */
function agree(want: any, got: any, where: string): void {
  if (Array.isArray(want)) {
    expect(got, where).toHaveLength(want.length);
    want.forEach((w, i) => agree(w, got[i], `${where}[${i}]`));
  } else if (typeof want === 'object' && want !== null) {
    for (const [k, w] of Object.entries(want)) {
      expect(Object.keys(got), where).toContain(k);
      agree(w, got[k], `${where}.${k}`);
    }
  } else if (typeof want === 'number' && !Number.isInteger(want)) expect(Math.fround(want), where).toBe(got);
  else expect(got, where).toBe(want);
}

const fixtures = shared('protocol/fixtures.json') as { name: string; hex: string; decoded: any }[];

test.each(fixtures)('$name', ({ hex: text, decoded }) => {
  const bytes = hex(text);
  if (decoded.error) return expect(() => decodePacket(bytes)).toThrow(PacketError);
  const { sequence, packet } = decodePacket(bytes);
  const got = { ...(plain(packet) as object), ...names(packet), seq: sequence };
  agree(decoded, got, 'packet');
  expect(toHex(encodePacket(packet, sequence))).toBe(text);
});

/** What the flight code keeps under another name, or as the octets of an argument. */
function names(p: Packet): object {
  switch (p.kind) {
    case 'imageChunk': return { dataHex: toHex(p.data) };
    case 'linkSecurityReply': case 'filePdu': return { pduHex: toHex(p.pdu) };
    case 'gps': return p.net ? Object.fromEntries(Object.entries(p.net).map(([k, v]) => [`net${k[0].toUpperCase()}${k.slice(1)}`, plain(v)])) : {};
    case 'command': return args(p.opcode, new Reader(p.args));
    case 'verification': return { payload: p.stage === Stage.COMPLETED ? payload(p.payload) : { type: 'none' } };
    default: return {};
  }
}
function args(opcode: number, r: Reader): object {
  switch (opcode) {
    case Opcode.SET_MODE: return { mode: r.u8() };
    case Opcode.GET_IMAGE: {
      const imageId = r.u16(), imageRanges: number[][] = [];
      while (r.left) imageRanges.push([r.u16(), r.u16()]);
      return { imageId, imageRanges };
    }
    case Opcode.SET_OVERRIDE: return { channel: r.u8(), value: r.f32(), durationS: r.u16() };
    case Opcode.CLEAR_OVERRIDE: return { channel: r.u8() };
    case Opcode.SET_GPS: return { gpsReceiver: r.u8() === 1, gpsReal: r.u8() === 1 };
    case Opcode.SET_FAULT: return { fault: r.u8(), active: r.u8() === 1 };
    case Opcode.SET_POINTING: return { pointing: r.u8() };
    case Opcode.SET_EQUIPMENT: return { item: r.u8(), setting: r.u8() };
    default: return {};
  }
}
/** Which command it answers is not in the packet, but the length tells: a list has 1 + 18 n octets. */
function payload(b: Uint8Array): object {
  const r = new Reader(b);
  if (b.length === 0) return { type: 'none' };
  if (b.length === 2) return { type: 'capture', imageId: r.u16() };
  if (b.length === 4) return { type: 'getImage', imageId: r.u16(), chunkCount: r.u16() };
  const image = (): object => ({ imageId: r.u16(), length: r.u32(), crc32: r.u32(), capturedUtcMs: r.u64() });
  return { type: 'list', images: Array.from({ length: r.u8() }, image) };
}

test('sequence counts are per APID and wrap', () => {
  const s = new SequenceCounters();
  for (let i = 0; i < 16384; i++) expect(s.next(1)).toBe(i);
  expect([s.next(1), s.next(2)]).toEqual([0, 0]);
});
