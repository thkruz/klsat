import { spawn } from 'node:child_process';
import type { ChildProcess } from 'node:child_process';
import { once } from 'node:events';
import { existsSync, mkdtempSync, readFileSync, rmSync } from 'node:fs';
import { createServer } from 'node:http';
import type { AddressInfo } from 'node:net';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { afterEach, beforeEach, expect, test, vi } from 'vitest';
import { WebSocketServer } from 'ws';
import type { WebSocket } from 'ws';
import { createSimulator, parseOptions } from '../src/index.ts';
import type { Simulator } from '../src/index.ts';

/** A ground that only listens: enough to see the craft connect, talk and come back. */
class Ground {
  readonly server: WebSocketServer;
  readonly port: number;
  readonly visits: { url: string; ws: WebSocket; texts: string[]; packets: number; closed: string | null }[] = [];
  private constructor(server: WebSocketServer) {
    this.server = server;
    this.port = (server.address() as AddressInfo).port;
    server.on('connection', (ws, request) => {
      const visit = { url: request.url ?? '', ws, texts: [] as string[], packets: 0, closed: null as string | null };
      this.visits.push(visit);
      ws.on('message', (data, binary) => { if (binary) visit.packets++; else visit.texts.push(String(data)); });
      ws.on('close', (code, reason) => { visit.closed = `${code} ${reason}`; });
    });
  }
  static async open(options = {}): Promise<Ground> {
    const server = new WebSocketServer({ port: 0, host: '127.0.0.1', ...options });
    await once(server, 'listening');
    return new Ground(server);
  }
  close(): void { for (const c of this.server.clients) c.terminate(); this.server.close(); }
}

const MAIN = join(import.meta.dirname, '../src/main.ts');
const wait = (check: () => void, timeout = 10_000): Promise<void> => vi.waitFor(check, { timeout, interval: 20 });
let folder: string, ground: Ground, sims: Simulator[], programs: ChildProcess[], lines: string[];

beforeEach(async () => { folder = mkdtempSync(join(tmpdir(), 'klsat-sim-')); ground = await Ground.open(); sims = []; programs = []; lines = []; });
afterEach(async () => {
  await Promise.all(sims.map((s) => s.stop()));
  await Promise.all(programs.map(async (p) => { if (p.exitCode === null && p.signalCode === null) { p.kill('SIGKILL'); await once(p, 'exit'); } }));
  ground.close();
  rmSync(folder, { recursive: true, force: true, maxRetries: 10 });
});

function sim(args: string[] = [], link = {}): Simulator {
  const o = parseOptions(['--host', '127.0.0.1', '--port', String(ground.port), '--token', 'a b&c', ...args]);
  const s = createSimulator({ ...o, stateFolder: join(folder, 'state') }, (text) => lines.push(text), undefined, { retryMs: 50, ...link });
  sims.push(s);
  s.start();
  return s;
}

test('dials out with its token, says hello first and sends telemetry', async () => {
  sim();
  await wait(() => expect(ground.visits[0]?.packets).toBeGreaterThan(3));
  expect(ground.visits[0].url).toBe('/flight?token=a%20b%26c');
  expect(JSON.parse(ground.visits[0].texts[0])).toMatchObject({ type: 'hello', target: 'sim' });
  expect(lines[0]).toBe(`klsat sim, protocol v2, boot 1, target 127.0.0.1:${ground.port}`);
});

test('a craft from a profile names itself and its sources', async () => {
  sim(['--craft', 'klsat-2']);
  await wait(() => expect(ground.visits[0]?.packets).toBeGreaterThan(3));
  expect(ground.visits[0].texts[0]).toContain('"klsat-2"');
  expect(lines[0]).toMatch(/, craft KLSAT-2, sources \{.*attitude=simulated/);
});

test('comes back after a lost connection, with the same boot', async () => {
  const s = sim();
  await wait(() => expect(ground.visits[0]?.texts.length).toBeGreaterThan(0));
  ground.visits[0].ws.terminate();
  await wait(() => expect(ground.visits[1]?.packets).toBeGreaterThan(3));
  expect(s.core.bootCount).toBe(1);
  expect(lines.filter((l) => l.endsWith('retry in 50 ms'))).toHaveLength(1);
});

test('waits longer after each failed try, and keeps flying meanwhile', async () => {
  ground.close();
  sim();
  await wait(() => expect(lines.filter((l) => l.includes('retry in')).length).toBeGreaterThanOrEqual(3));
  expect(lines.filter((l) => l.includes('retry in')).slice(0, 3).map((l) => Number(/retry in (\d+) ms/.exec(l)![1]))).toEqual([50, 100, 200]);
  expect(lines.some((l) => l.includes('error:'))).toBe(false);
});

test('follows a ground that has moved', async () => {
  const old = createServer((_, response) => response.end()).listen(0, '127.0.0.1');
  old.on('upgrade', (request, socket) => socket.end(`HTTP/1.1 307 Moved\r\nLocation: ws://127.0.0.1:${ground.port}${request.url}\r\n\r\n`));
  await once(old, 'listening');
  try {
    sim(['--port', String((old.address() as AddressInfo).port)]);
    await wait(() => expect(ground.visits[0]?.packets).toBeGreaterThan(0));
    expect(ground.visits[0].url).toBe('/flight?token=a%20b%26c');
  } finally { old.close(); }
});

test('gives up on a ground that no longer answers', async () => {
  ground.close();
  ground = await Ground.open({ autoPong: false });
  sim([], { pingMs: 100 });
  await wait(() => expect(ground.visits.length).toBeGreaterThan(1));
  expect(lines.some((l) => l.startsWith('failure no answer to a ping'))).toBe(true);
});

test('what the ground sends in error does not end the program', async () => {
  sim();
  await wait(() => expect(ground.visits[0]?.packets).toBeGreaterThan(0));
  ground.visits[0].ws.send('not json'); ground.visits[0].ws.send(new Uint8Array([1, 2, 3]));
  const before = ground.visits[0].packets;
  await wait(() => expect((ground.visits[1] ?? ground.visits[0]).packets).toBeGreaterThan(ground.visits[1] ? 0 : before + 5));
});

test('a stop closes the connection properly and counts the next start as a new boot', async () => {
  const first = sim();
  await wait(() => expect(ground.visits[0]?.packets).toBeGreaterThan(0));
  await first.stop();
  await wait(() => expect(ground.visits[0].closed).toBe('1000 stop'));
  expect(first.core.linkConnected).toBe(false);
  expect(sim().core.bootCount).toBe(2);
});

test('power save closes the link, wakes at the alarm and writes both down', async () => {
  const s = sim();
  await wait(() => expect(ground.visits[0]?.packets).toBeGreaterThan(0));
  const { controller } = s.power;
  controller.asleep = true;
  s.power.armWake(400); s.power.enterSleep();
  await wait(() => expect(ground.visits[0].closed).toBe('1000 stop'));
  await wait(() => expect(lines).toContain('power radio-off'));
  expect(ground.visits).toHaveLength(1);
  await wait(() => expect(ground.visits[1]?.packets).toBeGreaterThan(0));
  expect(lines).toContain('power radio-on');
  const csv = readFileSync(join(folder, 'state', 'power-save.csv'), 'utf8').trim().split('\n');
  expect(csv[0]).toBe('utcIso,event,levelPct,volts');
  expect(csv.slice(1).every((l) => /^\d{4}-\d\d-\d\dT[\d:.]+Z,[a-z-]+,,$/.test(l))).toBe(true);
});

function program(args: string[], env = {}): { child: ChildProcess; out: () => string; err: () => string } {
  const child = spawn(process.execPath, [MAIN, ...args], { cwd: folder, env: { ...process.env, KLSAT_DEV_TOKEN: '', ...env }, windowsHide: true });
  programs.push(child);
  let out = '', err = '';
  child.stdout.on('data', (d) => { out += d; }); child.stderr.on('data', (d) => { err += d; });
  return { child, out: () => out, err: () => err };
}

test('the program runs, keeps its state in the folder it starts in, and refuses to share it', async () => {
  const args = ['--host', '127.0.0.1', '--port', String(ground.port), '--token', 'dev'];
  const one = program(args);
  await wait(() => expect(ground.visits[0]?.packets).toBeGreaterThan(0));
  expect(one.out()).toMatch(/^\[sim\] klsat sim, protocol v2, boot 1, /);
  expect(existsSync(join(folder, '.klsat-sim', 'craft-klsat-1.properties'))).toBe(true);
  const two = program(args);
  const [code] = await once(two.child, 'exit');
  expect(code).toBe(2);
  expect(two.err()).toContain('another simulator already runs');
  // A killed program leaves its state free for the next one.
  one.child.kill('SIGKILL');
  await once(one.child, 'exit');
  const three = program(args);
  await wait(() => expect(three.out()).toContain('boot 2,'));
});

test('the program says what is wrong with its arguments and stops', async () => {
  const p = program(['--nope', '1']);
  const [code] = await once(p.child, 'exit');
  expect(code).toBe(2);
  expect(p.err().trim()).toBe('unknown argument --nope');
});
