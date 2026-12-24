import { mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { expect, test } from 'vitest';
import { testKeyText } from '../../core/test/ground.ts';
import { BadOption, parseOptions } from '../src/index.ts';

const T = ['--token', 'dev'];
const why = (args: string[], env = {}): string => { try { parseOptions(args, env); } catch (e) { expect(e).toBeInstanceOf(BadOption); return (e as Error).message; } return 'accepted'; };

test('defaults, and the token from the environment', () => {
  expect(parseOptions([], { KLSAT_DEV_TOKEN: 'abc' })).toEqual({ host: 'localhost', port: 8787, token: 'abc', captureDelayMs: 0, power: {}, link: true, stateFolder: '.klsat-sim' });
  expect(parseOptions(T, { KLSAT_DEV_TOKEN: 'abc' }).token).toBe('dev');
});

test('every argument', () => {
  const o = parseOptions([...T, '--host', 'h', '--port', '9', '--craft', 'klsat-2', '--sources', 'attitude=none', '--camera-url', 'http://localhost:1/x', '--capture-delay-ms', '5',
    '--power-lead-s', '1', '--power-stay-awake-s', '2', '--power-min-sleep-s', '3', '--power-reply-timeout-s', '4', '--power-command-grace-s', '5']);
  expect(o).toMatchObject({ host: 'h', port: 9, cameraUrl: 'http://localhost:1/x', captureDelayMs: 5, power: { leadS: 1, stayAwakeS: 2, minSleepS: 3, replyTimeoutS: 4, commandGraceS: 5 } });
  expect(o.profile).toMatchObject({ id: 'klsat-2', sources: { attitude: 'none' } });
});

test('what cannot be used is refused with its reason', () => {
  expect(why([])).toBe('need --token or KLSAT_DEV_TOKEN');
  expect(why([...T, '--nope', '1'])).toBe('unknown argument --nope');
  expect(why([...T, '--port'])).toBe('--port needs a value');
  expect(why([...T, '--port', 'x'])).toBe('--port needs a whole number');
  for (const port of ['0', '65536']) expect(why([...T, '--port', port])).toBe('--port must be from 1 to 65535');
  for (const host of ['localhost:9000', '::1', 'a/b', 'u@h', '']) expect(why([...T, '--host', host])).toMatch(/^--host must be/);
  for (const host of ['[::1]', '127.0.0.1', 'ground.example']) expect(why([...T, '--host', host])).toBe('accepted');
  expect(why([...T, '--craft', 'no-such-craft'])).toMatch(/^bad craft no-such-craft: /);
  expect(why([...T, '--sources', 'attitude=none'])).toBe('--sources needs --craft');
  expect(why([...T, '--craft', 'klsat-2', '--sources', 'wings=none'])).toMatch(/^bad --sources: /);
  expect(why([...T, '--camera-url', 'http://localhost:1'])).toBe('--camera-url needs --craft');
  expect(why([...T, '--craft', 'klsat-2', '--camera-url', 'nope'])).toBe('bad --camera-url: not an http address');
  expect(why([...T, '--craft', 'klsat-2', '--camera-url', 'http://user:secret@localhost:1'])).toBe('bad --camera-url: an address with a user name or password cannot be used');
});

test('the link: off, its own keys, or a bad key file', () => {
  const folder = mkdtempSync(join(tmpdir(), 'klsat-options-'));
  try {
    expect(parseOptions(T, { KLSAT_LINK: '0', KLSAT_LINK_KEYS: 'not read' }).link).toBe(false);
    const good = join(folder, 'keys.json'), bad = join(folder, 'bad.json');
    writeFileSync(good, testKeyText()); writeFileSync(bad, '{}');
    const own = parseOptions(T, { KLSAT_LINK_KEYS: good }).keys;
    expect(own).toBeDefined();
    expect(why(T, { KLSAT_LINK_KEYS: bad })).toMatch(/^bad link key file: /);
    expect(why(T, { KLSAT_LINK_KEYS: join(folder, 'none') })).toMatch(/^bad link key file: /);
  } finally { rmSync(folder, { recursive: true }); }
});
