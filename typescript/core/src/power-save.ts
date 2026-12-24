import { Contact, Mode } from './flight-core.ts';
import type { FlightCore } from './flight-core.ts';
import type { FlightClock } from './providers.ts';

/** What the platform does for power save. The controller decides when; the platform does the work. */
export interface PowerPlatform {
  /** True when this platform really switches its radio off in [enterSleep] (reported to the ground). */
  readonly radioControllable: boolean;
  /** Close the radio link and stop the ticks. The wake alarm is already armed when this is called. */
  enterSleep(): void;
  /** Arm one alarm that calls [PowerSaveController.onAlarm] after [delayMs] of real time. Replaces any armed one. */
  armWake(delayMs: number): void;
  /** Switch the radio on, start ticking and connect again. */
  resume(): void;
  /** Measurement hook: [event] names a power save step ("sleep", "wake-contact", "released", "hold", ...). */
  record(event: string): void;
}

export interface PowerSaveConfig {
  /** How long before the next AOS the craft wakes, switches the radio on and reconnects. */
  leadS: number;
  /** If the next AOS is closer than this the craft stays awake. Keep at least [leadS] + [minSleepS]. */
  stayAwakeS: number;
  /** A sleep shorter than this is not worth the wake and sleep cost; the craft stays awake instead. */
  minSleepS: number;
  /** A contact request with no answer for this long counts as RELEASE. */
  replyTimeoutS: number;
  /** Longest single HOLD. */
  maxHoldS: number;
  /** After an accepted command the craft stays up at least this long before a release takes effect. */
  commandGraceS: number;
  /** Longest wait for playback, a capture or a transfer before sleeping anyway. */
  flushMaxS: number;
  /** After missed passes: the radio is tried every [retryEveryS] for [retryOnS]. */
  retryEveryS: number;
  retryOnS: number;
  /** One missed pass is enough for the retry timer when the next AOS is further away than this. */
  missedFarS: number;
}
const DEFAULTS: PowerSaveConfig = {
  leadS: 45, stayAwakeS: 90, minSleepS: 10, replyTimeoutS: 20, maxHoldS: 1800, commandGraceS: 60, flushMaxS: 60, retryEveryS: 1800, retryOnS: 120, missedFarS: 10_800,
};
const FALLBACK_WAKE_MS = 300_000;

/**
 * Decisions of the duty-cycled power save mode.
 *
 * Awake: [onTick] (called after the flight tick) asks the ground for instructions at each contact and puts the craft to
 * sleep at LOS, or earlier when released. A HOLD keeps it awake for its duration, also past LOS.
 * Asleep: [onAlarm] runs at each alarm; it records one engineering sample and either sleeps again or wakes fully.
 */
export class PowerSaveController {
  private readonly core: FlightCore;
  private readonly clock: FlightClock;
  private readonly platform: PowerPlatform;
  private readonly cfg: PowerSaveConfig;
  asleep = false;

  private holdUntil: number | null = null;
  /** Contact pass the ground (or the timeout) has released; it is not woken for or asked about again. */
  private releasedPass = -1;
  private askedPass = -1;
  private askedAt = 0;
  private askedLink = 0;
  /** Contact pass seen and not yet judged, and the last pass that had a link. */
  private openPass: number | null = null;
  private linkedPass = -1;
  private missedPasses = 0;
  private retryAt: number | null = null;
  private retryUntil = 0;
  private flushSince: number | null = null;
  private sleepReason = 'los';

  constructor(core: FlightCore, clock: FlightClock, platform: PowerPlatform, config: Partial<PowerSaveConfig> = {}) {
    this.core = core; this.clock = clock; this.platform = platform; this.cfg = { ...DEFAULTS, ...config };
  }

  /** Call on every flight tick while awake. */
  onTick(now: number = this.clock.monoMs()): void {
    const { core, cfg, platform } = this;
    if (this.asleep) return;
    if (core.mode !== Mode.POWER_SAVE) return this.reset();
    this.trackPass();
    if (!core.sleepAllowed) return;
    const connected = core.linkConnected, inContact = core.contact === Contact.AOS;
    if (connected) { this.missedPasses = 0; this.retryAt = null; this.retryUntil = 0; }
    this.takeInstruction(inContact);
    if (this.holdUntil !== null) {
      if (now < this.holdUntil) return;
      this.holdUntil = null;
      if (inContact) this.releasedPass = core.passId;
      this.sleepReason = 'hold-expired';
      platform.record('hold-expired');
    }
    if (inContact) {
      if (!this.released(now, connected)) return;
      if (core.lastCommandMono !== null && now - core.lastCommandMono < cfg.commandGraceS * 1000) return;
      if (this.sleepReason === 'los') this.sleepReason = 'released';
    } else if (now < this.retryUntil) return;
    if (core.uplinkHeld) return;
    const toAos = core.msToNextAos(now);
    if (toAos !== null && toAos < cfg.stayAwakeS * 1000) return;
    const delay = this.wakeDelayMs(toAos, now);
    if (delay === null || delay < cfg.minSleepS * 1000) return;
    if (core.busy) {
      this.flushSince ??= now;
      if (now - this.flushSince < cfg.flushMaxS * 1000) return;
    }
    this.flushSince = null;
    this.asleep = true;
    core.releaseGps(); // the receiver is off for the whole sleep
    platform.record('sleep');
    if (connected) core.sendSleepNotice(this.sleepReason, toAos === null ? null : Math.trunc(Math.max(0, toAos - cfg.leadS * 1000) / 1000), platform.radioControllable);
    this.sleepReason = 'los';
    platform.armWake(delay); // armed before the radio goes off
    platform.enterSleep();
  }

  private takeInstruction(inContact: boolean): void {
    const i = this.core.takeInstruction();
    if (!i) return;
    if (i.hold) {
      this.holdUntil = i.atMono + Math.min(Math.max(i.holdS, 0), this.cfg.maxHoldS) * 1000;
      this.releasedPass = -1;
    } else {
      this.holdUntil = null;
      if (inContact) this.releasedPass = this.core.passId;
    }
    this.platform.record(i.hold ? 'hold' : 'released');
  }

  /** Whether the ground needs no more of this pass. Asks it once for each pass and connection. */
  private released(now: number, connected: boolean): boolean {
    const { core } = this, pass = core.passId;
    if (this.releasedPass === pass) return true;
    if (connected && (this.askedPass !== pass || this.askedLink !== core.linkCount)) {
      if (this.askedPass !== pass) this.askedAt = now;
      this.askedPass = pass; this.askedLink = core.linkCount;
      core.sendContactRequest();
    }
    if (this.askedPass !== pass || now - this.askedAt < this.cfg.replyTimeoutS * 1000) return false;
    this.releasedPass = pass;
    this.platform.record('release-timeout');
    return true;
  }

  /** Call when the alarm fires. */
  onAlarm(now: number = this.clock.monoMs()): void {
    const { core, cfg, platform } = this;
    if (!this.asleep) return;
    platform.armWake(FALLBACK_WAKE_MS); // if anything below fails, another alarm still comes
    core.recordEngineeringSample(now);
    this.trackPass();
    const releasedContact = core.contact === Contact.AOS && core.passId === this.releasedPass;
    const canSleep = core.sleepAllowed && !core.uplinkHeld && (core.contact === Contact.LOS || releasedContact);
    const retryDue = this.retryAt !== null && now >= this.retryAt;
    const toAos = core.msToNextAos(now), delay = canSleep && !retryDue ? this.wakeDelayMs(toAos, now) : null;
    if (delay !== null && delay >= cfg.minSleepS * 1000 && !(toAos !== null && toAos < cfg.stayAwakeS * 1000)) {
      platform.record('wake-engineering');
      platform.record('sleep');
      return platform.armWake(delay);
    }
    this.asleep = false;
    this.flushSince = null;
    if (retryDue) {
      this.retryAt = null;
      this.retryUntil = now + cfg.retryOnS * 1000;
      platform.record('retry');
    }
    platform.record(core.contact === Contact.AOS ? 'wake-contact' : 'wake-engineering');
    platform.resume();
  }

  /** Judge a finished contact pass: without a link at any time during it, it was missed. */
  private trackPass(): void {
    const pass = this.core.passId, inContact = this.core.contact === Contact.AOS;
    if (this.openPass !== null && (!inContact || this.openPass !== pass)) {
      if (this.linkedPass !== this.openPass) { this.missedPasses++; this.platform.record('pass-missed'); }
      this.openPass = null;
    }
    if (!inContact) return;
    this.openPass = pass;
    if (this.core.linkConnected) this.linkedPass = pass;
  }

  private reset(): void {
    this.core.takeInstruction();
    this.holdUntil = this.openPass = this.retryAt = this.flushSince = null;
    this.releasedPass = this.askedPass = -1;
    this.missedPasses = this.retryUntil = 0;
    this.sleepReason = 'los';
  }

  /** Delay to the earliest of the next engineering sample, the wake before AOS and the link retry; null when none exists. */
  private wakeDelayMs(toAosMs: number | null, now: number): number | null {
    const { cfg } = this;
    const retryNeeded = this.missedPasses >= 2 || (this.missedPasses >= 1 && (toAosMs === null || toAosMs > cfg.missedFarS * 1000));
    this.retryAt = retryNeeded ? this.retryAt ?? now + cfg.retryEveryS * 1000 : null;
    const delays: number[] = [];
    if (this.core.engineeringIntervalS > 0) delays.push(this.core.engineeringIntervalS * 1000);
    if (toAosMs !== null) delays.push(Math.max(0, toAosMs - cfg.leadS * 1000));
    if (this.retryAt !== null) delays.push(Math.max(0, this.retryAt - now));
    return delays.length ? Math.min(...delays) : null;
  }
}
