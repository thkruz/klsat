import { randomBytes } from '@noble/ciphers/utils.js';
import { bytesOf, concat, equalSecret, hexOrNull, toHex, uint, uintBig } from '../../bytes.ts';
import type { KeyValueStore } from '../../store.ts';
import { channelId, SA_STATE, SecurityAssociation, TC_WINDOW } from './associations.ts';
import type { SaState } from './associations.ts';
import { cmac, gcmSeal, IV_BYTES, MAC_BYTES } from './crypto.ts';
import { isKeyState, Key, KeyFile, KeyStore } from './keys.ts';
import { handleProcedure } from './procedures.ts';

export type FrameStatus = 'ok' | 'bad-spi' | 'bad-mac' | 'bad-sequence';

/**
 * [data] is the frame data field, only when [status] is ok. [stored] false: the sequence number is not on disk, so after
 * a restart the craft would take the same frame again.
 */
export interface TcResult { status: FrameStatus; spi: number; sequence: number; data: Uint8Array | null; stored: boolean }

export const SecurityEvent = { BAD_SPI: 1, BAD_MAC: 2, BAD_SEQUENCE: 3, PROCEDURE_REFUSED: 4 } as const;
export interface LoggedEvent { code: number; spi: number; number: number }
const EVENT_OF = { 'bad-spi': SecurityEvent.BAD_SPI, 'bad-mac': SecurityEvent.BAD_MAC, 'bad-sequence': SecurityEvent.BAD_SEQUENCE };

/** TM counters are saved this far ahead. */
export const TM_SAVE_AHEAD = 4096n;
export const MAX_TC_NUMBER = 0xffff_ffffn;
/** A number may be set only in the lower half of its range, so that an association never runs out at once. */
export const MAX_TC_SET = MAX_TC_NUMBER / 2n;
export const MAX_TM_SET = (1n << 61n) - 1n;
export const LOG_CAPACITY = 64;
export const SAFE_VCID = 1;
export const LINK_STATE = 'sdls.state';

const STATE_VERSION = 2;
const UPLINK_SPIS = [1, 2, 4];
const TC_PRIMARY = 5;
export const TC_SECURITY_HEADER = 6; // SPI 2, sequence number 4 (355.0 E2.2)
const TC_DATA_AT = TC_PRIMARY + 1 + TC_SECURITY_HEADER;
const TM_PRIMARY = 6;
export const TM_SECURITY_HEADER = 14; // SPI 2, IV 12 (355.0 E1.2)

const max = (a: bigint, b: bigint): bigint => (a > b ? a : b);
/** Numbers in the saved state: a string where a JSON number would lose digits. */
const written = (v: bigint): number | string => (v <= BigInt(Number.MAX_SAFE_INTEGER) ? Number(v) : v.toString());

/** Reads the saved state. Anything that is not as it was written throws. */
const check = {
  fail: (): never => { throw new Error('damaged'); },
  int: (v: unknown): number => (typeof v === 'number' && Number.isSafeInteger(v) && v >= 0 ? v : check.fail()),
  big: (v: unknown): bigint => (typeof v === 'string' && /^\d{1,19}$/.test(v) ? BigInt(v) : BigInt(check.int(v))),
  text: (v: unknown): string => (typeof v === 'string' ? v : check.fail()),
  flag: (v: unknown): boolean => (typeof v === 'boolean' ? v : check.fail()),
  list: (v: unknown): unknown[] => (Array.isArray(v) ? v : check.fail()),
  map: (v: unknown): Record<string, unknown> => (typeof v === 'object' && v !== null && !Array.isArray(v) ? v as Record<string, unknown> : check.fail()),
  orNull: <T>(v: unknown, read: (v: unknown) => T): T | null => (v === null ? null : read(v)),
};

/** The craft's side of SDLS (355.0 baseline modes) and its extended procedures (355.1). */
export class LinkSecurity {
  readonly scid: number;
  readonly random: (octets: number) => Uint8Array;
  private readonly store: KeyValueStore;
  private readonly firstKeys: KeyFile;

  readonly keys = new KeyStore();
  readonly table = new Map<number, SecurityAssociation>();
  readonly log: LoggedEvent[] = [];
  /** So that SA status can still report the delete. */
  readonly deletedSpis = new Set<number>();
  startCounter = 0;

  /** Highest IV counter that may have been used, per key material. Kept across resets. */
  private readonly ivBounds = new Map<string, bigint>();
  private readonly ivUsed = new Map<string, bigint>();
  /** Highest TC number ever taken with each key, by fingerprint. Kept across resets. */
  private readonly tcPeaks = new Map<string, bigint>();
  /** Fingerprints of all keys ever held, also of replaced and destroyed ones. */
  private readonly held = new Set<string>();

  trainingKeys = false;
  alarm = false;
  /** The saved numbers belong to other key bytes than the saved keys: nothing is protected or accepted until [reset]. */
  blocked = false;
  /** The saved state could not be read; [blocked] is set too. */
  damaged = false;
  /** The store holds a state, be it an old one. */
  stored = false;
  /** Why the last extended procedure PDU was refused, or null. */
  lastRefusal: string | null = null;
  private last: { status: FrameStatus; spi: number; number: number } = { status: 'ok', spi: 0, number: 0 };
  private unsaved = false;

  constructor(scid: number, store: KeyValueStore, firstKeys: KeyFile, random: (octets: number) => Uint8Array = randomBytes) {
    this.scid = scid; this.store = store; this.firstKeys = firstKeys; this.random = random;
    const saved = store.getString(LINK_STATE);
    if (saved === null) {
      this.install(firstKeys, {});
      this.save();
    } else {
      this.stored = true;
      this.restore(saved);
    }
  }

  associations(): SecurityAssociation[] { return [...this.table.values()].sort((a, b) => a.spi - b.spi); }
  association(spi: number): SecurityAssociation | undefined { return this.table.get(spi); }

  /** The next TC number of each uplink SA. */
  nextTcNumbers(): Record<number, number> {
    return Object.fromEntries(this.associations().filter((a) => a.uplink).map((a) => [a.spi, Number(a.sequence) + 1]));
  }

  wasHeld(key: Key): boolean { return this.held.has(key.fingerprint); }
  hold(key: Key): void { this.keys.put(key); this.held.add(key.fingerprint); }
  /** Highest IV number that this key may have been used with. */
  lastIv(key: Key | undefined): bigint { return (key && this.ivUsed.get(key.fingerprint)) ?? 0n; }

  /**
   * First keys and SAs again. [tcNumbersFrom] has the first number that each uplink SPI takes. With a new key that
   * number counts; with one that the craft had before, a number that is not past the old ones is raised to that.
   * TM keys must be new, because the IVs of an old one may be used up. Throws when refused or not stored, and then
   * nothing has changed.
   */
  reset(freshKeys: KeyFile, tcNumbersFrom: Record<number, number>): void {
    const missing = UPLINK_SPIS.filter((spi) => tcNumbersFrom[spi] === undefined);
    if (missing.length) throw new Error(`no TC number for SPI ${missing.join(', ')}`);
    if (Object.values(tcNumbersFrom).some((n) => !Number.isSafeInteger(n) || n < 1 || BigInt(n) > MAX_TC_SET)) throw new Error('TC number range');
    for (const key of freshKeys.keys) {
      if (key.id >= 131 && key.id <= 133 && this.wasHeld(key)) throw new Error(`TM key ${key.id} is not new`);
      if (key.id < 128 || key.id > 130) continue;
      // With a damaged state nobody knows what was taken with an old key.
      if (this.damaged && this.wasHeld(key)) throw new Error(`TC key ${key.id} is not new, and the saved numbers are damaged`);
      if ((this.tcPeaks.get(key.fingerprint) ?? 0n) >= MAX_TC_SET) throw new Error(`TC key ${key.id} is used up, it needs a new one`);
    }
    const undo = this.snapshot();
    this.install(freshKeys, tcNumbersFrom);
    this.blocked = this.damaged = this.alarm = false;
    this.last = { status: 'ok', spi: 0, number: 0 };
    this.lastRefusal = null;
    if (!this.save()) {
      undo();
      throw new Error('the new state could not be stored');
    }
  }

  /** What a reset replaces. The keys and SAs of [install] are new objects, so the old ones are still whole. */
  private snapshot(): () => void {
    const keys = this.keys.all(), table = [...this.table], deleted = [...this.deletedSpis], held = [...this.held], peaks = [...this.tcPeaks];
    const { startCounter, last, trainingKeys, blocked, damaged, alarm } = this;
    return () => {
      this.keys.clear(); keys.forEach((k) => this.keys.put(k));
      refill(this.table, table); refill(this.tcPeaks, peaks);
      this.deletedSpis.clear(); deleted.forEach((s) => this.deletedSpis.add(s));
      this.held.clear(); held.forEach((h) => this.held.add(h));
      Object.assign(this, { startCounter, last, trainingKeys, blocked, damaged, alarm });
    };
  }

  private install(file: KeyFile, tcFrom: Record<number, number>): void {
    this.keys.clear();
    for (const k of file.keys) this.hold(new Key(k.id, k.state, k.bytes));
    this.trainingKeys = file.publicTraining;
    this.table.clear();
    this.deletedSpis.clear();
    this.startCounter = 0;
    const serve = (spi: number, uplink: boolean, keyId: number, vcid: number, mapId: number): void => {
      const sa = new SecurityAssociation(spi, uplink), print = this.keys.get(keyId)!.fingerprint;
      if (uplink) sa.sequence = max(BigInt((tcFrom[spi] ?? 1) - 1), this.tcPeaks.get(print) ?? 0n);
      sa.keyId = keyId;
      sa.keyPrint = print;
      sa.state = 'operational';
      sa.channels = [channelId(this.scid, vcid, mapId)];
      sa.startOrder = ++this.startCounter;
      this.table.set(spi, sa);
    };
    serve(1, true, 128, 0, 0);
    serve(2, true, 129, 0, 1);
    serve(4, true, 130, SAFE_VCID, 0);
    serve(17, false, 131, 0, 0);
    serve(18, false, 132, 1, 0);
    serve(19, false, 133, 2, 0);
    for (const spi of [11, 12, 14, 27, 28, 29]) this.table.set(spi, new SecurityAssociation(spi, spi < 16));
  }

  /**
   * ProcessSecurity for a TC frame: primary header, segment header, security header, data and MAC,
   * without the frame error control field.
   */
  processTc(frame: Uint8Array): TcResult {
    const hasSpi = frame.length >= TC_PRIMARY + 3;
    const spi = hasSpi ? uint(frame, TC_PRIMARY + 1, 2) : 0;
    const number = frame.length >= TC_DATA_AT ? uint(frame, TC_PRIMARY + 3, 4) : 0;
    const sa = this.table.get(spi);
    // 355.0 section 4.2.4.3, and the conditions of the bad SA flag in 355.1 section 4.2.2.5.4.
    const channel = hasSpi ? channelId(this.scid, frame[2] >>> 2, frame[TC_PRIMARY] & 0x3f) : -1;
    const judge = (): FrameStatus => {
      if (this.blocked || !sa?.uplink || sa.state !== 'operational' || !sa.channels.includes(channel) || !this.keys.isActive(sa.keyId)) return 'bad-spi';
      if (frame.length < TC_DATA_AT + MAC_BYTES || !this.macMatches(sa, frame)) return 'bad-mac';
      const ahead = BigInt(number) - sa.sequence;
      return ahead <= 0n || ahead > BigInt(sa.window) ? 'bad-sequence' : 'ok'; // 355.0 section 4.2.4.4 h) and i)
    };
    const status = judge();
    this.last = { status, spi, number };
    if (status === 'ok') {
      sa!.sequence = BigInt(number);
      const stored = this.save();
      return { status, spi, sequence: number, data: frame.slice(TC_DATA_AT, frame.length - MAC_BYTES), stored };
    }
    // Anybody can send such a frame, so it causes no write. The alarm goes to the disk with the next one.
    if (!this.alarm) this.unsaved = true;
    this.alarm = true;
    this.record(EVENT_OF[status], spi, number);
    return { status, spi, sequence: number, data: null, stored: true };
  }

  private macMatches(sa: SecurityAssociation, frame: Uint8Array): boolean {
    const end = frame.length - MAC_BYTES, payload = frame.slice(0, end);
    // 355.0 section 4.2.2.6.2: of the primary header only the VCID is authenticated.
    payload.set([0, 0, payload[2] & 0xfc, 0, 0]);
    return equalSecret(cmac(this.keys.get(sa.keyId)!.bytes, payload), frame.subarray(end));
  }

  /**
   * ApplySecurity for a TM frame: security header, encrypted data and MAC. Null means that the channel has no working
   * SA, so nothing may be sent on it. Virtual channel 7 carries only idle data and does not come here (355.0 4.2.2.2.3).
   */
  applyTm(header: Uint8Array, data: Uint8Array): { header: Uint8Array; data: Uint8Array; trailer: Uint8Array } | null {
    if (header.length !== TM_PRIMARY) throw new RangeError('TM primary header length');
    const sa = this.sender((header[1] >>> 1) & 7);
    if (!sa) return null;
    const key = this.keys.get(sa.keyId)!;
    const n = max(sa.sequence, this.lastIv(key)) + 1n;
    if (!this.reserve(key, n)) return null; // before the frame leaves
    sa.sequence = n;
    this.ivUsed.set(key.fingerprint, n);
    const iv = bytesOf(n, IV_BYTES), spi = bytesOf(sa.spi, 2);
    // Masked header (VCID only), SPI, and zeros where the IV is (355.0 section 4.2.2.6.2 h).
    const aad = new Uint8Array(TM_PRIMARY + TM_SECURITY_HEADER);
    aad[1] = header[1] & 0x0e;
    aad.set(spi, TM_PRIMARY);
    const sealed = gcmSeal(key.bytes, iv, data, aad);
    return { header: concat(spi, iv), data: sealed.slice(0, data.length), trailer: sealed.slice(data.length) };
  }

  /** The SA for telemetry on [vcid]: the newest started one. */
  private sender(vcid: number): SecurityAssociation | undefined {
    if (this.blocked) return undefined;
    const channel = channelId(this.scid, vcid);
    let best: SecurityAssociation | undefined;
    for (const a of this.table.values()) {
      if (!a.uplink && a.state === 'operational' && a.channels.includes(channel) && this.keys.isActive(a.keyId) && a.startOrder > (best?.startOrder ?? -1)) best = a;
    }
    return best;
  }

  /** Whether an association serves [vcid], whatever its numbers. */
  hasSender(vcid: number): boolean { return this.sender(vcid) !== undefined; }

  /**
   * Stores numbers for the next [frames] frames on each of [vcids], with a write even when enough are stored already.
   * Counted from the last number used, so doing it again without frames between takes no more of them.
   */
  reserveNow(vcids: readonly number[], frames: number): boolean {
    const before = [...this.ivBounds];
    for (const vcid of vcids) {
      const sa = this.sender(vcid);
      if (!sa) continue;
      const key = this.keys.get(sa.keyId)!;
      const bound = max(sa.sequence, this.lastIv(key)) + BigInt(frames) + TM_SAVE_AHEAD;
      this.ivBounds.set(key.fingerprint, max(bound, this.ivBounds.get(key.fingerprint) ?? 0n));
    }
    if (this.save()) return true;
    refill(this.ivBounds, before);
    return false;
  }

  /** Whether the next [frames] frames on [vcid] can be protected, with their numbers covered by what is on disk. */
  canSend(vcid: number, frames = 1): boolean {
    const sa = this.sender(vcid);
    if (!sa) return false;
    const key = this.keys.get(sa.keyId)!;
    return this.reserve(key, max(sa.sequence, this.lastIv(key)) + BigInt(frames));
  }

  /**
   * A number is used only when a bound at or above it has been written. The next bound is written when half is used up,
   * so a store that fails for a while stops nothing. The bound never goes back.
   */
  private reserve(key: Key, n: bigint): boolean {
    const bound = this.ivBounds.get(key.fingerprint);
    if (bound !== undefined && n <= bound - TM_SAVE_AHEAD / 2n) return true;
    this.ivBounds.set(key.fingerprint, n + TM_SAVE_AHEAD);
    if (this.save()) return true;
    if (bound === undefined) this.ivBounds.delete(key.fingerprint);
    else this.ivBounds.set(key.fingerprint, bound);
    return bound !== undefined && n <= bound;
  }

  /** The frame security report as an OCF type 2 word (355.1 section 4.2.2.1.4). */
  fsr(): Uint8Array {
    const { status, spi, number } = this.last;
    const flags = (this.alarm ? 8 : 0) | (status === 'bad-sequence' ? 4 : 0) | (status === 'bad-mac' ? 2 : 0) | (status === 'bad-spi' ? 1 : 0);
    return Uint8Array.of(0xc0 | flags, spi >>> 8, spi, number); // control word type 1, version '100'
  }

  /** One extended procedure command PDU; returns the reply PDUs. A refused PDU changes no key or SA. */
  handle(pdu: Uint8Array): Uint8Array[] { return handleProcedure(this, pdu); }

  /** A procedure that is not carried out because the number of its frame is not on disk. */
  refused(frame: TcResult): void { this.record(SecurityEvent.PROCEDURE_REFUSED, frame.spi, frame.sequence); }

  record(code: number, spi: number, number: number): void {
    if (this.log.length === LOG_CAPACITY) this.log.shift();
    this.log.push({ code, spi, number });
  }

  /** Whether a working association serves uplink VC 1, on which SAFE comes. */
  safeChannelWorks(): boolean {
    const channel = channelId(this.scid, SAFE_VCID);
    // Too small a window, or hardly any numbers left, and the SA works only in name.
    return !this.blocked && this.associations().some((a) => a.uplink && a.state === 'operational' && a.channels.includes(channel)
      && this.keys.isActive(a.keyId) && a.window >= TC_WINDOW && a.sequence <= MAX_TC_NUMBER - BigInt(TC_WINDOW));
  }

  /** Stores an alarm that is not on disk yet. */
  close(): void { if (this.unsaved && !this.blocked) this.save(); }

  /** False when the store could not write. */
  save(): boolean {
    for (const a of this.table.values()) {
      if (a.uplink && a.keyId !== null && a.keyPrint !== null) this.tcPeaks.set(a.keyPrint, max(a.sequence, this.tcPeaks.get(a.keyPrint) ?? 0n));
    }
    const numbers = (m: Map<string, bigint>) => Object.fromEntries([...m].map(([k, v]) => [k, written(v)]));
    const text = JSON.stringify({
      version: STATE_VERSION, training: this.trainingKeys, alarm: this.alarm, startCounter: this.startCounter,
      iv: numbers(this.ivBounds), tcPeaks: numbers(this.tcPeaks), held: [...this.held], deleted: [...this.deletedSpis],
      keys: this.keys.all().map((k) => ({ id: k.id, state: k.state, hex: toHex(k.bytes) })),
      sas: this.associations().map((a) => ({
        spi: a.spi, uplink: a.uplink, state: a.state, key: a.keyId, seq: written(a.sequence), window: a.window,
        channels: a.channels, last: a.lastDirective, order: a.startOrder, print: a.keyPrint,
      })),
    });
    try { this.store.putString(LINK_STATE, text); } catch { return false; }
    this.unsaved = false;
    this.stored = true;
    return true;
  }

  private restore(text: string): void {
    // Starting over from the first keys would reopen replay and reuse IVs, so a damaged state blocks the link.
    try {
      const root = check.map(JSON.parse(text));
      if (root.version !== STATE_VERSION) check.fail();
      this.trainingKeys = check.flag(root.training);
      this.alarm = check.flag(root.alarm);
      this.startCounter = check.int(root.startCounter);
      for (const e of check.list(root.deleted)) this.deletedSpis.add(check.int(e));
      for (const [k, v] of Object.entries(check.map(root.iv))) {
        this.ivBounds.set(k, check.big(v));
        this.ivUsed.set(k, check.big(v));
      }
      for (const e of check.list(root.held)) this.held.add(check.text(e));
      for (const [k, v] of Object.entries(check.map(root.tcPeaks))) this.tcPeaks.set(k, check.big(v));
      for (const e of check.list(root.keys)) {
        const m = check.map(e);
        if (!isKeyState(m.state)) return check.fail();
        this.keys.put(new Key(check.int(m.id), m.state, hexOrNull(check.text(m.hex)) ?? check.fail()));
      }
      for (const e of check.list(root.sas)) {
        const m = check.map(e), sa = new SecurityAssociation(check.int(m.spi), check.flag(m.uplink));
        if (!Object.hasOwn(SA_STATE, check.text(m.state))) check.fail();
        sa.state = m.state as SaState;
        sa.keyId = check.orNull(m.key, check.int);
        sa.sequence = check.big(m.seq);
        sa.window = check.int(m.window);
        sa.channels = check.list(m.channels).map(check.int);
        sa.lastDirective = check.orNull(m.last, check.int);
        sa.startOrder = check.int(m.order);
        sa.keyPrint = check.orNull(m.print, check.text);
        const key = this.keys.get(sa.keyId);
        if (sa.keyId !== null && key?.state !== 'destroyed' && key?.fingerprint !== sa.keyPrint) this.blocked = true;
        // A downlink SA goes on from the saved bound of its key, past anything it may have sent.
        if (!sa.uplink && key) sa.sequence = max(sa.sequence, this.ivBounds.get(key.fingerprint) ?? 0n);
        this.table.set(sa.spi, sa);
      }
    } catch {
      // What could be read of used keys and numbers stays, for the checks of a reset. Without them no numbers are known.
      this.keys.clear();
      this.table.clear();
      for (const k of this.firstKeys.keys) this.held.add(k.fingerprint);
      this.damaged = this.blocked = true;
    }
  }
}

function refill<K, V>(map: Map<K, V>, entries: [K, V][]): void {
  map.clear();
  for (const [k, v] of entries) map.set(k, v);
}

/** A 96-bit field whose upper 4 octets must be zero, or null. */
export const number96 = (field: Uint8Array, at: number): bigint | null => (uint(field, at, 4) === 0 ? uintBig(field, at + 4, 8) : null);
