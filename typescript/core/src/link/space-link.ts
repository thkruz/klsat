import { equalBytes, uint } from '../bytes.ts';
import { Apid } from '../codec.ts';
import type { KeyValueStore } from '../store.ts';
import { decodeCltu, encodeCadu } from './coding.ts';
import { decodeControl, encodeClcw, Farm1 } from './farm1.ts';
import { MAC_BYTES } from './security/crypto.ts';
import { KeyFile } from './security/keys.ts';
import { LinkSecurity, TC_SECURITY_HEADER, TM_SECURITY_HEADER, type TcResult } from './security/link-security.ts';
import { TRAINING_KEYS } from './security/training-keys.ts';
import { decodeTcFrame, TcReassembler, TcRejected } from './tc-frame.ts';
import type { TcFrame } from './tc-frame.ts';
import { IDLE_VC, PACKET_VCS, TM_FRAME_LENGTH, TmChannel } from './tm-channel.ts';

export const SPACE_LINK_VERSION = 1;
/** The IDs are for simulation and not assigned by SANA. */
export const scidOf = (craftId: string): number => (craftId === 'klsat-2' ? 0x0a2 : craftId === 'klsat-1' ? 0x0a1 : 0x0a0);
/** The public keys of one craft, made from the bundled ones. */
export const trainingKeys = (scid: number): KeyFile => KeyFile.from(TRAINING_KEYS).forCraft(scid);
/** What the names of all stored values for one spacecraft ID begin with. */
export const linkPrefix = (scid: number): string => `link.${scid.toString(16).padStart(3, '0')}.`;

/** Makes a craft offer the framed link in its hello. */
export interface SpaceLinkConfig {
  scid: number;
  /** Used as it is, and only while no saved state exists. Left out: the public training keys of this spacecraft ID. */
  keys?: KeyFile;
  /** Take `link_reset` from the ground. For simulators: it stands outside the space link and has no protection. */
  allowReset?: boolean;
}

/**
 * What a craft does with the space link at the moment.
 * off: the host did not ask for it. damaged: not offered, the stored state is damaged or SAFE could not come through.
 * not-stored: not offered, keys and numbers cannot be stored. waiting: offered, and no ground has answered on this
 * connection. declined: the ground answered without it, so all packets are plain.
 */
export type SpaceLinkUse = 'off' | 'damaged' | 'not-stored' | 'waiting' | 'in-use' | 'declined';

/** What one CLTU held for the craft. */
export interface Uplinked {
  /** Whole space packets with commands. */
  packets: Uint8Array[];
  securityReplies: Uint8Array[];
  /** The number of the frame is not on disk, so only SAFE may be carried out. */
  safeOnly: boolean;
  /** The packets came on VC 1, past COP-1. */
  expedited: boolean;
  /** Link security accepted the frame, whatever it held. */
  authenticated: boolean;
}
const NOTHING: Uplinked = { packets: [], securityReplies: [], safeOnly: false, expedited: false, authenticated: false };

/** Downlink virtual channels. */
export const Vc = { LIVE: 0, PLAYBACK: 1, IMAGES: 2, IDLE: IDLE_VC } as const;
/** Uplink virtual channels and MAPs. */
const COMMANDS = 0, EXPEDITED = 1, COMMAND_MAP = 0, SECURITY_MAP = 1;
/** What a bit rate counts: the bits of the transfer frame, without the coding around it. */
export const FRAME_BITS = TM_FRAME_LENGTH * 8;
/** Less than the second that the ground expects, because a tick can come late. */
const IDLE_PERIOD_MS = 900;
const RETRY_MS = 1000;
/** Half of what an 8-bit count can show. */
const COUNTS_AHEAD = 128;
/** More than the frames of the longest space packet, 65542 octets, and what was queued before it. */
const FRAMES_AHEAD = 64;
/** More than a whole recorder takes, which goes out in one tick, and enough for answers until the connection is closed. */
const CLOSE_AHEAD = 256;
const KEY_FARM = 'farm', KEY_TM = 'tmCounts';

export interface SpaceLinkHost { nowMs(): number; log(text: string): void; sendCadu(cadu: Uint8Array): void }

/** One store can serve several craft, and security associations name their spacecraft. */
class LinkStore implements KeyValueStore {
  private fails = false;
  private readonly kv: KeyValueStore;
  private readonly prefix: string;
  private readonly log: (text: string) => void;
  constructor(kv: KeyValueStore, scid: number, log: (text: string) => void) { this.kv = kv; this.prefix = linkPrefix(scid); this.log = log; }

  /** What cannot be read counts as damaged and not as missing. */
  getString(key: string): string | null {
    try { return this.kv.getString(this.prefix + key); } catch (e) {
      this.log(`space link state not read: ${nameOf(e)}`);
      return '';
    }
  }
  putString(key: string, value: string): void {
    try {
      this.kv.putString(this.prefix + key, value);
      this.fails = false;
    } catch (e) {
      if (!this.fails) this.log(`space link state not saved: ${nameOf(e)}`);
      this.fails = true;
      throw e;
    }
  }
}
const nameOf = (e: unknown): string => (e instanceof Error ? e.name : 'error');

/**
 * The craft's end of the space link: space packets into CADUs, and CLTUs into commands. FARM-1, frame counts, keys and
 * security counters outlive a connection and, through the store, a restart.
 */
export class SpaceLink {
  private readonly config: SpaceLinkConfig;
  private readonly host: SpaceLinkHost;
  private readonly store: LinkStore;
  readonly security: LinkSecurity;
  private readonly farm: Farm1;
  private farmSaved: string;
  private readonly segments = new TcReassembler();
  private readonly channel: TmChannel;

  /** VC of the frame being built, for the choice of its control word. */
  private building: number = Vc.IDLE;
  private lastWasFsr = true;
  private reportedClcw: Uint8Array | null = null;
  private reportedFsr: Uint8Array | null = null;
  private lastFrameAt = 0;
  private transmitting = true;
  /** Channels whose silence is already in the log. */
  private readonly silent = new Set<number>();
  /** Counts frames of all channels. */
  framesSent = 0;
  /**
   * Numbers cannot be stored and those of a channel run out, on a craft without `link_reset`. The connection has to end
   * while the rest still lasts for answers, so that the next one uses plain packets.
   */
  runningOut = false;
  /** Until [framesSent] gets here, the stored counts are ahead of the used ones. */
  private countsReach = 0;
  private countsFailedAt: number | null = null;
  /** Time that one frame takes at a slow rate, or null when frames leave as soon as they are full. */
  private frameMs: number | null = null;
  /** When a slow transmitter has sent its frame. */
  private lineFreeAt = 0;
  /** Channels that a slow transmitter serves before their next frame is full. */
  private readonly due = new Set<number>();
  /** Whether the recorder or pictures went last. */
  private lastBulk: number = Vc.IMAGES;

  constructor(config: SpaceLinkConfig, kv: KeyValueStore, host: SpaceLinkHost) {
    if (!Number.isInteger(config.scid) || config.scid < 0 || config.scid > 1023) throw new RangeError(`spacecraft ID ${config.scid}`);
    this.config = config;
    this.host = host;
    this.store = new LinkStore(kv, config.scid, (t) => host.log(t));
    this.security = new LinkSecurity(config.scid, this.store, config.keys ?? trainingKeys(config.scid));
    if (this.security.blocked) {
      const why = this.security.damaged ? 'the saved state is damaged' : 'the saved numbers belong to other keys';
      host.log(`link security: ${why}, ${config.allowReset ? 'nothing is sent or accepted until link_reset' : 'the space link is not offered and packets are plain'}`);
    }
    const f = this.saved(KEY_FARM, 3);
    this.farm = f && f[1] < 2 ? new Farm1({ vr: f[0], lockout: f[1] === 1, farmB: f[2] }) : new Farm1();
    this.farmSaved = this.farmState();
    this.channel = new TmChannel(config.scid, () => this.controlWord(), {
      headerLength: () => TM_SECURITY_HEADER,
      trailerLength: () => MAC_BYTES,
      protect: (vc, header, data) => {
        const p = this.security.applyTm(header, data);
        if (!p) throw new Error(`no security association for virtual channel ${vc}`);
        return p;
      },
    });
    const n = this.saved(KEY_TM, 6);
    if (n) this.channel.restore({ master: n[0], virtual: { [Vc.LIVE]: n[1], [Vc.PLAYBACK]: n[2], [Vc.IMAGES]: n[3], [Vc.IDLE]: n[4] }, idlePackets: n[5] });
  }

  /**
   * Why the craft must not offer the link in its next hello, or null when it may. SAFE has to come through, so a craft
   * that nobody can reset over the connection asks for plain packets as soon as its state is damaged or not stored. To
   * find out it stores the numbers of the first frames now: a store can be full although it could be read.
   */
  withheld(): 'damaged' | 'not-stored' | null {
    if (this.config.allowReset) return null;
    if (!this.security.safeChannelWorks()) return 'damaged';
    return this.security.reserveNow([Vc.LIVE, Vc.PLAYBACK, Vc.IMAGES], CLOSE_AHEAD) ? null : 'not-stored';
  }

  // ---------------- downlink ----------------

  /**
   * Queues a packet; frames that are full go out, at a slow rate by turns. [urgent] matters at a slow rate only: the
   * packet does not wait for its frame to be full. Without a working security association nothing may be sent.
   */
  send(vc: number, packet: Uint8Array, urgent = false): void {
    const atMost = Math.floor(packet.length / 1000) + 2;
    if (this.usable(vc, atMost)) {
      this.silent.delete(vc);
      if (this.slow) {
        this.channel.queue(vc, packet);
        if (urgent) this.due.add(vc);
      } else this.emit(vc, () => this.channel.send(vc, packet), atMost);
    } else if (!this.silent.has(vc)) {
      this.silent.add(vc);
      this.host.log(`virtual channel ${vc} has no working security association, or its numbers cannot be stored: its packets are dropped`);
    }
  }

  /** Whether packets on [vc] can leave now. */
  ready(vc: number): boolean { return this.usable(vc); }
  /** Sends the frame that is not full yet. At a slow rate it goes when it is its turn. */
  flush(vc: number): void {
    if (!this.usable(vc)) return;
    if (!this.slow) this.emit(vc, () => this.channel.flush(vc));
    else if (this.waiting(vc)) this.due.add(vc);
  }

  /**
   * [bps] for a transmitter so slow that a frame takes longer than a tick: frames then leave one at a time and back to
   * back, each when the one before it is through. With null they leave as soon as they are full.
   */
  setSlowRate(bps: number | null): void {
    const frameMs = bps === null ? null : (FRAME_BITS * 1000) / bps;
    if (frameMs === this.frameMs) return;
    this.frameMs = frameMs;
    if (frameMs === null) this.release();
    else if (this.waiting(Vc.LIVE)) this.due.add(Vc.LIVE); // the answer to the command that chose the rate
  }
  /** Whether frames wait for their turn. Out of contact there is no transmission to wait for. */
  get slow(): boolean { return this.frameMs !== null && this.transmitting; }
  waiting(vc: number): boolean { return this.channel.waiting(vc) > 0; }
  hasFrame(vc: number): boolean { return this.channel.hasFrame(vc); }

  /** What waited for a slow transmitter. */
  private release(): void {
    this.due.clear();
    for (const vc of PACKET_VCS) {
      const atMost = Math.floor(this.channel.waiting(vc) / 1000) + 2;
      if (this.waiting(vc) && this.usable(vc, atMost)) this.emit(vc, () => this.channel.flush(vc), atMost);
    }
  }

  private sendInTurn(frameMs: number): void {
    const now = this.host.nowMs();
    if (this.lineFreeAt < now - frameMs) this.lineFreeAt = now; // a gap gives no transmit credit
    for (; this.lineFreeAt <= now; this.lineFreeAt += frameMs) {
      const vc = this.nextInTurn();
      if (vc === null) { this.idle(); continue; }
      this.emit(vc, () => [this.channel.take(vc)]);
      if (vc !== Vc.LIVE) this.lastBulk = vc;
      if (!this.waiting(vc)) this.due.delete(vc);
    }
  }

  /**
   * Full frames and those that are due go first: live telemetry, then the recorder and pictures by turns. Otherwise a
   * live frame goes with what there is, so that telemetry is not older than it has to be. Null is an idle frame.
   */
  private nextInTurn(): number | null {
    const bulk = this.lastBulk === Vc.PLAYBACK ? [Vc.IMAGES, Vc.PLAYBACK] : [Vc.PLAYBACK, Vc.IMAGES];
    const usable = [Vc.LIVE, ...bulk].filter((vc) => this.usable(vc)), newFsr = !same(this.security.fsr(), this.reportedFsr);
    if (newFsr && !usable.includes(Vc.LIVE)) return null; // only an idle frame can carry the report then
    const ready = usable.find((vc) => this.hasFrame(vc) || (this.due.has(vc) && this.waiting(vc)));
    if (ready !== undefined) return ready;
    if (usable.includes(Vc.LIVE) && (this.waiting(Vc.LIVE) || newFsr)) return Vc.LIVE;
    return usable.find((vc) => this.waiting(vc)) ?? null;
  }

  /** Call when it is known whether the transmitter is on, before the packets of a tick. */
  transmitter(on: boolean): void {
    if (this.transmitting === on) return;
    this.transmitting = on;
    this.due.clear();
    this.lineFreeAt = this.host.nowMs();
    if (on) this.reportAgain();
    else this.channel.drop();
  }

  /** Images are flushed by whoever sends them. */
  endOfTick(): void {
    if (this.slow) return this.sendInTurn(this.frameMs!);
    this.flush(Vc.LIVE);
    this.flush(Vc.PLAYBACK);
    if (!this.transmitting) return;
    if (!same(this.clcw(), this.reportedClcw)) this.idle();
    if (!same(this.security.fsr(), this.reportedFsr)) {
      if (this.usable(Vc.LIVE)) this.emit(Vc.LIVE, () => this.channel.flush(Vc.LIVE, true));
      else this.idle();
    }
    if (this.host.nowMs() - this.lastFrameAt >= IDLE_PERIOD_MS) this.idle();
  }

  /** A connection begins to use frames. */
  open(): void { this.transmitting = true; this.runningOut = false; this.reportAgain(); }

  /** The connection is gone and parts of packets with it. All states and numbers stay. */
  close(): void {
    this.channel.drop();
    this.due.clear();
    this.segments.clear();
    this.runningOut = false;
    if (this.countsReach > this.framesSent) this.saveCounts(0);
    this.saveFarm();
    this.security.close();
  }

  private reportAgain(): void { this.reportedClcw = this.reportedFsr = null; }
  private idle(): void { this.emit(Vc.IDLE, () => [this.channel.idle()]); }

  /** [atMost]: no more frames than this come out. */
  private emit(vc: number, frames: () => Uint8Array[], atMost = 2): void {
    this.building = vc;
    if (this.framesSent + atMost > this.countsReach) this.saveCounts(COUNTS_AHEAD);
    for (const f of frames()) {
      this.framesSent++;
      this.lastFrameAt = this.host.nowMs();
      this.host.sendCadu(encodeCadu(f));
    }
  }

  /** A working association, and frame numbers on disk: for the longest packet, or while [runningOut] for [atMost] frames. */
  private usable(vc: number, atMost = 2): boolean {
    if (this.config.allowReset) return this.security.canSend(vc, FRAMES_AHEAD);
    if (this.security.canSend(vc, CLOSE_AHEAD)) return true;
    if (this.security.hasSender(vc)) this.runningOut = true;
    return this.security.canSend(vc, atMost);
  }

  private clcw(): Uint8Array { return encodeClcw(this.farm.report(Vc.LIVE)); }

  /** CLCW and frame security report by turns on VC 0, whichever is new first. Other channels carry the CLCW. */
  private controlWord(): Uint8Array {
    const clcw = this.clcw(), fsr = this.security.fsr();
    const newClcw = !same(clcw, this.reportedClcw), newFsr = !same(fsr, this.reportedFsr);
    const live = this.building === Vc.LIVE;
    const carriesFsr = live || (this.building === Vc.IDLE && !this.usable(Vc.LIVE));
    const sendFsr = carriesFsr && (newClcw !== newFsr ? newFsr : !this.lastWasFsr);
    if (live || sendFsr || !this.usable(Vc.LIVE)) this.lastWasFsr = sendFsr;
    if (sendFsr) this.reportedFsr = fsr;
    else this.reportedClcw = clcw;
    return sendFsr ? fsr : clcw;
  }

  /**
   * Each write goes through to the disk, so the counts are stored [ahead] frames before they are used. After a restart
   * without [close] they jump, and never repeat what was just sent.
   */
  private saveCounts(ahead: number): void {
    const now = this.host.nowMs();
    if (this.countsFailedAt !== null && now - this.countsFailedAt < RETRY_MS) return;
    const n = this.channel.snapshot();
    const counts = [n.master, ...[Vc.LIVE, Vc.PLAYBACK, Vc.IMAGES, Vc.IDLE].map((vc) => n.virtual[vc])].map((c) => (c + ahead) & 0xff);
    if (this.save(KEY_TM, [...counts, (n.idlePackets + ahead) & 0x3fff].join(':'))) {
      this.countsReach = this.framesSent + ahead;
      this.countsFailedAt = null;
    } else this.countsFailedAt = now;
  }

  private farmState(): string { return `${this.farm.vr}:${this.farm.lockout ? 1 : 0}:${this.farm.farmB}`; }

  /** FARM-1 also moves for frames that anybody can send, so it is stored with authentic ones and at the end of a connection. */
  private saveFarm(): void {
    const now = this.farmState();
    if (now !== this.farmSaved && this.save(KEY_FARM, now)) this.farmSaved = now;
  }

  /** The store logs a failure; frame counts and FARM-1 go on without it, because the ground can set them right. */
  private save(key: string, value: string): boolean {
    // Without the state of link security beside them these values look like a damaged state after a restart.
    if (!this.security.stored && !this.security.save()) return false;
    try { this.store.putString(key, value); return true; } catch { return false; }
  }

  /** [size] numbers of a stored list. A damaged one is as good as none: the ground sets both right. */
  private saved(key: string, size: number): number[] | null {
    const text = this.store.getString(key);
    if (text === null) return null;
    const parts = text.split(':'), n = parts.map(Number);
    if (n.length === size && parts.every((p) => /^\d{1,5}$/.test(p)) && n.every((v, i) => v <= (i < 5 ? 0xff : 0x3fff))) return n;
    this.host.log(`space link: the saved ${key} is damaged, starting from zero`);
    return null;
  }

  // ---------------- uplink ----------------

  receive(cltu: Uint8Array): Uplinked {
    const decoded = decodeCltu(cltu);
    if (!decoded) return this.ignored('no CLTU');
    let frame: TcFrame;
    try {
      frame = decodeTcFrame(decoded.data, this.config.scid, () => ({ header: TC_SECURITY_HEADER, trailer: MAC_BYTES }), [COMMANDS, EXPEDITED]);
    } catch (e) {
      if (e instanceof TcRejected) return this.ignored(`TC frame invalid: ${e.reason}`);
      throw e;
    }
    if (!this.passes(frame)) return NOTHING;
    // FARM-1 comes first (232.0 6.5.1): a forged frame can move it, but its data stops here.
    const { mapId } = frame.segment!;
    const checked = this.security.processTc(frame.octets);
    if (checked.status !== 'ok') {
      // A frame in sequence is lost for good, so what it was a part of cannot be completed.
      if (!frame.bypass) this.segments.discard(frame.vcid, mapId);
      return this.ignored(`TC frame refused by link security: ${checked.status}, SPI ${checked.spi}`);
    }
    if (frame.vcid === COMMANDS) this.saveFarm();
    return { ...this.deliver(frame, checked), authenticated: true };
  }

  /** The data of a frame that link security accepted. */
  private deliver(frame: TcFrame, checked: TcResult): Uplinked {
    const { flags, mapId } = frame.segment!;
    const unit = this.segments.accept(frame.vcid, mapId, flags, checked.data!);
    if (!unit) return NOTHING;
    if (!checked.stored) this.host.log('the number of a TC frame could not be stored: only SAFE is carried out');
    if (mapId === COMMAND_MAP) return { ...NOTHING, packets: split(unit), safeOnly: !checked.stored, expedited: frame.vcid === EXPEDITED };
    if (!checked.stored) { this.security.refused(checked); return NOTHING; }
    if (frame.vcid !== COMMANDS || mapId !== SECURITY_MAP) return this.ignored(`nothing listens on VC ${frame.vcid} MAP ${mapId}`);
    // Each PDU is the data of one space packet on this MAP (355.1 section 4.2.1.1).
    const securityReplies = split(unit).flatMap((packet) => {
      const pdu = securityPdu(packet);
      if (!pdu) {
        this.host.log(`no command packet with APID ${Apid.SECURITY_REPLY} on MAP ${SECURITY_MAP}`);
        return [];
      }
      const replies = this.security.handle(pdu);
      if (this.security.lastRefusal) this.host.log(`security procedure refused: ${this.security.lastRefusal}`);
      return replies;
    });
    return { ...NOTHING, securityReplies };
  }

  private ignored(why: string): Uplinked { this.host.log(why); return NOTHING; }

  /** FARM-1 on VC 0; VC 1 has no COP and takes only Type-BD. True when the frame data goes on to security. */
  private passes(frame: TcFrame): boolean {
    if (frame.vcid === EXPEDITED) {
      if (frame.bypass && !frame.control) return true;
      this.host.log(`VC ${EXPEDITED} takes only Type-BD frames`);
      return false;
    }
    const command = frame.control ? decodeControl(frame.data) : null;
    if (frame.control && !command) { this.host.log('unknown control command'); return false; } // event E9
    const wasLocked = this.farm.lockout;
    let accepted = false;
    if (command) this.farm.control(command);
    else accepted = frame.bypass ? this.farm.typeBd() : this.farm.typeAd(frame.sequence);
    if (this.farm.lockout !== wasLocked) this.host.log(wasLocked ? 'FARM-1 unlocked' : 'FARM-1 lockout');
    return accepted;
  }

  // ---------------- simulator only ----------------

  /**
   * First associations again, with new keys, for when one side lost its state. Returns the first TC number that the
   * craft now takes on each uplink SPI. Throws with the reason when nothing was changed.
   */
  reset(keys: () => KeyFile, tcNumbersFrom: Record<number, number>): Record<number, number> {
    if (!this.config.allowReset) throw new Error('not allowed on this craft');
    this.security.reset(keys(), tcNumbersFrom);
    this.segments.clear();
    return this.security.nextTcNumbers();
  }
}

const same = (a: Uint8Array, b: Uint8Array | null): boolean => b !== null && equalBytes(a, b);

/** The PDU of a whole, unsegmented command packet without a secondary header. */
function securityPdu(p: Uint8Array): Uint8Array | null {
  const whole = p.length >= 7 && uint(p, 0, 2) === (0x1000 | Apid.SECURITY_REPLY) && p[2] >>> 6 === 3 && uint(p, 4, 2) + 7 === p.length;
  return whole ? p.slice(6) : null;
}

/** A segment data unit may hold several whole packets (232.0 4.3.1). The packet decoder refuses what is left of a bad one. */
function split(unit: Uint8Array): Uint8Array[] {
  const out: Uint8Array[] = [];
  for (let at = 0; at < unit.length;) {
    const end = unit.length - at < 6 ? unit.length : Math.min(unit.length, at + 7 + uint(unit, at + 4, 2));
    out.push(unit.slice(at, end));
    at = end;
  }
  return out;
}
