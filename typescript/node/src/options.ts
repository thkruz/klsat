import { readFileSync } from 'node:fs';
import { KeyFile } from '@klsat/core';
import type { PowerSaveConfig } from '@klsat/core';
import { bundledProfile, parseProfile, withSources } from '@klsat/craft';
import type { CraftProfile } from '@klsat/craft';
import { renderedPictures } from './rendered-pictures.ts';

export interface SimOptions {
  host: string; port: number; token: string;
  /** Left out: KLSAT-1 on its bench. */
  profile?: CraftProfile;
  cameraUrl?: string;
  captureDelayMs: number;
  power: Partial<PowerSaveConfig>;
  /** False: plain packets only. */
  link: boolean;
  /** Keys to start with instead of the public training keys. They count only while there is no saved link state. */
  keys?: KeyFile;
  /** Folder for what the craft remembers. */
  stateFolder: string;
}
/** Arguments that cannot be used. The message is for the person who gave them. */
export class BadOption extends Error {}

const said = <T>(what: string, work: () => T): T => { try { return work(); } catch (e) { throw new BadOption(`${what}: ${(e as Error).message}`); } };
const POWER = { '--power-lead-s': 'leadS', '--power-stay-awake-s': 'stayAwakeS', '--power-min-sleep-s': 'minSleepS', '--power-reply-timeout-s': 'replyTimeoutS', '--power-command-grace-s': 'commandGraceS' } as const;

/** Reads the arguments of the simulator. They are the same as those of the Kotlin one. */
export function parseOptions(args: readonly string[], env: Record<string, string | undefined> = {}): SimOptions {
  const o: SimOptions = { host: 'localhost', port: 8787, token: env.KLSAT_DEV_TOKEN ?? '', captureDelayMs: 0, power: {}, link: env.KLSAT_LINK !== '0', stateFolder: '.klsat-sim' };
  let sources: string | undefined;
  for (let i = 0; i < args.length; i += 2) {
    const name = args[i], value = args[i + 1] as string | undefined;
    const text = (): string => { if (value === undefined) throw new BadOption(`${name} needs a value`); return value; };
    const whole = (): number => { if (!/^\d+$/.test(text())) throw new BadOption(`${name} needs a whole number`); return Number(value); };
    if (name in POWER) o.power[POWER[name as keyof typeof POWER]] = whole();
    // A bundled profile name, or the path of a profile file.
    else if (name === '--craft') o.profile = said(`bad craft ${text()}`, () => bundledProfile(text()) ?? parseProfile(readFileSync(text(), 'utf8')));
    else if (name === '--sources') sources = text();
    else if (name === '--host') o.host = text();
    else if (name === '--port') o.port = whole();
    else if (name === '--token') o.token = text();
    else if (name === '--camera-url') o.cameraUrl = text();
    else if (name === '--capture-delay-ms') o.captureDelayMs = whole();
    else throw new BadOption(`unknown argument ${name}`);
  }
  if (!o.token) throw new BadOption('need --token or KLSAT_DEV_TOKEN');
  // Checked here because the error of a failed connection would show the whole address, token included.
  if (o.port < 1 || o.port > 65_535) throw new BadOption('--port must be from 1 to 65535');
  if (!/^(\[[\da-f:.]+\]|[^\s:/?#@[\]\\]+)$/i.test(o.host) || !URL.canParse(`ws://${o.host}:${o.port}`)) throw new BadOption('--host must be a host name or address alone; an IPv6 address needs [ ]');
  const { cameraUrl } = o;
  if (cameraUrl !== undefined) {
    if (!o.profile) throw new BadOption('--camera-url needs --craft');
    said('bad --camera-url', () => renderedPictures(cameraUrl));
  }
  if (sources !== undefined) {
    const { profile } = o, wanted = sources;
    if (!profile) throw new BadOption('--sources needs --craft');
    o.profile = said('bad --sources', () => withSources(profile, wanted));
  }
  const file = env.KLSAT_LINK_KEYS;
  if (o.link && file) o.keys = said('bad link key file', () => KeyFile.parse(readFileSync(file, 'utf8')));
  return o;
}
