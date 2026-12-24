/** Codes in housekeeping. */
export const LinkMode = { ENGINEERING: 0, MISSION: 1 } as const;
export type LinkModeName = keyof typeof LinkMode;

const EVENT_KINDS = ['AOS', 'LOS', 'ECLIPSE_ENTER', 'ECLIPSE_EXIT', 'PENUMBRA_ENTER', 'PENUMBRA_EXIT', 'CAPTURE'] as const;
export type EventKind = (typeof EVENT_KINDS)[number];
export interface ScheduleEvent { tS: number; kind: EventKind }

export interface PowerSpec { capacityWh: number; loadSafeW: number; loadNominalW: number; generationSunlitW: number; initialSocPct: number }
export const DEFAULT_POWER: PowerSpec = { capacityWh: 8.7, loadSafeW: 0.8, loadNominalW: 1.6, generationSunlitW: 2.4, initialSocPct: 80 };

/** Simulated orbit position: geodetic latitude and longitude in degrees, altitude in km, speed in km/s. */
export interface OrbitPosition { latDeg: number; lonDeg: number; altKm: number; speedKmS: number }

/** What came out of JSON.parse as an object, or null. */
export const record = (v: unknown): Record<string, unknown> | null =>
  (typeof v === 'object' && v !== null && !Array.isArray(v) ? v as Record<string, unknown> : null);
const number = (v: unknown): number | undefined => (typeof v === 'number' ? v : undefined);

/**
 * Ground track uploaded with the schedule, computed on the ground from the same TLE and clock that produce the pass and
 * eclipse events. Sample i is the position at mission time i * [stepS]. The craft only interpolates: latitude, altitude
 * and speed linearly, longitude linearly along the shorter way round, so the antimeridian is safe.
 */
export class GroundTrack {
  readonly stepS: number;
  readonly samples: readonly (readonly number[])[];
  constructor(stepS: number, samples: readonly (readonly number[])[]) {
    if (!(stepS > 0) || !samples.length || !samples.every((s) => s.length === 4)) throw new Error('bad track');
    this.stepS = stepS; this.samples = samples;
  }

  /** Position at mission time [tS]; null outside the sampled span. */
  at(tS: number): OrbitPosition | null {
    const last = this.samples.length - 1;
    if (tS < 0 || tS > last * this.stepS) return null;
    const f = tS / this.stepS, i = Math.max(0, Math.min(Math.trunc(f), last - 1));
    const a = this.samples[i], b = this.samples[Math.min(i + 1, last)], w = last === 0 ? 0 : f - i;
    const mix = (k: number): number => a[k] + (b[k] - a[k]) * w;
    return { latDeg: mix(0), lonDeg: turn(a[1] + turn(b[1] - a[1], true) * w), altKm: mix(2), speedKmS: mix(3) };
  }

  /** From {"stepS":10,"samples":[[latDeg,lonDeg,altKm,speedKmS],...]}. */
  static fromJson(o: Record<string, unknown>): GroundTrack {
    if (typeof o.stepS !== 'number') throw new Error('track stepS missing');
    if (!Array.isArray(o.samples)) throw new Error('track samples missing');
    if (!o.samples.every((r) => Array.isArray(r) && r.length === 4 && r.every(Number.isFinite))) throw new Error('bad track sample');
    return new GroundTrack(o.stepS, o.samples);
  }
}
/** Degrees from -180 on, up to but not including 180, or for a difference including it. */
function turn(deg: number, difference = false): number {
  while (difference ? deg > 180 : deg >= 180) deg -= 360;
  while (deg < -180) deg += 360;
  return deg;
}

export interface Schedule {
  missionId: string; linkMode: LinkModeName; startUtcMs: number; rate: number; validForS: number;
  initialContact: boolean; initialSun: number; events: ScheduleEvent[]; power: PowerSpec; track: GroundTrack | null;
  /** Only the time changes: a craft with its own hardware goes on with the battery, heat and pointing it has. */
  keepState: boolean;
}

/** Reads a "schedule" control message. Throws with the reason when it is invalid. */
export function scheduleFromJson(o: Record<string, unknown>): Schedule {
  const need = (v: unknown, name: string): number => number(v) ?? fail(`${name} missing`);
  const linkMode = o.linkMode ?? 'ENGINEERING';
  if (linkMode !== 'MISSION' && linkMode !== 'ENGINEERING') return fail('bad linkMode');
  const rate = need(o.rate, 'rate');
  if (!(rate > 0)) fail('rate must be positive');
  const initial = record(o.initial), sun = Math.trunc(number(initial?.sun) ?? 2);
  if (!(sun >= 0 && sun <= 3)) fail('bad sun');
  const events = (Array.isArray(o.events) ? o.events : []).map((v): ScheduleEvent => {
    const e = record(v) ?? fail('bad event');
    if (typeof e.kind !== 'string') return fail('bad event kind');
    const kind = EVENT_KINDS.find((k) => k === e.kind) ?? fail(`unknown event ${e.kind}`);
    return { tS: need(e.tS, 'tS'), kind };
  }).sort((a, b) => a.tS - b.tS);
  const p = record(o.power), load = record(p?.loadW), d = DEFAULT_POWER;
  const power: PowerSpec = {
    capacityWh: number(p?.capacityWh) ?? d.capacityWh,
    loadSafeW: number(load?.SAFE) ?? d.loadSafeW,
    loadNominalW: number(load?.NOMINAL) ?? d.loadNominalW,
    generationSunlitW: number(p?.generationSunlitW) ?? d.generationSunlitW,
    initialSocPct: number(p?.initialSocPct) ?? d.initialSocPct,
  };
  if (!(power.capacityWh > 0)) fail('capacity must be positive');
  const track = record(o.track);
  return {
    missionId: typeof o.missionId === 'string' ? o.missionId : fail('missionId missing'),
    linkMode, startUtcMs: Math.trunc(need(o.startUtcMs, 'startUtcMs')), rate, validForS: need(o.validForS, 'validForS'),
    initialContact: typeof initial?.contact === 'boolean' ? initial.contact : true, initialSun: sun, events, power,
    track: track && GroundTrack.fromJson(track), keepState: o.keepState === true,
  };
}
function fail(why: string): never { throw new Error(why); }

/**
 * The one place that decides what sunlight the craft sees. The power model and the sun sensor channel both read it, so
 * they cannot disagree. Penumbra counts as sunlit. Unknown sun (schedule expired) counts as dark.
 */
export const SunModel = {
  /**
   * Direct solar illuminance above the atmosphere, lux: the CIE luminous solar constant is about 1.28e5 lx (Darula,
   * Kittler and Gueymard, Solar Energy 79, 2005). A real sensor reads a fraction of it that depends on its angle to the
   * Sun; the simulation uses the face-on value.
   */
  SUNLIT_LX: 128_000,
  lit: (sun: number): boolean => sun === 1 || sun === 2,
  illuminanceLx: (sun: number): number => (SunModel.lit(sun) ? SunModel.SUNLIT_LX : 0),
};
