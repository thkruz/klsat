/**
 * The state files of the simulator. Names and format are those of the Kotlin simulator (Java `.properties`), so either one
 * can go on where the other stopped, in the same folder.
 */
import { closeSync, existsSync, fsyncSync, mkdirSync, openSync, readFileSync, renameSync, rmSync, writeFileSync } from 'node:fs';
import { EOL } from 'node:os';
import { dirname, join, resolve } from 'node:path';
import { DatabaseSync } from 'node:sqlite';
import { LINK_STATE, linkPrefix } from '@klsat/core';
import type { KeyValueStore } from '@klsat/core';

/** Another program has the file. */
export class StateInUse extends Error {
  override name = 'StateInUse';
}

/** A state file that cannot be read. Nothing is replaced: its numbers may still be needed. */
export class StateUnreadable extends Error {
  override name = 'StateUnreadable';
}

/** The file that all craft shared before. */
const OLD_FILE = 'kv.properties';
const LINK = 'link.';

type Properties = Map<string, string>;

const SPACES = ' \t\f';
const ESCAPED: Record<string, string> = { t: '\t', n: '\n', r: '\r', f: '\f' };

/** The lines as `java.util.Properties` sees them: no blank or comment lines, and continued lines joined. */
function logicalLines(text: string): string[] {
  const lines: string[] = [];
  let line = '';
  let continued = false;
  const natural = text.split(/\r\n|\r|\n/);
  for (let i = 0; i < natural.length; i++) {
    let part = natural[i]!.replace(/^[ \t\f]+/, '');
    if (line === '') {
      if (part === '') { continued = false; continue; }
      if (part[0] === '#' || part[0] === '!') continue;
    }
    // An odd number of backslashes at the end: the last one joins the next line to this one.
    continued = (/\\*$/.exec(part)![0].length & 1) === 1;
    if (continued) part = part.slice(0, -1);
    line += part;
    if (!continued) { if (line !== '') lines.push(line); line = ''; }
  }
  if (line !== '') lines.push(line);
  return lines;
}

function unescape(s: string): string {
  return s.replace(/\\(u[0-9a-fA-F]{4}|[\s\S])/g, (_, c: string) => {
    if (c === 'u') throw new Error('Malformed \\uxxxx encoding.');
    return c.length > 1 ? String.fromCharCode(parseInt(c.slice(1), 16)) : (ESCAPED[c] ?? c);
  });
}

/** As `Properties.load` reads an input stream. */
function load(bytes: Uint8Array): Properties {
  const props: Properties = new Map();
  for (const line of logicalLines(Buffer.from(bytes).toString('latin1'))) {
    let end = 0;
    while (end < line.length && !`=:${SPACES}`.includes(line[end]!)) end += line[end] === '\\' ? 2 : 1;
    let start = end;
    while (start < line.length && SPACES.includes(line[start]!)) start++;
    if (line[start] === '=' || line[start] === ':') start++;
    while (start < line.length && SPACES.includes(line[start]!)) start++;
    props.set(unescape(line.slice(0, end)), unescape(line.slice(start)));
  }
  return props;
}

/** Plain ASCII, as `Properties.store` writes to an output stream. In a value only the first space needs a backslash. */
function escape(s: string, isKey: boolean): string {
  return s.replace(/[\\=:#! ]|[^\x20-\x7e]/g, (c, at: number) => {
    if (c === ' ') return isKey || at === 0 ? '\\ ' : ' ';
    if (c === '\t') return '\\t';
    if (c === '\n') return '\\n';
    if (c === '\r') return '\\r';
    if (c === '\f') return '\\f';
    if (c < ' ' || c > '~') return `\\u${c.charCodeAt(0).toString(16).toUpperCase().padStart(4, '0')}`;
    return `\\${c}`;
  });
}

function storeText(props: Properties): Buffer {
  // toString() names the time zone in the system language, and some of those letters would become NUL bytes here.
  const lines = [`#${new Date().toISOString()}`, ...[...props].map(([k, v]) => `${escape(k, true)}=${escape(v, false)}`)];
  return Buffer.from(lines.map((l) => l + EOL).join(''), 'latin1');
}

/** Properties from a whole file that a program wrote. It is never empty and holds no NUL byte. */
function readProperties(bytes: Uint8Array): Properties {
  if (bytes.length === 0) throw new Error('it is empty');
  if (bytes.includes(0)) throw new Error('it holds NUL bytes');
  return load(bytes);
}

/**
 * The values in a stored link file. A file that is there is never taken for a new one, because starting again would repeat
 * numbers: an empty one, one with NUL bytes (left by a power failure) and one without the state of link security are damaged.
 */
function readLinkFile(bytes: Uint8Array, scid: number): Properties {
  const values = readProperties(bytes);
  if (!values.get(linkPrefix(scid) + LINK_STATE)) throw new Error('the link state is missing');
  return values;
}

const reason = (e: unknown): string => (e instanceof Error ? e.message : String(e));

/**
 * Node has no file lock. SQLite has one, and it conflicts with the Java `FileChannel` lock of the Kotlin simulator in both
 * directions, so an exclusive transaction on the lock file keeps both out. Nothing is written: the file stays empty.
 * Returns null when another program holds it.
 */
function lock(path: string): DatabaseSync | null {
  let db: DatabaseSync | null = null;
  try {
    // When Java holds it, opening already fails.
    db = new DatabaseSync(path);
    db.exec('PRAGMA busy_timeout=0; BEGIN EXCLUSIVE');
    return db;
  } catch (e) {
    db?.close();
    // SQLITE_BUSY when Node holds it, an I/O error of the read (266) when Java does.
    const code = (e as { errcode?: number }).errcode;
    if (code === 5 || code === 266) return null;
    throw e;
  }
}

/** A properties file that belongs to this process until [close]. [read] throws when the text is damaged. */
class StateFile {
  readonly isNew: boolean;
  readonly props: Properties;
  private readonly path: string;
  private readonly held: DatabaseSync;

  constructor(path: string, what: string, read: (bytes: Uint8Array) => Properties) {
    this.path = path;
    const held = lock(`${path}.lock`);
    if (!held) {
      throw new StateInUse(`another simulator already runs ${what} in this folder (${path} is in use). Stop it, or start another craft. A copy of the same craft in another folder repeats its keys and numbers.`);
    }
    this.held = held;
    this.isNew = !existsSync(path);
    try {
      this.props = this.isNew ? new Map() : read(readFileSync(path));
    } catch (e) {
      this.close();
      const old = join(dirname(resolve(path)), OLD_FILE);
      const both = existsSync(old) ? ` Move ${old} away too: it can hold older values of the same craft, and they would be used again.` : '';
      throw new StateUnreadable(`the state file ${path} cannot be read (${reason(e)}). Move it away to start ${what} with a new state, then resynchronize link security.${both}`);
    }
  }

  write(): void {
    const tmp = `${this.path}.tmp`;
    writeFileSync(tmp, storeText(this.props));
    try { renameSync(tmp, this.path); } catch { rmSync(this.path, { force: true }); renameSync(tmp, this.path); }
  }

  /** On the disk before it replaces the old file, and at no time is there no file: link security counts on it. */
  writeForGood(): void {
    const tmp = `${this.path}.tmp`;
    const fd = openSync(tmp, 'w');
    try { writeFileSync(fd, storeText(this.props)); fsyncSync(fd); } finally { closeSync(fd); }
    renameSync(tmp, this.path);
    // The new name is in the directory, which Windows cannot sync.
    let folder: number;
    try { folder = openSync(dirname(resolve(this.path)), 'r'); } catch { return; }
    try { fsyncSync(folder); } catch (e) { if (process.platform !== 'win32') throw e; } finally { closeSync(folder); }
  }

  close(): void {
    if (this.held.isOpen) this.held.close();
  }
}

/**
 * What one craft keeps in [folder]; every put is written through. The space link has its own file, named after the
 * spacecraft ID because keys and numbers belong to that. Only this one is synced, so the craft without the link pays
 * nothing for it. Both are locked: two simulators with the same keys and numbers would send the same IVs.
 */
export class FileKeyValueStore implements KeyValueStore {
  private readonly craft: StateFile;
  private readonly link: StateFile | null = null;

  constructor(folder: string, craftId: string, scid: number | null) {
    mkdirSync(folder, { recursive: true });
    // The file that all craft shared before. It is read for a new state only, and it stays for the other craft.
    const oldFile = join(folder, OLD_FILE);
    const readOld = (read: (bytes: Uint8Array) => Properties): Properties => {
      try { return read(readFileSync(oldFile)); } catch (e) {
        throw new StateUnreadable(`the old state file ${oldFile} cannot be read (${reason(e)}). Move it away to start without its values, then resynchronize link security.`);
      }
    };
    let cached: Properties | null = null;
    const take = (into: StateFile, wanted: (name: string) => boolean): void => {
      cached ??= existsSync(oldFile) ? readOld(readProperties) : new Map();
      for (const [name, value] of cached) if (wanted(name)) into.props.set(name, value);
    };
    // By UTF-16 code unit, as Kotlin does it.
    const name = craftId.replace(/[^A-Za-z0-9-]/g, (c) => `_${c.charCodeAt(0).toString(16).padStart(4, '0')}`);
    this.craft = new StateFile(join(folder, `craft-${name}.properties`), `craft ${craftId}`, load);
    try {
      if (this.craft.isNew) take(this.craft, (n) => !n.startsWith(LINK));
      if (scid !== null) {
        const hex = scid.toString(16).padStart(3, '0');
        const file = new StateFile(join(folder, `link-${hex}.properties`), `spacecraft ID 0x${hex}`, (bytes) => readLinkFile(bytes, scid));
        this.link = file;
        if (file.isNew) take(file, (n) => n.startsWith(linkPrefix(scid)));
        if (file.props.size > 0 && file.isNew) { readOld((bytes) => readLinkFile(bytes, scid)); file.writeForGood(); }
      }
      if (this.craft.isNew && this.craft.props.size > 0) this.craft.write();
    } catch (e) {
      this.close();
      throw e;
    }
  }

  private fileOf(key: string): StateFile {
    return this.link && key.startsWith(LINK) ? this.link : this.craft;
  }

  getString(key: string): string | null {
    return this.fileOf(key).props.get(key) ?? null;
  }

  putString(key: string, value: string): void {
    const file = this.fileOf(key);
    const before = file.props.get(key);
    file.props.set(key, value);
    try {
      if (file === this.craft) file.write();
      else file.writeForGood();
    } catch (e) {
      // The caller goes on with the old value, so a later put of another key must not store this one.
      if (before === undefined) file.props.delete(key);
      else file.props.set(key, before);
      throw e;
    }
  }

  close(): void {
    this.link?.close();
    this.craft.close();
  }
}
