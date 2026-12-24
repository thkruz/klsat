import { describe, expect, test } from 'vitest';
import { bytesOf, concat, hex, toHex, uint } from '../src/bytes.ts';
import { channelId } from '../src/link/security/associations.ts';
import { gcmOpen } from '../src/link/security/crypto.ts';
import { KeyFile } from '../src/link/security/keys.ts';
import { LINK_STATE, LinkSecurity, MAX_TC_NUMBER } from '../src/link/security/link-security.ts';
import { MemoryStore } from '../src/store.ts';
import { KEY_IDS, otar, pdu, SCID, tcFrame, testKey, testKeys, testKeyText, u16 } from './ground.ts';

class Disk extends MemoryStore {
  writes = 0; fails = false;
  override putString(key: string, value: string): void { this.writes++; if (this.fails) throw new Error('disk'); super.putString(key, value); }
  get state(): string { return this.values.get(LINK_STATE) ?? ''; }
}
const setup = (store = new Disk(), keys = testKeys()) => ({ store, link: new LinkSecurity(SCID, store, keys, (n) => new Uint8Array(n).fill(5)) });
const tc = (spi: number, key: number, number: number, more: { vc?: number; map?: number } = {}) => tcFrame({ spi, key: testKey(key), number, ...more });
const send = (l: LinkSecurity, number: number) => l.processTc(tc(1, 128, number)).status;
const header = (vc: number) => Uint8Array.of(0x0a, 0x11 | (vc << 1), 7, 7, 0x18, 0);
/** One protected telemetry frame, or null. */
const tm = (l: LinkSecurity, vc = 0, data: Uint8Array = new Uint8Array(1)) => {
  const p = l.applyTm(header(vc), data);
  return p && concat(header(vc), p.header, p.data, p.trailer);
};
const iv = (l: LinkSecurity) => uint(tm(l)!, 12, 8);
/** A key file whose octets come from the key IDs by [octet]. */
const file = (octet: (id: number) => number) => {
  const root = JSON.parse(testKeyText());
  for (const k of root.keys) k.hex = toHex(testKey(octet(k.id)));
  return KeyFile.from(root);
};
const isTm = (id: number) => id >= 131 && id <= 133;
const fresh = () => file((id) => id + 60);
const newTm = () => file((id) => (isTm(id) ? id + 60 : id));
const first = (n: number) => ({ 1: n, 2: n, 4: n });
const bounds = (store: MemoryStore) => Object.values(JSON.parse(store.getString(LINK_STATE) ?? '{"iv":{}}').iv).map(Number);

describe('link security', () => {
  test('accepts an authentic command', () => {
    const { link } = setup(), r = link.processTc(tc(1, 128, 1));
    expect(r).toMatchObject({ status: 'ok', stored: true });
    expect([...r.data!]).toEqual([1, 2, 3]);
    expect(link.association(1)!.sequence).toBe(1n);
    expect(link.processTc(tc(4, 130, 1, { vc: 1 })).status).toBe('ok');
  });

  test('only the VCID of the primary header is authenticated; segment header, SPI, number and data are', () => {
    for (const at of [0, 1, 3, 4]) {
      const f = tc(1, 128, 1);
      f[at] ^= 1;
      expect(setup().link.processTc(f).status, `octet ${at} is outside the mask`).toBe('ok');
    }
    const { link } = setup();
    for (const at of [5, 11, 12, 14, tc(1, 128, 1).length - 1]) {
      const f = tc(1, 128, 1);
      f[at] ^= 0x40;
      expect(at === 5 ? ['bad-mac', 'bad-spi'] : ['bad-mac'], `octet ${at}`).toContain(link.processTc(f).status);
    }
    expect(link.association(1)!.sequence).toBe(0n);
  });

  test('anti-replay window', () => {
    const { link } = setup();
    const expected: [number, string][] = [[0, 'bad'], [1025, 'bad'], [1024, 'ok'], [1024, 'bad'], [3, 'bad'], [2049, 'bad'], [2048, 'ok']];
    for (const [n, status] of expected) expect(send(link, n), `${n}`).toBe(status === 'ok' ? 'ok' : 'bad-sequence');
  });

  test('bad security association', () => {
    const { link } = setup(), bad = (f: Uint8Array, why?: string) => expect(link.processTc(f).status, why).toBe('bad-spi');
    bad(tc(99, 128, 1));
    bad(tc(11, 128, 1), 'a standby SA is not operational');
    bad(tc(17, 131, 1), 'downlink SA');
    bad(tc(1, 128, 1, { vc: 1 }), 'other channel');
    bad(tc(1, 128, 1, { map: 1 }), 'other MAP');
    for (let n = 0; n < 28; n++) expect(link.processTc(tc(1, 128, 1).slice(0, n)).status).not.toBe('ok');
    link.keys.deactivate(128);
    bad(tc(1, 128, 1), 'key not active');
  });

  // 355.1 figure 4-1: 1, 100, alarm, bad SN, bad MAC, bad SA, last SPI, 8 LSBs of the number.
  test('frame security report', () => {
    const { link, store } = setup(), report = (what: string) => expect(toHex(link.fsr())).toBe(what);
    report('c0000000');
    send(link, 0x101); report('c0000101');
    link.processTc(tc(1, 129, 0x102)); report('ca000102');
    send(link, 0x101); report('cc000101');
    link.processTc(tc(0x1234, 128, 0x1ff)); report('c91234ff');
    send(link, 0x102); report('c8000102'); // the flags clear, the alarm stays
    link.close();
    expect(setup(store).link.fsr()[0], 'the alarm survives a restart').toBe(0xc8);
    link.handle(pdu(0x37)); report('c0000102');
  });

  test('protects telemetry', () => {
    const { link } = setup(), data = Uint8Array.from({ length: 1073 }, (_, i) => i);
    for (const vc of [0, 1, 2]) {
      const spi = 17 + vc, frame = tm(link, vc, data)!;
      expect(frame.length).toBe(6 + 14 + data.length + 16);
      expect(uint(frame, 6, 2)).toBe(spi);
      expect(toHex(frame.slice(8, 20))).toBe('000000000000000000000001');
      // Masked header (VCID only), SPI, IV masked out.
      const aad = concat([0, vc << 1, 0, 0, 0, 0, 0, spi], new Uint8Array(12));
      expect(toHex(gcmOpen(testKey(131 + vc), frame.slice(8, 20), frame.slice(20), aad)!)).toBe(toHex(data));
    }
    expect(iv(link)).toBe(2);
    link.keys.deactivate(131);
    expect(tm(link), 'nothing leaves in the clear').toBeNull();
    expect(tm(link, 3)).toBeNull();
  });

  test('TC numbers survive a restart', () => {
    const { link, store } = setup();
    expect(send(link, 500)).toBe('ok');
    const after = setup(store).link;
    expect([send(after, 500), send(after, 501)]).toEqual(['bad-sequence', 'ok']);
  });

  test('no IV repeats across restarts', () => {
    const store = new Disk(), seen: number[] = [];
    for (let i = 0; i < 4; i++) { const { link } = setup(store); for (let n = 0; n < 3; n++) seen.push(iv(link)); }
    expect(new Set(seen).size).toBe(12);
    expect(Math.max(...seen), 'each restart resumes past the saved bound').toBe(3 * 4097 + 3);
  });

  test('a bound is stored before the first frame, also after a restart and a rekey', () => {
    const store = new Disk();
    const frame = (l: LinkSecurity) => { const n = iv(l); expect(bounds(store).some((b) => b >= n + 2048)).toBe(true); return n; };
    const { link } = setup(store);
    expect([frame(link), frame(link)]).toEqual([1, 2]);
    const after = setup(store).link;
    expect(frame(after)).toBe(4098);
    // A new key on the standby SA: its own bound, before its first frame.
    const own = bounds(store).length;
    for (const p of [otar([134, testKey(40)]), pdu(0x02, u16(134)), pdu(0x26, u16(27), u16(134), bytesOf(500, 12)), pdu(0x2b, u16(27), bytesOf(channelId(SCID, 0), 4))]) {
      expect(after.handle(p).length).toBe(0); expect(after.lastRefusal).toBeNull();
    }
    expect(frame(after)).toBe(501); expect(bounds(store).length).toBe(own + 1);
    expect(frame(setup(store).link)).toBe(501 + 4096 + 1);
  });

  test('a store that fails for a while stops nothing', () => {
    const { link, store } = setup();
    const frames = (n: number) => { let sent = 0; for (let i = 0; i < n; i++) if (tm(link)) sent++; return sent; };
    expect(frames(1)).toBe(1);
    store.fails = true; const before = store.writes;
    expect(frames(3000)).toBe(3000); expect(store.writes).toBeGreaterThan(before);
    store.fails = false; expect(frames(3000)).toBe(3000);
    store.fails = true;
    const last = frames(9000);
    expect(last >= 2048 && last <= 4096, `then it stops: ${last}`).toBe(true);
    store.fails = false; expect(frames(10)).toBe(10);
  });

  test('telemetry counters are saved rarely', () => {
    const { link, store } = setup(), before = store.writes;
    for (let i = 0; i < 2049; i++) tm(link);
    expect(store.writes - before).toBe(1);
    tm(link);
    expect(store.writes - before).toBe(2);
  });

  test('forged frames cause no write', () => {
    const { link, store } = setup();
    send(link, 1); const before = store.writes;
    for (let i = 0; i < 50; i++) { link.processTc(tc(1, 99, i)); link.processTc(tc(i, 128, 1)); send(link, 1); }
    expect(store.writes).toBe(before);
    link.close(); link.close();
    expect(store.writes, 'one for the alarm').toBe(before + 1);
  });

  test('a number that is not on disk is reported', () => {
    const { link, store } = setup(), at = (n: number) => { const { status, stored } = link.processTc(tc(1, 128, n)); return [status, stored]; };
    expect(at(1)).toEqual(['ok', true]);
    store.fails = true; expect(at(2)).toEqual(['ok', false]);
    store.fails = false; expect(at(3)).toEqual(['ok', true]);
  });

  describe('reset', () => {
    test('resynchronization', () => {
      const { link } = setup(), at = (n: number) => file((id) => (isTm(id) ? n + id : id));
      send(link, 700); tm(link); link.keys.deactivate(128);
      expect(() => link.reset(testKeys(), first(5000)), 'TM keys must be new').toThrow();
      expect(() => link.reset(at(10), { 1: 5000, 2: 5000 })).toThrow();
      expect(link.keys.get(128)!.state, 'a refused reset changes nothing').toBe('deactivated');
      link.reset(at(10), { 1: 5000, 2: 1, 4: 30 });
      expect([700, 4999, 5000].map((n) => send(link, n))).toEqual(['bad-sequence', 'bad-sequence', 'ok']);
      expect(link.nextTcNumbers()).toEqual({ 1: 5001, 2: 1, 4: 30, 11: 1, 12: 1, 14: 1 });
      tm(link);
      link.reset(at(20), first(10));
      expect(link.nextTcNumbers(), 'never goes back').toMatchObject({ 1: 5001, 2: 10, 4: 30 });
      expect(() => link.reset(at(10), first(10)), 'used before the last reset').toThrow();
      expect(iv(link), 'a new key starts at one').toBe(1);
    });

    test('an old key at the last number that can be set is refused', () => {
      const { link } = setup();
      link.handle(pdu(0x15, u16(1), bytesOf(MAX_TC_NUMBER, 4))); expect(link.lastRefusal).toBeNull();
      expect(send(link, 2 ** 31 - 1)).toBe('ok');
      expect(() => link.reset(newTm(), first(1))).toThrow();
    });

    test('new keys start the numbers again', () => {
      const { link, store } = setup();
      link.handle(pdu(0x15, u16(1), bytesOf(MAX_TC_NUMBER, 4)));
      expect(send(link, Number(MAX_TC_NUMBER))).toBe('ok');
      expect(() => link.reset(newTm(), first(1)), 'numbers of an old key only go forward').toThrow();
      // The used up octets under the key ID of SAFE.
      expect(() => link.reset(file((id) => (id === 130 ? 128 : id + 60)), first(1))).toThrow();
      expect(() => link.reset(fresh(), { ...first(1), 4: 2 ** 31 })).toThrow();
      link.reset(fresh(), first(1));
      expect(link.processTc(tc(1, 188, 1)).status).toBe('ok');
      expect(link.processTc(tc(4, 190, 1, { vc: 1 })).status).toBe('ok');
      // The same key again keeps its number, also after a restart.
      const after = setup(store).link;
      after.reset(file((id) => (isTm(id) ? id + 30 : id + 60)), first(1));
      expect(after.nextTcNumbers()).toEqual({ 1: 2, 2: 1, 4: 2, 11: 1, 12: 1, 14: 1 });
    });

    test('a damaged state blocks the link until a reset', () => {
      const { link, store: good } = setup();
      send(link, 5); tm(link);
      const state = good.state;
      for (const text of ['', '7', `{${toHex(testKey(128))}`, state.slice(0, -40), state.replace('"sas"', '"x"'), state.replace('"version":2', '"version":3')]) {
        const store = new Disk([[LINK_STATE, text]]), l = setup(store).link;
        expect(l.blocked && l.damaged).toBe(true);
        expect(tm(l)).toBeNull(); expect(l.canSend(0)).toBe(false);
        expect(l.processTc(tc(1, 128, 6)).status).toBe('bad-spi');
        expect(l.processTc(tc(4, 130, 6, { vc: 1 })).status).toBe('bad-spi');
        l.close();
        expect(store.state, 'it stays as it is').toBe(text);
        expect(() => l.reset(testKeys(), first(9)), 'numbers of the first keys are lost').toThrow();
        expect(() => l.reset(file((id) => (id === 129 ? id : id + 60)), first(9))).toThrow();
        l.reset(fresh(), first(9));
        expect(l.processTc(tc(4, 190, 9, { vc: 1 })).status).toBe('ok');
        expect(tm(l)).not.toBeNull();
        expect(setup(store).link.blocked).toBe(false);
      }
    });

    test('one that is not stored changes nothing', () => {
      const { link, store } = setup();
      send(link, 5);
      expect(store.state).toContain(toHex(testKey(128)));
      store.fails = true; expect(() => link.reset(fresh(), first(1))).toThrow('stored');
      store.fails = false;
      expect(send(link, 6)).toBe('ok'); expect(tm(link)).not.toBeNull();
      expect(link.processTc(tc(1, 188, 7)).status).toBe('bad-mac');
      expect(store.state).not.toContain(toHex(testKey(188)));
      link.reset(fresh(), first(1)); // and is not refused as used
    });
  });

  test('key file and secrecy', () => {
    const { link } = setup(), secret = toHex(testKey(128)), text = testKeyText();
    expect(link.trainingKeys).toBe(true);
    for (const shown of [String(link.keys.get(128)), JSON.stringify(link.keys.all()), JSON.stringify([...testKeys().keys]), JSON.stringify(link.associations(), (_, v) => (typeof v === 'bigint' ? `${v}` : v))]) {
      expect(shown).not.toContain(secret);
      expect(shown).not.toContain('128,128,128');
    }
    const without = JSON.parse(text); without.keys.pop();
    for (const bad of [text.slice(0, -3), JSON.stringify(without), text.replace(secret, secret.slice(2)), text.replace(secret, `zz${secret.slice(2)}`), text.replace('"version":1', '"version":2')]) {
      let error: any = null;
      try { KeyFile.parse(bad); } catch (e) { error = e; }
      expect(error?.message).toMatch(/^key file: /);
      expect(error.message).not.toMatch(/8080|8181/);
      expect(error.cause).toBeUndefined();
    }
  });

  test('the first session keys must be active', () => {
    for (const state of ['pre-active', 'deactivated']) for (const id of KEY_IDS.slice(1)) {
      const root = JSON.parse(testKeyText());
      root.keys.find((k: any) => k.id === id).state = state;
      expect(() => KeyFile.from(root), `${id} ${state}`).toThrow();
    }
  });
});

describe('extended procedures', () => {
  const channel = (vc: number, map = 0, scid = SCID) => bytesOf(channelId(scid, vc, map), 4);
  const gvc = channel(1);
  const rekey = (tag: number, spi: number, key: number, number: number | bigint = 0) => pdu(tag, u16(spi), u16(key), bytesOf(number, 12));
  const key = (id: number, material = 40 + id - 134): [number, Uint8Array] => [id, testKey(material)];
  const rig = () => {
    const { link, store } = setup();
    const snapshot = () => { link.save(); return store.state; };
    const done = (p: Uint8Array) => { const out = link.handle(p); expect(link.lastRefusal, toHex(p)).toBeNull(); return out; };
    const refused = (p: Uint8Array) => {
      const before = snapshot();
      expect(link.handle(p).length).toBe(0);
      expect(link.lastRefusal, toHex(p)).not.toBeNull();
      expect(snapshot(), toHex(p)).toBe(before);
    };
    const reply = (p: Uint8Array) => { const out = done(p); expect(out.length).toBe(1); return toHex(out[0]); };
    return { link, store, snapshot, done, refused, reply };
  };
  const changed = (p: Uint8Array, at: number, change: (v: number) => number) => { const out = p.slice(); out[at] = change(out[at]); return out; };

  test('changes a key without a gap', () => {
    const { link, store, done } = rig(), state = (id: number) => link.keys.get(id)!.state;
    done(otar(key(134), key(135)));
    expect(state(134)).toBe('pre-active');
    done(pdu(0x02, u16(134), u16(135)));
    expect(state(134)).toBe('active');
    const challenge = new Uint8Array(16).fill(9), [answer] = done(pdu(0x04, u16(134), challenge));
    expect(toHex(answer)).toMatch(/^840170008685(05){11}/);
    expect(answer.length).toBe(3 + 46);
    expect(gcmOpen(testKey(40), answer.slice(5, 17), answer.slice(17))).toEqual(challenge);
    done(rekey(0x16, 14, 134, 50));
    expect(link.association(14)!.state).toBe('keyed');
    done(pdu(0x1b, u16(14), gvc));
    expect(link.association(14)!.state).toBe('operational');
    expect([50, 51].map((n) => link.processTc(tc(14, 40, n, { vc: 1 })).status)).toEqual(['bad-sequence', 'ok']);
    done(pdu(0x1e, u16(4))); done(pdu(0x19, u16(4))); done(pdu(0x03, u16(130)));
    expect(state(130)).toBe('deactivated');
    expect(link.association(4)!.keyId).toBeNull();
    const after = setup(store).link;
    expect([after.association(4)!.state, after.keys.get(130)!.state]).toEqual(['unkeyed', 'deactivated']);
    expect(after.processTc(tc(14, 40, 52, { vc: 1 })).status).toBe('ok');
  });

  test('keeps SAFE reachable', () => {
    const { link, refused } = rig();
    for (const p of [pdu(0x1e, u16(4)), pdu(0x03, u16(130)), pdu(0x03, u16(128), u16(130))]) {
      refused(p); expect(link.lastRefusal).toBe('would leave uplink VC 1 without a working SA');
    }
    expect(link.keys.isActive(128)).toBe(true);
    expect(link.processTc(tc(4, 130, 1, { vc: 1 })).status).toBe('ok');
  });

  test('numbers and windows of the SAFE channel stay', () => {
    const { link, done, refused } = rig();
    for (const spi of [4, 14]) { refused(pdu(0x1a, u16(spi), bytesOf(0xffff_ffff, 12))); refused(pdu(0x15, u16(spi), bytesOf(1, 4))); }
    // A standby that is out of numbers takes over, but not alone.
    done(otar(key(134))); done(pdu(0x02, u16(134))); done(rekey(0x16, 14, 134));
    link.association(14)!.sequence = MAX_TC_NUMBER;
    done(pdu(0x1b, u16(14), gvc));
    refused(pdu(0x1e, u16(4))); refused(pdu(0x03, u16(130)));
    // Nor one of another SPI with a window of one.
    done(pdu(0x15, u16(11), bytesOf(1, 4))); done(otar(key(135))); done(pdu(0x02, u16(135))); done(rekey(0x16, 11, 135)); done(pdu(0x1b, u16(11), gvc));
    refused(pdu(0x1e, u16(4))); refused(pdu(0x15, u16(11), bytesOf(1, 4)));
  });

  test('no number in the upper half', () => {
    const { link, done, refused } = rig();
    done(otar(key(134), key(135))); done(pdu(0x02, u16(134), u16(135)));
    for (const spi of [1, 2, 11, 12]) refused(pdu(0x1a, u16(spi), bytesOf(2 ** 31, 12)));
    for (const spi of [17, 18, 19, 27, 28, 29]) refused(pdu(0x2a, u16(spi), bytesOf(1n << 61n, 12)));
    for (const spi of [11, 12, 14]) refused(rekey(0x16, spi, 134, 2 ** 31));
    refused(rekey(0x26, 27, 135, 1n << 61n));
    done(pdu(0x1a, u16(1), bytesOf(2 ** 31 - 1, 12)));
    done(rekey(0x16, 14, 134, 2 ** 31 - 1)); done(rekey(0x26, 27, 135, (1n << 61n) - 1n));
    expect(link.processTc(tc(1, 128, 2 ** 31)).status, 'counting goes on').toBe('ok');
  });

  const TC_SA = hex('401010000001020c0000fc0000ffffffffffffff04000000140400000040');

  test('every procedure is stored at once', () => {
    const { link, store, snapshot, done } = rig();
    link.processTc(tc(99, 128, 7)); // an alarm to reset
    for (const p of [
      otar(key(134), key(135)), pdu(0x02, u16(134)), pdu(0x02, u16(135)), rekey(0x16, 11, 134, 5), pdu(0x1b, u16(11), channel(0)),
      pdu(0x1e, u16(1)), pdu(0x19, u16(1)), pdu(0x03, u16(128)), pdu(0x14, u16(1)), pdu(0x11, u16(30), TC_SA),
      pdu(0x1a, u16(2), bytesOf(77, 12)), pdu(0x15, u16(2), bytesOf(10, 4)), pdu(0x2a, u16(18), bytesOf(9, 12)), pdu(0x37),
    ]) {
      const before = store.state; done(p); const after = store.state;
      expect(after, `${toHex(p)} is not stored`).not.toBe(before); expect(snapshot(), toHex(p)).toBe(after);
    }
    const restarted = setup(store).link;
    expect(restarted.keys.isActive(135)).toBe(true);
    expect(restarted.processTc(tc(11, 40, 6)).status).toBe('ok');
  });

  test('key rules', () => {
    const { link, store, done, refused } = rig();
    const wrongMaster = otar(key(134)); wrongMaster[4] = 2; refused(wrongMaster);
    refused(otar(key(128))); refused(otar(key(5, 7))); refused(otar(key(134), key(134)));
    refused(otar(...Array.from({ length: 29 }, (_, i) => key(134 + i))));
    const o = otar(key(134)); refused(changed(o, o.length - 1, (v) => v + 1));
    refused(pdu(0x02, u16(128))); refused(pdu(0x03, u16(200)));
    refused(pdu(0x04, u16(1), new Uint8Array(16)));
    done(otar(key(134)));
    refused(pdu(0x03, u16(134)));
    refused(pdu(0x04, u16(134), new Uint8Array(16))); // still pre-active
    refused(pdu(0x04, u16(128), new Uint8Array(16), u16(128), new Uint8Array(16)));
    refused(otar(key(135, 40))); // the bytes of key 134
    refused(otar(key(135, 128))); // the bytes of key 128
    done(otar(key(134, 70)));
    refused(otar(key(136, 40))); // the bytes that key 134 had before
    expect(link.keys.deactivate(128) && link.keys.destroy(128)).toBe(true);
    link.save();
    const after = setup(store).link;
    expect(after.handle(otar(key(136, 128))).length).toBe(0);
    expect(after.lastRefusal).toBe('key 136 repeats a key'); // destroyed, and the craft restarted
    refused(pdu(0x02, u16(134), u16(200)));
    expect(link.keys.get(134)!.state).toBe('pre-active');
  });

  test('a key held by an SA is not replaced', () => {
    const { done, refused } = rig();
    done(otar(key(134))); done(pdu(0x02, u16(134))); done(rekey(0x16, 11, 134)); done(pdu(0x03, u16(134)));
    refused(otar(key(134, 60)));
    done(pdu(0x19, u16(11))); done(otar(key(134, 60)));
  });

  test('a TM key never starts again lower', () => {
    const { link, done, refused } = rig();
    for (let i = 0; i < 3; i++) tm(link);
    done(pdu(0x2e, u16(17))); done(pdu(0x29, u16(17)));
    refused(rekey(0x26, 17, 131, 2)); done(rekey(0x26, 17, 131, 3));
  });

  test('a downlink key changes without a gap', () => {
    const { link, done, reply } = rig(), spi = () => uint(tm(link)!, 6, 2);
    expect(reply(pdu(0x2f, u16(27)))).toBe('af0018001b01');
    done(otar(key(134))); done(pdu(0x02, u16(134))); done(rekey(0x26, 27, 134));
    expect(spi()).toBe(17);
    done(pdu(0x2b, u16(27), channel(0)));
    expect(spi()).toBe(27);
    done(pdu(0x2e, u16(17))); done(pdu(0x29, u16(17))); done(pdu(0x03, u16(131)));
    expect(spi()).toBe(27);
  });

  test('SA state machine', () => {
    const { done, refused } = rig();
    refused(rekey(0x16, 1, 134)); done(otar(key(134))); refused(rekey(0x16, 1, 134)); refused(rekey(0x16, 11, 128));
    refused(pdu(0x1b, u16(11), gvc)); refused(pdu(0x1e, u16(11))); refused(pdu(0x19, u16(1))); refused(pdu(0x14, u16(1)));
    refused(rekey(0x26, 11, 134));
    refused(rekey(0x16, 11, 134)); // still pre-active
    done(pdu(0x02, u16(134))); done(rekey(0x16, 11, 134));
    refused(pdu(0x1b, u16(11), gvc, gvc));
    refused(pdu(0x1b, u16(11), channel(0, 1), gvc)); // two virtual channels
    refused(pdu(0x1b, u16(11), channel(0, 0, SCID + 1))); refused(pdu(0x1b, u16(11), channel(2)));
  });

  test('status and numbers', () => {
    const { link, done, refused, reply } = rig();
    expect(reply(pdu(0x1f, u16(1)))).toBe('9f0018000103');
    expect(reply(pdu(0x1f, u16(11)))).toBe('9f0018000b01');
    expect(reply(pdu(0x2f, u16(99)))).toBe('af0018006300');
    done(pdu(0x1e, u16(1)));
    expect(reply(pdu(0x1f, u16(1)))).toBe('9f001800010e');
    done(pdu(0x1a, u16(2), bytesOf(77, 12)));
    expect(reply(pdu(0x10, u16(2)))).toBe('90003000020000004d');
    done(pdu(0x15, u16(2), bytesOf(10, 4)));
    expect([88, 87].map((n) => link.processTc(tc(2, 129, n, { map: 1 })).status)).toEqual(['bad-sequence', 'ok']);
    refused(pdu(0x1a, u16(2), bytesOf(2 ** 32, 12))); refused(pdu(0x15, u16(2), bytesOf(0, 4)));
    done(pdu(0x2a, u16(17), bytesOf(100, 12)));
    expect(reply(pdu(0x20, u16(17)))).toBe('a000700011000000000000000000000064');
    expect(iv(link)).toBe(101);
    refused(pdu(0x2a, u16(17), bytesOf(5, 12))); refused(pdu(0x2a, u16(17), bytesOf(100, 12)));
    done(pdu(0x2a, u16(17), bytesOf(101, 12)));
    expect(iv(link)).toBe(102);
  });

  test('creates and deletes', () => {
    const { link, done, refused, reply } = rig(), status = pdu(0x1f, u16(30));
    done(pdu(0x11, u16(30), TC_SA));
    expect(reply(status)).toBe('9f0018001e01');
    expect(link.association(30)).toMatchObject({ sequence: 20n, window: 64 });
    refused(pdu(0x11, u16(30), TC_SA)); refused(pdu(0x21, u16(31), TC_SA)); refused(pdu(0x11, u16(0), TC_SA));
    for (let n = 0; n < TC_SA.length; n++) refused(pdu(0x11, u16(31), TC_SA.slice(0, n)));
    refused(pdu(0x11, u16(31), hex('40101000000000040000001402' + '0040'))); // no suite and no mask
    for (let i = 0; i < TC_SA.length; i++) {
      if (!(i >= 21 && i <= 24) && !(i >= 26 && i <= 29)) refused(pdu(0x11, u16(31), changed(TC_SA, i, (v) => v + 1)));
    }
    done(pdu(0x21, u16(31), hex(`cc001001010c0000000000000000000000050101${'14000e00000000ffff000000000000000000000000'}000400100000`)));
    expect(link.association(31)).toMatchObject({ uplink: false, sequence: 5n });
    done(pdu(0x14, u16(30)));
    expect(link.association(30)).toBeUndefined();
    expect(reply(status)).toBe('9f0018001e04');
  });

  test('monitoring', () => {
    const { link, done, refused, reply } = rig();
    expect(reply(pdu(0x31))).toBe('b10000');
    expect(reply(pdu(0x32))).toBe('b2002000000040');
    link.processTc(tc(99, 128, 7));
    refused(pdu(0x3f));
    expect(reply(pdu(0x33))).toBe('b300900100300063000000070400300000' + '0000003f');
    expect(reply(pdu(0x34))).toBe('b4002000000040');
    expect(reply(pdu(0x35))).toBe('b5000800');
    expect(done(pdu(0x37)).length).toBe(0);
  });

  test('malformed PDUs change nothing', () => {
    const { link, refused } = rig();
    for (const p of [
      otar(key(134)), pdu(0x02, u16(134)), pdu(0x03, u16(128)), rekey(0x16, 11, 134), pdu(0x1b, u16(11), gvc), pdu(0x1e, u16(1)), pdu(0x19, u16(1)),
      pdu(0x14, u16(11)), pdu(0x1a, u16(1), bytesOf(9, 12)), pdu(0x15, u16(1), bytesOf(9, 4)), pdu(0x31), pdu(0x37),
    ]) {
      for (let n = 0; n < p.length; n++) refused(p.slice(0, n));
      refused(concat(p, [0]));
      refused(changed(p, 2, (v) => v + 1)); refused(changed(p, 0, (v) => v | 0x80)); refused(changed(p, 0, (v) => v | 0x40));
    }
    expect(link.log.length).toBeGreaterThan(0);
  });
});
