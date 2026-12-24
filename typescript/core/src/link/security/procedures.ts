import { bytesOf, concat, equalBytes, hex, toHex, uint } from '../../bytes.ts';
import { channelId, channelVc, SA_STATE, SecurityAssociation } from './associations.ts';
import type { SaState } from './associations.ts';
import { cmac, gcmOpen, gcmSeal, IV_BYTES, KEY_BYTES, MAC_BYTES } from './crypto.ts';
import { Key } from './keys.ts';
import type { KeyState } from './keys.ts';
import { LOG_CAPACITY, MAX_TC_SET, MAX_TM_SET, number96, SAFE_VCID, SecurityEvent } from './link-security.ts';
import type { LinkSecurity } from './link-security.ts';

// Procedure identifications, 355.1 table 5-1.
const KeyProc = { OTAR: 1, ACTIVATE: 2, DEACTIVATE: 3, VERIFY: 4 } as const;
const SaProc = {
  CREATE: 0x1, REKEY: 0x6, START: 0xb, STOP: 0xe, EXPIRE: 0x9, DELETE: 0x4, SET_ARSN: 0xa, SET_WINDOW: 0x5, READ_ARSN: 0x0, STATUS: 0xf,
} as const;
const Monitor = { PING: 1, LOG_STATUS: 2, DUMP_LOG: 3, ERASE_LOG: 4, SELF_TEST: 5, RESET_ALARM: 7 } as const;
const SAFE_SPIS = [4, 14];

// Create SA up to and after the first number. Service types and field lengths (EST 1, AST 1, IV 6, SN 6, PL 2, MAC 8 bits),
// then counted fields: encryption suite, IV, authentication suite, mask, ARSN, window. The suite numbers are our own:
// 1 is GCM, 2 is CMAC. The mask has ones for the VCID, and further for what 355.0 section 4.2.2.6.2 authenticates.
const CREATE_TC = { before: hex('401010' + '00' + '00' + '0102' + '0c0000fc0000ffffffffffffff' + '04'), between: hex('04'), numberSize: 4 };
const CREATE_TM = { before: hex('cc0010' + '0101' + '0c'), between: hex('0101' + '14000e00000000ffff000000000000000000000000' + '00' + '04'), numberSize: IV_BYTES };
const KEY_AT_OTAR = 2 + KEY_BYTES;
const CHALLENGE = 18;

type Reply = Uint8Array | null;

class Refused extends Error {}
const refuse = (why: string): never => { throw new Refused(why); };
function need(ok: boolean, why: string): asserts ok { if (!ok) refuse(why); }

/** Recipient side of the extended procedures, in the baseline layouts of 355.1 annex D. */
export function handleProcedure(ls: LinkSecurity, pdu: Uint8Array): Uint8Array[] {
  ls.lastRefusal = null;
  try {
    return run(ls, pdu);
  } catch (e) {
    if (!(e instanceof Refused)) throw e;
    ls.lastRefusal = e.message;
    ls.record(SecurityEvent.PROCEDURE_REFUSED, 0, pdu[0] ?? 0);
    return [];
  }
}

function run(ls: LinkSecurity, pdu: Uint8Array): Uint8Array[] {
  // Tag 8 bits, then the data field length in bits (355.1 sections 5.3.2.2 and 5.3.2.3).
  need(pdu.length >= 3, 'short PDU');
  need(uint(pdu, 1, 2) === (pdu.length - 3) * 8, 'length field does not match');
  need(!ls.blocked, 'the saved numbers belong to other keys');
  const tag = pdu[0], group = (tag >>> 4) & 3, id = tag & 0x0f, data = pdu.slice(3);
  need((tag & 0xc0) === 0, 'not a command of a CCSDS procedure');
  const reply = group === 0 ? keyManagement(ls, id, data) : group === 3 ? monitoring(ls, id, data) : saManagement(ls, group === 1, id, data);
  return reply === null ? [] : [concat([tag | 0x80], bytesOf(reply.length * 8, 2), reply)];
}

const saved = (ls: LinkSecurity): null => { ls.save(); return null; };
const distinct = (list: readonly number[]): boolean => new Set(list).size === list.length;
/** The unsigned fields of [octets] octets at every [step] octets. */
const fields = (data: Uint8Array, octets: number, step = octets): number[] =>
  Array.from({ length: data.length / step }, (_, i) => uint(data, i * step, octets));

// ---------------- keys ----------------

function keyManagement(ls: LinkSecurity, id: number, data: Uint8Array): Reply {
  switch (id) {
    case KeyProc.OTAR: return otar(ls, data);
    case KeyProc.ACTIVATE:
      transition(ls, data, 'pre-active', 'active');
      return saved(ls);
    case KeyProc.DEACTIVATE:
      return safely(ls, () => transition(ls, data, 'active', 'deactivated'));
    case KeyProc.VERIFY: return verify(ls, data);
    default: return refuse('procedure not supported');
  }
}

function otar(ls: LinkSecurity, data: Uint8Array): Reply {
  // Master key ID 2, IV 12, N encrypted (key ID 2, key 32), MAC 16; N up to 28 (D4.3.1).
  const block = data.length - 2 - IV_BYTES - MAC_BYTES;
  need(block > 0 && block % KEY_AT_OTAR === 0 && block / KEY_AT_OTAR <= 28, 'OTAR length');
  const masterId = uint(data, 0, 2), master = ls.keys.get(masterId);
  need(master !== undefined && master.master && (master.state === 'pre-active' || master.state === 'active'), `no usable master key ${masterId}`);
  const plain = gcmOpen(master.bytes, data.slice(2, 14), data.slice(14)) ?? refuse('OTAR key block does not authenticate');
  try {
    const uploads = fields(plain, 2, KEY_AT_OTAR).map((id, i) => new Key(id, 'pre-active', plain.slice(i * KEY_AT_OTAR + 2, (i + 1) * KEY_AT_OTAR)));
    need(distinct(uploads.map((k) => k.id)), 'repeated key ID');
    for (const k of uploads) {
      need(!k.master, `key ${k.id} is not a session key ID`);
      need(!ls.keys.isActive(k.id), `key ${k.id} is active`);
      need(!holdsKey(ls, k.id), `key ${k.id} is held by an SA`);
      // Also of keys that were replaced or destroyed: under any ID they could repeat a GCM IV.
      need(!ls.wasHeld(k) && !uploads.some((o) => o !== k && o.sameBytes(k)), `key ${k.id} repeats a key`);
    }
    // The first use makes a master key active (355.1 section 3.2.3.1).
    ls.keys.activate(masterId);
    uploads.forEach((k) => ls.hold(k));
  } finally {
    plain.fill(0);
  }
  return saved(ls);
}

const holdsKey = (ls: LinkSecurity, id: number): boolean => ls.associations().some((a) => a.keyId === id);

function transition(ls: LinkSecurity, data: Uint8Array, from: KeyState, to: 'active' | 'deactivated'): void {
  need(data.length > 0 && data.length % 2 === 0 && data.length / 2 <= 16, 'key ID list length');
  const ids = fields(data, 2);
  need(distinct(ids), 'repeated key ID');
  for (const id of ids) need(ls.keys.get(id)?.state === from, `key ${id} is not ${from}`);
  for (const id of ids) ls.keys.get(id)!.state = to;
}

function verify(ls: LinkSecurity, data: Uint8Array): Reply {
  // N of (key ID 2, challenge 16); reply N of (key ID 2, IV 12, encrypted challenge 16, MAC 16) (D4.3.4).
  need(data.length > 0 && data.length % CHALLENGE === 0 && data.length / CHALLENGE <= 21, 'verification length');
  const ids = fields(data, 2, CHALLENGE);
  need(distinct(ids), 'repeated key ID');
  for (const id of ids) need(ls.keys.get(id)?.master === false && ls.keys.isActive(id), `no active session key ${id}`);
  return concat(...ids.flatMap((id, i) => {
    // Frame numbers never reach this bit, so an answer cannot repeat the IV of a frame under the same key.
    const iv = ls.random(IV_BYTES);
    iv[0] |= 0x80;
    return [bytesOf(id, 2), iv, gcmSeal(ls.keys.get(id)!.bytes, iv, data.slice(i * CHALLENGE + 2, (i + 1) * CHALLENGE))];
  }));
}

// ---------------- security associations ----------------

/** Wrong numbers or windows here would shut SAFE out, so only a resynchronization changes them. */
const notForSafe = (sa: SecurityAssociation): void => need(
  !sa.uplink || (!SAFE_SPIS.includes(sa.spi) && !sa.channels.some((c) => channelVc(c) === SAFE_VCID)), `SA ${sa.spi} is for uplink VC 1`,
);

/** Refuses, and undoes, an action that would leave SAFE without an SA. */
function safely(ls: LinkSecurity, action: () => void): Reply {
  const worked = ls.safeChannelWorks();
  const keys = ls.keys.all().map((k) => [k, k.state] as const);
  const sas = ls.associations().map((a) => [a, { state: a.state, lastDirective: a.lastDirective, channels: a.channels }] as const);
  action();
  if (worked && !ls.safeChannelWorks()) {
    for (const [k, state] of keys) k.state = state;
    for (const [a, before] of sas) Object.assign(a, before);
    refuse('would leave uplink VC 1 without a working SA');
  }
  return saved(ls);
}

function saManagement(ls: LinkSecurity, uplink: boolean, id: number, data: Uint8Array): Reply {
  need(data.length >= 2, 'no SPI');
  const spi = uint(data, 0, 2), rest = data.slice(2);
  if (id === SaProc.CREATE) return create(ls, uplink, spi, rest);
  const sa = ls.table.get(spi);
  need(!sa || sa.uplink === uplink, `SPI ${spi} is in the other direction`);
  if (id === SaProc.STATUS) {
    need(rest.length === 0, 'SA status length');
    // Last directive, else the current state (355.1 section 5.5.1.10.3.4).
    return concat(data, [sa ? sa.lastDirective ?? SA_STATE[sa.state] : ls.deletedSpis.has(spi) ? SaProc.DELETE : 0]);
  }
  need(sa !== undefined, `no SA ${spi}`);
  switch (id) {
    case SaProc.START: return start(ls, sa, rest);
    case SaProc.STOP: return safely(ls, () => { move(sa, rest, 'operational', 'keyed', SaProc.STOP); sa.channels = []; });
    case SaProc.EXPIRE: return safely(ls, () => { move(sa, rest, 'keyed', 'unkeyed', SaProc.EXPIRE); sa.keyId = null; });
    case SaProc.DELETE:
      need(rest.length === 0, 'delete length');
      need(sa.state === 'unkeyed', `SA ${spi} is not unkeyed`);
      ls.table.delete(spi);
      ls.deletedSpis.add(spi);
      return saved(ls);
    case SaProc.REKEY: return rekey(ls, sa, rest);
    case SaProc.SET_ARSN: {
      need(rest.length === 12, 'sequence number length');
      notForSafe(sa);
      const n = sequence(sa.uplink, rest, 0);
      // A TM number is the GCM IV, so it only goes forward. For TC the book lets it go back (355.1 section 3.3.3.7).
      need(sa.uplink || (n >= sa.sequence && n >= ls.lastIv(ls.keys.get(sa.keyId))), `SA ${spi}: a TM number only goes forward`);
      sa.sequence = n;
      return saved(ls);
    }
    case SaProc.SET_WINDOW:
      need(rest.length === 4, 'window length');
      notForSafe(sa);
      need(uint(rest, 0, 4) > 0, 'window of zero');
      sa.window = uint(rest, 0, 4);
      return saved(ls);
    case SaProc.READ_ARSN:
      need(rest.length === 0, 'read length');
      return concat(data, bytesOf(sa.sequence, sa.uplink ? 4 : IV_BYTES)); // D5.7
    default: return refuse('procedure not supported');
  }
}

/** A 96-bit right-justified field (D5.4, D5.6). Numbers in the upper half of 32 bits (TC) or 62 bits (TM) are refused. */
function sequence(uplink: boolean, field: Uint8Array, at: number): bigint {
  const n = number96(field, at);
  need(n !== null && n <= (uplink ? MAX_TC_SET : MAX_TM_SET), 'sequence number too large');
  return n;
}

function move(sa: SecurityAssociation, rest: Uint8Array, from: SaState, to: SaState, directive: number): void {
  need(rest.length === 0, 'PDU length');
  need(sa.state === from, `SA ${sa.spi} is not ${from}`);
  sa.state = to;
  sa.lastDirective = directive;
}

function start(ls: LinkSecurity, sa: SecurityAssociation, rest: Uint8Array): Reply {
  need(rest.length > 0 && rest.length % 4 === 0, 'start length');
  need(sa.state === 'keyed', `SA ${sa.spi} is not keyed`);
  const channels = fields(rest, 4);
  need(distinct(channels), 'repeated channel');
  // 355.0 section 5.2 c).
  need(!sa.uplink || new Set(channels.map((c) => c >>> 6)).size === 1, 'a TC SA serves one virtual channel');
  for (const c of channels) {
    const vcid = channelVc(c), mapId = c & 0x3f;
    need(c === channelId(ls.scid, vcid, mapId), 'channel of another spacecraft or frame version');
    need(sa.uplink ? vcid <= 1 : vcid <= 2 && mapId === 0, 'channel does not exist');
  }
  sa.channels = channels;
  sa.state = 'operational';
  sa.lastDirective = SaProc.START;
  sa.startOrder = ++ls.startCounter;
  return saved(ls);
}

function rekey(ls: LinkSecurity, sa: SecurityAssociation, rest: Uint8Array): Reply {
  // Key ID 2, then the ARSN (TC) or IV (TM) in 96 bits (figure D-8).
  need(rest.length === 14, 'rekey length');
  need(sa.state === 'unkeyed', `SA ${sa.spi} is not unkeyed`);
  const keyId = uint(rest, 0, 2), key = ls.keys.get(keyId);
  need(key !== undefined && !key.master && key.state === 'active', `no active session key ${keyId}`);
  need(!holdsKey(ls, keyId), `key ${keyId} belongs to another SA`);
  // The number of the SA itself does not count here: another key has its own IVs.
  const n = sequence(sa.uplink, rest, 2);
  need(sa.uplink || n >= ls.lastIv(key), `key ${keyId} was used up to a higher number`);
  sa.sequence = n;
  sa.keyId = keyId;
  sa.keyPrint = key.fingerprint;
  sa.state = 'keyed';
  sa.lastDirective = SaProc.REKEY;
  return saved(ls);
}

/**
 * Create SA in the fields of 355.1 section 5.5.1.6.2. Only the two baseline configurations of 355.0 annex E can be
 * created, so apart from the first number and the window every octet has one right value.
 */
function create(ls: LinkSecurity, uplink: boolean, spi: number, rest: Uint8Array): Reply {
  need(spi >= 1 && spi <= 0xfffe, 'reserved SPI');
  need(!ls.table.has(spi), `SA ${spi} exists`);
  const { before, between, numberSize } = uplink ? CREATE_TC : CREATE_TM;
  const numberAt = before.length, betweenAt = numberAt + numberSize, windowAt = betweenAt + between.length;
  need(rest.length === windowAt + 4, 'create length');
  need(equalBytes(rest.slice(0, numberAt), before) && equalBytes(rest.slice(betweenAt, windowAt), between), 'not the baseline service of this direction');
  need(uint(rest, windowAt, 4) > 0, 'window of zero');
  const sa = new SecurityAssociation(spi, uplink);
  sa.sequence = uplink ? BigInt(uint(rest, numberAt, 4)) : sequence(false, rest, numberAt);
  need(sa.sequence <= (uplink ? MAX_TC_SET : MAX_TM_SET), 'sequence number too large');
  sa.window = uint(rest, windowAt, 4);
  sa.lastDirective = SaProc.CREATE;
  ls.table.set(spi, sa);
  ls.deletedSpis.delete(spi);
  return saved(ls);
}

// ---------------- monitoring ----------------

function monitoring(ls: LinkSecurity, id: number, data: Uint8Array): Reply {
  need(data.length === 0, 'data field must be empty');
  switch (id) {
    case Monitor.PING: return new Uint8Array(0);
    case Monitor.LOG_STATUS: return logStatus(ls);
    case Monitor.DUMP_LOG:
      // TLV per event: code, length in bits, SPI, sequence number or command tag.
      return concat(...ls.log.flatMap((e) => [[e.code, 0, 48], bytesOf(e.spi, 2), bytesOf(e.number, 4)]));
    case Monitor.ERASE_LOG:
      ls.log.length = 0;
      return logStatus(ls);
    case Monitor.SELF_TEST: return Uint8Array.of(selfTest() ? 0 : 0x80);
    case Monitor.RESET_ALARM:
      ls.alarm = false;
      return saved(ls);
    default: return refuse('procedure not supported');
  }
}

/** Events held and room left, 16 bits each (the sizes are managed parameters). */
const logStatus = (ls: LinkSecurity): Uint8Array => concat(bytesOf(ls.log.length, 2), bytesOf(LOG_CAPACITY - ls.log.length, 2));

/** AES-256-CMAC of the empty message (SP 800-38B) and a GCM round trip. */
function selfTest(): boolean {
  const key = hex('603deb1015ca71be2b73aef0857d77811f352c073b6108d72d9810a30914dff4'), iv = new Uint8Array(IV_BYTES);
  const back = gcmOpen(key, iv, gcmSeal(key, iv, key));
  return toHex(cmac(key, new Uint8Array(0))) === '028962f61b7bf89efc6b551f4667d983' && back !== null && equalBytes(back, key);
}
