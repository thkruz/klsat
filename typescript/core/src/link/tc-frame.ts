import { concat, uint } from '../bytes.ts';
import { crc16 } from './coding.ts';

/** Lengths of the Security Header and Trailer of a virtual channel (232.0 6.3). */
export interface SecurityLengths { header: number; trailer: number }
const NONE: SecurityLengths = { header: 0, trailer: 0 };

/** Sequence flags of the segment header (232.0 table 4-2). */
export const Segment = { CONTINUING: 0, FIRST: 1, LAST: 2, UNSEGMENTED: 3 } as const;

/** Why a frame failed validation (232.0 4.4.9.3.3), in the order of the tests. */
export type TcReject = 'too-short' | 'version' | 'spacecraft-id' | 'header' | 'length' | 'crc';
export class TcRejected extends Error {
  readonly reason: TcReject;
  constructor(reason: TcReject) { super(`TC frame rejected: ${reason}`); this.reason = reason; }
}

export interface TcFrame {
  bypass: boolean; control: boolean; vcid: number; sequence: number;
  /** Null in a control command frame, which has neither segment header nor security (232.0 4.1.3.2.2.1.3). */
  segment: { flags: number; mapId: number } | null;
  securityHeader: Uint8Array; data: Uint8Array; securityTrailer: Uint8Array;
  /** The frame as received, without fill, up to but not including the FECF. */
  octets: Uint8Array;
}

const HEADER = 5;
const FECF = 2;

/** [bytes] may end in fill: the frame length field says where the frame ends. Throws [TcRejected]. */
export function decodeTcFrame(
  bytes: Uint8Array, scid: number, security: (vc: number) => SecurityLengths = () => NONE, virtualChannels: readonly number[] = [0, 1],
): TcFrame {
  if (bytes.length < HEADER) throw new TcRejected('too-short');
  if (bytes[0] >>> 6 !== 0) throw new TcRejected('version');
  if ((((bytes[0] & 3) << 8) | bytes[1]) !== scid) throw new TcRejected('spacecraft-id');
  const bypass = (bytes[0] & 0x20) !== 0, control = (bytes[0] & 0x10) !== 0, vcid = bytes[2] >>> 2;
  // Spare bits are 00, a control command without bypass is reserved (table 4-1).
  if (bytes[0] & 0x0c || (control && !bypass) || !virtualChannels.includes(vcid)) throw new TcRejected('header');
  const length = (((bytes[2] & 3) << 8) | bytes[3]) + 1;
  const { header, trailer } = control ? NONE : security(vcid);
  const start = HEADER + (control ? 0 : 1);
  // The data field holds at least one octet.
  if (length > bytes.length || length < start + header + 1 + trailer + FECF) throw new TcRejected('length');
  const end = length - FECF;
  if (crc16(bytes, end) !== uint(bytes, end, 2)) throw new TcRejected('crc');
  return {
    bypass, control, vcid, sequence: bytes[4],
    segment: control ? null : { flags: bytes[HEADER] >>> 6, mapId: bytes[HEADER] & 0x3f },
    securityHeader: bytes.slice(start, start + header),
    data: bytes.slice(start + header, end - trailer),
    securityTrailer: bytes.slice(end - trailer, end),
    octets: bytes.slice(0, end),
  };
}

/** Puts segmented service data units together again, one at a time for each MAP (232.0 4.4.1 and 4.4.2). */
export class TcReassembler {
  private readonly partial = new Map<number, Uint8Array>();
  private readonly maxLength: number;
  constructor(maxLength = 65542) { this.maxLength = maxLength; }

  /**
   * The whole unit when [data] completes one, else null. A unit with a missing start is discarded, and so is an
   * unfinished one when a new start arrives or when it grows past the maximum.
   */
  accept(vcid: number, mapId: number, flags: number, data: Uint8Array): Uint8Array | null {
    const key = (vcid << 6) | mapId;
    const before = this.partial.get(key);
    this.partial.delete(key);
    if (flags === Segment.UNSEGMENTED) return data;
    if (flags !== Segment.FIRST && !before) return null;
    const joined = flags === Segment.FIRST ? data : concat(before!, data);
    if (joined.length > this.maxLength) return null;
    if (flags === Segment.LAST) return joined;
    this.partial.set(key, joined);
    return null;
  }

  /** Part of the unit on this MAP is lost. */
  discard(vcid: number, mapId: number): void { this.partial.delete((vcid << 6) | mapId); }
  clear(): void { this.partial.clear(); }
}
