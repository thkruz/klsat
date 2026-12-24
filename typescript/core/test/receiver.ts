import { concat } from '../src/bytes.ts';
import { Condition, decodePdu, Directive, encodePdu, ModularChecksum, pduHeader, TransactionStatus } from '../src/files/pdu.ts';
import type { Eof, PduBody, PduHeader, SegmentRequest } from '../src/files/pdu.ts';

export type Body<T extends PduBody['type']> = Extract<PduBody, { type: T }>;

/** A small class 2 receiver for the sender's tests: deferred NAK, Finished repeated until it is acknowledged. */
export class TestReceiver {
  metadata: Body<'metadata'> | null = null;
  data = new Uint8Array(0);
  complete = false;
  private have = new Uint8Array(0);
  private eof: Eof | null = null;
  private header: PduHeader | null = null;
  private readonly out: PduBody[] = [];
  private nakAt = 0;
  private finishedAt = 0;
  private acknowledged = false;
  private readonly crc: boolean;
  constructor(crc = false) { this.crc = crc; }

  receive(bytes: Uint8Array): void {
    const pdu = decodePdu(bytes);
    if (!pdu) throw new Error('the sender made a bad PDU');
    const { sourceId, sequence, destinationId } = pdu.header, b = pdu.body;
    this.header = pduHeader({ sourceId, sequence, destinationId, toSender: true, crc: this.crc });
    if (b.type === 'metadata') { this.metadata = b; this.grow(b.fileSize); }
    else if (b.type === 'fileData') {
      this.grow(b.offset + b.data.length);
      this.data.set(b.data, b.offset);
      this.have.fill(1, b.offset, b.offset + b.data.length);
    } else if (b.type === 'eof') {
      this.out.push({ type: 'ack', directive: Directive.EOF, condition: b.condition, status: TransactionStatus.ACTIVE });
      if (b.condition === Condition.NO_ERROR) this.eof = b;
    } else if (b.type === 'ack' && b.directive === Directive.FINISHED) this.acknowledged = true;
  }

  private grow(size: number): void {
    const more = size - this.data.length;
    if (more <= 0) return;
    this.data = concat(this.data, new Uint8Array(more)) as Uint8Array<ArrayBuffer>;
    this.have = concat(this.have, new Uint8Array(more)) as Uint8Array<ArrayBuffer>;
  }

  nextPdu(nowMs: number): Uint8Array | null {
    const end = this.eof;
    if (!this.header) return null;
    if (end) {
      if (!this.complete && this.metadata && this.data.length === end.fileSize && this.have.every((h) => h === 1)) {
        this.complete = new ModularChecksum().add(0, this.data).value === end.checksum;
        if (!this.complete) throw new Error('checksum');
      }
      if (this.complete && !this.acknowledged && nowMs >= this.finishedAt) {
        this.finishedAt = nowMs + 5000;
        this.out.push({ type: 'finished', condition: Condition.NO_ERROR, incomplete: false, fileStatus: 2, filestoreResponses: [] });
      }
      if (!this.complete && nowMs >= this.nakAt) { this.nakAt = nowMs + 10_000; this.grow(end.fileSize); this.nak(end.fileSize); }
    }
    const body = this.out.shift();
    return body ? encodePdu({ header: this.header, body }) : null;
  }

  private nak(size: number): void {
    const gaps: SegmentRequest[] = this.metadata ? [] : [{ start: 0, end: 0 }];
    for (let i = this.have.indexOf(0); i >= 0;) {
      const next = this.have.indexOf(1, i), end = next < 0 ? this.have.length : next;
      gaps.push({ start: i, end });
      i = this.have.indexOf(0, end);
    }
    for (let n = 0, start = 0; n < gaps.length; n += 10) {
      const requests = gaps.slice(n, n + 10), scopeEnd = n + 10 >= gaps.length ? size : requests.at(-1)!.end;
      this.out.push({ type: 'nak', scopeStart: start, scopeEnd, requests });
      start = scopeEnd;
    }
  }
}
