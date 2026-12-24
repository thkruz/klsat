import { describe, expect, test } from 'vitest';
import { bytesOf, concat, hex, toHex, uint } from '../src/bytes.ts';
import { crc16, decodeCltu, encodeCadu, RS_DEPTH, rsEncode, tmRandomize } from '../src/link/coding.ts';
import { decodeControl, encodeClcw, Farm1 } from '../src/link/farm1.ts';
import { channelId } from '../src/link/security/associations.ts';
import { cmac, gcmOpen, gcmSeal } from '../src/link/security/crypto.ts';
import { KeyFile } from '../src/link/security/keys.ts';
import { LinkSecurity } from '../src/link/security/link-security.ts';
import { trainingKeys } from '../src/link/space-link.ts';
import { decodeTcFrame, Segment, TcReassembler } from '../src/link/tc-frame.ts';
import { TmChannel } from '../src/link/tm-channel.ts';
import { MemoryStore } from '../src/store.ts';
import { codeword, encodeCltu, flip, otar, pdu, randomize, SCID, shared, tcFrame, testKey, testKeyText, u16 } from './ground.ts';

/**
 * The shared vectors of protocol/vectors, made by the ground's code, against the craft's. Every case is either checked or
 * named in the list of those that the craft has no code for, so that a new case cannot pass unseen.
 */
const file = (name: string): any => shared(`protocol/vectors/${name}.json`);

test('coding', () => {
  const skipped: string[] = [];
  for (const c of file('coding')) {
    const input = hex(c.in);
    const is = (got: Uint8Array): void => expect(toHex(got), c.name).toBe(c.out);
    switch (c.op) {
      case 'tmRandomize': if (c.options.kind === 'long') is(tmRandomize(input)); else skipped.push(c.name); break;
      case 'rsEncode': if (c.options.interleave === RS_DEPTH) is(rsEncode(input)); else skipped.push(c.name); break;
      case 'encodeCadu': is(encodeCadu(input)); break;
      // The craft only decodes these; the test's own encoder stands for the ground elsewhere, so it is checked too.
      case 'bchEncode': is(codeword(input)); break;
      case 'tcRandomize': is(randomize(input)); break;
      case 'encodeCltu': {
        is(encodeCltu(input, c.options.randomize === true));
        if (!c.options.randomize) break; // the craft's decoder always derandomizes
        for (const [bytes, corrected] of [[hex(c.out), 0], [flip(hex(c.out), 16 + 5), 1]] as const) {
          const decoded = decodeCltu(bytes)!;
          expect([toHex(decoded.data.slice(0, input.length)), decoded.correctedBits], c.name).toEqual([c.in, corrected]);
        }
        break;
      }
      default: skipped.push(c.name);
    }
  }
  expect(skipped, 'cases the craft has no code for').toEqual(['tm-randomizer-legacy', 'rs-e16-i1', 'rs-e16-i1-shortened']);
});

test('frames', () => {
  const skipped: string[] = [], segments = new TcReassembler();
  for (const { name, op, fields: f, bytes: text } of file('frames')) {
    const bytes = hex(text), secured = f.securityHeader != null;
    const lengths = { header: (f.securityHeader ?? '').length / 2, trailer: (f.securityTrailer ?? '').length / 2 };
    switch (op) {
      case 'appendCrc16': expect(crc16(hex(f.data)), name).toBe(uint(bytes, bytes.length - 2, 2)); break;
      case 'encodeTmFrame': {
        const channel = new TmChannel(f.scid, () => hex(f.ocf), secured ? {
          headerLength: () => lengths.header, trailerLength: () => lengths.trailer,
          protect: (_vc, _header, data) => ({ header: hex(f.securityHeader), data, trailer: hex(f.securityTrailer) }),
        } : null);
        channel.restore({ master: f.mcCount, virtual: { [f.vcid]: f.vcCount }, idlePackets: 0 });
        expect(channel.send(f.vcid, hex(f.data)).map(toHex), name).toEqual([text]);
        break;
      }
      case 'TmSender.idleFrame': expect(toHex(new TmChannel(f.scid, () => hex(f.ocf)).idle()), name).toBe(text); break;
      case 'encodeTcFrame': {
        const frame = decodeTcFrame(bytes, f.scid, () => lengths);
        expect([frame.bypass, frame.control, frame.vcid, frame.sequence, frame.segment!.flags, frame.segment!.mapId, toHex(frame.data)], name)
          .toEqual([f.bypass === true, false, f.vcid, f.sequenceNumber, f.segmentHeader.sequenceFlags, f.segmentHeader.mapId, f.data]);
        if (secured) expect([toHex(frame.securityHeader), toHex(frame.securityTrailer)]).toEqual([f.securityHeader, f.securityTrailer]);
        if (f.unit) {
          const unit = segments.accept(frame.vcid, frame.segment!.mapId, frame.segment!.flags, frame.data);
          expect(unit && toHex(unit), name).toBe(frame.segment!.flags === Segment.LAST ? f.unit : null);
        }
        break;
      }
      case 'encodeControlFrame': {
        const frame = decodeTcFrame(bytes, f.scid);
        expect([frame.control, frame.bypass]).toEqual([true, true]);
        expect(decodeControl(frame.data), name).toEqual({ ...f.command, type: f.command.type === 'unlock' ? 'unlock' : 'set-vr' });
        break;
      }
      case 'encodeClcw': if (f.statusField === 0) expect(toHex(encodeClcw(f)), name).toBe(text); else skipped.push(name); break;
      default: skipped.push(name);
    }
  }
  // Space packets have their own cases, other time codes are not in use, and the craft's status field is 0.
  expect(skipped).toEqual(['packet-tm', 'packet-tc', 'packet-idle-7', 'packet-idle-64', 'cuc-4-3', 'cuc-extended', 'cds-16-ms', 'cds-24-ps', 'ascii-a', 'clcw-all-set']);
});

test('farm1', () => {
  const skipped: string[] = [], states = ['', 'open', 'wait', 'lockout'];
  for (const c of file('farm1').cases) {
    if (c.pw !== c.nw) { skipped.push(c.name); continue; } // the craft's window has two equal halves
    const farm = new Farm1({ window: c.pw * 2 });
    c.steps.forEach((step: any, i: number) => {
      const e = step.in, where = `${c.name}, step ${i}, ${step.cell}`;
      const action = ((): string | null => {
        if (e.op === 'buffer-released') { farm.bufferRelease(); return null; }
        if (e.op === 'invalid-frame') return 'discard'; // decodeTcFrame throws, and FARM-1 does not hear of it
        if (e.op !== 'frame') { expect(e.op).toBe('report'); return null; }
        if (e.type === 'AD') return farm.typeAd(e.ns, e.bufferFree === true) ? 'accept' : 'discard';
        if (e.type === 'BD') return farm.typeBd() ? 'accept' : 'discard';
        if (!e.control) return 'discard';
        const ignored = e.control.type !== 'unlock' && farm.lockout;
        farm.control(e.control);
        return ignored ? 'discard' : 'execute';
      })();
      expect(action, where).toBe(step.action ?? null);
      const a = step.after;
      expect([farm.state, farm.vr, farm.lockout, farm.wait, farm.retransmit, farm.farmB & 3], where)
        .toEqual([states[a.state], a.vr, a.lockout, a.wait, a.retransmit, a.farmB & 3]);
    });
  }
  expect(skipped).toEqual(['No repeats allowed: PW = W = 256, NW = 0, so lockout is impossible']);
});

describe('security', () => {
  const security = file('security');
  const craft = (keys = testKeyText(), random = (n: number): Uint8Array => new Uint8Array(n).fill(5)): LinkSecurity =>
    new LinkSecurity(SCID, new MemoryStore(), KeyFile.parse(keys), random);
  const run = (ls: LinkSecurity, command: Uint8Array): string | null => {
    const replies = ls.handle(command);
    expect(ls.lastRefusal, toHex(command)).toBeNull();
    expect(replies.length).toBeLessThan(2);
    return replies.length ? toHex(replies[0]) : null;
  };
  const load = (ls: LinkSecurity, keys: [number, Uint8Array][], activate = true): void => {
    run(ls, otar(...keys));
    if (activate) run(ls, pdu(0x02, ...keys.map(([id]) => u16(id))));
  };
  const pduOf = (name: string): Uint8Array => hex(security.ep.find((c: any) => c.name === name).pdu);
  const onVc0 = bytesOf(channelId(SCID, 0), 4);
  /** SPI of a vector with its key and number, in service on VC 0. */
  const withSa = (c: any, tag: number, create: string): LinkSecurity => {
    const ls = craft(), spi = u16(c.spi), command = pduOf(create);
    command.set(spi, 3);
    load(ls, [[140, hex(c.key)]]);
    run(ls, command);
    run(ls, pdu(tag | 0x06, spi, u16(140), new Uint8Array(12)));
    ls.association(c.spi)!.sequence = BigInt(c.storedCounter); // the craft lets no command set one near the top
    if (c.window != null) run(ls, pdu(tag | 0x05, spi, bytesOf(c.window, 4)));
    run(ls, pdu(tag | 0x0b, spi, onVc0));
    return ls;
  };
  const octets = (c: any): Uint8Array => hex(c.primaryHeader + (c.segmentHeader ?? '') + c.securityHeader + c.protectedData + c.securityTrailer);

  test('ciphers', () => {
    for (const c of security.cmac) if (c.mac) expect(toHex(cmac(hex(c.key), hex(c.message))), c.name).toBe(c.mac);
    for (const c of security.gcm) {
      const [key, iv, aad] = [c.key, c.iv, c.aad].map(hex);
      expect(toHex(gcmSeal(key, iv, hex(c.plaintext), aad)), c.name).toBe(c.ciphertext + c.mac);
      expect(toHex(gcmOpen(key, iv, hex(c.ciphertext + c.mac), aad)!), c.name).toBe(c.plaintext);
      expect(gcmOpen(key, iv, flip(hex(c.ciphertext + c.mac), 0), aad), c.name).toBeNull();
    }
  });

  test('training keys', () => {
    expect(security.trainingKeys).toHaveLength(6);
    for (const c of security.trainingKeys) expect(toHex(trainingKeys(c.scid).keys.find((k) => k.id === c.keyId)!.bytes), c.name).toBe(c.key);
  });

  test('protected frames', () => {
    const skipped: string[] = [];
    for (const c of security.tcApply) {
      if (c.segmentHeader == null) { skipped.push(c.name); continue; } // the craft takes no frame without a segment header
      const got = withSa(c, 0x10, 'create-sa-tc').processTc(octets(c));
      expect([got.status, got.data && toHex(got.data)], c.name).toEqual(['ok', c.data]);
    }
    expect(skipped).toEqual(['tc-apply-no-segment-header']);
    for (const c of security.tmApply) {
      const p = withSa(c, 0x20, 'create-sa-tm').applyTm(hex(c.primaryHeader), hex(c.data))!;
      expect(c.primaryHeader + toHex(concat(p.header, p.data, p.trailer)), c.name).toBe(toHex(octets(c)));
    }
  });

  test('processing', () => {
    const skipped: string[] = [];
    for (const c of security.process) {
      if (c.link !== 'tc') { skipped.push(c.name); continue; }
      const ls = withSa(c, 0x10, 'create-sa-tc');
      c.steps.forEach((step: any, i: number) => {
        const got = ls.processTc(octets(step));
        expect([got.status, got.data && toHex(got.data), ls.association(c.spi)!.sequence.toString()], `${c.name}, step ${i}`)
          .toEqual([step.status, step.data ?? null, step.storedAfter]);
      });
    }
    expect(skipped, 'the ground processes telemetry').toEqual(['tm-replay-and-window', 'tm-damage-moves-nothing']);
  });

  const other: [number, Uint8Array][] = [[140, testKey(40)], [141, testKey(41)]];
  const loaded = (activate = true): LinkSecurity => { const ls = craft(); load(ls, other, activate); return ls; };
  const twoEvents = (ls: LinkSecurity): void => {
    ls.processTc(tcFrame({ spi: 1, key: testKey(99), number: 10 }));
    ls.handle(hex('31000800'));
  };
  const sa = (ls: LinkSecurity, spi: number): unknown[] => { const a = ls.association(spi)!; return [a.uplink, a.state, a.keyId, a.sequence, Number(a.window)]; };
  /** What each command does, or how its reply comes about. */
  const procedures: Record<string, (p: Uint8Array) => void> = {
    'activate-keys': (p) => { const ls = loaded(false); run(ls, p); expect([ls.keys.isActive(140), ls.keys.isActive(141)]).toEqual([true, true]); },
    'deactivate-keys': (p) => { const ls = craft(); run(ls, p); expect(ls.keys.get(128)!.state).toBe('deactivated'); },
    'verify-keys': (p) => {
      const reply = hex(run(loaded(), p)!);
      expect(gcmOpen(testKey(40), reply.slice(5, 17), reply.slice(17, 49))).toEqual(p.slice(5, 21));
    },
    'create-sa-tc': (p) => { const ls = craft(); run(ls, p); expect(sa(ls, 21)).toEqual([true, 'unkeyed', null, 0n, 1024]); },
    'create-sa-tm': (p) => { const ls = craft(); run(ls, p); expect(sa(ls, 22)).toEqual([false, 'unkeyed', null, 0n, 1_048_576]); },
    'rekey-sa-tc': (p) => { const ls = loaded(); run(ls, p); expect(sa(ls, 11).slice(1, 4)).toEqual(['keyed', 140, 0x01020304n]); },
    'rekey-sa-tm': (p) => { const ls = loaded(); run(ls, pduOf('create-sa-tm')); run(ls, p); expect(sa(ls, 22).slice(1, 4)).toEqual(['keyed', 141, 0x0102030405060708n]); },
    'start-sa-tc': (p) => {
      const ls = loaded(); run(ls, pduOf('rekey-sa-tc')); run(ls, p);
      expect(ls.association(11)!.channels).toEqual([channelId(SCID, 0, 0), channelId(SCID, 0, 1)]);
    },
    'start-sa-tm': (p) => {
      const ls = loaded(); run(ls, pduOf('create-sa-tm')); run(ls, pduOf('rekey-sa-tm')); run(ls, p);
      expect(uint(ls.applyTm(Uint8Array.of(0x0a, 0x15, 7, 7, 0x18, 0), new Uint8Array(4))!.header, 0, 2)).toBe(22);
    },
    'stop-sa': (p) => { const ls = craft(); run(ls, p); expect(ls.association(1)!.state).toBe('keyed'); },
    'expire-sa': (p) => { const ls = craft(); run(ls, pdu(0x2e, u16(17))); run(ls, p); expect(ls.association(17)!.state).toBe('unkeyed'); },
    'delete-sa': (p) => { const ls = craft(); run(ls, pduOf('create-sa-tc')); run(ls, p); expect(ls.association(21)).toBeUndefined(); },
    'set-arsn': (p) => { const ls = craft(); run(ls, p); expect(ls.association(1)!.sequence).toBe(500n); },
    'set-arsn-window': (p) => { const ls = craft(); run(ls, p); expect(Number(ls.association(1)!.window)).toBe(2048); },
    'sa-status': (p) => expect(run(craft(), p)).toBe('9f0018000b01'),
    'read-arsn': (p) => expect(run(craft(), p)).toBe('900030000100000000'),
    'reset-alarm': (p) => { const ls = craft(); twoEvents(ls); expect(ls.alarm).toBe(true); expect(run(ls, p)).toBeNull(); expect(ls.alarm).toBe(false); },
  };
  for (const name of ['ping', 'log-status', 'dump-log', 'erase-log', 'self-test']) procedures[name] = (p) => expect(run(craft(), p)).not.toBeNull();
  // Not in the design's list of procedures.
  for (const name of ['destroy-keys', 'key-inventory']) procedures[name] = (p) => { const ls = craft(); expect(ls.handle(p)).toEqual([]); expect(ls.lastRefusal).toBe('procedure not supported'); };
  const answers = (name: string, command: () => Uint8Array, prepare: (ls: LinkSecurity) => void = () => {}): void => {
    procedures[name] = (p) => { const ls = craft(); prepare(ls); expect(run(ls, command())).toBe(toHex(p)); };
  };
  answers('ping-reply', () => pduOf('ping'));
  answers('self-test-reply', () => pduOf('self-test'));
  for (const name of ['log-status', 'dump-log', 'erase-log']) answers(`${name}-reply`, () => pduOf(name), twoEvents);
  answers('sa-status-reply', () => pduOf('sa-status'), (ls) => { load(ls, other); run(ls, pduOf('rekey-sa-tc')); run(ls, pdu(0x1b, u16(11), onVc0)); });
  answers('read-arsn-reply-tc', () => pduOf('read-arsn'), (ls) => run(ls, pduOf('set-arsn')));
  answers('read-arsn-reply-tm', () => pdu(0x20, u16(17)), (ls) => run(ls, pdu(0x2a, u16(17), bytesOf(500, 12))));

  test('procedures one by one', () => {
    const skipped: string[] = [];
    for (const c of security.ep) {
      const check = Object.hasOwn(procedures, c.name) ? procedures[c.name] : null;
      if (check) check(hex(c.pdu)); else skipped.push(c.name);
    }
    // No inventory, and a failed self-test cannot be brought about from outside.
    expect(skipped).toEqual(['key-inventory-reply', 'self-test-reply-failed']);
  });

  test('key changeover', () => {
    for (const c of [security.epSequence].flat()) {
      // Key ID and IV of the reply follow its tag and length.
      const iv = hex(c.steps.find((s: any) => s.name === 'verify').reply).slice(5, 17);
      const keys = testKeyText().replace(toHex(testKey(1)), c.masterKey.hex).replace(toHex(testKey(128)), c.sessionKey.hex);
      const ls = craft(keys, () => iv.slice());
      for (const step of c.steps) {
        expect(run(ls, hex(step.command)), step.name).toBe(step.reply ?? null);
        for (const k of step.keys) expect(ls.keys.get(k.id)!.state, step.name).toBe(k.state);
        for (const s of step.sas) {
          const a = ls.association(s.spi)!;
          expect([a.state, a.keyId, a.sequence, Number(a.window), a.channels], `${step.name}, SPI ${s.spi}`)
            .toEqual([s.state, s.keyId ?? null, BigInt(s.counter), s.window, s.channels.map((x: any) => channelId(x.scid, x.vcid, x.mapId))]);
          expect(hex(run(ls, pdu(0x1f, u16(s.spi)))!).at(-1), `${step.name}, status of SPI ${s.spi}`).toBe(s.status);
        }
      }
    }
  });

  test('security reports', () => {
    for (const { name, report: r, ocf } of security.fsr) {
      const ls = craft(), number = Number(r.lastSequence);
      if (r.alarm) ls.processTc(tcFrame({ spi: 1, key: testKey(99), number: 1 }));
      if (r.badSequence) run(ls, pdu(0x1a, u16(r.lastSpi), bytesOf(number, 12)));
      ls.processTc(tcFrame({ spi: r.lastSpi, key: testKey(r.badMac ? 99 : 128), number }));
      expect(toHex(ls.fsr()), name).toBe(ocf);
    }
  });
});

test('the bundled training keys are those of the Kotlin port', async () => {
  const { TRAINING_KEYS } = await import('../src/link/security/training-keys.ts');
  const { notice, ...keys } = shared('kotlin/core/src/main/resources/space/klsat/core/link/link-keys.training.json');
  expect(notice).toContain('Public training keys');
  expect(TRAINING_KEYS).toEqual(keys);
});
