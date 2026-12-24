import { concat, uint, uintBig, Writer } from '../bytes.ts';
import { crc16 } from '../link/coding.ts';

/** Condition codes (727.0 table 5-5). */
export const Condition = {
  NO_ERROR: 0, ACK_LIMIT: 1, KEEP_ALIVE_LIMIT: 2, INVALID_TRANSMISSION_MODE: 3, FILESTORE_REJECTION: 4, CHECKSUM_FAILURE: 5,
  FILE_SIZE_ERROR: 6, NAK_LIMIT: 7, INACTIVITY: 8, INVALID_FILE_STRUCTURE: 9, CHECK_LIMIT: 10, UNSUPPORTED_CHECKSUM: 11,
  SUSPEND_REQUEST: 14, CANCEL_REQUEST: 15,
} as const;
/** Directive codes (727.0 table 5-4). */
export const Directive = { EOF: 4, FINISHED: 5, ACK: 6, METADATA: 7, NAK: 8, PROMPT: 9, KEEP_ALIVE: 12 } as const;
/** Transaction status of an ACK (727.0 5.2.4). */
export const TransactionStatus = { UNDEFINED: 0, ACTIVE: 1, TERMINATED: 2, UNRECOGNIZED: 3 } as const;
/** TLV types (727.0 5.4). */
export const TlvType = { FILESTORE_REQUEST: 0, FILESTORE_RESPONSE: 1, MESSAGE_TO_USER: 2, FAULT_HANDLER_OVERRIDE: 4, FLOW_LABEL: 5, ENTITY_ID: 6 } as const;
/** Checksum type identifiers (727.0 4.2.2). Only these two are available here. */
export const ChecksumType = { MODULAR: 0, NONE: 15 } as const;

/**
 * The modular checksum (727.0 4.2.5): the sum, modulo 2^32, of the file's 4-octet words, aligned from the start of
 * the file. Pieces may be added in any order, each at its own offset; a short last word counts as zero filled.
 */
export class ModularChecksum {
  private sum = 0;
  get value(): number { return this.sum; }
  add(offset: number, data: Uint8Array): this {
    for (let i = 0; i < data.length; i++) this.sum = (this.sum + ((data[i] << (24 - 8 * ((offset + i) % 4))) >>> 0)) >>> 0;
    return this;
  }
}

/** The fixed PDU header (727.0 table 5-1). IDs and numbers can have eight octets, so they are bigints. */
export interface PduHeader {
  sourceId: bigint; sequence: bigint; destinationId: bigint;
  toSender: boolean; unacknowledged: boolean; crc: boolean; largeFile: boolean; segmentationControl: boolean;
  entityIdLength: number; sequenceLength: number;
}
export interface Tlv { type: number; value: Uint8Array }
/** A gap a receiver asks for; zero to zero stands for the Metadata (727.0 5.2.6). [end] is after the last octet. */
export interface SegmentRequest { start: number; end: number }

export interface Eof { type: 'eof'; condition: number; checksum: number; fileSize: number; faultLocation?: bigint }
export interface Finished {
  type: 'finished'; condition: number; incomplete: boolean; fileStatus: number; filestoreResponses: Uint8Array[]; faultLocation?: bigint;
}
/** [directive] is EOF or FINISHED, the PDU being acknowledged. */
export interface Ack { type: 'ack'; directive: number; condition: number; status: number }
export interface Nak { type: 'nak'; scopeStart: number; scopeEnd: number; requests: SegmentRequest[] }
export type PduBody =
  | {
    type: 'metadata'; fileSize: number; sourceName: Uint8Array; destinationName: Uint8Array; closureRequested: boolean; checksumType: number;
    options: readonly Tlv[];
  }
  | { type: 'fileData'; offset: number; data: Uint8Array; segment?: { recordState: number; metadata: Uint8Array } }
  | Eof | Finished | Ack | Nak
  | { type: 'prompt'; keepAlive: boolean }
  | { type: 'keepAlive'; progress: number };
export interface Pdu { header: PduHeader; body: PduBody }

export const pduHeader = (h: Pick<PduHeader, 'sourceId' | 'sequence' | 'destinationId'> & Partial<PduHeader>): PduHeader => ({
  toSender: false, unacknowledged: false, crc: false, largeFile: false, segmentationControl: false, entityIdLength: 2, sequenceLength: 4, ...h,
});

const bit = (set: boolean, mask: number): number => (set ? mask : 0);

class PduWriter extends Writer {
  private readonly large: boolean;
  constructor(large: boolean) { super(); this.large = large; }
  field(v: number | bigint, octets: number): this {
    let rest = BigInt(v);
    if (rest < 0n || rest >> BigInt(8 * octets) !== 0n) throw new RangeError(`value does not fit in ${octets} octets`);
    const out = new Uint8Array(octets);
    for (let i = octets - 1; i >= 0; i--) { out[i] = Number(rest & 0xffn); rest >>= 8n; }
    return this.bytes(out);
  }
  /** A file size sensitive value (727.0 5.1.10). */
  size(v: number): this { return this.field(v, this.large ? 8 : 4); }
  lv(b: Uint8Array): this {
    if (b.length > 255) throw new RangeError('value too long');
    return this.u8(b.length).bytes(b);
  }
  tlv(type: number, value: Uint8Array): this { return this.u8(type).lv(value); }
  entity(id: bigint | undefined, octets: number): this { return id === undefined ? this : this.u8(TlvType.ENTITY_ID).u8(octets).field(id, octets); }
}

/** Throws a RangeError for values that the header cannot carry: a mistake of the caller. */
export function encodePdu({ header: h, body: b }: Pdu): Uint8Array {
  const lengths = [h.entityIdLength, h.sequenceLength];
  if (lengths.some((n) => n < 1 || n > 8)) throw new RangeError('ID length');
  const w = new PduWriter(h.largeFile);
  switch (b.type) {
    case 'fileData':
      if (b.segment) {
        const { recordState, metadata } = b.segment;
        if (recordState < 0 || recordState > 3 || metadata.length > 63) throw new RangeError('segment metadata');
        w.u8((recordState << 6) | metadata.length).bytes(metadata);
      }
      w.size(b.offset).bytes(b.data);
      break;
    case 'eof':
      w.u8(Directive.EOF).u8(b.condition << 4).field(b.checksum, 4).size(b.fileSize).entity(b.faultLocation, h.entityIdLength);
      break;
    case 'finished':
      w.u8(Directive.FINISHED).u8((b.condition << 4) | bit(b.incomplete, 4) | (b.fileStatus & 3));
      for (const r of b.filestoreResponses) w.tlv(TlvType.FILESTORE_RESPONSE, r);
      w.entity(b.faultLocation, h.entityIdLength);
      break;
    case 'ack':
      // The subtype is 1 for Finished and 0 otherwise (table 5-8).
      w.u8(Directive.ACK).u8((b.directive << 4) | bit(b.directive === Directive.FINISHED, 1)).u8((b.condition << 4) | (b.status & 3));
      break;
    case 'metadata':
      w.u8(Directive.METADATA).u8(bit(b.closureRequested, 0x40) | (b.checksumType & 0x0f)).size(b.fileSize).lv(b.sourceName).lv(b.destinationName);
      for (const o of b.options) w.tlv(o.type, o.value);
      break;
    case 'nak':
      w.u8(Directive.NAK).size(b.scopeStart).size(b.scopeEnd);
      for (const r of b.requests) w.size(r.start).size(r.end);
      break;
    case 'prompt': w.u8(Directive.PROMPT).u8(bit(b.keepAlive, 0x80)); break;
    case 'keepAlive': w.u8(Directive.KEEP_ALIVE).size(b.progress); break;
  }
  const field = w.done(), length = field.length + (h.crc ? 2 : 0);
  if (length > 0xffff) throw new RangeError('PDU too long');
  const file = b.type === 'fileData';
  const out = new PduWriter(h.largeFile)
    .u8(0x20 | bit(file, 0x10) | bit(h.toSender, 8) | bit(h.unacknowledged, 4) | bit(h.crc, 2) | bit(h.largeFile, 1)).u16(length)
    .u8(bit(h.segmentationControl, 0x80) | ((h.entityIdLength - 1) << 4) | bit(file && b.segment !== undefined, 8) | (h.sequenceLength - 1))
    .field(h.sourceId, h.entityIdLength).field(h.sequence, h.sequenceLength).field(h.destinationId, h.entityIdLength).bytes(field).done();
  const crc = crc16(out);
  return h.crc ? concat(out, [crc >>> 8, crc]) : out;
}

class Malformed extends Error {}
const check = (ok: boolean): void => { if (!ok) throw new Malformed(); };

/** Reads up to [end]; every read past it is Malformed. */
class PduReader {
  at: number;
  private readonly all: Uint8Array;
  private readonly end: number;
  private readonly large: boolean;
  constructor(all: Uint8Array, at: number, end: number, large: boolean) { this.all = all; this.at = at; this.end = end; this.large = large; }
  get left(): number { return this.end - this.at; }
  private step(n: number): number { check(n <= this.left); const at = this.at; this.at += n; return at; }
  peek(): number { check(this.left > 0); return this.all[this.at]; }
  u8(): number { return this.all[this.step(1)]; }
  u32(): number { return uint(this.all, this.step(4), 4); }
  id(octets: number): bigint { return uintBig(this.all, this.step(octets), octets); }
  bytes(n: number): Uint8Array { const at = this.step(n); return this.all.slice(at, at + n); }
  /** A file size sensitive value (727.0 5.1.10). */
  size(): number {
    if (!this.large) return this.u32();
    const v = this.id(8);
    check(v <= BigInt(Number.MAX_SAFE_INTEGER));
    return Number(v);
  }
  tlv(): Tlv { return { type: this.u8(), value: this.bytes(this.u8()) }; }
  entity(): bigint {
    check(this.u8() === TlvType.ENTITY_ID);
    const n = this.u8();
    check(n >= 1 && n <= 8);
    return this.id(n);
  }
}

/** More TLVs than this in one PDU are refused. */
const MAX_TLVS = 256;

/**
 * Null for anything that is not exactly one well-formed PDU, including a wrong CRC (727.0 4.1.2). File sizes and
 * offsets above 2^53 are refused; no file is that large.
 */
export function decodePdu(bytes: Uint8Array): Pdu | null {
  try { return parse(bytes); } catch (e) {
    if (e instanceof Malformed) return null;
    throw e;
  }
}

function parse(bytes: Uint8Array): Pdu {
  const head = new PduReader(bytes, 0, bytes.length, false);
  const first = head.u8();
  check(first >>> 5 === 1);
  const length = head.u8() * 256 + head.u8(), fourth = head.u8();
  const entityIdLength = ((fourth >>> 4) & 7) + 1, sequenceLength = (fourth & 7) + 1;
  const sourceId = head.id(entityIdLength), sequence = head.id(sequenceLength), destinationId = head.id(entityIdLength);
  check(head.left === length);
  const crc = (first & 2) !== 0;
  let end = bytes.length;
  if (crc) {
    check(length >= 2);
    end -= 2;
    check(crc16(bytes, end) === uint(bytes, end, 2));
  }
  const header: PduHeader = {
    sourceId, sequence, destinationId, crc, entityIdLength, sequenceLength, toSender: (first & 8) !== 0, unacknowledged: (first & 4) !== 0,
    largeFile: (first & 1) !== 0, segmentationControl: (fourth & 0x80) !== 0,
  };
  const r = new PduReader(bytes, head.at, end, header.largeFile);
  const body = first & 0x10 ? fileData(r, (fourth & 8) !== 0) : directive(r);
  check(r.left === 0);
  return { header, body };
}

function fileData(r: PduReader, segmented: boolean): PduBody {
  if (!segmented) return { type: 'fileData', offset: r.size(), data: r.bytes(r.left) };
  const octet = r.u8(), segment = { recordState: octet >>> 6, metadata: r.bytes(octet & 0x3f) };
  return { type: 'fileData', offset: r.size(), data: r.bytes(r.left), segment };
}

function directive(r: PduReader): PduBody {
  switch (r.u8()) {
    case Directive.EOF: {
      const body: Eof = { type: 'eof', condition: r.u8() >>> 4, checksum: r.u32(), fileSize: r.size() };
      if (r.left > 0) body.faultLocation = r.entity();
      return body;
    }
    case Directive.FINISHED: {
      const octet = r.u8();
      const body: Finished = { type: 'finished', condition: octet >>> 4, incomplete: (octet & 4) !== 0, fileStatus: octet & 3, filestoreResponses: [] };
      while (r.left > 0) {
        if (r.peek() === TlvType.ENTITY_ID) { body.faultLocation = r.entity(); break; }
        check(body.filestoreResponses.length < MAX_TLVS);
        const tlv = r.tlv();
        check(tlv.type === TlvType.FILESTORE_RESPONSE);
        body.filestoreResponses.push(tlv.value);
      }
      return body;
    }
    case Directive.ACK: {
      const acknowledged = r.u8() >>> 4;
      check(acknowledged === Directive.EOF || acknowledged === Directive.FINISHED);
      const octet = r.u8();
      return { type: 'ack', directive: acknowledged, condition: octet >>> 4, status: octet & 3 };
    }
    case Directive.METADATA: {
      const octet = r.u8(), fileSize = r.size(), sourceName = r.bytes(r.u8()), destinationName = r.bytes(r.u8()), options: Tlv[] = [];
      while (r.left > 0) { check(options.length < MAX_TLVS); options.push(r.tlv()); }
      return { type: 'metadata', fileSize, sourceName, destinationName, closureRequested: (octet & 0x40) !== 0, checksumType: octet & 0x0f, options };
    }
    case Directive.NAK: {
      const scopeStart = r.size(), scopeEnd = r.size(), requests: SegmentRequest[] = [];
      while (r.left > 0) requests.push({ start: r.size(), end: r.size() });
      return { type: 'nak', scopeStart, scopeEnd, requests };
    }
    case Directive.PROMPT: return { type: 'prompt', keepAlive: (r.u8() & 0x80) !== 0 };
    case Directive.KEEP_ALIVE: return { type: 'keepAlive', progress: r.size() };
    default: throw new Malformed();
  }
}
