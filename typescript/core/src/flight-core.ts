import { bytesOf, concat, hexOrNull, Reader, textBytes, toHex, Writer } from './bytes.ts';
import {
  Apid, apidOf, crc32, decodePacket, encodePacket, Equipment, MAX_CHUNK, ModeReason, Opcode, PacketError, Pointing, Reason, SequenceCounters, Stage,
} from './codec.ts';
import type { ChannelReading, Command, Gps, Housekeeping, NetPos, Packet, Sensors } from './codec.ts';
import { TlvType } from './files/pdu.ts';
import type { Tlv } from './files/pdu.ts';
import { SenderEntity } from './files/sender-entity.ts';
import { bytesSource } from './files/sender.ts';
import { KeyFile } from './link/security/keys.ts';
import { FRAME_BITS, SPACE_LINK_VERSION, SpaceLink, Vc } from './link/space-link.ts';
import type { SpaceLinkConfig, SpaceLinkUse } from './link/space-link.ts';
import { GpsState, NetPosState, radioJson } from './providers.ts';
import type {
  AttitudeProvider, BatteryProvider, CameraProvider, CaptureResult, EnvironmentProvider, FlightClock, FlightSink, GpsProvider, ImageStore,
  NetPosProvider, RadioSpec, SensorsProvider, VehicleModel,
} from './providers.ts';
import { Recorder } from './recorder.ts';
import { DEFAULT_POWER, GroundTrack, LinkMode, record, scheduleFromJson, SunModel } from './schedule.ts';
import type { EventKind, LinkModeName, OrbitPosition, PowerSpec, Schedule } from './schedule.ts';
import type { KeyValueStore } from './store.ts';

export const PROTOCOL_VERSION = 2;
export const Policy = { PHYSICAL: 0, SIMULATED: 1, AUTO: 2, OVERRIDE: 3 } as const;
/** Mode values in housekeeping. */
export const Mode = { SAFE: 0, NOMINAL: 1, POWER_SAVE: 2 } as const;
/** Contact values in housekeeping. */
export const Contact = { LOS: 0, AOS: 1, UNKNOWN: 2 } as const;
const Capture = { NONE: 0, RUNNING: 1, DONE: 2, FAILED: 3 } as const;

export const CHANNEL_IDS = ['BATT_SOC', 'BATT_V', 'BATT_I', 'BATT_T', 'EPS_GEN', 'EPS_LOAD', 'SUN_ILLUM'] as const;
const CHANNEL_COUNT = CHANNEL_IDS.length;
/** The first ones have a measured value of a real battery. */
const BATTERY_CHANNELS = 4;
const SUN_CHANNEL = 6;

export const STALE_MS = 5000;
/** Frames recorded during loss of signal, for housekeeping and for sensors each. */
export const RECORDER_MAX = 600;
export const CMD_HISTORY = 256;
/** A capture with no result after this long is abandoned and rejected as a hardware failure. */
export const CAPTURE_TIMEOUT_MS = 10_000;
/** Most chunk ranges in one GET_IMAGE. */
export const MAX_IMAGE_RANGES = 32;
/** Pictures that may wait for the transmitter at once. */
export const MAX_TRANSFERS = 4;
/** 64 KiB, some 60 frames. */
const CHUNKS_AT_ONCE = 16;
/** As much data in PDUs of 1024 octets as [CHUNKS_AT_ONCE] chunks hold. */
const FILE_PDUS_AT_ONCE = CHUNKS_AT_ONCE * 4;
/** CFDP entity ID of the ground; the craft's is its spacecraft ID. */
export const GROUND_ENTITY = 1n;
export const FILES_VERSION = 1;
export const HK_PERIOD_MS = 1000;
export const ATT_PERIOD_MS = 200;
/** At the relay rate: attitude every second at most, and a recorded frame is repeated when no confirmation can still be on its way. */
const RELAY_ATT_PERIOD_MS = 1000, RELAY_RESEND_MS = 8000;
const ATT_PERIOD_MIN_MS = 100, ATT_PERIOD_MAX_MS = 2000;
/** GPS packet period (APID 10), real milliseconds. */
export const GPS_PERIOD_MS = 5000;
export const SIM_STATE_PERIOD_MS = 500;
export const ENG_INTERVAL_DEFAULT_S = 600;
const ENG_INTERVAL_MAX_S = 65_535;
/** Longest stretch of mission time integrated with one sun state when an environment supplies it. */
const ENVIRONMENT_STEP_S = 10;
/** These act on the simulator and not on the spacecraft, so with frames in use they go outside the link. */
const SIMULATOR_OPCODES: readonly number[] = [Opcode.SET_OVERRIDE, Opcode.CLEAR_OVERRIDE, Opcode.SET_GPS, Opcode.SET_FAULT];
const KEY = {
  BOOT: 'bootCount', COMMANDS: 'commandLog', POWER_SAVE: 'powerSave', ENG_INTERVAL: 'engineeringIntervalS', GPS_RECEIVER: 'gpsReceiver',
  GPS_REAL: 'gpsReal', TRANSACTION: 'cfdpTransaction', CAPTURE_TIMES: 'captureTimes',
} as const;

/** Battery rule of the onboard software, in percent of charge as the craft reports it (BATT_SOC). */
export interface LowBatteryRule { safeBelowPct: number; nominalFromPct: number }

/** What the hello says the platform has. */
export interface Capabilities {
  battery: boolean; batteryCurrent: boolean; rotation: boolean; camera: boolean; cameraSizes: string[];
  light: boolean; pressure: boolean; proximity: boolean; accel: boolean; gyro: boolean; mag: boolean; gps: boolean;
}

/** Static description of the platform the core runs on. Sources: 1 physical, 2 simulated. */
/** Assumed: time enough for the answers, and for the ground's next command. */
export const UPLINK_WINDOW_S = 60;
/** Assumed: a picture may keep the transmitter on this long after the last authenticated frame. */
export const UPLINK_LIMIT_S = 1800;

export interface FlightConfig {
  /** "sim" or "phone" (sent in hello). */
  target: string;
  build: string;
  capabilities: Partial<Capabilities>;
  /** Default policy for the BATT_* channels: PHYSICAL (phone) or SIMULATED (sim). */
  batteryDefaultPolicy: number;
  attitudeSource: number;
  sensorsSource: number;
  /** Source per field of the Sensors packet (light, pressure, proximity, accel, gyro, mag); left out sends no per-field block. */
  sensorSources?: number[];
  gpsSource: number;
  /** Spacecraft named in hello. */
  craft?: { id: string; name: string };
  /** Left out, every mode change is up to the ground. */
  lowBattery?: LowBatteryRule;
  /** Radio of a simulated craft. With one, the core also sends `sim_state`, from which the ground works out what the link lets through. */
  radio?: RadioSpec;
  /** Phone make and model for hello, nothing else. */
  device?: { manufacturer: string; model: string };
  /** Transfer frames, coding, COP-1 and link security towards a ground that wants them; left out: plain packets only. */
  link?: SpaceLinkConfig;
  /**
   * How long an authenticated frame received out of contact keeps the transmitter on, in seconds of craft time.
   * Left out, [UPLINK_WINDOW_S].
   */
  uplinkWindowS?: number;
}
const DEFAULTS: FlightConfig = {
  target: 'sim', build: '0.1.0', capabilities: {}, batteryDefaultPolicy: Policy.SIMULATED, attitudeSource: 2, sensorsSource: 2, gpsSource: 1,
};
const NO_CAPABILITIES: Capabilities = {
  battery: false, batteryCurrent: false, rotation: true, camera: true, cameraSizes: ['1280x720'],
  light: false, pressure: false, proximity: false, accel: false, gyro: false, mag: false, gps: false,
};

/** What the host gives the core: time, a way out, storage, and whatever sensors or models the craft has. */
export interface FlightHost {
  clock: FlightClock; sink: FlightSink; store: KeyValueStore; images: ImageStore;
  log?: (text: string) => void;
  camera?: CameraProvider; battery?: BatteryProvider; attitude?: AttitudeProvider; sensors?: SensorsProvider;
  gps?: GpsProvider; netPos?: NetPosProvider; environment?: EnvironmentProvider; vehicle?: VehicleModel;
}

/** The ground's answer to a contact request (or an unasked renewal or release). [atMono] is the craft's clock at receipt. */
export interface ContactInstruction { hold: boolean; holdS: number; atMono: number }

/** A picture on its way down at the radio's bit rate. [next] is the index in [wanted] of the chunk to send next. */
interface ChunkTransfer { commandId: number; imageId: number; data: Uint8Array; crc: number; chunkCount: number; wanted: number[]; next: number }
interface Final { stage: number; payload: Uint8Array }
/** [commandId] is null for a capture that the schedule asked for. */
interface PendingCapture { commandId: number | null; startMono: number }

const STATE_FORMAT = 'klsat.flight/1';
/** A saved [FlightCore], safe to write as JSON. Times are relative to the moment it was saved. */
export type FlightState = ReturnType<FlightCore['save']>;

const NO_BYTES = new Uint8Array(0);
const f32 = (v: number | null | undefined): number => (v == null ? NaN : Math.fround(v));
const clamp = (v: number, from: number, to: number): number => Math.min(Math.max(v, from), to);
const whole = (v: unknown): number | null => (typeof v === 'number' ? Math.trunc(v) : null);
const text = (e: unknown): string => (e instanceof Error ? e.message : String(e));
const nameOf = (e: unknown): string => (e instanceof Error ? e.name : 'error');

/**
 * The shared flight software. Transport neutral: feed it [onText], [onBinary] and [tick]; it writes to the sink. It has
 * no timer of its own and keeps nothing outside this object and the store.
 */
export class FlightCore {
  private readonly config: FlightConfig;
  private readonly host: FlightHost;
  private readonly clock: FlightClock;
  private readonly log: (text: string) => void;
  private readonly vehicle: VehicleModel | null;
  private readonly environment: EnvironmentProvider | null;

  private transfers: ChunkTransfer[] = [];
  /** When the transmitter has finished the chunks sent so far, in monotonic ms. */
  private transmitterFreeAt = 0;
  /** Pictures sent by CFDP. They outlive a connection and are frozen while nothing can be sent. */
  private readonly files: SenderEntity | null;
  /** The ground of this connection answered the hello with `files`. */
  private filesOn = false;
  /** The entity had nothing to send, or could not, at the last look, so the transmitter owes it no time. */
  private filesIdle = true;

  private pending: PendingCapture | null = null;
  /** Results of the camera, taken by [tick] so that nothing changes between ticks. */
  private finished: { capture: PendingCapture; result: CaptureResult }[] = [];

  private readonly sequence = new SequenceCounters();
  private readonly commandLog = new Map<number, Final>();
  private readonly recorder = new Recorder(RECORDER_MAX);
  /** The ground said in its last `paired` that it confirms recorded frames. */
  private playbackAck = false;

  private readonly spaceLink: SpaceLink | null;
  /** The ground of this connection answered the hello with `link`. */
  private framesOn = false;
  private answered = false;
  /** See [connectionToClose]. */
  private closing = false;
  /** Why the last hello did not offer the space link. */
  private linkWithheld: 'damaged' | 'not-stored' | null;
  /** The command being handled came as a plain packet beside the frames, and so does its answer go. */
  private answerPlain = false;
  /** The number of the frame with the command being handled is not on disk. */
  private safeOnly = false;
  /** The recorder waits for a security association, and the log says so. */
  private playbackHeld = false;

  /** An authenticated frame holds the transmitter on until this monotonic time. */
  private uplinkUntil: number | null = null;
  /** A picture on its way keeps the transmitter on up to this monotonic time. */
  private uplinkLimit: number | null = null;

  private instruction: ContactInstruction | null = null;
  private linkToken: unknown = null;
  /** Counts link connections, so a request lost with a dropped link can be sent again. */
  linkCount = 0;
  /** Counts contact passes: every AOS, and the start of a loaded schedule. */
  passId = 0;
  /** When the last command was accepted. */
  lastCommandMono: number | null = null;

  mode: number = Mode.SAFE;
  /** Why the mode last changed. */
  modeReason: number = ModeReason.START;
  /** Seconds between engineering samples while asleep in power save; 0 = none. Kept across restarts. */
  engineeringIntervalS = ENG_INTERVAL_DEFAULT_S;
  contact: number = Contact.AOS;
  sun = 2;
  linkMode: LinkModeName = 'ENGINEERING';
  captureState: number = Capture.NONE;
  bootCount = 0;
  missionId: string | null = null;

  private schedule: Schedule | null = null;
  private t0Mono = 0;
  private missionS = 0;
  private eventIdx = 0;
  private expired = false;
  private lastTick: number | null = null;
  private nextHk = 0;
  private nextAtt = 0;
  private attPeriodMs = ATT_PERIOD_MS;
  private nextGps: number | null = null;
  private nextSimState = -1;
  private simStateLinkUp = true;
  /** What the core last told the receiver. */
  private gpsActive = false;
  /** Ground switches, kept across restarts. */
  gpsReceiverEnabled = true;
  gpsRealCoordinates = false;
  private power: PowerSpec = DEFAULT_POWER;
  private socWh = (DEFAULT_POWER.initialSocPct * DEFAULT_POWER.capacityWh) / 100;
  private genW = 0;
  private loadW = 0;
  /** The charge fell below the lower limit and has not reached the upper one since. */
  private batteryLow = false;

  /** Last measured values of the battery channels. */
  private readonly physical = Array.from({ length: BATTERY_CHANNELS }, () => ({ value: NaN, at: 0 }));
  private readonly basePolicy: number[];
  private readonly overrides = new Map<number, { value: number; until: number }>();

  constructor(config: Partial<FlightConfig>, host: FlightHost) {
    this.config = { ...DEFAULTS, ...config };
    this.host = host;
    this.clock = host.clock;
    this.log = host.log ?? ((): void => {});
    this.vehicle = host.vehicle ?? null;
    this.environment = host.environment ?? null;
    if (this.vehicle && !this.environment) throw new Error('a vehicle model needs an environment');
    const { lowBattery: rule, link } = this.config;
    if (rule && !(rule.safeBelowPct >= 0 && rule.safeBelowPct <= rule.nominalFromPct && rule.nominalFromPct <= 100)) {
      throw new RangeError('low battery limits must satisfy 0 <= safeBelowPct <= nominalFromPct <= 100');
    }
    this.basePolicy = CHANNEL_IDS.map((_, i) => (i < BATTERY_CHANNELS ? this.config.batteryDefaultPolicy : Policy.SIMULATED));
    this.files = link ? new SenderEntity(BigInt(link.scid), () => this.nextTransactionNumber()) : null;
    this.spaceLink = link
      ? new SpaceLink(link, host.store, { nowMs: () => this.clock.monoMs(), log: this.log, sendCadu: (cadu) => host.sink.sendBinary(cadu) })
      : null;
    this.linkWithheld = this.spaceLink?.withheld() ?? null;

    this.bootCount = ((this.storedInt(KEY.BOOT) ?? 0) + 1) & 0xffff;
    this.store(KEY.BOOT, String(this.bootCount));
    this.readCommands(host.store.getString(KEY.COMMANDS) ?? '');
    this.engineeringIntervalS = clamp(this.storedInt(KEY.ENG_INTERVAL) ?? ENG_INTERVAL_DEFAULT_S, 0, ENG_INTERVAL_MAX_S);
    if (host.store.getString(KEY.POWER_SAVE) === '1') this.mode = Mode.POWER_SAVE;
    this.gpsReceiverEnabled = host.store.getString(KEY.GPS_RECEIVER) !== '0';
    this.gpsRealCoordinates = host.store.getString(KEY.GPS_REAL) === '1';
    this.refreshModel();
  }

  private storedInt(key: string): number | null {
    const v = this.host.store.getString(key);
    return v !== null && /^-?\d{1,15}$/.test(v) ? Number(v) : null;
  }

  // ---------------- connection ----------------

  /** For the status display of a host. */
  get spaceLinkUse(): SpaceLinkUse {
    if (!this.spaceLink) return 'off';
    if (this.framesOn) return 'in-use';
    return this.linkWithheld ?? (this.answered ? 'declined' : 'waiting');
  }
  private get frames(): SpaceLink | null { return this.framesOn ? this.spaceLink : null; }

  get linkConnected(): boolean { return this.linkToken !== null; }
  /** The host reports its connection here; [token] identifies it, so a late close of an old one is ignored. */
  linkOpened(token: unknown): void { this.linkToken = token; this.linkCount++; this.dropLink(); }
  linkClosed(token: unknown): void {
    if (this.linkToken !== token) return;
    this.linkToken = null;
    this.dropLink();
  }
  /** Chunks on their way end without a final answer, so the same command can run again: nobody got the rest. */
  private dropLink(): void {
    this.transfers = [];
    this.files?.freeze(this.clock.monoMs());
    this.frames?.close();
    this.filesOn = this.framesOn = this.answered = this.closing = false;
    this.filesIdle = true;
  }

  /**
   * The connection that the host must close, by its token, or null. The numbers of the space link run out and cannot be
   * stored, and only a new hello can go back to plain packets. Ask for it after each tick.
   */
  get connectionToClose(): unknown { return this.closing ? this.linkToken : null; }
  takeInstruction(): ContactInstruction | null {
    const i = this.instruction;
    this.instruction = null;
    return i;
  }

  private sendText(message: object): void { this.host.sink.sendText(JSON.stringify(message)); }
  sendContactRequest(): void { this.sendText({ type: 'contact_request', missionId: this.missionId ?? '' }); }
  /** Tell the ground the craft is going to sleep; [wakeInS] is the time to the wake before the next contact, when known. */
  sendSleepNotice(reason: string, wakeInS: number | null, radioOff: boolean): void {
    this.sendText({ type: 'sleep_notice', reason, radioOff, wakeInS: wakeInS ?? undefined });
  }

  /** True while a capture runs, recorded frames still wait for playback over an open link, or the host has unsent bytes. */
  get busy(): boolean {
    if (!this.linkConnected) return false;
    if (this.captureState === Capture.RUNNING || (this.host.sink.backlog?.() ?? 0) > 0) return true;
    return this.linkUp && (this.picturesRunning || (!this.recorder.isEmpty && !this.playbackHeld));
  }

  /** The space link for the hello. The host asks for it, and the craft withholds it while SAFE could be lost in it. */
  private linkOffer(): object {
    const link = this.config.link;
    if (!link || !this.spaceLink) return {};
    const before = this.linkWithheld;
    this.linkWithheld = this.spaceLink.withheld();
    if (this.linkWithheld !== before) this.log(`space link: ${this.linkWithheld ? `not offered, ${this.linkWithheld}` : 'offered again'}`);
    if (this.linkWithheld) return {};
    return { link: { version: SPACE_LINK_VERSION, scid: link.scid, listensAlways: true }, files: { version: FILES_VERSION, entity: link.scid } };
  }

  /** hello control message for this platform. */
  helloJson(): string {
    const { target, build, capabilities, device, craft, radio, attitudeSource } = this.config;
    return JSON.stringify({
      type: 'hello', protocol: PROTOCOL_VERSION, target, build,
      capabilities: {
        ...NO_CAPABILITIES, ...capabilities, imageRanges: true, pointing: this.vehicle?.canPoint === true,
        equipment: (this.vehicle?.equipment ?? []).flatMap((setting, i) => (setting === Equipment.NOT_FITTED ? [] : [i + 1])),
        ...this.linkOffer(),
      },
      device,
      craft: craft && { id: craft.id, name: craft.name, attitudeReference: attitudeSource === 2 ? 'inertial' : 'bench', radio: radio && radioJson(radio) },
    });
  }
  /** Call after every (re)connect. */
  sendHello(): void { this.host.sink.sendText(this.helloJson()); this.sendSimState(this.clock.monoMs()); }

  /**
   * Where the simulated craft really is and how it is turned, for the ground's radio model. It stands in for physics, not
   * for a transmission, so it is sent in and out of contact and the ground must not show it to operators.
   */
  private sendSimState(now: number): void {
    this.nextSimState = now + SIM_STATE_PERIOD_MS;
    if (!this.config.radio) return;
    const utcMs = this.missionUtcMs(), state = this.environment?.simState?.(utcMs);
    if (!state) return;
    this.sendText({
      type: 'sim_state', utcMs, rate: this.schedule?.rate ?? 1, linkMode: this.linkMode, transmitting: this.linkUp,
      rKm: state.rKm, vKmS: state.vKmS, q: state.q, downlinkBitRateBps: this.chosenBps,
    });
  }

  // ---------------- settings and status of the host ----------------

  get recorderDepth(): number { return this.recorder.housekeepingDepth; }
  get attitudePeriodMs(): number { return this.attPeriodMs; }
  /** Attitude packet period, clamped to 100..2000 ms; 0 turns the attitude stream off. */
  setAttitudePeriodMs(ms: number): void {
    this.attPeriodMs = ms === 0 ? 0 : clamp(ms, ATT_PERIOD_MIN_MS, ATT_PERIOD_MAX_MS);
    // A shorter period takes effect within one new period, not after the old, longer wait.
    if (this.attPeriodMs && this.lastTick !== null) this.nextAtt = Math.min(this.nextAtt, this.lastTick + this.attPeriodMs);
  }
  /** Set the base policy of a channel: PHYSICAL, SIMULATED or AUTO. */
  setPolicy(channel: number, policy: number): void {
    if (!(channel in CHANNEL_IDS) || ![0, 1, 2].includes(policy)) throw new RangeError(`channel ${channel}, policy ${policy}`);
    this.basePolicy[channel] = policy;
  }
  /** Mission time in seconds as in housekeeping, 0 without a schedule. */
  get missionElapsedS(): number { return this.schedule ? Math.trunc(this.missionS) : 0; }
  /** Modeled state of charge, percent. */
  get modeledSocPct(): number { return this.vehicle?.socPct ?? (this.socWh / this.power.capacityWh) * 100; }
  /** Mission time as UTC: the schedule's clock at its rate, or the real clock without a schedule. It keeps running after the schedule expires. */
  missionUtcMs(): number {
    const s = this.schedule;
    return s ? s.startUtcMs + Math.trunc((this.clock.monoMs() - this.t0Mono) * s.rate) : this.clock.utcMs();
  }

  // ---------------- save and restore ----------------

  /**
   * The state to go on from later in a new core, with [restore]. Nothing changes here.
   *
   * What belongs to a connection is left out: pictures on their way, the space link and an unread contact instruction. So
   * are a capture that is running and readings of real hardware. Pictures, link keys and the numbers of the space link stay
   * in the stores of the host: encryption numbers must never go back, not even when the run does.
   */
  save() {
    const now = this.clock.monoMs(), since = (t: number): number => t - now;
    const {
      bootCount, passId, mode, modeReason, engineeringIntervalS, contact, sun, linkMode, missionId, missionS, eventIdx, expired, attPeriodMs, simStateLinkUp,
      gpsReceiverEnabled, gpsRealCoordinates, power, socWh, genW, loadW, batteryLow, playbackAck, schedule: s,
    } = this;
    return {
      format: STATE_FORMAT, craft: this.config.craft?.id ?? null, utcMs: this.clock.utcMs(),
      plain: {
        bootCount, passId, mode, modeReason, engineeringIntervalS, contact, sun, linkMode, missionId, missionS, eventIdx, expired, attPeriodMs, simStateLinkUp,
        gpsReceiverEnabled, gpsRealCoordinates, power, socWh, genW, loadW, batteryLow, playbackAck,
        captureState: this.captureState === Capture.RUNNING ? Capture.FAILED : this.captureState,
      },
      times: {
        t0Mono: since(this.t0Mono), nextHk: since(this.nextHk), nextAtt: since(this.nextAtt), nextSimState: since(this.nextSimState),
        lastTick: this.lastTick === null ? null : since(this.lastTick), nextGps: this.nextGps === null ? null : since(this.nextGps),
        lastCommandMono: this.lastCommandMono === null ? null : since(this.lastCommandMono),
        uplinkUntil: this.uplinkUntil === null ? null : since(this.uplinkUntil),
        uplinkLimit: this.uplinkLimit === null ? null : since(this.uplinkLimit),
      },
      schedule: s && { ...s, track: s.track && { stepS: s.track.stepS, samples: s.track.samples } },
      policies: [...this.basePolicy],
      overrides: [...this.overrides].map(([channel, o]) => ({ channel, value: o.value, until: since(o.until) })),
      commands: this.commandLines(), sequence: this.sequence.save(), recorder: this.recorder.save(),
      transaction: this.storedInt(KEY.TRANSACTION) ?? 0,
    };
  }

  /**
   * Go on from [state], saved by a core with the same configuration. For a new core, before its first connection and tick.
   * Restore the vehicle model first. The mission goes on where it was; the time between does not count. Without a schedule
   * mission time is the real clock, so there the craft moves to the present.
   */
  restore(state: FlightState): void {
    if (this.lastTick !== null || this.linkConnected) throw new Error('only a new flight core can take a saved state');
    if (state.format !== STATE_FORMAT) throw new Error(`unknown saved state ${state.format}`);
    const craft = this.config.craft?.id ?? null;
    if (state.craft !== craft) throw new Error(`the saved craft is ${state.craft ?? 'none'}, not ${craft ?? 'none'}`);
    const now = this.clock.monoMs(), at = (t: number | null): number | null => (t === null ? null : t + now);
    const { t0Mono, nextHk, nextAtt, nextSimState, lastTick, nextGps, lastCommandMono } = state.times, s = state.schedule;
    Object.assign(this, state.plain, {
      t0Mono: t0Mono + now, nextHk: nextHk + now, nextAtt: nextAtt + now, nextSimState: nextSimState + now,
      lastTick: at(lastTick), nextGps: at(nextGps), lastCommandMono: at(lastCommandMono),
      uplinkUntil: at(state.times.uplinkUntil ?? null), // left out by an older save
      uplinkLimit: at(state.times.uplinkLimit ?? null),
    });
    this.schedule = s && { ...s, track: s.track && GroundTrack.fromJson(s.track) };
    state.policies.forEach((p, i) => { this.basePolicy[i] = p; });
    this.overrides.clear();
    for (const o of state.overrides) this.overrides.set(o.channel, { value: o.value, until: o.until + now });
    this.commandLog.clear();
    this.readCommands(state.commands);
    this.sequence.restore(state.sequence);
    this.recorder.restore(state.recorder);

    this.store(KEY.BOOT, String(this.bootCount));
    this.store(KEY.COMMANDS, state.commands);
    this.store(KEY.ENG_INTERVAL, String(this.engineeringIntervalS));
    this.store(KEY.POWER_SAVE, this.mode === Mode.POWER_SAVE ? '1' : '0');
    this.store(KEY.GPS_RECEIVER, this.gpsReceiverEnabled ? '1' : '0');
    this.store(KEY.GPS_REAL, this.gpsRealCoordinates ? '1' : '0');
    // Like the numbers of the link, this one never goes back.
    if (state.transaction > (this.storedInt(KEY.TRANSACTION) ?? 0)) this.store(KEY.TRANSACTION, String(state.transaction));

    const utcMs = this.clock.utcMs();
    if (!s && lastTick !== null && utcMs !== state.utcMs) this.vehicle?.moveTo(utcMs + lastTick);
  }

  private commandLines(): string { return [...this.commandLog].map(([k, f]) => `${k}:${f.stage}:${toHex(f.payload)}`).join('\n'); }
  private readCommands(lines: string): void {
    for (const line of lines.split('\n')) {
      const m = /^(\d+):(\d+):([0-9a-f]*)$/.exec(line), payload = m && hexOrNull(m[3]);
      if (m && payload) this.commandLog.set(Number(m[1]), { stage: Number(m[2]), payload });
    }
  }

  // ---------------- input ----------------

  onText(json: string): void {
    try {
      const o = record(JSON.parse(json));
      if (o) this.onControl(o);
    } catch (e) { this.log(`bad control message: ${text(e)}`); }
  }

  private onControl(o: Record<string, unknown>): void {
    switch (o.type) {
      case 'paired':
        this.missionId = typeof o.missionId === 'string' ? o.missionId : null;
        this.playbackAck = o.playbackAck === true;
        this.answered = true;
        if (this.spaceLink && !this.linkWithheld && !this.framesOn && whole(o.link) === SPACE_LINK_VERSION) {
          this.framesOn = true;
          this.spaceLink.open();
          this.log('space link: frames in use');
        }
        this.filesOn = this.framesOn && whole(o.files) === FILES_VERSION;
        return;
      case 'link_reset':
        return this.spaceLink ? this.resetLink(this.spaceLink, o) : this.log('ignored control link_reset');
      case 'playback_ack': {
        const apid = whole(o.apid);
        if (apid !== Apid.HOUSEKEEPING && apid !== Apid.SENSORS) return this.log(`ignored playback_ack for APID ${apid}`);
        if (!Array.isArray(o.seqs)) return this.log('ignored playback_ack without seqs');
        for (const c of o.seqs) if (typeof c === 'number') this.recorder.confirm(apid, Math.trunc(c));
        return;
      }
      case 'schedule': return this.applySchedule(scheduleFromJson(o));
      case 'contact_instruction':
        if (o.action !== 'HOLD' && o.action !== 'RELEASE') return this.log(`ignored contact instruction ${String(o.action)}`);
        this.instruction = { hold: o.action === 'HOLD', holdS: whole(o.holdS) ?? 0, atMono: this.clock.monoMs() };
        return;
      default: this.log(`ignored control ${String(o.type)}`);
    }
  }

  onBinary(bytes: Uint8Array): void {
    if (this.frames) return this.onFramedLink(this.frames, bytes);
    const p = this.decoded(bytes);
    if (p?.kind === 'command') this.handleCommand(p);
  }
  private decoded(bytes: Uint8Array, quiet = false): Packet | null {
    try { return decodePacket(bytes).packet; } catch (e) {
      if (!(e instanceof PacketError)) throw e;
      if (!quiet) this.log(`rejected packet: ${e.message}`);
      return null;
    }
  }

  /** A CLTU, or beside the link a plain packet with a command for the simulator. Neither can be taken for the other. */
  private onFramedLink(link: SpaceLink, bytes: Uint8Array): void {
    const plain = this.decoded(bytes, true);
    if (plain?.kind === 'command') {
      if (!SIMULATOR_OPCODES.includes(plain.opcode)) return this.log(`ignored plain command, opcode ${plain.opcode}: frames are in use`);
      this.answerPlain = true;
      try { this.handleCommand(plain); } finally { this.answerPlain = false; }
      return;
    }
    const up = link.receive(bytes);
    if (up.authenticated) this.heard();
    for (const raw of up.packets) {
      const p = this.decoded(raw);
      this.safeOnly = up.safeOnly;
      try {
        if (p?.kind === 'command') this.handleCommand(p);
        else if (p?.kind === 'filePdu' && p.fromGround && !up.safeOnly && !up.expedited) this.receiveFilePdu(p.pdu);
      } finally { this.safeOnly = false; }
    }
    for (const pdu of up.securityReplies) this.send({ kind: 'linkSecurityReply', utcMs: this.clock.utcMs(), playback: false, pdu });
  }

  /** An authenticated frame arrived. Out of contact the transmitter comes on for it, before anything it holds is done. */
  private heard(): void {
    if (this.linkMode !== 'MISSION' || this.contact === Contact.AOS) return;
    const now = this.clock.monoMs(), was = this.linkUp;
    this.uplinkUntil = now + (this.config.uplinkWindowS ?? UPLINK_WINDOW_S) * 1000;
    this.uplinkLimit = now + UPLINK_LIMIT_S * 1000;
    this.frames?.transmitter(true);
    // The ground learns that the transmitter is on before it gets the answers.
    if (!was) { this.simStateLinkUp = true; this.sendSimState(now); }
  }

  /** The window starts again while a picture is on its way: the ground has nothing to send until it is there. */
  private holdForPicture(now: number): void {
    const until = this.uplinkUntil;
    if (until === null || now >= until || this.contact === Contact.AOS || !this.picturesRunning) return;
    this.uplinkUntil = Math.max(until, Math.min(now + (this.config.uplinkWindowS ?? UPLINK_WINDOW_S) * 1000, this.uplinkLimit ?? until));
  }

  /** Image chunks or files that the ground asked for are not finished. */
  private get picturesRunning(): boolean {
    return this.transfers.length > 0 || (this.filesOn && this.files !== null && this.files.transactions.length > 0);
  }

  /** The simulator's way out when one side lost its keys or numbers. It is no transmission and works out of contact. */
  private resetLink(link: SpaceLink, o: Record<string, unknown>): void {
    try {
      const from = Object.entries(record(o.tcNumbersFrom) ?? {}).filter(([spi, n]) => /^\d+$/.test(spi) && typeof n === 'number');
      const next = link.reset(() => KeyFile.from(o.keys), Object.fromEntries(from.map(([spi, n]) => [Number(spi), Math.trunc(n as number)])));
      this.log(`link security resynchronized, TC numbers from ${JSON.stringify(next)}`);
      this.sendText({ type: 'link_reset_ack', ok: true, tcNumbersFrom: next });
    } catch (e) {
      // Texts of a plain Error are ours and hold no key; that of any other could quote the message.
      const reason = e instanceof Error && e.constructor === Error ? e.message : 'malformed message';
      this.log(`link_reset refused: ${reason}`);
      this.sendText({ type: 'link_reset_ack', ok: false, reason });
    }
  }

  // ---------------- tick ----------------

  /** Advance the core to monotonic time [now]. Call at least every 100 ms or so. */
  tick(now: number = this.clock.monoMs()): void {
    if (this.lastTick === null) this.lastTick = this.nextHk = this.nextAtt = this.nextGps = now;
    this.advanceModel(now);
    this.lastTick = now;
    this.holdForPicture(now);
    if (this.uplinkUntil !== null && now >= this.uplinkUntil) this.uplinkUntil = null;
    this.frames?.transmitter(this.linkUp);
    this.setSlowRate();
    if (now >= this.nextSimState || this.linkUp !== this.simStateLinkUp) { this.simStateLinkUp = this.linkUp; this.sendSimState(now); }
    this.updateGps();
    this.pollCapture(now);
    this.sendTransfers(now);
    this.pollBattery();
    this.checkBattery(now);
    if (this.linkUp && !this.recorder.isEmpty && this.canPlayBack()) {
      const send = (p: Packet): number => this.send(p);
      // At the relay rate one frame waits and the others stay here, so that little is lost with the contact.
      const room = (): boolean => !(this.frames?.slow && this.frames.hasFrame(Vc.PLAYBACK));
      if (this.playbackAck) this.recorder.sendWindow(now, send, this.relayRate ? RELAY_RESEND_MS : undefined, room);
      else this.recorder.dump(send, room);
      if (this.frames?.slow) this.frames.flush(Vc.PLAYBACK);
    }
    if (now - this.nextHk > 5 * HK_PERIOD_MS) this.nextHk = now;
    for (; now >= this.nextHk; this.nextHk += HK_PERIOD_MS) {
      const lag = now - this.nextHk;
      this.sendOrRecord(this.housekeeping(now, lag));
      this.sendOrRecord(this.sensorsPacket(now, lag));
      this.sendCraftStatus(lag);
    }
    const attPeriodMs = this.attPeriodMs && this.relayRate ? Math.max(this.attPeriodMs, RELAY_ATT_PERIOD_MS) : this.attPeriodMs;
    if (attPeriodMs === 0 || now - this.nextAtt > 5 * attPeriodMs) this.nextAtt = now;
    this.nextAtt = Math.min(this.nextAtt, now + attPeriodMs); // the relay rate has ended
    for (; attPeriodMs > 0 && now >= this.nextAtt; this.nextAtt += attPeriodMs) this.sendAttitude(now, now - this.nextAtt);
    if (this.nextGps === null || now - this.nextGps > 5 * GPS_PERIOD_MS) this.nextGps = now;
    for (; now >= this.nextGps; this.nextGps += GPS_PERIOD_MS) if (this.linkUp) this.send(this.gpsPacket(now - this.nextGps));
    if (!this.frames) return;
    this.frames.endOfTick();
    if (this.frames.runningOut && !this.closing) {
      this.closing = true;
      this.setSlowRate(); // the answers go at once
      this.log('space link: numbers run out and cannot be stored, the connection has to close');
    }
  }

  /** Recorded frames stay in the recorder while the space link cannot carry them. */
  private canPlayBack(): boolean {
    const can = this.frames?.ready(Vc.PLAYBACK) !== false;
    if (this.frames?.runningOut) return false; // the next connection gets them
    if (!can && !this.playbackHeld) this.log(`recorder playback failed: no working security association on virtual channel ${Vc.PLAYBACK}, the frames are kept`);
    this.playbackHeld = !can;
    return can;
  }

  // ---------------- GPS receiver (APID 10) ----------------

  /** The receiver runs only while the craft is awake (this is called from the tick), the link carries live packets, and the ground switch is on. */
  private updateGps(): void {
    const want = this.gpsReceiverEnabled && this.linkUp && !this.expired;
    if (want !== this.gpsActive) this.switchGps(want);
  }
  private switchGps(on: boolean): void {
    this.gpsActive = on;
    for (const [name, provider] of [['gps', this.host.gps], ['network position', this.host.netPos]] as const) {
      try { provider?.setActive(on); } catch (e) { this.log(`${name} provider: ${text(e)}`); }
    }
  }
  /** The craft is going to sleep (power save) or the host is stopping. */
  releaseGps(): void { this.switchGps(false); }

  /** From the environment, else from the schedule track (null without one or after the schedule expired). */
  private simPosition(): OrbitPosition | null {
    if (this.environment) return this.environment.position(this.missionUtcMs());
    return this.expired ? null : this.schedule?.track?.at(this.missionS) ?? null;
  }

  private gpsPacket(lagMs: number): Gps {
    const sim = this.simPosition(), phys = this.gpsReceiverEnabled ? this.host.gps?.sample() ?? null : null;
    const state = phys?.state ?? GpsState.OFF;
    const real = this.gpsRealCoordinates && (state === GpsState.FIX_2D || state === GpsState.FIX_3D) ? phys : null;
    return {
      kind: 'gps', utcMs: this.clock.utcMs() - lagMs, playback: false,
      simLatDeg: f32(sim?.latDeg), simLonDeg: f32(sim?.lonDeg), simAltKm: f32(sim?.altKm), simSpeedKmS: f32(sim?.speedKmS),
      receiverState: state, realSent: this.gpsRealCoordinates, receiverEnabled: this.gpsReceiverEnabled, receiverSimulated: this.config.gpsSource === 2,
      satsInView: phys?.satsInView ?? 0, satsUsed: phys?.satsUsed ?? 0, meanCn0DbHz: f32(phys?.meanCn0DbHz), hAccM: f32(phys?.hAccM), fixAgeS: seconds(phys?.fixAgeMs),
      realLatDeg: f32(real?.latDeg), realLonDeg: f32(real?.lonDeg), realAltM: f32(real?.altM),
      net: this.netPosBlock(),
    };
  }

  /** State, accuracy and age are always sent; the coordinates only while the real-coordinates switch is on and there is a current position. */
  private netPosBlock(): NetPos | undefined {
    if (!this.host.netPos) return undefined;
    const n = this.gpsReceiverEnabled ? this.host.netPos.sample() : null;
    const state = n?.state ?? NetPosState.OFF, shown = this.gpsRealCoordinates && state === NetPosState.POSITION ? n : null;
    return { state, accM: f32(n?.accM), ageS: seconds(n?.ageMs), latDeg: f32(shown?.latDeg), lonDeg: f32(shown?.lonDeg), altM: f32(shown?.altM) };
  }

  // ---------------- power save support (decisions are in PowerSaveController) ----------------

  /**
   * True when the craft may sleep apart from the contact and the uplink window: power save mode and a schedule in
   * MISSION link mode that has not expired. In ENGINEERING link mode or without a schedule there is no contact to wait for.
   */
  get sleepAllowed(): boolean { return this.mode === Mode.POWER_SAVE && this.schedule !== null && this.linkMode === 'MISSION' && !this.expired; }

  /** An authenticated frame holds the transmitter on: the craft does not sleep until the window ends. */
  get uplinkHeld(): boolean { return this.uplinkUntil !== null; }

  /** Milliseconds (real time) from [now] to the next AOS event not yet applied, 0 if due, null if none. */
  msToNextAos(now: number): number | null {
    const s = this.schedule;
    if (!s || this.expired) return null;
    const target = Math.min(((now - this.t0Mono) / 1000) * s.rate, s.validForS);
    const next = s.events.slice(this.eventIdx).find((e) => e.kind === 'AOS' && e.tS <= s.validForS);
    return next ? Math.max(0, Math.trunc(((next.tS - target) / s.rate) * 1000)) : null;
  }

  /**
   * Bring the model up to [now] and record one housekeeping frame, whatever the link state. For the brief engineering
   * wakes of power save, when no radio link exists.
   */
  recordEngineeringSample(now: number): void {
    if (this.lastTick === null) this.lastTick = this.nextHk = this.nextAtt = now;
    this.advanceModel(now);
    this.lastTick = now;
    this.pollBattery();
    this.recorder.add(this.housekeeping(now, 0));
  }

  // ---------------- link and model ----------------

  private get linkUp(): boolean {
    return this.linkMode === 'ENGINEERING' || this.contact === Contact.AOS || (this.framesOn && this.uplinkUntil !== null);
  }

  private applySchedule(s: Schedule): void {
    const now = this.clock.monoMs();
    this.schedule = s;
    this.t0Mono = this.lastTick = now;
    this.missionS = this.eventIdx = 0;
    this.expired = false;
    this.passId++;
    this.contact = s.initialContact ? Contact.AOS : Contact.LOS;
    this.sun = this.environment?.sun(s.startUtcMs) ?? s.initialSun;
    this.linkMode = s.linkMode;
    this.power = s.power;
    this.socWh = (clamp(s.power.initialSocPct, 0, 100) * s.power.capacityWh) / 100;
    if (s.keepState) this.vehicle?.moveTo(s.startUtcMs); else this.vehicle?.reset(s.startUtcMs);
    this.refreshModel();
    this.missionId = s.missionId;
    this.sendText({ type: 'schedule_ack', missionId: s.missionId });
    this.sendSimState(now);
  }

  private refreshModel(): void {
    this.genW = this.vehicle?.generationW ?? (SunModel.lit(this.sun) ? this.power.generationSunlitW : 0);
    this.loadW = this.vehicle?.loadW ?? (this.mode === Mode.NOMINAL ? this.power.loadNominalW : this.power.loadSafeW);
  }
  private integrate(simS: number): void {
    if (simS <= 0) return;
    this.refreshModel();
    this.socWh = clamp(this.socWh + ((this.genW - this.loadW) * simS) / 3600, 0, this.power.capacityWh);
  }

  /** Integrate power over [simS] mission seconds from [fromUtcMs], following the environment's sunlight when there is one. */
  private integrateSpan(fromUtcMs: number, simS: number): void {
    const env = this.environment;
    if (!env) return this.integrate(simS);
    if (simS <= 0) return;
    const at = (s: number): number => fromUtcMs + Math.trunc(s * 1000);
    if (this.vehicle) this.vehicle.advanceTo(at(simS), this.mode);
    else {
      const n = Math.ceil(simS / ENVIRONMENT_STEP_S), h = simS / n;
      for (let i = 0; i < n; i++) { this.sun = env.sun(at((i + 0.5) * h)); this.integrate(h); }
    }
    this.sun = env.sun(at(simS));
    this.refreshModel();
  }

  private advanceModel(now: number): void {
    const s = this.schedule;
    if (!s) {
      const dt = (now - this.lastTick!) / 1000;
      return this.integrateSpan(this.clock.utcMs() - Math.trunc(dt * 1000), dt);
    }
    const target = ((now - this.t0Mono) / 1000) * s.rate;
    const advanceTo = (tS: number): void => this.integrateSpan(s.startUtcMs + Math.trunc(this.missionS * 1000), tS - this.missionS);
    if (this.expired) {
      // The plan has run out, but a craft that owns its environment stays in orbit.
      if (this.environment) { advanceTo(target); this.missionS = target; }
      return;
    }
    const cap = Math.min(target, s.validForS);
    while (this.eventIdx < s.events.length && s.events[this.eventIdx].tS <= cap) {
      const e = s.events[this.eventIdx++];
      advanceTo(e.tS);
      this.missionS = Math.max(this.missionS, e.tS);
      this.applyEvent(e.kind);
    }
    advanceTo(cap);
    this.missionS = cap;
    if (target >= s.validForS) {
      this.expired = true;
      this.contact = Contact.UNKNOWN;
      if (!this.environment) this.sun = 3;
      this.refreshModel();
    }
  }

  private applyEvent(kind: EventKind): void {
    switch (kind) {
      case 'AOS': this.contact = Contact.AOS; this.passId++; break;
      case 'LOS': this.contact = Contact.LOS; break;
      case 'CAPTURE': this.scheduledCapture(); break;
      default: if (!this.environment) this.sun = kind === 'ECLIPSE_ENTER' ? 0 : kind === 'PENUMBRA_ENTER' ? 1 : 2;
    }
    this.refreshModel();
  }

  private scheduledCapture(): void {
    if (this.mode !== Mode.NOMINAL) { this.captureState = Capture.FAILED; this.log('scheduled capture skipped: SAFE'); }
    else if (this.pending) this.log('scheduled capture skipped: busy');
    else this.startCapture(null);
  }

  private pollBattery(): void {
    const s = this.host.battery?.sample();
    if (!s) return;
    [s.levelPct, s.volts, s.amps, s.tempC].forEach((v, i) => { if (v !== null) this.physical[i] = { value: f32(v), at: s.sampleMonoMs }; });
  }

  /** Reported charge in percent, whatever its source, or null while it is stale or unavailable. */
  private chargePct(now: number): number | null {
    const r = this.resolve(0, now);
    return r.quality === 0 && !Number.isNaN(r.effective) ? r.effective : null;
  }
  /** Below the charge that a return to NOMINAL needs. */
  private get batteryTooLow(): boolean {
    const rule = this.config.lowBattery, pct = rule ? this.chargePct(this.clock.monoMs()) : null;
    return pct !== null && pct < rule!.nominalFromPct;
  }
  /** Commands that would drain the battery are refused, in every mode. */
  private get savingBattery(): boolean { return this.batteryLow && this.batteryTooLow; }

  /** Save the battery without waiting for the ground. The way back to NOMINAL is always a command. */
  private checkBattery(now: number): void {
    const rule = this.config.lowBattery, pct = rule ? this.chargePct(now) : null;
    if (!rule || pct === null) return;
    if (pct >= rule.nominalFromPct) this.batteryLow = false;
    if (pct >= rule.safeBelowPct) return;
    const isNew = !this.batteryLow, v = this.vehicle;
    this.batteryLow = true;
    // The panels are what fills it again. Doing this at every check also catches what was set while the charge was unknown.
    if (v?.canPoint) v.setPointing(Pointing.SUN);
    // A heater left on drains the battery; one left off lets it freeze, and a frozen battery takes no charge.
    if (isNew || v?.equipment?.[Equipment.HEATER - 1] === Equipment.HEATER_ON) v?.setEquipment(Equipment.HEATER, Equipment.HEATER_AUTO);
    if (this.mode !== Mode.NOMINAL) return;
    this.mode = Mode.SAFE;
    this.modeReason = ModeReason.LOW_BATTERY;
    this.refreshModel();
    this.log('low battery: NOMINAL to SAFE');
  }

  /** The values of all channels as the model has them. */
  private simValue(channel: number): number {
    const v = this.vehicle;
    if (v) return f32([v.socPct, v.volts, v.amps, v.batteryC, v.generationW, v.loadW, v.sunSensorLux][channel]);
    const soc = this.modeledSocPct, volts = 3.4 + (0.8 * soc) / 100;
    return f32([soc, volts, (this.genW - this.loadW) / volts, 25, this.genW, this.loadW, SunModel.illuminanceLx(this.sun)][channel]);
  }

  /** Measured ambient light in lux, or NaN where the sensor is simulated or absent. */
  private physicalLight(): number {
    if ((this.config.sensorSources?.[0] ?? this.config.sensorsSource) !== 1) return NaN;
    return f32(this.host.sensors?.sample()?.lightLux);
  }

  private resolve(i: number, now: number): ChannelReading {
    const measured = i < BATTERY_CHANNELS ? this.physical[i] : null;
    const physical = measured?.value ?? (i === SUN_CHANNEL ? this.physicalLight() : NaN), has = !Number.isNaN(physical);
    // The light sensor reports on change only, so a held value counts as current while it is registered.
    const age = has && measured ? Math.max(0, now - measured.at) : 0;
    const simulated = this.simValue(i), override = this.overrides.get(i);
    if (override && now < override.until) {
      return { physical, simulated, effective: override.value, source: 2, policy: Policy.OVERRIDE, quality: 0, sampleAgeMs: 0 };
    }
    this.overrides.delete(i);
    const policy = this.basePolicy[i], stale = age > STALE_MS;
    if (policy === Policy.PHYSICAL && !has) return { physical, simulated, effective: NaN, source: 0, policy, quality: 2, sampleAgeMs: 0 };
    if (has && (policy === Policy.PHYSICAL || (policy === Policy.AUTO && !stale))) {
      return { physical, simulated, effective: physical, source: 1, policy, quality: stale ? 1 : 0, sampleAgeMs: age };
    }
    return { physical, simulated, effective: simulated, source: 2, policy, quality: 0, sampleAgeMs: 0 };
  }

  // ---------------- telemetry ----------------

  private housekeeping(now: number, lagMs: number): Housekeeping {
    const list = this.host.images.list();
    return {
      kind: 'housekeeping', utcMs: this.clock.utcMs() - lagMs, playback: false, mode: this.mode, missionElapsedS: this.missionElapsedS,
      contact: this.contact, sun: this.sun, linkMode: LinkMode[this.linkMode], channels: CHANNEL_IDS.map((_, i) => this.resolve(i, now)),
      imageCount: Math.min(list.length, 255), lastImageId: list.at(-1)?.id ?? 0, captureState: this.captureState,
      recorderDepth: this.recorder.housekeepingDepth, bootCount: this.bootCount,
    };
  }

  private sensorsPacket(now: number, lagMs: number): Sensors {
    const s = this.host.sensors?.sample();
    const v3 = (v: number[] | null | undefined): number[] => (v?.length === 3 ? v.map(f32) : [NaN, NaN, NaN]);
    const age = s?.oldestMonoMs != null ? Math.max(0, now - s.oldestMonoMs) : 0;
    return {
      kind: 'sensors', utcMs: this.clock.utcMs() - lagMs - age, playback: false,
      lightLux: f32(s?.lightLux), pressureHpa: f32(s?.pressureHpa), proximityCm: f32(s?.proximityCm), accel: v3(s?.accel), gyro: v3(s?.gyro), mag: v3(s?.mag),
      source: this.config.sensorsSource, sampleAgeMs: age, fieldSources: this.config.sensorSources,
    };
  }

  private sendOrRecord(p: Housekeeping | Sensors): void { if (this.linkUp) this.send(p); else this.recorder.add(p); }

  private sendCraftStatus(lagMs: number): void {
    if (!this.vehicle || !this.linkUp) return;
    const v = this.vehicle.status(), modeled = v.tempC !== null;
    this.send({
      kind: 'craftStatus', utcMs: this.clock.utcMs() - lagMs, playback: false, wheelRpm: v.wheelRpm, dipoleAm2: v.dipoleAm2, panelW: v.panelW, source: 2,
      control: { mode: v.controlMode, modeReason: this.modeReason, sunAngleDeg: v.sunAngleDeg },
      thermal: v.tempC ? { tempC: v.tempC, heaterOn: v.heaterOn } : undefined,
      pointing: modeled ? { target: v.pointing, nadirAngleDeg: v.nadirAngleDeg } : undefined,
      equipment: modeled ? this.vehicle.equipment ?? undefined : undefined,
    });
  }

  private sendAttitude(now: number, lagMs: number): void {
    if (!this.linkUp) return;
    const a = this.host.attitude?.sample(), age = a ? Math.max(0, now - a.sampleMonoMs) : 0;
    this.send({
      kind: 'attitude', utcMs: this.clock.utcMs() - lagMs - age, playback: false, q: a?.q ?? [NaN, NaN, NaN, NaN],
      source: this.config.attitudeSource, quality: a ? (age > STALE_MS ? 1 : 0) : 2, sampleAgeMs: age,
    });
  }

  /** Returns the sequence count the packet was sent with. */
  private send(p: Packet): number {
    const n = this.sequence.next(apidOf(p)), bytes = encodePacket(p, n), link = this.frames;
    if (!link) this.host.sink.sendBinary(bytes);
    else if (this.answerPlain) {
      link.flush(Vc.LIVE); // what waits for the end of the tick has lower sequence counts, so it goes first
      this.host.sink.sendBinary(bytes);
    } else link.send(p.kind === 'imageChunk' || p.kind === 'filePdu' ? Vc.IMAGES : p.kind !== 'command' && p.playback ? Vc.PLAYBACK : Vc.LIVE, bytes,
      p.kind === 'verification' || p.kind === 'linkSecurityReply');
    return n;
  }

  // ---------------- commands ----------------

  private report(commandId: number, stage: number, reason: number, payload: Uint8Array): void {
    this.send({ kind: 'verification', utcMs: this.clock.utcMs(), playback: false, commandId, stage, reason, payload });
  }
  private accept(id: number): void { this.lastCommandMono = this.clock.monoMs(); this.report(id, Stage.ACCEPTED, Reason.NONE, NO_BYTES); }
  private complete(id: number, payload: Uint8Array = NO_BYTES): void { this.report(id, Stage.COMPLETED, Reason.NONE, payload); this.remember(id, { stage: Stage.COMPLETED, payload }); }
  private reject(id: number, reason: number): void { this.report(id, Stage.REJECTED, reason, NO_BYTES); this.remember(id, { stage: Stage.REJECTED, payload: NO_BYTES }); }

  /** A value that cannot be stored must not stop the command that changes it. */
  private store(key: string, value: string): void {
    try { this.host.store.putString(key, value); } catch (e) { this.log(`${key} not stored: ${nameOf(e)}`); }
  }

  private remember(id: number, final: Final): void {
    this.commandLog.delete(id);
    this.commandLog.set(id, final);
    for (const old of this.commandLog.keys()) {
      if (this.commandLog.size <= CMD_HISTORY) break;
      this.commandLog.delete(old);
    }
    this.store(KEY.COMMANDS, this.commandLines());
  }

  private handleCommand(c: Command): void {
    const id = c.commandId, op = c.opcode, before = this.commandLog.get(id);
    if (this.pending?.commandId === id || this.transfers.some((t) => t.commandId === id)) return this.report(id, Stage.ACCEPTED, Reason.DUPLICATE, NO_BYTES);
    if (before) return this.report(id, before.stage, Reason.DUPLICATE, before.payload);
    // Sent again after a restart the frame would count a second time. SAFE twice does no harm.
    if (this.safeOnly && !(op === Opcode.SET_MODE && c.args.length === 1 && c.args[0] === Mode.SAFE)) return this.reject(id, Reason.HARDWARE_FAILURE);
    // Inside the link there is only the spacecraft, and it does not know the simulator's commands.
    if (!this.knows(op) || (this.framesOn && !this.answerPlain && SIMULATOR_OPCODES.includes(op))) return this.reject(id, Reason.UNKNOWN_OPCODE);
    if (!SIMULATOR_OPCODES.includes(op)) {
      // With frames in use a command comes in an authenticated frame, and needs no contact.
      if (!this.framesOn && this.linkMode === 'MISSION' && this.contact !== Contact.AOS && !this.expired) return this.reject(id, Reason.NO_CONTACT);
      if (this.expired && op !== Opcode.PING) return this.reject(id, Reason.ENVIRONMENT_UNKNOWN);
    }
    const refused = this.execute(id, op, c.args);
    if (refused !== null) this.reject(id, refused);
  }

  private knows(op: number): boolean {
    switch (op) {
      case Opcode.SET_FAULT: return this.vehicle !== null;
      case Opcode.SET_POINTING: return this.vehicle?.canPoint === true;
      case Opcode.SET_EQUIPMENT: return this.vehicle?.equipment != null;
      default: return op >= Opcode.PING && op <= Opcode.SET_GPS;
    }
  }

  /** Carries a command out and sends its answers. Returns the reason instead when the craft refuses it. */
  private execute(id: number, op: number, args: Uint8Array): number | null {
    const a = new Reader(args);
    const done = (): null => { this.accept(id); this.complete(id); return null; };
    switch (op) {
      case Opcode.PING: return done();
      case Opcode.SET_MODE: {
        // u8 mode; POWER_SAVE may add u16 engineeringIntervalS.
        const mode = args.length ? a.u8() : -1;
        if (!((args.length === 1 && mode >= Mode.SAFE && mode <= Mode.POWER_SAVE) || (args.length === 3 && mode === Mode.POWER_SAVE))) return Reason.BAD_ARGUMENTS;
        if (mode === Mode.NOMINAL && this.batteryTooLow) return Reason.LOW_BATTERY;
        this.accept(id);
        // SAFE again changes nothing about why the craft is there.
        const same = mode === Mode.SAFE && this.mode === Mode.SAFE && this.modeReason === ModeReason.LOW_BATTERY && this.batteryTooLow;
        if (!same) this.modeReason = ModeReason.COMMAND;
        this.mode = mode;
        if (a.left) { this.engineeringIntervalS = a.u16(); this.store(KEY.ENG_INTERVAL, String(this.engineeringIntervalS)); }
        this.store(KEY.POWER_SAVE, mode === Mode.POWER_SAVE ? '1' : '0');
        this.refreshModel();
        this.complete(id);
        return null;
      }
      case Opcode.CAPTURE:
        if (args.length) return Reason.BAD_ARGUMENTS;
        if (this.mode !== Mode.NOMINAL) return Reason.WRONG_MODE;
        if (this.captureState === Capture.RUNNING) return Reason.BUSY;
        this.accept(id);
        if (!this.host.camera) return Reason.HARDWARE_FAILURE;
        this.startCapture(id);
        return null;
      case Opcode.LIST_IMAGES: {
        if (args.length) return Reason.BAD_ARGUMENTS;
        this.accept(id);
        const list = this.host.images.list().slice(-255), w = new Writer().u8(list.length);
        for (const i of list) w.u16(i.id).u32(i.length).u32(i.crc32).u64(i.capturedUtcMs);
        this.complete(id, w.done());
        return null;
      }
      case Opcode.GET_IMAGE: return this.getImage(id, args);
      case Opcode.SET_GPS: {
        // u8 receiver (0 off, 1 on), u8 realCoordinates (0 not sent, 1 sent). Both kept across restarts.
        if (args.length !== 2 || args[0] > 1 || args[1] > 1) return Reason.BAD_ARGUMENTS;
        this.accept(id);
        this.gpsReceiverEnabled = args[0] === 1; this.gpsRealCoordinates = args[1] === 1;
        this.store(KEY.GPS_RECEIVER, String(args[0])); this.store(KEY.GPS_REAL, String(args[1]));
        this.updateGps();
        this.complete(id);
        return null;
      }
      case Opcode.SET_OVERRIDE: {
        if (args.length !== 7) return Reason.BAD_ARGUMENTS;
        const channel = a.u8(), value = a.f32(), durationS = a.u16();
        if (channel >= CHANNEL_COUNT || !Number.isFinite(value) || durationS < 1 || durationS > 600) return Reason.BAD_ARGUMENTS;
        this.overrides.set(channel, { value, until: this.clock.monoMs() + durationS * 1000 });
        return done();
      }
      case Opcode.CLEAR_OVERRIDE:
        if (args.length !== 1 || args[0] >= CHANNEL_COUNT) return Reason.BAD_ARGUMENTS;
        this.overrides.delete(args[0]);
        return done();
      case Opcode.SET_FAULT: // u8 fault, u8 active
        return args.length === 2 && args[1] <= 1 && this.vehicle!.setFault(args[0], args[1] === 1) ? done() : Reason.BAD_ARGUMENTS;
      case Opcode.SET_POINTING: // u8 target. Not kept across restarts: a restarted craft points at the Sun.
        if (args.length !== 1) return Reason.BAD_ARGUMENTS;
        // Saving the battery comes first until it has recovered.
        if ((args[0] === Pointing.OFF || args[0] === Pointing.NADIR) && this.savingBattery) return Reason.LOW_BATTERY;
        return this.vehicle!.setPointing(args[0]) ? done() : Reason.BAD_ARGUMENTS;
      case Opcode.SET_EQUIPMENT: { // u8 item, u8 setting. Not kept across restarts: a restarted craft has setting 0 everywhere.
        if (args.length !== 2) return Reason.BAD_ARGUMENTS;
        const [item, setting] = args;
        if (item === Equipment.HEATER && setting === Equipment.HEATER_ON && this.savingBattery) return Reason.LOW_BATTERY;
        if (!this.vehicle!.setEquipment(item, setting)) return Reason.BAD_ARGUMENTS;
        done();
        if (item === Equipment.DOWNLINK_RATE) { this.setSlowRate(); this.sendSimState(this.clock.monoMs()); }
        return null;
      }
      default: return Reason.UNKNOWN_OPCODE;
    }
  }

  // ---------------- pictures ----------------

  /** u16 imageId, then up to 32 of (u16 firstChunk, u16 chunks); without a range the whole image is sent. */
  private getImage(id: number, args: Uint8Array): number | null {
    if (args.length < 2 || (args.length - 2) % 4 || args.length > 2 + 4 * MAX_IMAGE_RANGES) return Reason.BAD_ARGUMENTS;
    const a = new Reader(args), imageId = a.u16(), data = this.host.images.load(imageId);
    if (!data) return Reason.NOT_FOUND;
    const chunkCount = Math.max(1, Math.ceil(data.length / MAX_CHUNK)), asked = new Set<number>(), whole = !a.left;
    while (a.left) {
      const first = a.u16(), n = a.u16();
      if (n === 0 || first + n > chunkCount) return Reason.BAD_ARGUMENTS;
      for (let k = first; k < first + n; k++) asked.add(k);
    }
    if (whole && this.filesOn && this.files) return this.sendPicture(this.files, id, imageId, data);
    if (this.transfers.length >= MAX_TRANSFERS) return Reason.BUSY;
    this.accept(id);
    // Every chunk goes out once, however the ranges overlap.
    const wanted = whole ? Array.from({ length: chunkCount }, (_, k) => k) : [...asked].sort((x, y) => x - y);
    const now = this.clock.monoMs();
    this.frames?.flush(Vc.LIVE); // the answer goes before the first chunk
    if (!this.transfers.length) this.transmitterFreeAt = Math.max(this.transmitterFreeAt, now);
    this.transfers.push({ commandId: id, imageId, data, crc: crc32(data), chunkCount, wanted, next: 0 });
    this.sendTransfers(now);
    return null;
  }

  /** The rate that the ground chose instead of the high one. */
  private get chosenBps(): number | undefined {
    const setting = this.vehicle?.equipment?.[Equipment.DOWNLINK_RATE - 1], r = this.config.radio;
    return setting === Equipment.RATE_LOW ? r?.downlinkLowBps : setting === Equipment.RATE_RELAY ? r?.downlinkRelayBps : undefined;
  }
  private get downlinkBps(): number { return this.chosenBps ?? this.config.radio!.downlinkBps; }
  /** A craft with a radio sends at its bit rate, in real seconds; without one, or in ENGINEERING, everything goes at once. */
  private get paced(): boolean { return this.config.radio !== undefined && this.linkMode === 'MISSION'; }
  /** At the relay rate a frame takes about a second, so telemetry has to share the transmitter with everything else. */
  private get relayRate(): boolean {
    return this.paced && this.chosenBps !== undefined && this.vehicle?.equipment?.[Equipment.DOWNLINK_RATE - 1] === Equipment.RATE_RELAY;
  }
  private setSlowRate(): void {
    this.frames?.setSlowRate(this.relayRate && !this.closing ? this.downlinkBps : null);
    // The link keeps the time itself while it is slow, and that gives no transmit credit afterwards.
    if (this.frames?.slow) this.transmitterFreeAt = Math.max(this.transmitterFreeAt, this.clock.monoMs());
  }
  /** Whether pictures and files have to wait. The relay rate keeps one of their frames ready. */
  private transmitterBusy(now: number): boolean {
    return this.frames?.slow ? this.frames.hasFrame(Vc.IMAGES) : this.paced && this.transmitterFreeAt > now;
  }
  private occupy(bits: number): void { if (this.paced) this.transmitterFreeAt += (bits * 1000) / this.downlinkBps; }

  /**
   * Send what the transmitter has time for. Out of contact the rest is dropped: the ground asks again for what it misses.
   * Telemetry between the chunks is not counted. With frames in use the bit rate is that of the frames, so packet headers,
   * security fields and the fill of the last frame take their time too. Frames cost computing time, so with them only
   * [CHUNKS_AT_ONCE] go in one call, and the next tick goes on.
   */
  private sendTransfers(now: number): void {
    this.syncFiles(now);
    if (this.sendChunks(now)) this.sendFiles(now);
  }

  /** False while chunks still wait, so that nothing else takes their turn. */
  private sendChunks(now: number): boolean {
    let left = this.frames ? CHUNKS_AT_ONCE : Infinity;
    for (let t = this.transfers[0]; t; t = this.transfers[0]) {
      if (!this.linkUp) { this.transfers.shift(); this.reject(t.commandId, Reason.NO_CONTACT); continue; }
      const link = this.frames, ready = link?.ready(Vc.IMAGES) !== false;
      if (link?.runningOut) return false; // ends with the connection, without a final answer
      if (!ready) { this.transfers.shift(); this.reject(t.commandId, Reason.HARDWARE_FAILURE); continue; }
      while (t.next < t.wanted.length) {
        if (this.transmitterBusy(now) || left-- === 0) return false;
        const k = t.wanted[t.next++], data = t.data.slice(k * MAX_CHUNK, (k + 1) * MAX_CHUNK), before = link?.framesSent ?? 0;
        this.send({
          kind: 'imageChunk', utcMs: this.clock.utcMs(), playback: false,
          imageId: t.imageId, chunkIndex: k, chunkCount: t.chunkCount, totalLength: t.data.length, crc32: t.crc, data,
        });
        if (!link) { this.occupy(data.length * 8); continue; }
        this.occupy((link.framesSent - before) * FRAME_BITS);
        this.sendBesideChunk(link, now);
        // Until the last chunk the open frame waits for the next one instead of going out half empty.
        if (t.next === t.wanted.length) this.occupyWith(link, () => link.flush(Vc.IMAGES));
      }
      // The last chunk has to be out before the transfer counts as done.
      if (link?.slow ? link.waiting(Vc.IMAGES) : this.transmitterBusy(now)) return false;
      this.transfers.shift();
      this.complete(t.commandId, new Writer().u16(t.imageId).u16(t.chunkCount).done());
    }
    return true;
  }
  private occupyWith(link: SpaceLink, send: () => void): void {
    const before = link.framesSent;
    send();
    this.occupy((link.framesSent - before) * FRAME_BITS);
  }
  private sendPdu(link: SpaceLink, pdu: Uint8Array): void { this.occupyWith(link, () => this.send({ kind: 'filePdu', pdu, fromGround: false })); }

  /** Beside a chunk go the ACKs that are due and one more file PDU, so that chunks do not hold the transactions up. */
  private sendBesideChunk(link: SpaceLink, now: number): void {
    if (!this.files || !this.canSendFiles()) return;
    for (let more = true; more;) {
      more = this.files.hasAck;
      const pdu = this.files.nextPdu(now);
      if (!pdu) break;
      this.sendPdu(link, pdu);
    }
    this.logEnded(this.files);
  }

  /** Out of contact, without a ground that takes files or a working VC 2, the transactions stand still (727.0 4.12). */
  private canSendFiles(): boolean {
    const link = this.frames;
    return link !== null && this.filesOn && this.linkUp && link.ready(Vc.IMAGES) && !link.runningOut;
  }
  private syncFiles(now: number): void {
    if (!this.files) return;
    if (this.canSendFiles()) return this.files.thaw(now);
    this.files.freeze(now);
    this.filesIdle = true; // a gap gives no transmit credit
  }

  /** GET_IMAGE without ranges from a ground that takes files. It is complete once the transaction exists. */
  private sendPicture(files: SenderEntity, id: number, imageId: number, data: Uint8Array): number | null {
    const now = this.clock.monoMs(), name = `images/${imageId}.jpg`;
    this.syncFiles(now);
    let transaction = files.find(name) ?? null;
    if (!transaction && files.transactions.length >= MAX_TRANSFERS) return Reason.BUSY;
    this.accept(id);
    const link = this.frames;
    if (link && !link.ready(Vc.IMAGES) && !link.runningOut) return Reason.HARDWARE_FAILURE;
    try {
      transaction ??= files.start({
        peerId: GROUND_ENTITY, sourceName: name, destinationName: name, source: bytesSource(data), options: [this.pictureNote(imageId, data)],
      }, now);
    } catch (e) { this.log(`picture ${imageId} not started: ${nameOf(e)}`); }
    if (!transaction) return Reason.HARDWARE_FAILURE;
    this.complete(id, concat(bytesOf(imageId, 2), [0, 0], bytesOf(transaction.sequence, 4)));
    this.frames?.flush(Vc.LIVE); // the answer goes before the first PDU
    this.sendTransfers(now);
    return null;
  }

  /** Message to user: `KLIM`, real and mission time of the capture, CRC-32 of the picture. */
  private pictureNote(imageId: number, data: Uint8Array): Tlv {
    const real = this.host.images.list().find((i) => i.id === imageId)?.capturedUtcMs ?? 0;
    const saved = Number(this.captureTimes().find((l) => l.startsWith(`${imageId},${real},`))?.split(',')[2] ?? NaN);
    const mission = Number.isSafeInteger(saved) ? saved : real;
    return { type: TlvType.MESSAGE_TO_USER, value: new Writer().bytes(textBytes('KLIM')).u64(real).u64(mission).u32(crc32(data)).done() };
  }
  private captureTimes(): string[] {
    try { return this.host.store.getString(KEY.CAPTURE_TIMES)?.split('\n') ?? []; } catch { return []; }
  }
  /** The image store keeps the real time only. */
  private rememberCaptureTime(imageId: number, realMs: number): void {
    const others = this.captureTimes().filter((l) => !l.startsWith(`${imageId},`)).slice(-254);
    this.store(KEY.CAPTURE_TIMES, [...others, `${imageId},${realMs},${this.missionUtcMs()}`].join('\n'));
  }

  /** Kept across restarts, and on disk before it is used: the ground must never see one number for two transfers. */
  private nextTransactionNumber(): bigint {
    const next = ((this.storedInt(KEY.TRANSACTION) ?? 0) + 1) % 2 ** 32;
    this.host.store.putString(KEY.TRANSACTION, String(next));
    return BigInt(next);
  }

  private receiveFilePdu(pdu: Uint8Array): void {
    if (!this.files) return;
    if (!this.filesOn) return this.log('ignored file PDU: the ground did not take files');
    const now = this.clock.monoMs();
    this.syncFiles(now);
    if (!this.files.receive(pdu, now)) this.log('ignored file PDU');
    this.logEnded(this.files);
  }
  private logEnded(files: SenderEntity): void {
    for (const t of files.takeEnded()) this.log(`file ${t.sourceName}, transaction ${t.sequence}: ${t.state}, condition ${t.condition}`);
  }

  /** Paced like the chunks: PDUs leave when the transmitter has time, and the last frame goes when there is no more. */
  private sendFiles(now: number): void {
    const { files, frames: link } = this;
    if (!files || !link || !this.canSendFiles()) return;
    if (this.filesIdle) this.transmitterFreeAt = Math.max(this.transmitterFreeAt, now);
    this.filesIdle = false;
    for (let left = FILE_PDUS_AT_ONCE; left > 0 && !this.transmitterBusy(now); left--) {
      const pdu = files.nextPdu(now);
      if (pdu) { this.sendPdu(link, pdu); continue; }
      this.occupyWith(link, () => link.flush(Vc.IMAGES));
      this.filesIdle = true;
      break;
    }
    this.logEnded(files);
  }

  // ---------------- camera ----------------

  /** Start a capture without waiting for it. */
  private startCapture(commandId: number | null): void {
    const camera = this.host.camera;
    if (!camera) { this.captureState = Capture.FAILED; return; }
    const capture: PendingCapture = { commandId, startMono: this.clock.monoMs() };
    const done = (result: CaptureResult): void => { this.finished.push({ capture, result }); };
    this.pending = capture;
    this.captureState = Capture.RUNNING;
    try { camera.capture(done); } catch (e) { done({ failure: `provider threw: ${text(e)}` }); }
  }

  /** Finish or time out the pending capture. Results of abandoned captures are dropped. */
  private pollCapture(now: number): void {
    for (const { capture, result } of this.finished.splice(0)) {
      if (this.pending !== capture) continue;
      if ('failure' in result) { this.failCapture(capture, result.failure); continue; }
      const real = this.clock.utcMs(), imageId = this.host.images.save(result.jpeg, real);
      this.captureState = Capture.DONE;
      this.pending = null;
      if (this.config.link) this.rememberCaptureTime(imageId, real);
      this.log(`capture -> ${imageId}`);
      if (capture.commandId !== null) this.complete(capture.commandId, bytesOf(imageId, 2));
    }
    if (this.pending && now - this.pending.startMono > CAPTURE_TIMEOUT_MS) this.failCapture(this.pending, 'timed out');
  }
  private failCapture(capture: PendingCapture, why: string): void {
    this.log(`capture failed: ${why}`);
    this.captureState = Capture.FAILED;
    this.pending = null;
    if (capture.commandId !== null) this.reject(capture.commandId, Reason.HARDWARE_FAILURE);
  }
}

const seconds = (ms: number | null | undefined): number => (ms == null ? NaN : Math.fround(ms / 1000));
