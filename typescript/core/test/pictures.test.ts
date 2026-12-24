import { expect, test } from 'vitest';
import { bytesText, uint } from '../src/bytes.ts';
import { encodePacket, Opcode, Reason } from '../src/codec.ts';
import { Condition, decodePdu } from '../src/files/pdu.ts';
import type { Pdu, PduBody } from '../src/files/pdu.ts';
import { MemoryImageStore } from '../src/providers.ts';
import { MemoryStore } from '../src/store.ts';
import { FakeCamera, scheduleJson } from './harness.ts';
import { DONE, LinkRig } from './link-rig.ts';
import type { LinkRigOptions } from './link-rig.ts';
import { TestReceiver } from './receiver.ts';
import type { Body } from './receiver.ts';

const { SET_MODE, CAPTURE, GET_IMAGE } = Opcode;
const RADIO = {
  downlinkHz: 437e6, transmitW: 1, downlinkBps: 40_000, downlinkRequiredEbN0Db: 6, uplinkHz: 435e6, receiveNoiseK: 600, uplinkBps: 9600, uplinkRequiredEbN0Db: 11,
  lineLossDb: 1, antennas: [{ boresight: [0, 0, -1], peakGainDbi: 2, beamwidthDeg: 90, floorGainDbi: -10 }],
};
const WITH_FILES = { link: 1, files: 1 };
const picture = (size: number) => Uint8Array.from({ length: size }, (_, i) => i * 31 + Math.trunc(i / 251));
const sum = (l: number[]) => l.reduce((a, b) => a + b, 0);

/** The ground's end of the file transfers: a receiver per transaction, whose answers go up as commands do. */
class Station {
  readonly receivers = new Map<number, TestReceiver>();
  /** Sequence numbers in the order their PDUs arrived. */
  readonly order: number[] = [];
  readonly bodies: PduBody[] = [];
  lost: (p: Pdu) => boolean = () => false;
  /** The ground hears and says nothing while false. */
  listening = true;
  readonly r: LinkRig;
  private seen: number;
  constructor(options: LinkRigOptions, answer: object = WITH_FILES) { this.r = new LinkRig(options).connect(answer).step(200); this.seen = this.r.ground.packets.length; }

  step(ms: number): this {
    const { ground, clock } = this.r;
    for (let t = 0; t < ms; t += 50) {
      this.r.step(50);
      for (; this.seen < ground.packets.length; this.seen++) {
        const { packet } = ground.packets[this.seen];
        if (packet.kind !== 'filePdu') continue;
        expect(ground.channels[this.seen]).toBe(2);
        const pdu = decodePdu(packet.pdu)!, number = Number(pdu.header.sequence);
        this.order.push(number); this.bodies.push(pdu.body);
        if (!this.listening || this.lost(pdu)) continue;
        if (!this.receivers.has(number)) this.receivers.set(number, new TestReceiver());
        this.receivers.get(number)!.receive(packet.pdu);
      }
      if (!this.listening) continue;
      for (const receiver of this.receivers.values()) for (let p; (p = receiver.nextPdu(clock.mono));) this.r.send(ground.ad(encodePacket({ kind: 'filePdu', pdu: p, fromGround: true }, 0)));
    }
    return this;
  }
  getImage(imageId: number, ranges: number[] = [], id?: number): number {
    this.r.send(this.r.ground.ad(this.r.packet(GET_IMAGE, [0, imageId, ...ranges], id)));
    const sent = this.r.lastId;
    this.step(50);
    return sent;
  }
  answers(id: number) { return this.r.answers(this.r.ground.packets, id); }
  /** The transaction number in `completed`. */
  number(id: number): number {
    const answers = this.answers(id), payload = answers.at(-1)!.payload;
    expect(answers.map((v) => v.stage)).toEqual(DONE);
    expect([payload.length, uint(payload, 2, 2)]).toEqual([8, 0]);
    return uint(payload, 4, 4);
  }
  done(number: number, data: Uint8Array): void {
    expect(this.receivers.get(number)?.complete, `transaction ${number}`).toBe(true);
    expect(this.receivers.get(number)!.data).toEqual(data);
  }
  ended(number: number): boolean { return this.r.log.some((l) => l.includes(`transaction ${number}: completed`)); }
  count(type: PduBody['type']): number { return this.bodies.filter((b) => b.type === type).length; }
}
/** A station whose craft has these pictures already. */
const withPictures = (pictures: Uint8Array[], o: LinkRigOptions = {}, answer?: object) => {
  const images = new MemoryImageStore(), ids = pictures.map((p) => images.save(p, 5));
  return { s: new Station({ ...o, images }, answer), ids };
};

test('a picture arrives whole with its name and note', () => {
  const images = new MemoryImageStore(), s = new Station({ camera: Object.assign(new FakeCamera(), { size: 50_000 }), images });
  expect(s.r.hello().capabilities.files).toEqual({ version: 1, entity: 161 });
  s.r.core.onText(scheduleJson({ rate: 60 })); s.step(100);
  s.r.command(SET_MODE, [1]); s.r.command(CAPTURE); s.step(500);
  const [image] = images.list(), number = s.number(s.getImage(image.id));
  s.step(3000);
  s.done(number, images.load(image.id)!); expect(s.ended(number)).toBe(true);
  const { sourceName, destinationName, options } = s.receivers.get(number)!.metadata!;
  expect([sourceName, destinationName].map(bytesText)).toEqual(Array(2).fill(`images/${image.id}.jpg`));
  const [{ type, value }] = options;
  expect([options.length, type, value.length, bytesText(value.slice(0, 4))]).toEqual([1, 2, 24, 'KLIM']);
  expect(uint(value, 4, 8)).toBe(image.capturedUtcMs);
  // The schedule's clock runs from its own start, 60 times faster.
  const mission = uint(value, 12, 8);
  expect(mission > 1_797_638_400_000 && mission !== image.capturedUtcMs, `${mission}`).toBe(true);
  expect(uint(value, 20, 4)).toBe(image.crc32);
  expect(s.r.received('imageChunk')).toEqual([]);
});

test('lost PDUs are asked for again', () => {
  const data = picture(20_000), { s, ids } = withPictures([data]);
  let metadata = 1, files = 0;
  s.lost = ({ body }) => (body.type === 'metadata' ? metadata-- > 0 : body.type === 'fileData' && [2, 7, 19].includes(files++));
  const number = s.number(s.getImage(ids[0]));
  s.step(12_000); s.done(number, data); expect(s.ended(number)).toBe(true);
  expect([s.count('fileData'), s.count('metadata')]).toEqual([23, 2]);
});

test('loss of contact and of the connection freezes, and contact goes on', () => {
  const data = picture(50_000), { s, ids } = withPictures([data], { config: { radio: RADIO } });
  s.r.core.onText(scheduleJson({ events: [[3, 'LOS'], [800, 'AOS']] })); s.step(100);
  const number = s.number(s.getImage(ids[0]));
  s.step(3500);
  const before = s.order.length;
  expect(before >= 1 && before <= 30, `paced at the bit rate: ${before}`).toBe(true);
  s.r.ground.forgetParts(); // what was in the open frame is gone with the transmitter
  s.step(700_000); // longer than the inactivity limit
  expect(s.order.length, 'silent out of contact').toBe(before);
  s.step(98_000);
  expect(s.order.length).toBeGreaterThan(before);

  // A closed connection, and then a ground that takes no files.
  s.r.disconnect(); s.r.step(700_000);
  s.r.ground.gaps = true; s.r.connect(); s.step(2000);
  const held = s.order.length;
  s.step(2000); expect(s.order.length).toBe(held);
  s.r.disconnect(); s.r.connect(WITH_FILES); s.step(40_000);
  s.done(number, data); expect(s.ended(number)).toBe(true);
});

test('a repeated request gives the same transaction and two pictures take turns', () => {
  const pictures = [1, 2, 3, 4, 5].map((i) => picture(8000 + i)), { s, ids } = withPictures(pictures);
  s.listening = false;
  const id = s.getImage(ids[0]), a = s.number(id), b = s.number(s.getImage(ids[1]));
  expect(s.number(s.getImage(ids[0]))).toBe(a); expect(b).not.toBe(a);
  s.getImage(ids[0], [], id); // the same command ID again replays the answer
  expect(s.answers(id).at(-1)!.reason).toBe(Reason.DUPLICATE);
  s.getImage(ids[2]); s.getImage(ids[3]);
  expect(s.answers(s.getImage(ids[4])).map((v) => v.reason)).toEqual([Reason.BUSY]);
  // Nothing was heard: the EOFs are repeated, and the NAK brings the rest.
  s.listening = true; s.step(30_000);
  s.done(a, pictures[0]); s.done(b, pictures[1]);
  expect(s.order.filter((n, i) => i && n !== s.order[i - 1]).length, 'interleaved').toBeGreaterThan(4);
});

test.each([['without the answer', { link: 1 }, [], 3], ['with ranges', WITH_FILES, [0, 0, 0, 2], 2]])('%s the chunks go as before', (_, answer, ranges, count) => {
  const { s, ids } = withPictures([picture(9000)], {}, answer), id = s.getImage(ids[0], ranges);
  s.step(500);
  expect(s.answers(id).map((v) => v.stage)).toEqual(DONE);
  expect([...s.answers(id).at(-1)!.payload]).toEqual([0, ids[0], 0, 3]);
  expect([s.r.received('imageChunk').length, s.order.length]).toEqual([count, 0]);
});

test('the transaction number goes on after a restart and must be stored', () => {
  let full = false;
  const store = new (class extends MemoryStore { override putString(k: string, v: string): void { if (full && k === 'cfdpTransaction') throw new Error('full'); super.putString(k, v); } })();
  const images = new MemoryImageStore(), id = images.save(picture(100), 5);
  const first = new Station({ store, images }), g = first.r.ground;
  expect(first.number(first.getImage(id))).toBe(1);
  first.r.disconnect(); g.forgetParts(); g.gaps = true;
  const second = new Station({ store, images, ground: g });
  second.r.send(g.unlock()); second.step(50);
  full = true; expect(second.answers(second.getImage(id)).map((v) => v.stage)).toEqual([1, 3]);
  full = false; expect(second.number(second.getImage(id))).toBe(2);
});

test('a gap gives no transmit credit', () => {
  const { s, ids } = withPictures([picture(900_000)], { config: { radio: RADIO } }), g = s.r.ground;
  s.r.core.onText(scheduleJson({ events: [[10, 'LOS'], [600, 'AOS']] })); s.step(100);
  // File PDUs, not frames: at AOS the recorder sends what it kept as well.
  const seconds = (n: number) => Array.from({ length: n }, () => { const before = s.order.length; s.step(1000); return s.order.length - before; });
  s.getImage(ids[0]); s.step(2000);
  const steady = Math.max(...seconds(3));
  expect(steady).toBeGreaterThan(0);
  const paced = (l: number[], when: string) => expect(l.every((n) => n <= steady + 1), `${when} ${l}, steady ${steady}`).toBe(true);

  // Through the loss of signal to the last second before contact.
  s.step(4000); g.forgetParts(); g.gaps = true; s.step(585_000);
  let after = seconds(12); expect(sum(after)).toBeGreaterThan(0); paced(after, 'after AOS');
  s.r.disconnect(); s.r.step(100_000); s.r.connect(WITH_FILES);
  after = seconds(5); expect(sum(after)).toBeGreaterThan(0); paced(after, 'after a reconnect');
  // And a reconnect with no tick while the connection is closed.
  s.r.disconnect(); s.r.clock.mono += 100_000; s.r.connect(WITH_FILES);
  paced(seconds(5), 'after a silent reconnect');
});

test('a canceled picture can be asked for again', () => {
  const data = picture(3000), { s, ids } = withPictures([data]); s.listening = false;
  const first = s.number(s.getImage(ids[0])); s.step(602_000);
  expect((s.bodies.at(-1) as Body<'eof'>).condition).toBe(Condition.ACK_LIMIT);
  const again = s.number(s.getImage(ids[0])); expect(again).not.toBe(first);
  s.listening = true; s.step(20_000);
  s.done(again, data); expect(s.ended(again)).toBe(true);
});

test('chunks asked for do not hold a file transfer up', () => {
  const { s, ids } = withPictures([picture(200_000), picture(40_000)], { config: { radio: RADIO } });
  s.r.core.onText(scheduleJson({ events: [[5000, 'LOS']] })); s.step(100); // paced only in a mission
  const number = s.number(s.getImage(ids[0]));
  s.step(1000); expect(s.ended(number)).toBe(false);
  const from = s.r.ground.packets.length;
  s.getImage(ids[1], [0, 0, 0, 10]); s.step(60_000);
  const kinds = s.r.ground.packets.slice(from).map(({ packet: { kind } }) => (kind === 'imageChunk' ? 'c' : kind === 'filePdu' ? 'f' : '')).join('');
  expect(kinds.replaceAll('f', '').length).toBe(10);
  expect(kinds, 'while chunks go, a file PDU goes with each').not.toContain('cc');
  expect(s.ended(number)).toBe(true);
});
