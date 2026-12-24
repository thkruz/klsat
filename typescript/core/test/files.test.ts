import { describe, expect, test } from 'vitest';
import { bytesText, hex, textBytes, toHex } from '../src/bytes.ts';
import { ChecksumType, Condition, decodePdu, Directive, encodePdu, ModularChecksum, pduHeader, TlvType, TransactionStatus } from '../src/files/pdu.ts';
import type { PduBody } from '../src/files/pdu.ts';
import { SenderEntity } from '../src/files/sender-entity.ts';
import { bytesSource, Sender, senderConfig } from '../src/files/sender.ts';
import type { FileSource, SenderConfig } from '../src/files/sender.ts';
import { random, shared } from './ground.ts';
import { TestReceiver } from './receiver.ts';
import type { Body } from './receiver.ts';

describe('protocol/vectors/cfdp.json', () => {
  const file = shared('protocol/vectors/cfdp.json');
  const location = (f: any) => (f.faultLocation == null ? {} : { faultLocation: BigInt(f.faultLocation) });
  const body = (f: any): PduBody => {
    switch (f.type) {
      case 'metadata': return {
        type: 'metadata', fileSize: f.fileSize, sourceName: textBytes(f.sourceName), destinationName: textBytes(f.destinationName),
        closureRequested: f.closureRequested, checksumType: f.checksumType, options: (f.options ?? []).map((o: any) => ({ type: o.type, value: hex(o.value) })),
      };
      case 'fileData': return {
        type: 'fileData', offset: f.offset, data: hex(f.data),
        ...(f.segmentMetadata ? { segment: { recordState: f.segmentMetadata.recordState, metadata: hex(f.segmentMetadata.metadata) } } : {}),
      };
      case 'eof': return { type: 'eof', condition: f.condition, checksum: f.checksum, fileSize: f.fileSize, ...location(f) };
      case 'finished': return {
        type: 'finished', condition: f.condition, incomplete: f.delivery === 'incomplete',
        fileStatus: ['discarded', 'rejected', 'retained', 'unreported'].indexOf(f.fileStatus),
        filestoreResponses: (f.filestoreResponses ?? []).map((r: any) => { expect(r.type).toBe(TlvType.FILESTORE_RESPONSE); return hex(r.value); }), ...location(f),
      };
      case 'ack': return {
        type: 'ack', directive: f.directive === 'eof' ? Directive.EOF : Directive.FINISHED, condition: f.condition,
        status: ['undefined', 'active', 'terminated', 'unrecognized'].indexOf(f.status),
      };
      case 'nak': return { type: 'nak', scopeStart: f.scope.start, scopeEnd: f.scope.end, requests: f.requests };
      case 'prompt': return { type: 'prompt', keepAlive: f.response === 'keepAlive' };
      case 'keepAlive': return { type: 'keepAlive', progress: f.progress };
      default: throw new Error(`unknown type ${f.type}`);
    }
  };

  test.each<[string, any]>(file.pdus.map((c: any) => [c.name, c]))('PDU %s', (_name, c) => {
    const f = c.fields, bytes = hex(c.bytes);
    const header = {
      sourceId: BigInt(f.sourceId), sequence: BigInt(f.sequenceNumber), destinationId: BigInt(f.destinationId), toSender: f.direction === 'toSender',
      unacknowledged: f.mode === 'unacknowledged', crc: f.crc, largeFile: f.largeFile, segmentationControl: f.segmentationControl,
      entityIdLength: f.entityIdLength, sequenceLength: f.sequenceLength,
    };
    expect(toHex(encodePdu({ header, body: body(f) }))).toBe(c.bytes);
    const decoded = decodePdu(bytes)!;
    expect(decoded.header).toEqual(header);
    expect(decoded.body).toMatchObject(body(f));
    expect(toHex(encodePdu(decoded))).toBe(c.bytes);
    for (let n = 0; n < bytes.length; n++) expect(decodePdu(bytes.slice(0, n)), `cut to ${n}`).toBeNull();
  });

  test('checksums', () => {
    for (const c of file.checksums) {
      const sum = new ModularChecksum();
      if (c.type === ChecksumType.MODULAR) for (const s of c.segments) sum.add(s.offset, hex(s.data));
      expect(sum.value.toString(16).padStart(8, '0'), c.name).toBe(c.checksum);
    }
  });
  test('refused', () => { for (const c of file.refused) expect(decodePdu(hex(c.bytes)), c.name).toBeNull(); });

  // The craft sends class 2, and class 1 without closure only: it has no check timer for a Finished.
  const exchanges = file.exchanges.filter((e: any) => e.name !== 'class 1 with closure');
  test('only one exchange is left out', () => { expect(exchanges.length).toBe(file.exchanges.length - 1); });
  test.each<[string, any]>(exchanges.map((e: any) => [e.name, e]))('exchange %s', (name, e) => {
    const first = decodePdu(hex(e.pdus[0].bytes))!, meta = first.body as Body<'metadata'>, { sourceId, destinationId, sequence } = first.header;
    const s = new Sender({
      localId: sourceId, peerId: destinationId, sequence, sourceName: bytesText(meta.sourceName), destinationName: bytesText(meta.destinationName),
      source: bytesSource(hex(e.file)), options: meta.options,
    }, senderConfig({ segmentSize: e.segmentSize }));
    s.tick(0);
    for (let t = 100; t <= e.pdus.at(-1).ms; t += 100) {
      for (const a of e.actions ?? []) {
        if (a.by === 'sender' && a.ms === t) { if (a.action === 'cancel') s.cancel(t); else s.prompt(a.response === 'keepAlive'); }
      }
      const now = e.pdus.filter((p: any) => p.ms === t), out = s.nextPdu(t);
      expect(out ? [toHex(out)] : [], `at ${t}`).toEqual(now.filter((p: any) => p.from === 'sender').map((p: any) => p.bytes));
      // `received` is there when the link changed the octets on the way.
      for (const p of now) if (p.from === 'receiver' && !p.lost) expect(s.receive(hex(p.received ?? p.bytes), t), `at ${t}`).toBe(true);
    }
    // Not every exchange delivers the file: a cancel from either end, a checksum that fails.
    expect(s.state).toBe(name.startsWith('cancel from') ? 'canceled' : name.startsWith('checksum failure') ? 'failed' : 'completed');
  });
});

describe('sender', () => {
  const config = senderConfig({ segmentSize: 100 });
  const rnd = random(1);
  const picture = Uint8Array.from({ length: 350 }, () => rnd() * 256);
  const sender = (data: Uint8Array = picture, c: SenderConfig = config, acknowledged = true) => new Sender({
    localId: 0xa1n, peerId: 1n, sequence: 7n, sourceName: 'images/1.jpg', destinationName: 'images/1.jpg', source: bytesSource(data), acknowledged,
  }, c);
  const reply = (body: PduBody, sequence = 7n) => encodePdu({ header: pduHeader({ sourceId: 0xa1n, sequence, destinationId: 1n, toSender: true }), body });
  const ackEof = (condition = 0, sequence = 7n) => reply({ type: 'ack', directive: Directive.EOF, condition, status: TransactionStatus.ACTIVE }, sequence);
  const done = (sequence = 7n) => reply({ type: 'finished', condition: 0, incomplete: false, fileStatus: 2, filestoreResponses: [] }, sequence);
  const nak = (end: number, ...requests: [number, number][]) => reply({ type: 'nak', scopeStart: 0, scopeEnd: end, requests: requests.map(([start, e]) => ({ start, end: e })) });
  const body = <T extends PduBody['type']>(bytes: Uint8Array | null, type: T): Body<T> => {
    const b = decodePdu(bytes!)!.body;
    expect(b.type).toBe(type);
    return b as Body<T>;
  };
  const drain = (s: { nextPdu(t: number): Uint8Array | null }, t: number) => {
    const out = [];
    for (let p = s.nextPdu(t); p; p = s.nextPdu(t)) out.push(decodePdu(p)!);
    return out;
  };
  /** A sender whose whole file has gone out at 0. */
  const sent = (c?: SenderConfig, data?: Uint8Array) => { const s = sender(data, c); s.tick(0); drain(s, 0); return s; };

  test('lossy link', () => {
    let completed = 0;
    for (let seed = 0; seed < 300; seed++) {
      const r = random(seed), int = (from: number, to: number) => from + Math.floor(r() * (to - from));
      const data = Uint8Array.from({ length: int(0, 4000) }, () => int(0, 256)), crc = seed % 2 === 0;
      const s = sender(data, senderConfig({ segmentSize: int(32, 200), crc, maxResendRanges: 4 })), receiver = new TestReceiver(crc);
      // Each PDU is dropped, or arrives up to 500 ms late and so out of order, and now and then twice.
      type Link = [number, Uint8Array][];
      const carry = (link: Link, bytes: Uint8Array | null, t: number) => {
        if (!bytes || r() < 0.2) return;
        for (let n = r() < 0.05 ? 2 : 1; n > 0; n--) link.push([t + 100 * int(0, 6), bytes]);
      };
      const arrived = (link: Link, t: number) => {
        const now = link.filter(([at]) => at <= t);
        link.splice(0, link.length, ...link.filter(([at]) => at > t));
        return now.map(([, bytes]) => bytes);
      };
      const down: Link = [], up: Link = [];
      let t = 0, frozen = 0;
      while (!s.ended && t < 3_000_000) {
        t += 100;
        if (frozen > 0) { if (--frozen === 0) s.thaw(t); continue; }
        if (int(0, 500) === 0) { frozen = int(1, 10_000); s.freeze(t); continue; }
        carry(down, s.nextPdu(t), t);
        for (const b of arrived(down, t)) receiver.receive(b);
        carry(up, receiver.nextPdu(t), t);
        for (const b of arrived(up, t)) s.receive(b, t);
        if (s.pendingRanges > 4) throw new Error(`seed ${seed}: ${s.pendingRanges} ranges`);
      }
      expect(s.ended, `seed ${seed} did not end`).toBe(true);
      if (s.state === 'completed') { completed++; expect(receiver.complete && toHex(receiver.data) === toHex(data), `seed ${seed}`).toBe(true); }
    }
    expect(completed).toBeGreaterThanOrEqual(294);
  });

  test('the positive ACK limit cancels and then abandons', () => {
    const s = sent(senderConfig({ segmentSize: 100, ackLimit: 5 })), repeats = [];
    for (let t = 1000; t <= 80_000; t += 1000) { const p = s.nextPdu(t); if (p) repeats.push([t, body(p, 'eof').condition]); }
    expect(repeats).toEqual(Array.from({ length: 11 }, (_, i) => [(i + 1) * 5000, i < 5 ? 0 : 1]));
    expect([s.state, s.condition]).toEqual(['abandoned', Condition.ACK_LIMIT]);
  });

  test('a fade of the downlink alone does not end the transfer', () => {
    const s = sent(); // nothing of it arrives, and the craft cannot know
    for (let t = 1000; t <= 300_000; t += 1000) s.nextPdu(t);
    expect(s.state).toBe('waiting');
    s.receive(ackEof(), 300_000); s.receive(done(), 301_000);
    expect(s.state).toBe('completed');
  });

  test('inactivity counts only time in contact', () => {
    const s = sent();
    s.receive(ackEof(), 0);
    s.freeze(100_000);
    expect(s.nextPdu(5_000_000)).toBeNull();
    s.thaw(5_000_000);
    s.tick(5_499_999);
    expect(s.state).toBe('waiting');
    // First the EOF once more.
    expect(body(s.nextPdu(5_500_000), 'eof').condition).toBe(Condition.NO_ERROR);
    expect(body(s.nextPdu(6_100_000), 'eof')).toMatchObject({ condition: Condition.INACTIVITY, fileSize: 350 });
    s.receive(ackEof(Condition.INACTIVITY), 6_100_000);
    expect(s.state).toBe('failed');
  });

  test('a cancel sends the progress and its checksum', () => {
    const s = sender();
    s.tick(0); s.nextPdu(0); s.nextPdu(0);
    s.cancel(0);
    expect(body(s.nextPdu(0), 'eof')).toMatchObject({
      condition: Condition.CANCEL_REQUEST, fileSize: 100, checksum: new ModularChecksum().add(0, picture.slice(0, 100)).value, faultLocation: 0xa1n,
    });
    expect(s.nextPdu(1)).toBeNull();
    // An ACK of another EOF does not count; a Finished is acknowledged and changes nothing.
    s.receive(ackEof(), 1); s.receive(done(), 1);
    body(s.nextPdu(1), 'ack');
    expect(s.state).toBe('canceling');
    s.receive(ackEof(Condition.CANCEL_REQUEST), 2);
    expect(s.state).toBe('canceled');
  });

  test('suspend stops data and timers but not acknowledgments', () => {
    const s = sent();
    s.suspend(1000);
    expect(s.nextPdu(100_000)).toBeNull();
    s.resume(100_000);
    expect(s.nextPdu(103_999)).toBeNull();
    body(s.nextPdu(104_000), 'eof');
    s.suspend(104_000);
    s.receive(done(), 104_000);
    expect(body(s.nextPdu(104_000), 'ack').status).toBe(TransactionStatus.ACTIVE);
    expect(s.state).toBe('completed');
    s.receive(done(), 105_000);
    expect(body(s.nextPdu(105_000), 'ack').status).toBe(TransactionStatus.TERMINATED);
    expect(s.nextPdu(200_000)).toBeNull();
  });

  test('repeats take turns with new data, merged and only for what was sent', () => {
    const s = sender();
    s.tick(0);
    for (let i = 0; i < 3; i++) s.nextPdu(0);
    for (let i = 0; i < 3; i++) s.receive(nak(900, [50, 100], [0, 60], [150, 900], [0, 0]), 0);
    expect(s.pendingRanges).toBe(2);
    expect(drain(s, 0).map(({ body: b }) => (b.type === 'fileData' ? `${b.offset}+${b.data.length}` : b.type)))
      .toEqual(['metadata', '0+100', '200+100', '150+50', '300+50', 'eof']);
  });

  test('a NAK list is merged in whatever order it comes', () => {
    const s = sent(senderConfig({ segmentSize: 1000 }), new Uint8Array(1_000_000));
    // 600 gaps, highest first, each in two halves that touch.
    const starts = Array.from({ length: 600 }, (_, i) => i * 1000);
    s.receive(nak(1_000_000, ...starts.toReversed().flatMap((i): [number, number][] => [[i + 100, i + 200], [i, i + 100]])), 0);
    expect(s.pendingRanges).toBe(600);
    expect(drain(s, 0).map((p) => (p.body as Body<'fileData'>).offset)).toEqual(starts);
  });

  test('a receiver that only asks again is faulted', () => {
    const s = sent(senderConfig({ segmentSize: 100, repeatFiles: 2, repeatFloor: 1000 }));
    let octets = 0, eof: Body<'eof'> | null = null;
    for (let t = 1000; !eof; t += 1000) {
      s.receive(nak(350, [0, 350]), t);
      for (const { body: b } of drain(s, t)) if (b.type === 'fileData') octets += b.data.length; else eof = b as Body<'eof'>;
      expect(t).toBeLessThan(100_000);
    }
    expect(eof.condition).toBe(Condition.NAK_LIMIT);
    expect(octets >= 1700 && octets <= 1800, `${octets}`).toBe(true);
    expect(s.state).toBe('canceling');
  });

  test('the limit on repeats does not stop unsent data', () => {
    const s = sender(picture, senderConfig({ segmentSize: 100, repeatFiles: 0, repeatFloor: 0 }));
    s.tick(0); s.nextPdu(0); s.nextPdu(0);
    // Asked for again before every PDU, the new data still goes, every other time.
    expect(Array.from({ length: 6 }, () => { s.receive(nak(100, [0, 100]), 0); return body(s.nextPdu(0), 'fileData').offset; })).toEqual([0, 100, 0, 200, 0, 300]);
  });

  test('a silent receiver gets the EOF once more before the fault', () => {
    const s = sent();
    s.receive(ackEof(), 0);
    expect(s.nextPdu(599_999)).toBeNull();
    expect(body(s.nextPdu(600_000), 'eof').condition).toBe(Condition.NO_ERROR);
    expect(s.nextPdu(1_199_999)).toBeNull(); // no ACK is waited for
    expect(s.state).toBe('waiting');
    expect(body(s.nextPdu(1_200_000), 'eof').condition).toBe(Condition.INACTIVITY);
    expect(s.state).toBe('canceling');
  });

  test('class 1 ends with its EOF', () => {
    const s = sender(picture, config, false);
    s.tick(0);
    expect(drain(s, 0).length).toBe(6);
    expect(s.state).toBe('completed');
  });

  describe('entity', () => {
    const setup = () => {
      let number = 0n;
      const entity = new SenderEntity(0xa1n, () => ++number, config);
      const start = (name: string, source: FileSource = bytesSource(picture)) => entity.start({ peerId: 1n, sourceName: name, destinationName: name, source }, 0);
      return { entity, start, count: () => number };
    };

    test('takes turns and answers late PDUs', () => {
      const { entity, start, count } = setup(), one = start('1');
      expect(one).not.toBeNull();
      expect(start('1')).toBe(one); expect(entity.find('1')).toBe(one);
      for (const name of ['2', '3', '4']) expect(start(name)).not.toBeNull();
      expect(start('5')).toBeNull();
      expect(count()).toBe(4n);
      expect(Array.from({ length: 8 }, () => decodePdu(entity.nextPdu(0)!)!.header.sequence)).toEqual([1n, 2n, 3n, 4n, 1n, 2n, 3n, 4n]);
      entity.freeze(0);
      expect(entity.nextPdu(1)).toBeNull();
      entity.thaw(2);
      expect(entity.receive(done(2n), 2)).toBe(true);
      expect(entity.takeEnded().map((s) => s.sourceName)).toEqual(['2']);
      expect(entity.find('2')).toBeFalsy();
      expect(body(entity.nextPdu(2), 'ack').status).toBe(TransactionStatus.ACTIVE);
      expect(start('5')).not.toBeNull();
      expect(entity.receive(done(2n), 3)).toBe(true);
      expect(body(entity.nextPdu(3), 'ack').status).toBe(TransactionStatus.TERMINATED);
      expect(entity.receive(done(99n), 3)).toBe(true);
      expect(body(entity.nextPdu(3), 'ack').status).toBe(TransactionStatus.UNDEFINED);
      expect(entity.receive(ackEof(), 3)).toBe(false);
    });

    test('a canceling transaction keeps its place but sends the name no more', () => {
      const { entity, start } = setup();
      start('1')!.cancel(0);
      expect(entity.find('1')).toBeFalsy();
      const again = start('1')!;
      expect(again.sequence).toBe(2n);
      expect(entity.find('1')).toBe(again);
      for (const name of ['2', '3']) expect(start(name)).not.toBeNull();
      expect(start('4')).toBeNull();
    });

    test('a file that cannot be read is a filestore rejection and the others go on', () => {
      const failing = (then: (length: number) => Uint8Array): FileSource => ({ size: 350, read: (offset, length) => (offset === 0 ? new Uint8Array(length) : then(length)) });
      for (const bad of [failing(() => { throw new Error('gone'); }), failing((n) => new Uint8Array(n - 1))]) {
        const { entity, start } = setup(), broken = start('a', bad)!, good = start('b')!;
        const out = drain(entity, 0);
        expect(out.filter((p) => p.header.sequence === 1n && p.body.type === 'eof').map((p) => p.body)).toMatchObject([{ condition: Condition.FILESTORE_REJECTION, fileSize: 100 }]);
        expect([broken.condition, broken.state, good.state]).toEqual([Condition.FILESTORE_REJECTION, 'canceling', 'waiting']);
        expect(out.filter((p) => p.header.sequence === 2n && p.body.type === 'fileData').length).toBe(4);
        entity.receive(ackEof(Condition.FILESTORE_REJECTION, 1n), 0);
        expect(broken.state).toBe('failed');
      }
    });

    test('hostile input is bounded', () => {
      const s = sender(new Uint8Array(1_000_000), senderConfig());
      s.tick(0);
      for (let i = 0; i < 1000; i++) s.nextPdu(0);
      s.receive(nak(1_000_000, ...Array.from({ length: 8000 }, (_, i): [number, number] => [i * 4, i * 4 + 1])), 0);
      expect(s.pendingRanges).toBe(1024);

      const r = random(2), int = (n: number) => Math.floor(r() * n), { entity, start } = setup();
      const samples = [done(), ackEof(), nak(9, [1, 5]), reply({ type: 'keepAlive', progress: 3 })];
      start('a');
      for (let i = 0; i < 100_000; i++) {
        const bytes = i % 2 === 0 ? Uint8Array.from({ length: int(60) }, () => int(256)) : samples[int(samples.length)].slice();
        if (i % 2) for (let n = 1 + int(3); n > 0; n--) bytes[int(bytes.length)] = int(256);
        if (bytes.length > 4 && i % 4 === 0) bytes.set([0x28, 0, Math.max(bytes.length - 12, 0), 0x13]);
        decodePdu(bytes); entity.receive(bytes, i); entity.nextPdu(i);
      }
    });
  });
});
