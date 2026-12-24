import { describe, expect, test } from 'vitest';
import { Opcode, Stage } from '../src/codec.ts';
import { Mode } from '../src/flight-core.ts';
import { PowerSaveController } from '../src/power-save.ts';
import type { PowerPlatform, PowerSaveConfig } from '../src/power-save.ts';
import { shared } from './ground.ts';
import { DONE, LinkRig } from './link-rig.ts';
import { Rig, scheduleJson, START_MONO } from './harness.ts';
import type { ScheduleOptions } from './harness.ts';

const { SET_MODE } = Opcode;
type Events = NonNullable<ScheduleOptions['events']>;
const PASSES: Events = [[100, 'LOS'], [1000, 'AOS'], [1100, 'LOS']];
const within = (n: number | null, from: number, to: number) => expect(n !== null && n >= from && n <= to, `${n} in ${from}..${to}`).toBe(true);
const instruction = (action: string, holdS?: number) => JSON.stringify({ type: 'contact_instruction', action, holdS });
const RELEASE = instruction('RELEASE'), hold = (s: number) => instruction('HOLD', s);

/** A craft in power save on a platform where only alarms run while it sleeps, like a phone in deep sleep. */
class Craft {
  readonly r = new Rig({ target: 'phone' });
  readonly log: string[] = [];
  asleep = false; radioOn = true; alarmAt: number | null = null;
  /** The delay of the last alarm, as it was armed. */
  armed = 0;
  /** True: a link opens whenever the craft is awake. Null: nobody opens or closes one. */
  ground: boolean | null;
  /** Answer to each contact request. */
  reply: string | null = null;
  requests = 0;
  readonly control: PowerSaveController;

  constructor(o: { schedule?: ScheduleOptions | null; interval?: number | null; ground?: boolean | null; refuse?: boolean; config?: Partial<PowerSaveConfig> } = {}) {
    const { r, log } = this, clock = r.clock, self = this;
    this.ground = o.ground === undefined ? true : o.ground;
    let refused = false;
    const platform: PowerPlatform = {
      get radioControllable() { return !refused; },
      enterSleep: () => {
        log.push('enterSleep'); self.asleep = true; r.core.linkClosed('link');
        if (o.refuse) { refused = true; log.push('radio-off-refused'); } else { self.radioOn = false; log.push('radio-off'); }
      },
      armWake: (ms) => { log.push('arm'); self.armed = ms; self.alarmAt = clock.mono + ms; },
      resume: () => { self.asleep = false; self.alarmAt = null; self.radioOn = true; log.push('radio-on'); },
      record: (event) => { log.push(event); },
    };
    this.control = new PowerSaveController(r.core, clock, platform, o.config);
    if (o.schedule !== null) r.schedule(o.schedule ?? { validForS: 90_000, events: PASSES });
    const s = o.interval === undefined ? 0 : o.interval;
    if (s !== null) expect(r.result(r.command(SET_MODE, [2, s >> 8, s & 0xff]))[0]).toBe(Stage.COMPLETED);
  }
  get alarmIn(): number | null { return this.alarmAt === null ? null : this.alarmAt - this.r.clock.mono; }
  notices(): any[] { return this.r.texts.map((t) => JSON.parse(t)).filter((o) => o.type === 'sleep_notice'); }
  say(text: string): void { this.r.core.onText(text); }
  run(seconds: number): this {
    const { r } = this, { clock, core } = r, end = clock.mono + seconds * 1000;
    while (clock.mono < end) {
      if (this.asleep) {
        if (this.alarmAt === null || this.alarmAt > end) { clock.mono = end; break; }
        clock.mono = Math.max(clock.mono, this.alarmAt); this.alarmAt = null; this.control.onAlarm();
        continue;
      }
      clock.mono += 100;
      if (this.ground && !core.linkConnected) core.linkOpened('link');
      if (this.ground === false) core.linkClosed('link');
      core.tick(clock.mono); this.control.onTick();
      const n = r.texts.filter((t) => t.includes('contact_request')).length;
      if (n > this.requests) { this.requests = n; if (this.reply) this.say(this.reply); }
    }
    return this;
  }
}

describe('sleep and wake', () => {
  /** Short timings, no command grace and no link, so that the plain cycle is what is tested. */
  const plain = (events: Events = PASSES, interval: number | null = 600) => new Craft({ schedule: { events }, interval, ground: null, config: { leadS: 20, stayAwakeS: 60, commandGraceS: 0 } });
  const recorded = (c: Craft) => c.r.all('housekeeping').filter((h) => h.playback);

  test('the mode and its interval persist, the others do not', () => {
    const r = new Rig(), again = () => { const { mode, engineeringIntervalS } = new Rig({}, { store: r.store }).core; return [mode, engineeringIntervalS]; };
    r.command(SET_MODE, [2, 1, 44]);
    expect([r.core.mode, r.core.engineeringIntervalS]).toEqual([Mode.POWER_SAVE, 300]); expect(again()).toEqual([Mode.POWER_SAVE, 300]);
    r.setMode(1); expect(again()[0]).toBe(0);
    for (const bad of [[3], [1, 0, 5], []]) expect(r.result(r.command(SET_MODE, bad))[0]).toBe(Stage.REJECTED);
    expect(new Rig().core.msToNextAos(START_MONO)).toBeNull();
  });

  test('never by default, in contact, without a schedule, or on an engineering link', () => {
    const off = plain(PASSES, null).run(600); expect([off.asleep, off.control.asleep]).toEqual([false, false]);
    expect(plain().run(90).asleep).toBe(false);
    for (const schedule of [null, { linkMode: 'ENGINEERING', contact: false }]) expect(new Craft({ schedule, ground: null }).run(60).asleep).toBe(false);
  });

  test('sleeps at LOS, samples every interval and wakes before AOS', () => {
    const c = plain(PASSES, 300).run(101), { core, clock } = c.r, t0 = clock.utcMs();
    expect(c.control.asleep).toBe(true); expect(c.armed, 'nearer than the wake before AOS').toBe(300_000);
    const before = core.recorderDepth;
    for (const n of [1, 2]) { c.run(300); expect([core.recorderDepth, c.control.asleep]).toEqual([before + n, true]); }
    within(c.armed, 270_000, 285_000); // the wake 20 s before AOS now
    c.run(280); expect(c.control.asleep).toBe(false);
    c.r.clear(); c.run(21); expect(core.contact).toBe(1);
    const times = recorded(c).map((h) => h.utcMs); expect(times.length).toBeGreaterThanOrEqual(3);
    expect(recorded(c).every((h) => h.mode === Mode.POWER_SAVE)).toBe(true); expect(times).toEqual(times.toSorted((a, b) => a - b));
    expect(times.some((t, i) => i > 0 && Math.abs(t - times[i - 1] - 300_000) <= 1000), 'the two samples are 300 s apart').toBe(true);
    expect(times.some((t) => Math.abs(t - t0 - 300_000) <= 1000), 'at the real time').toBe(true);
  });

  test('interval zero sleeps to AOS only, and gaps between passes', () => {
    const c = plain(PASSES, 0).run(101); within(c.armed, 878_000, 881_000); expect(c.run(900).asleep).toBe(false);
    expect(plain([[100, 'LOS'], [150, 'AOS']]).run(120).log, 'too short').not.toContain('enterSleep');
    const short = plain([[100, 'LOS'], [175, 'AOS']]).run(101); expect(short.asleep).toBe(true); within(short.armed, 53_000, 55_000);
  });
});

describe('contact control', () => {
  const craft = (reply: string | null, o: ConstructorParameters<typeof Craft>[0] = {}) => { const c = new Craft(o); c.reply = reply; return c; };
  const passes = (events: Events) => ({ schedule: { validForS: 90_000, events } });

  test('a release ends the contact after the command grace, for that pass', () => {
    const c = craft(RELEASE, { interval: 30 }).run(50);
    expect([c.requests, c.asleep], 'the SET_MODE command holds the craft for 60 s').toEqual([1, false]);
    c.run(15); expect([c.asleep, c.radioOn, c.r.core.contact]).toEqual([true, false, 1]);
    expect(c.notices()).toMatchObject([{ reason: 'released' }]);
    // Samples inside the released contact are recorded and the radio stays off.
    c.run(40); expect([c.asleep, c.radioOn]).toEqual([true, false]); expect(c.log).not.toContain('wake-contact');
    c.run(870); expect([c.asleep, c.radioOn, c.requests], 'awake before the next pass').toEqual([false, true, 1]);
    c.run(26); expect([c.requests, c.asleep], 'asked again and released again').toEqual([2, true]);
  });

  test('wakes 45 s before AOS, with the alarm armed before the radio goes off', () => {
    const c = craft(RELEASE).run(70); expect(c.asleep).toBe(true); within(c.alarmAt, START_MONO + 954_000, START_MONO + 956_000);
    const [arm, sleep, off] = ['arm', 'enterSleep', 'radio-off'].map((e) => c.log.indexOf(e));
    expect(arm >= 0 && arm < sleep && sleep < off, c.log.join()).toBe(true);
  });

  test('a hold keeps the radio on past LOS until it ends', () => {
    const c = craft(hold(200)).run(150); expect([c.asleep, c.radioOn, c.r.core.contact]).toEqual([false, true, 0]);
    c.run(60); expect([c.asleep, c.radioOn]).toEqual([true, false]); expect(c.log).toContain('hold-expired'); expect(c.notices()).toMatchObject([{ reason: 'hold-expired' }]);
  });

  test('a hold is capped, and can be renewed or released', () => {
    const c = craft(hold(100_000), passes([[100, 'LOS'], [9000, 'AOS']])).run(1700); expect(c.asleep).toBe(false);
    expect(c.run(200).asleep, 'at most 1800 s').toBe(true);
    const d = craft(hold(80)).run(70); d.say(hold(200)); expect(d.run(100).asleep).toBe(false);
    d.say(RELEASE); expect(d.run(1).asleep).toBe(true);
  });

  test('no answer counts as a release', () => {
    const c = craft(null).run(65); expect([c.asleep, c.radioOn]).toEqual([true, false]); expect(c.log).toContain('release-timeout');
  });

  test('an engineering wake leaves the radio off and arms again', () => {
    const c = craft(RELEASE, { interval: 100 }).run(70); c.log.length = 0; c.run(300);
    expect([c.asleep, c.radioOn, c.alarmAt === null]).toEqual([true, false, false]); expect(c.log).not.toContain('radio-on'); expect(c.log).toContain('wake-engineering');
  });

  test('another mode keeps the radio on and clears the hold', () => {
    const c = craft(hold(300)).run(70); c.r.setMode(1); c.run(500); expect([c.asleep, c.radioOn, c.r.core.mode]).toEqual([false, true, 1]);
  });

  test('a missed pass: awake through it, then asleep to the next', () => {
    const c = craft(RELEASE, passes([...PASSES, [2000, 'AOS'], [2100, 'LOS']])).run(70); c.ground = false;
    c.run(980); expect([c.asleep, c.radioOn]).toEqual([false, true]);
    c.run(60); expect(c.asleep).toBe(true); expect(c.log).toContain('pass-missed'); expect(c.alarmAt, 'no retry timer').toBeGreaterThan(START_MONO + 1_900_000);
  });

  test('two missed passes: tries on a timer until a link succeeds', () => {
    const c = craft(RELEASE, passes([...PASSES, [2000, 'AOS'], [2100, 'LOS'], [20_000, 'AOS']])).run(70); c.ground = false;
    c.run(2040); expect(c.asleep).toBe(true); within(c.alarmIn, 1_770_000, 1_800_000);
    c.log.length = 0; c.run(1820); expect(c.log).toContain('retry'); expect([c.asleep, c.radioOn]).toEqual([false, true]);
    c.run(130); expect([c.asleep, c.radioOn], 'off again after 2 minutes').toEqual([true, false]);
    c.ground = true; c.run(1900); expect(c.asleep).toBe(true); expect(c.alarmAt, 'no retry after a link').toBeGreaterThan(START_MONO + 19_000_000);
  });

  test('one missed pass is enough when the next is far away', () => {
    const c = craft(RELEASE, passes([...PASSES, [20_000, 'AOS']])).run(70); c.ground = false; c.run(1050); expect(c.asleep).toBe(true); within(c.alarmIn, 1_740_000, 1_800_000);
  });

  test('a platform that keeps its radio on still works', () => {
    const c = craft(RELEASE, { refuse: true }).run(70); expect([c.asleep, c.radioOn]).toEqual([true, true]); expect(c.log).toContain('radio-off-refused');
    expect(c.run(900).asleep).toBe(false);
  });

  test('playback goes out before a release takes effect', () => {
    const c = craft(RELEASE, { interval: 100 }).run(70); c.r.clear(); c.requests = 0; c.run(1000);
    expect(c.r.all('housekeeping').filter((h) => h.playback).length).toBeGreaterThanOrEqual(5); expect(c.asleep).toBe(true);
  });

  test('messages and instructions match the shared fixtures', () => {
    const fixtures = new Map<string, string>(shared('protocol/control-fixtures.json').map((f: any) => [f.name, f.text])), text = (n: string) => fixtures.get(n)!;
    const r = new Rig(); r.core.onText('{"type":"paired","missionId":"m-20261222-01"}'); r.clear();
    r.core.sendContactRequest(); r.core.sendSleepNotice('released', 1200, true); r.core.sendSleepNotice('los', null, false);
    expect(r.texts.map((t) => JSON.parse(t))).toEqual(['contact-request', 'sleep-notice', 'sleep-notice-no-next-contact'].map((n) => JSON.parse(text(n))));
    r.core.onText(text('contact-instruction-hold')); expect(r.core.takeInstruction()).toEqual({ hold: true, holdS: 300, atMono: r.clock.mono });
    r.core.onText(text('contact-instruction-release')); expect(r.core.takeInstruction()?.hold).toBe(false); expect(r.core.takeInstruction()).toBeNull();
  });
});

describe('the uplink window', () => {
  /** A craft with the space link, out of contact, that an authenticated frame has put in power save. */
  function outOfContact(events: Events) {
    const r = new LinkRig().connect().step(200), log: string[] = [];
    const platform: PowerPlatform = {
      radioControllable: true, enterSleep: () => { log.push('enterSleep'); }, armWake: () => {}, resume: () => {}, record: () => {},
    };
    const control = new PowerSaveController(r.core, r.clock, platform);
    r.core.onText(scheduleJson({ validForS: 90_000, contact: false, events }));
    expect(r.command(SET_MODE, [2, 0, 0])).toEqual(DONE);
    const run = (seconds: number): void => { for (let i = 0; i < seconds * 10; i++) { r.step(100, 100); control.onTick(); } };
    return { r, log, control, run };
  }

  test('the craft stays awake until the window ends, then sleeps', () => {
    const { log, control, run } = outOfContact([[1000, 'AOS'], [1100, 'LOS']]);
    run(55); expect([control.asleep, log]).toEqual([false, []]);
    run(10); expect([control.asleep, log]).toEqual([true, ['enterSleep']]);
  });

  test('a frame shortly before AOS leaves the contact request at AOS', () => {
    const { r, run } = outOfContact([[20, 'AOS'], [65, 'LOS']]);
    const requests = (): number => r.texts.filter((t) => t.includes('contact_request')).length;
    run(15); expect(r.command(1)).toEqual(DONE);
    expect(requests()).toBe(0);
    run(10); expect([r.core.contact, requests()]).toEqual([1, 1]);
  });
});
