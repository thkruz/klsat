import { spawnSync } from 'node:child_process';
import { existsSync, mkdirSync, mkdtempSync, readFileSync, rmdirSync, rmSync, statSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { pathToFileURL } from 'node:url';
import { afterEach, beforeEach, describe, expect, test, vi } from 'vitest';
import { FlightCore, MemoryImageStore } from '@klsat/core';
import type { FlightClock } from '@klsat/core';
import { FileKeyValueStore, StateInUse, StateUnreadable } from '../src/state-files.ts';

/** The real files of the simulator. */
describe('state files', () => {
  let folder = '';
  let open: FileKeyValueStore[] = [];
  beforeEach(() => { folder = mkdtempSync(join(tmpdir(), 'klsat-state-')); open = []; });
  afterEach(() => { for (const s of open) s.close(); rmSync(folder, { recursive: true }); });

  const store = (craft: string, scid: number | null): FileKeyValueStore => { const s = new FileKeyValueStore(folder, craft, scid); open.push(s); return s; };
  const path = (name: string): string => join(folder, name);
  const text = (name: string): string => readFileSync(path(name), 'latin1');
  /** The names in a file that the store wrote, which has one value on each line. */
  const names = (name: string): string[] => text(name).split(/\r?\n/).filter((l) => l && !l.startsWith('#')).map((l) => l.slice(0, l.indexOf('='))).sort();
  const refused = (make: () => unknown): Error => { try { make(); } catch (e) { return e as Error; } throw new Error('it was not refused'); };

  test('two craft in one folder keep their own state', () => {
    const one = store('klsat-1', 0x0a1), two = store('klsat-2', 0x0a2);
    one.putString('counts', '1'); one.putString('link.0a1.sdls.state', '1:0:1');
    two.putString('counts', '2'); two.putString('link.0a2.sdls.state', '2:0:2');
    one.putString('other', '3');
    one.close(); two.close();
    const a = store('klsat-1', 0x0a1), b = store('klsat-2', 0x0a2);
    expect([a.getString('counts'), a.getString('link.0a1.sdls.state'), a.getString('other')]).toEqual(['1', '1:0:1', '3']);
    expect([b.getString('counts'), b.getString('link.0a2.sdls.state'), b.getString('other')]).toEqual(['2', '2:0:2', null]);
    expect(names('craft-klsat-1.properties')).toEqual(['counts', 'other']);
    expect(names('link-0a1.properties')).toEqual(['link.0a1.sdls.state']);
  });

  test('the system language does not get into the files', () => {
    // The low bytes of these letters include NUL, which marks a damaged file.
    const korean = vi.spyOn(Date.prototype, 'toString').mockReturnValue('GMT+0900 (\ub300\ud55c\ubbfc\uad6d \ud45c\uc900\uc2dc)');
    try {
      const s = store('klsat-1', 0x0a1);
      s.putString('link.0a1.sdls.state', '1:0:1'); s.close();
    } finally { korean.mockRestore(); }
    expect(text('link-0a1.properties')).toMatch(/^#[ -~]+\r?\n/);
    expect(store('klsat-1', 0x0a1).getString('link.0a1.sdls.state')).toBe('1:0:1');
  });

  test('a second simulator on the same state is refused', () => {
    const first = store('klsat-1', 0x0a1);
    const same = refused(() => store('klsat-1', 0x0a1));
    expect(same).toBeInstanceOf(StateInUse);
    expect(same.message).toContain('another simulator already runs craft klsat-1');
    expect(() => store('bench', 0x0a1), 'another craft with the same keys').toThrow(StateInUse);
    store('bench', null).close(); // the refused one holds nothing
    first.putString('counts', '1'); first.close();
    expect(store('klsat-1', 0x0a1).getString('counts')).toBe('1');
    expect(statSync(path('craft-klsat-1.properties.lock')).size).toBe(0);
  });

  test('a value that could not be stored is not stored later', () => {
    for (const [scid, key, other] of [[0x0a1, 'link.0a1.sdls', 'link.0a1.farm'], [null, 'a', 'b']] as const) {
      const name = scid === null ? 'craft-klsat-1.properties' : 'link-0a1.properties';
      const kv = store('klsat-1', scid); kv.putString(key, 'old');
      const block = path(`${name}.tmp`); mkdirSync(block);
      expect(() => kv.putString(key, 'refused')).toThrow(); expect(() => kv.putString(`${key}.new`, 'refused')).toThrow();
      expect(kv.getString(key)).toBe('old'); expect(kv.getString(`${key}.new`)).toBeNull();
      rmdirSync(block); kv.putString(other, '1'); kv.close();
      expect(text(name)).toContain(`${key}=old`); expect(names(name)).toEqual([key, other].sort());
    }
  });

  test('a file that cannot be read is named and kept', () => {
    writeFileSync(path('link-0a1.properties'), 'link.0a1.sdls=\\u00zz');
    const e = refused(() => store('klsat-1', 0x0a1));
    expect(e).toBeInstanceOf(StateUnreadable);
    expect(e.message).toContain('link-0a1.properties'); expect(e.message).toContain('Malformed \\uxxxx encoding.');
    expect(text('link-0a1.properties')).toBe('link.0a1.sdls=\\u00zz');
    store('klsat-1', null).close(); // nothing stays locked
  });

  test('a damaged link file is never new', () => {
    for (const damaged of ['', '\0\0\0', '#Mon\nlink.0a1.sdls.state={}\n\0', '#only a date\n', 'link.0a1.farm=1:0:0\n', 'link.0a1.sdls.state=\n']) {
      writeFileSync(path('link-0a1.properties'), damaged);
      const e = refused(() => store('klsat-1', 0x0a1));
      expect(e, damaged).toBeInstanceOf(StateUnreadable);
      expect(e.message).toContain('link-0a1.properties'); expect(e.message).not.toContain('kv.properties');
      expect(text('link-0a1.properties')).toBe(damaged);
    }
    writeFileSync(path('kv.properties'), 'counts=1\n');
    const e = refused(() => store('klsat-1', 0x0a1));
    expect(e).toBeInstanceOf(StateUnreadable);
    expect(e.message).toContain('link-0a1.properties'); expect(e.message).toContain('kv.properties');
    rmSync(path('link-0a1.properties')); store('klsat-1', 0x0a1).close(); // nothing stays locked
  });

  test('an old file that is damaged is named', () => {
    for (const damaged of ['counts=\\u00zz', '', '\0\0', 'counts=1\nlink.0a1.farm=1:0:0\n']) {
      writeFileSync(path('kv.properties'), damaged);
      const e = refused(() => store('klsat-1', 0x0a1));
      expect(e, damaged).toBeInstanceOf(StateUnreadable);
      expect(e.message).toContain('kv.properties');
      expect(text('kv.properties')).toBe(damaged);
      expect(existsSync(path('link-0a1.properties'))).toBe(false);
    }
    rmSync(path('kv.properties'));
    const kv = store('klsat-1', 0x0a1); kv.putString('counts', '1'); kv.putString('link.0a1.sdls.state', '{}'); kv.close();
    writeFileSync(path('kv.properties'), 'counts=\\u00zz');
    expect(store('klsat-1', 0x0a1).getString('counts'), 'it is not needed any more').toBe('1');
  });

  test('another process is refused too', () => {
    store('klsat-1', 0x0a1);
    const module = pathToFileURL(join(import.meta.dirname, '../src/state-files.ts')).href;
    const script = `import { FileKeyValueStore, StateInUse } from ${JSON.stringify(module)};
      try { new FileKeyValueStore(process.argv[1], 'klsat-1', 0x0a1); } catch (e) { if (!(e instanceof StateInUse)) throw e; console.error(e.message); process.exit(2); }`;
    const p = spawnSync(process.execPath, ['--input-type=module', '-e', script, folder], { encoding: 'utf8' });
    expect(p.status, p.stderr).toBe(2);
    expect(p.stderr).toContain('another simulator already runs');
  });

  test('the old file is read once', () => {
    const write = (counts: string, first: string, second: string): void =>
      writeFileSync(path('kv.properties'), `#old\ncounts=${counts}\nlink.0a1.sdls.state=${first}\nlink.0a2.sdls.state=${second}\n`);
    write('7', '7:0:0', '8:0:0');
    const a = store('klsat-1', 0x0a1);
    expect([a.getString('counts'), a.getString('link.0a1.sdls.state'), a.getString('link.0a2.sdls.state')]).toEqual(['7', '7:0:0', null]);
    a.putString('counts', '9'); a.close();
    expect(names('link-0a1.properties'), 'stored before the first change').toEqual(['link.0a1.sdls.state']);
    write('1', '1:0:0', '8:0:0');
    const b = store('klsat-1', 0x0a1);
    expect([b.getString('counts'), b.getString('link.0a1.sdls.state')]).toEqual(['9', '7:0:0']);
    expect(store('klsat-2', 0x0a2).getString('link.0a2.sdls.state')).toBe('8:0:0');
    expect(existsSync(path('kv.properties'))).toBe(true);
  });

  /** What `java.util.Properties.store` of JDK 21 wrote for these values. */
  const values: [string, string][] = [
    ['a key=with:#!', '  two leading, one=:#! trailing '], ['ctl', 'a\tb\nc\rd\fe\\f'], ['empty', ''], ['plain', '1:0:1'],
    ['uni\u00e9\u20ac', '\u00fc \u0001\u007f \ud83d\ude00'],
  ];
  const fromJava = [
    '#Thu Dec 24 05:59:50 EST 2026',
    String.raw`a\ key\=with\:\#\!=\  two leading, one\=\:\#\! trailing `,
    String.raw`ctl=a\tb\nc\rd\fe\\f`,
    'empty=',
    String.raw`plain=1\:0\:1`,
    String.raw`uni\u00E9\u20AC=\u00FC \u0001\u007F \uD83D\uDE00`,
  ];

  test('reads and writes text as Java does', () => {
    writeFileSync(path('craft-klsat-1.properties'), fromJava.map((l) => `${l}\r\n`).join(''));
    const kv = store('klsat-1', null);
    for (const [key, value] of values) expect(kv.getString(key), key).toBe(value);
    kv.putString('plain', '1:0:1');
    expect(text('craft-klsat-1.properties').split(/\r?\n/).slice(1, -1).sort()).toEqual(fromJava.slice(1).sort());
  });

  /** The expected values are what `Properties.load` of JDK 21 made of this text. */
  test('reads comments, separators and continued lines as Java does', () => {
    writeFileSync(path('craft-klsat-1.properties'),
      '  # c \\\n! d\n\n k1\\\n   continued\\\r\n\there\r\nk2 : v:=\rk3\t\t=  =x\nk\\ \\=4=\\q\\u00E9\nbare\n\\\n#notcomment=1\nk5=a\\\\\nk6=a\\\n\nk7=end\\', 'latin1');
    const kv = store('klsat-1', null);
    const expected = { k1continuedhere: '', k2: 'v:=', k3: '=x', 'k =4': 'q\u00e9', bare: '', k5: 'a\\', k6: 'a', k7: 'end' };
    for (const [key, value] of Object.entries(expected)) expect(kv.getString(key), key).toBe(value);
    expect(kv.getString('#notcomment')).toBeNull(); expect(kv.getString('notcomment')).toBeNull();
  });

  test('a craft ID that is not safe in a file name is encoded', () => {
    store('a b/\u00e9', null).putString('counts', '1');
    expect(existsSync(path('craft-a_0020b_002f_00e9.properties'))).toBe(true);
  });

  /** The core on the real store: numbers go on after a restart, and the craft without the link does not touch the link file. */
  test('the core on the real store', () => {
    let mono = 1000;
    const clock: FlightClock = { monoMs: () => mono, utcMs: () => 1_797_638_400_000 + mono };
    const run = (link: boolean): Uint8Array[] => {
      const sent: Uint8Array[] = [];
      const kv = store('klsat-1', 0x0a1);
      const sink = { sendText: (): void => {}, sendBinary: (p: Uint8Array): void => { sent.push(p); } };
      const core = new FlightCore(link ? { link: { scid: 0x0a1 } } : {}, { clock, sink, store: kv, images: new MemoryImageStore() });
      core.linkOpened(sent); core.sendHello(); core.onText(`{"type":"paired","missionId":"m-1"${link ? ',"link":1' : ''}}`);
      for (let i = 0; i < 40; i++) { mono += 50; core.tick(mono); }
      core.linkClosed(sent);
      kv.close();
      return sent;
    };
    run(false); expect(existsSync(path('link-0a1.properties'))).toBe(false);
    const first = run(true), second = run(true);
    expect(first.length).toBeGreaterThan(0); expect(first.every((p) => p.length === 1279)).toBe(true);
    const all = [...first, ...second].map((p) => Buffer.from(p).toString('hex'));
    expect(new Set(all).size).toBe(all.length);
    expect([...new Set([...names('link-0a1.properties'), 'link.0a1.farm'])].sort()).toEqual(['link.0a1.farm', 'link.0a1.sdls.state', 'link.0a1.tmCounts']);
  });
});
