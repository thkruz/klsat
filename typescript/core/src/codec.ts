import { concat, Reader, Writer } from './bytes.ts';

/** Raised by [decodePacket] for any packet the protocol says must be rejected. */
export class PacketError extends Error {}

export const Apid = {
  HOUSEKEEPING: 1, SENSORS: 2, ATTITUDE: 3, COMMAND: 5, IMAGE_CHUNK: 8, VERIFICATION: 9, GPS: 10, CRAFT_STATUS: 11,
  SECURITY_REPLY: 12, FILE_PDU: 13,
} as const;

export const Opcode = {
  PING: 1, SET_MODE: 2, CAPTURE: 3, LIST_IMAGES: 4, GET_IMAGE: 5, SET_OVERRIDE: 6, CLEAR_OVERRIDE: 7, SET_GPS: 8,
  SET_FAULT: 9, SET_POINTING: 10, SET_EQUIPMENT: 11,
} as const;

/** Pointing targets of SET_POINTING and APID 11. */
export const Pointing = { OFF: 0, SUN: 1, NADIR: 2 } as const;

/** Items of SET_EQUIPMENT, and their settings. Setting 0 is what the craft has after a start. */
export const Equipment = {
  HEATER: 1, GYRO: 2, DOWNLINK_RATE: 3, CAMERA_COVER: 4, COUNT: 4,
  /** In APID 11: this craft has no such equipment. */
  NOT_FITTED: 255,
  HEATER_AUTO: 0, HEATER_ON: 1, HEATER_OFF: 2, GYRO_MAIN: 0, GYRO_SPARE: 1, RATE_HIGH: 0, RATE_LOW: 1, RATE_RELAY: 2, COVER_OPEN: 0, COVER_CLOSED: 1,
  /** How many settings each item has, in item order. */
  SETTINGS: [3, 2, 3, 2],
} as const;

export const Stage = { ACCEPTED: 1, COMPLETED: 2, REJECTED: 3 } as const;

export const Reason = {
  NONE: 0, UNKNOWN_OPCODE: 1, BAD_ARGUMENTS: 2, WRONG_MODE: 3, NO_CONTACT: 4, DUPLICATE: 5, BUSY: 6, NOT_FOUND: 7,
  ENVIRONMENT_UNKNOWN: 8, HARDWARE_FAILURE: 9, LOW_BATTERY: 10,
} as const;

/** Why the operating mode last changed (APID 11). */
export const ModeReason = { START: 0, COMMAND: 1, LOW_BATTERY: 2 } as const;

/** Source: 0 none, 1 physical, 2 simulated. Policy: 0 PHYSICAL, 1 SIMULATED, 2 AUTO, 3 OVERRIDE. Quality: 0 good, 1 stale, 2 unavailable. */
export interface ChannelReading {
  physical: number; simulated: number; effective: number;
  source: number; policy: number; quality: number; sampleAgeMs: number;
}

/** In every float field, NaN = no sample. */
export interface Housekeeping {
  kind: 'housekeeping'; utcMs: number; playback: boolean;
  mode: number; missionElapsedS: number; contact: number; sun: number; linkMode: number;
  channels: ChannelReading[];
  imageCount: number; lastImageId: number; captureState: number; recorderDepth: number; bootCount: number;
}
export interface Attitude {
  kind: 'attitude'; utcMs: number; playback: boolean;
  /** x, y, z, w. */
  q: number[]; source: number; quality: number; sampleAgeMs: number;
}
export interface Sensors {
  kind: 'sensors'; utcMs: number; playback: boolean;
  lightLux: number; pressureHpa: number; proximityCm: number; accel: number[]; gyro: number[]; mag: number[];
  source: number; sampleAgeMs: number;
  /** Source of light, pressure, proximity, accel, gyro and mag. Packets from an older craft have none. */
  fieldSources?: number[];
}
/** Network position block of APID 10. The coordinates are NaN unless the real-coordinates switch is on. */
export interface NetPos { state: number; accM: number; ageS: number; latDeg: number; lonDeg: number; altM: number }
export interface Gps {
  kind: 'gps'; utcMs: number; playback: boolean;
  simLatDeg: number; simLonDeg: number; simAltKm: number; simSpeedKmS: number;
  /** 0 off, 1 permission denied, 2 no fix, 3 2D fix, 4 3D fix. */
  receiverState: number;
  /** The real-coordinates switch. */
  realSent: boolean; receiverEnabled: boolean;
  /** The receiver itself is modeled. */
  receiverSimulated: boolean;
  satsInView: number; satsUsed: number; meanCn0DbHz: number; hAccM: number; fixAgeS: number;
  /** NaN unless [realSent] is true and the receiver has a fix. */
  realLatDeg: number; realLonDeg: number; realAltM: number;
  net?: NetPos;
}
/** Sent only by a craft with modeled actuators and panels. Each optional block needs the one before it. */
export interface CraftStatus {
  kind: 'craftStatus'; utcMs: number; playback: boolean;
  /** Body x, y, z; panels +X, -X, +Y, -Y, +Z, -Z. */
  wheelRpm: number[]; dipoleAm2: number[]; panelW: number[]; source: number;
  /** Mode 0 off, 1 detumbling, 2 pointing at the Sun, 3 waiting for sunlight, 4 pointing at the Earth, 5 drifting by command. */
  control?: { mode: number; modeReason: number; sunAngleDeg: number };
  /** Faces +X, -X, +Y, -Y, +Z, -Z and the inside, degC. */
  thermal?: { tempC: number[]; heaterOn: boolean };
  pointing?: { target: number; nadirAngleDeg: number };
  /** Setting per item of [Equipment], or NOT_FITTED. */
  equipment?: number[];
}
export interface Command { kind: 'command'; utcMs: number; commandId: number; opcode: number; args: Uint8Array }
/** A reply of the link security procedures. Only sent inside frames. */
export interface SecurityReply { kind: 'linkSecurityReply'; utcMs: number; playback: boolean; pdu: Uint8Array }
export interface ImageChunk {
  kind: 'imageChunk'; utcMs: number; playback: boolean;
  imageId: number; chunkIndex: number; chunkCount: number; totalLength: number; crc32: number; data: Uint8Array;
}
export interface Verification {
  kind: 'verification'; utcMs: number; playback: boolean;
  commandId: number; stage: number; reason: number; payload: Uint8Array;
}
/** One CFDP PDU without a secondary header, so it carries no time. [fromGround] is the packet type. */
export interface FilePdu { kind: 'filePdu'; pdu: Uint8Array; fromGround: boolean }

export type Packet =
  | Housekeeping | Attitude | Sensors | Gps | CraftStatus | Command | SecurityReply | ImageChunk | Verification | FilePdu;

const APID_OF: Record<Packet['kind'], number> = {
  housekeeping: Apid.HOUSEKEEPING, sensors: Apid.SENSORS, attitude: Apid.ATTITUDE, command: Apid.COMMAND, imageChunk: Apid.IMAGE_CHUNK,
  verification: Apid.VERIFICATION, gps: Apid.GPS, craftStatus: Apid.CRAFT_STATUS, linkSecurityReply: Apid.SECURITY_REPLY, filePdu: Apid.FILE_PDU,
};
export const apidOf = (p: Packet): number => APID_OF[p.kind];

/** Per-APID 14-bit sequence counters. */
export class SequenceCounters {
  private readonly counts = new Map<number, number>();
  /** Returns the current count for [apid] and advances it (wraps 16383 to 0). */
  next(apid: number): number {
    const c = this.counts.get(apid) ?? 0;
    this.counts.set(apid, (c + 1) & 0x3fff);
    return c;
  }
  save(): [apid: number, next: number][] { return [...this.counts]; }
  restore(state: readonly (readonly [number, number])[]): void { this.counts.clear(); for (const [apid, next] of state) this.counts.set(apid, next); }
}

const CRC_TABLE = Uint32Array.from({ length: 256 }, (_, n) => {
  for (let k = 0; k < 8; k++) n = n & 1 ? 0xedb88320 ^ (n >>> 1) : n >>> 1;
  return n;
});
export function crc32(data: Uint8Array): number {
  let c = 0xffffffff;
  for (const b of data) c = CRC_TABLE[(c ^ b) & 0xff] ^ (c >>> 8);
  return (c ^ 0xffffffff) >>> 0;
}

export const MAX_CHUNK = 4096;
const TM_SECONDARY = 9;
const TC_SECONDARY = 8;
const CHANNEL = 19;
const HK_REST = 1 + 4 + 1 + 1 + 1 + 1 + 2 + 1 + 2 + 2;
const SENS_FIXED = 12 * 4 + 1 + 4;
const SENS_SOURCES = 6;
const CRAFT_FIXED = 12 * 4 + 1;
const CRAFT_CONTROL = 6;
const CRAFT_THERMAL = 7 * 4 + 1;
const CRAFT_POINTING = 5;
const GPS_FIXED = 4 * 4 + 4 + 6 * 4;
const GPS_NET = 1 + 5 * 4;
/** Protocol 1 housekeeping carried 6 channels; protocol 2 adds SUN_ILLUM as a 7th. A decoder takes both. */
const CHANNELS_V1 = 6;
const CHANNELS = 7;

const sized = (what: string, list: unknown[] | undefined, n: number): void => {
  if (list && list.length !== n) throw new RangeError(`${what} needs ${n} values`);
};
const wrap = (word0: number, sequence: number, data: Uint8Array): Uint8Array => {
  if (data.length < 1 || data.length > 65536) throw new RangeError('data field too long');
  return concat(new Writer().u16(word0).u16(0xc000 | (sequence & 0x3fff)).u16(data.length - 1).done(), data);
};

export function encodePacket(p: Packet, sequence: number): Uint8Array {
  if (p.kind === 'filePdu') return wrap((p.fromGround ? 0x1000 : 0) | Apid.FILE_PDU, sequence, p.pdu);
  const o = new Writer().u64(p.utcMs);
  if (p.kind !== 'command') o.u8(p.playback ? 1 : 0);
  switch (p.kind) {
    case 'housekeeping':
      if (p.channels.length !== CHANNELS && p.channels.length !== CHANNELS_V1) throw new RangeError('housekeeping needs 6 or 7 channels');
      o.u8(p.mode).u32(p.missionElapsedS).u8(p.contact).u8(p.sun).u8(p.linkMode);
      for (const c of p.channels) o.f32(c.physical, c.simulated, c.effective).u8(c.source).u8(c.policy).u8(c.quality).u32(c.sampleAgeMs);
      o.u8(p.imageCount).u16(p.lastImageId).u8(p.captureState).u16(p.recorderDepth).u16(p.bootCount);
      break;
    case 'attitude':
      sized('attitude', p.q, 4);
      o.f32(...p.q).u8(p.source).u8(p.quality).u32(p.sampleAgeMs);
      break;
    case 'sensors':
      for (const v of [p.accel, p.gyro, p.mag]) sized('a sensor vector', v, 3);
      sized('field sources', p.fieldSources, SENS_SOURCES);
      o.f32(p.lightLux, p.pressureHpa, p.proximityCm, ...p.accel, ...p.gyro, ...p.mag).u8(p.source).u32(p.sampleAgeMs);
      for (const s of p.fieldSources ?? []) o.u8(s);
      break;
    case 'gps':
      o.f32(p.simLatDeg, p.simLonDeg, p.simAltKm, p.simSpeedKmS).u8(p.receiverState);
      o.u8((p.realSent ? 1 : 0) | (p.receiverEnabled ? 2 : 0) | (p.receiverSimulated ? 4 : 0)).u8(p.satsInView).u8(p.satsUsed);
      o.f32(p.meanCn0DbHz, p.hAccM, p.fixAgeS, p.realLatDeg, p.realLonDeg, p.realAltM);
      if (p.net) o.u8(p.net.state).f32(p.net.accM, p.net.ageS, p.net.latDeg, p.net.lonDeg, p.net.altM);
      break;
    case 'craftStatus':
      sized('wheels', p.wheelRpm, 3); sized('torquers', p.dipoleAm2, 3); sized('panels', p.panelW, 6);
      sized('temperatures', p.thermal?.tempC, 7); sized('equipment', p.equipment, Equipment.COUNT);
      if ((p.thermal && !p.control) || (p.pointing && !p.thermal) || (p.equipment && !p.pointing)) throw new RangeError('a craft status block is missing');
      o.f32(...p.wheelRpm, ...p.dipoleAm2, ...p.panelW).u8(p.source);
      if (p.control) o.u8(p.control.mode).u8(p.control.modeReason).f32(p.control.sunAngleDeg);
      if (p.thermal) o.f32(...p.thermal.tempC).u8(p.thermal.heaterOn ? 1 : 0);
      if (p.pointing) o.u8(p.pointing.target).f32(p.pointing.nadirAngleDeg);
      for (const s of p.equipment ?? []) o.u8(s);
      break;
    case 'command':
      o.u32(p.commandId).u8(p.opcode).bytes(p.args);
      break;
    case 'imageChunk':
      o.u16(p.imageId).u16(p.chunkIndex).u16(p.chunkCount).u32(p.totalLength).u32(p.crc32).bytes(p.data);
      break;
    case 'linkSecurityReply':
      o.bytes(p.pdu);
      break;
    case 'verification':
      o.u32(p.commandId).u8(p.stage).u8(p.reason).bytes(p.payload);
      break;
  }
  return wrap((p.kind === 'command' ? 0x1000 : 0) | 0x0800 | apidOf(p), sequence, o.done());
}

export interface Decoded { sequence: number; packet: Packet }

export function decodePacket(bytes: Uint8Array): Decoded {
  const fail = (why: string): never => { throw new PacketError(why); };
  if (bytes.length < 6) fail('shorter than primary header');
  const r = new Reader(bytes);
  const w0 = r.u16(), w1 = r.u16(), length = r.u16();
  const apid = w0 & 0x7ff, sequence = w1 & 0x3fff;
  if (w0 >>> 13 !== 0) fail('version not 0');
  if (apid === Apid.FILE_PDU) {
    if (w0 & 0x0800) fail('APID 13 has no secondary header');
    if (w1 >>> 14 !== 3) fail('segmented packet');
  } else if (!(w0 & 0x0800)) fail('no secondary header');
  if (length + 1 !== bytes.length - 6) fail('length field mismatch');
  if (apid === Apid.FILE_PDU) return { sequence, packet: { kind: 'filePdu', pdu: r.rest(), fromGround: (w0 & 0x1000) !== 0 } };

  const need = (n: number): void => { if (r.left < n) fail('application data too short'); };
  const time = (n: number): { utcMs: number; playback: boolean } => {
    need(TM_SECONDARY + n);
    return { utcMs: r.u64(), playback: (r.u8() & 1) !== 0 };
  };
  const packet = ((): Packet => {
    switch (apid) {
      case Apid.HOUSEKEEPING: {
        need(TM_SECONDARY + HK_REST + CHANNELS_V1 * CHANNEL);
        const n = r.left >= TM_SECONDARY + HK_REST + CHANNELS * CHANNEL ? CHANNELS : CHANNELS_V1;
        return {
          kind: 'housekeeping', ...time(0), mode: r.u8(), missionElapsedS: r.u32(), contact: r.u8(), sun: r.u8(), linkMode: r.u8(),
          channels: Array.from({ length: n }, () => ({
            physical: r.f32(), simulated: r.f32(), effective: r.f32(), source: r.u8(), policy: r.u8(), quality: r.u8(), sampleAgeMs: r.u32(),
          })),
          imageCount: r.u8(), lastImageId: r.u16(), captureState: r.u8(), recorderDepth: r.u16(), bootCount: r.u16(),
        };
      }
      case Apid.ATTITUDE:
        return { kind: 'attitude', ...time(22), q: r.f32s(4), source: r.u8(), quality: r.u8(), sampleAgeMs: r.u32() };
      case Apid.SENSORS: {
        const p: Sensors = {
          kind: 'sensors', ...time(SENS_FIXED), lightLux: r.f32(), pressureHpa: r.f32(), proximityCm: r.f32(),
          accel: r.f32s(3), gyro: r.f32s(3), mag: r.f32s(3), source: r.u8(), sampleAgeMs: r.u32(),
        };
        if (r.left >= SENS_SOURCES) p.fieldSources = r.u8s(SENS_SOURCES);
        return p;
      }
      case Apid.CRAFT_STATUS: {
        const p: CraftStatus = { kind: 'craftStatus', ...time(CRAFT_FIXED), wheelRpm: r.f32s(3), dipoleAm2: r.f32s(3), panelW: r.f32s(6), source: r.u8() };
        // A short packet from an older craft ends after one of these blocks.
        if (r.left < CRAFT_CONTROL) return p;
        p.control = { mode: r.u8(), modeReason: r.u8(), sunAngleDeg: r.f32() };
        if (r.left < CRAFT_THERMAL) return p;
        p.thermal = { tempC: r.f32s(7), heaterOn: r.u8() !== 0 };
        if (r.left < CRAFT_POINTING) return p;
        p.pointing = { target: r.u8(), nadirAngleDeg: r.f32() };
        if (r.left >= Equipment.COUNT) p.equipment = r.u8s(Equipment.COUNT);
        return p;
      }
      case Apid.GPS: {
        const head = time(GPS_FIXED);
        const sim = { simLatDeg: r.f32(), simLonDeg: r.f32(), simAltKm: r.f32(), simSpeedKmS: r.f32(), receiverState: r.u8() };
        const flags = r.u8();
        const p: Gps = {
          kind: 'gps', ...head, ...sim, realSent: (flags & 1) !== 0, receiverEnabled: (flags & 2) !== 0, receiverSimulated: (flags & 4) !== 0,
          satsInView: r.u8(), satsUsed: r.u8(), meanCn0DbHz: r.f32(), hAccM: r.f32(), fixAgeS: r.f32(), realLatDeg: r.f32(), realLonDeg: r.f32(), realAltM: r.f32(),
        };
        if (r.left >= GPS_NET) p.net = { state: r.u8(), accM: r.f32(), ageS: r.f32(), latDeg: r.f32(), lonDeg: r.f32(), altM: r.f32() };
        return p;
      }
      case Apid.COMMAND:
        need(TC_SECONDARY + 5);
        return { kind: 'command', utcMs: r.u64(), commandId: r.u32(), opcode: r.u8(), args: r.rest() };
      case Apid.IMAGE_CHUNK:
        return {
          kind: 'imageChunk', ...time(14), imageId: r.u16(), chunkIndex: r.u16(), chunkCount: r.u16(), totalLength: r.u32(), crc32: r.u32(), data: r.rest(),
        };
      case Apid.VERIFICATION:
        return { kind: 'verification', ...time(6), commandId: r.u32(), stage: r.u8(), reason: r.u8(), payload: r.rest() };
      case Apid.SECURITY_REPLY:
        return { kind: 'linkSecurityReply', ...time(3), pdu: r.rest() };
      default:
        return fail(`unknown APID ${apid}`);
    }
  })();
  return { sequence, packet };
}
