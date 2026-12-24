import { appendFileSync, existsSync, mkdirSync, writeFileSync } from 'node:fs';
import { dirname } from 'node:path';
import { PowerSaveController } from '@klsat/core';
import type { FlightClock, FlightCore, PowerPlatform, PowerSaveConfig } from '@klsat/core';
import type { FlightLink } from './flight-link.ts';

/** The longest delay that setTimeout takes; a longer one would fire at once. */
const MAX_DELAY_MS = 2 ** 31 - 1;

/**
 * Power save on a computer: sleeping closes the link, stops the ticks and switches the simulated radio off, and a timer
 * wakes the craft. Events go to [csv] in the form the phone uses (utcIso,event,levelPct,volts; the battery columns stay empty).
 */
export class SimPowerPlatform implements PowerPlatform {
  readonly radioControllable = true;
  readonly controller: PowerSaveController;
  private readonly makeLink: (onTick: (now: number) => void) => FlightLink;
  private readonly clock: FlightClock;
  private readonly log: (text: string) => void;
  private readonly csv: string;
  private link: FlightLink | null = null;
  private radioOff = false;
  /** Goes up at each sleep and wake, so that a slow end of an old link does not switch off the radio of a new one. */
  private generation = 0;
  private alarm: NodeJS.Timeout | undefined;

  constructor(core: FlightCore, clock: FlightClock, log: (text: string) => void, csv: string, makeLink: (onTick: (now: number) => void) => FlightLink,
    config: Partial<PowerSaveConfig> = {}) {
    this.clock = clock; this.log = log; this.csv = csv; this.makeLink = makeLink;
    this.controller = new PowerSaveController(core, clock, this, config);
  }

  startLink(): void {
    if (this.radioOff) { this.radioOff = false; this.record('radio-on'); }
    this.link ??= this.makeLink((now) => this.controller.onTick(now));
    this.link.start();
  }

  enterSleep(): void {
    const link = this.link, mine = ++this.generation;
    this.link = null;
    void link?.stop().catch((e) => this.log(`stop error: ${e}`)).then(() => { if (mine === this.generation) { this.radioOff = true; this.record('radio-off'); } });
  }

  armWake(delayMs: number): void {
    clearTimeout(this.alarm);
    const at = this.clock.monoMs() + delayMs;
    const wait = (): void => {
      const left = at - this.clock.monoMs();
      if (left > 0) { this.alarm = setTimeout(wait, Math.min(left, MAX_DELAY_MS)); return; }
      try { this.controller.onAlarm(); } catch (e) { this.log(`alarm error: ${e}`); }
    };
    this.alarm = setTimeout(wait, Math.min(Math.max(delayMs, 0), MAX_DELAY_MS));
  }

  resume(): void { this.generation++; this.startLink(); }

  record(event: string): void {
    this.log(`power ${event}`);
    try {
      if (!existsSync(this.csv)) { mkdirSync(dirname(this.csv), { recursive: true }); writeFileSync(this.csv, 'utcIso,event,levelPct,volts\n'); }
      appendFileSync(this.csv, `${new Date(this.clock.utcMs()).toISOString()},${event},,\n`);
    } catch (e) { this.log(`power-save csv: ${e}`); }
  }

  async stopAll(): Promise<void> { this.generation++; clearTimeout(this.alarm); await this.link?.stop(); }
}
