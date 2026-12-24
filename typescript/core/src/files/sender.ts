import { textBytes } from '../bytes.ts';
import { ChecksumType, Condition, decodePdu, Directive, encodePdu, ModularChecksum, pduHeader, TransactionStatus } from './pdu.ts';
import type { Ack, Eof, Finished, Nak, Pdu, PduBody, Tlv } from './pdu.ts';

/** The file being sent. It must not change while its transaction runs. */
export interface FileSource {
  readonly size: number;
  /** The [length] octets from [offset]. It may throw, or give less when it cannot. */
  read(offset: number, length: number): Uint8Array;
}
/** A file already in memory. */
export const bytesSource = (data: Uint8Array): FileSource => ({ size: data.length, read: (offset, length) => data.subarray(offset, offset + length) });

export interface SenderConfig {
  /** File octets in one File Data PDU. */
  segmentSize: number;
  ackTimeoutMs: number;
  /**
   * Repeats of the EOF at the end of the file before the Positive ACK Limit fault. With the timeout this is ten minutes,
   * like [inactivityMs]: the ground cannot answer while only the downlink is out, and a fade shorter than this must not lose the file.
   */
  ackLimit: number;
  /** The same for the EOF (cancel), which has no file left to save. */
  cancelAckLimit: number;
  inactivityMs: number;
  crc: boolean;
  entityIdLength: number;
  sequenceLength: number;
  checksumType: number;
  /** Gaps waiting to be sent again; the highest are forgotten beyond this, and the receiver asks again. */
  maxResendRanges: number;
  /**
   * Once the whole file has gone out, at most this many file sizes plus [repeatFloor] octets are sent again, then
   * the transaction faults with NAK Limit Reached. Honest loss gets there only above 8 lost PDUs in 9.
   */
  repeatFiles: number;
  repeatFloor: number;
}
export const senderConfig = (o: Partial<SenderConfig> = {}): SenderConfig => {
  const c = {
    segmentSize: 1024, ackTimeoutMs: 5000, ackLimit: 119, cancelAckLimit: 5, inactivityMs: 600_000, crc: false, entityIdLength: 2, sequenceLength: 4,
    checksumType: ChecksumType.MODULAR, maxResendRanges: 1024, repeatFiles: 8, repeatFloor: 256 * 1024, ...o,
  };
  if (c.segmentSize < 1 || c.segmentSize > 65_000 || c.maxResendRanges < 1) throw new RangeError('sender configuration');
  if (c.checksumType !== ChecksumType.MODULAR && c.checksumType !== ChecksumType.NONE) throw new RangeError('checksum type');
  return c;
};

/**
 * sending: Metadata, File Data and EOF are going out. waiting: the EOF is out and the answer is not in.
 * canceling: the EOF (cancel) is going out or waits for its ACK. The rest are ends.
 */
export type SenderState = 'sending' | 'waiting' | 'canceling' | 'completed' | 'canceled' | 'failed' | 'abandoned';

export interface Transfer {
  localId: bigint; peerId: bigint; sequence: bigint; sourceName: string; destinationName: string; source: FileSource;
  options?: readonly Tlv[];
  /** Class 2 unless this is false. */
  acknowledged?: boolean;
}

/**
 * The sending side of one file transaction (727.0 4.6). It does no I/O and has no timer of its own: the caller passes
 * the time, takes PDUs from [nextPdu] at the pace of the link and hands in what arrives with [receive]. Timers count
 * only time that is neither frozen (4.12) nor suspended (4.11.2.6).
 */
export class Sender {
  readonly localId: bigint;
  readonly peerId: bigint;
  readonly sequence: bigint;
  readonly sourceName: string;
  readonly size: number;
  readonly acknowledged: boolean;
  private readonly destinationName: string;
  private readonly options: readonly Tlv[];
  private readonly config: SenderConfig;
  /** Let go at the end of the transaction (4.11.1.1.1). */
  private file: FileSource | null;

  state: SenderState = 'sending';
  suspended = false;
  frozen = false;
  /** Why the transaction was canceled or failed, or the condition of the receiver's Finished. */
  condition: number = Condition.NO_ERROR;
  /** File octets sent at least once. */
  sent = 0;
  /** The reception progress in the last Keep Alive, or null. */
  peerProgress: number | null = null;
  finished: Finished | null = null;

  private readonly checksum = new ModularChecksum();
  private metadataDue = true;
  private metadataAgain = false;
  private readonly resend: Ranges;
  /** The last file PDU was a repeat, so unsent data goes next. */
  private repeatedLast = false;
  /** Octets sent again since the whole file had gone out. */
  private repeated = 0;
  /** The acknowledged EOF has been repeated to a silent receiver. */
  private probed = false;
  /** The EOF issued last, kept to be repeated (4.7.1). */
  private eof: Eof | null = null;
  private eofDue = false;
  private awaitingAck = false;
  private retries = 0;
  private ackElapsed = 0;
  private idleElapsed = 0;
  private lastMs: number | null = null;
  private promptDue: boolean | null = null;
  private ackDue: Ack | null = null;

  constructor(t: Transfer, config: SenderConfig = senderConfig()) {
    // Refused here, so that no PDU fails to encode later.
    if (textBytes(t.sourceName).length > 255 || textBytes(t.destinationName).length > 255) throw new RangeError('name too long');
    if (t.options?.some((o) => o.value.length > 255)) throw new RangeError('option too long');
    if (t.sequence < 0n || t.sequence >> BigInt(8 * config.sequenceLength) !== 0n) throw new RangeError('transaction number');
    this.localId = t.localId; this.peerId = t.peerId; this.sequence = t.sequence;
    this.sourceName = t.sourceName; this.destinationName = t.destinationName;
    this.options = t.options ?? []; this.acknowledged = t.acknowledged ?? true;
    this.file = t.source; this.size = t.source.size; this.config = config;
    this.resend = new Ranges(config.maxResendRanges);
  }

  /** Gaps now waiting to be sent again. */
  get pendingRanges(): number { return this.resend.count; }
  get hasAck(): boolean { return this.ackDue !== null; }
  get ended(): boolean { return this.state !== 'sending' && this.state !== 'waiting' && this.state !== 'canceling'; }

  /** Runs the timers up to [nowMs] and declares the faults that are due. */
  tick(nowMs: number): void {
    const last = this.lastMs;
    this.lastMs = Math.max(nowMs, last ?? nowMs);
    if (last === null || this.frozen || this.suspended || this.ended) return;
    const passed = Math.max(0, nowMs - last);
    if (this.awaitingAck && !this.eofDue) {
      this.ackElapsed += passed;
      if (this.ackElapsed >= this.config.ackTimeoutMs) {
        if (this.retries >= (this.state === 'canceling' ? this.config.cancelAckLimit : this.config.ackLimit)) return this.fault(Condition.ACK_LIMIT);
        this.retries++;
        this.eofDue = true;
      }
    }
    // Nothing is expected from the receiver before the EOF, nor while its requests are being answered (4.10.1).
    if (this.acknowledged && this.state === 'waiting' && !this.metadataAgain && this.resend.count === 0) {
      this.idleElapsed += passed;
      if (this.idleElapsed < this.config.inactivityMs) return;
      if (this.awaitingAck || this.probed) return this.fault(Condition.INACTIVITY);
      // Not in the book: the EOF goes once more, in case the receiver restarted from a state without it.
      this.probed = true;
      this.eofDue = true;
      this.idleElapsed = 0;
    }
  }

  /** The next PDU to send, or null if there is none now. */
  nextPdu(nowMs: number): Uint8Array | null {
    this.tick(nowMs);
    if (this.frozen) return null;
    // Positive acknowledgments go out even when suspended (4.11.2.5.3).
    if (this.ackDue) {
      const ack = this.ackDue;
      this.ackDue = null;
      return this.pdu(ack);
    }
    if (this.ended || this.suspended) return null;
    if (this.eofDue && this.eof) return this.sendEof(this.eof);
    if (this.metadataDue) {
      this.metadataDue = false;
      return this.metadata();
    }
    if (this.promptDue !== null) {
      const keepAlive = this.promptDue;
      this.promptDue = null;
      return this.pdu({ type: 'prompt', keepAlive });
    }
    if (this.state === 'canceling') return null;
    const allSent = this.sent >= this.size;
    if (this.metadataAgain) {
      this.metadataAgain = false;
      const again = this.metadata();
      if (allSent) this.repeated += again.length;
      return again;
    }
    // While there is unsent data, repeats and new segments take turns.
    if (this.resend.count > 0 && !(this.repeatedLast && this.state === 'sending' && !allSent)) {
      if (allSent && this.repeated >= this.config.repeatFiles * this.size + this.config.repeatFloor) return this.canceled(Condition.NAK_LIMIT);
      this.repeatedLast = true;
      const { start, length } = this.resend.take(this.config.segmentSize);
      if (allSent) this.repeated += length;
      return this.fileData(start, length, false);
    }
    if (this.state !== 'sending') return null;
    if (!allSent) {
      this.repeatedLast = false;
      return this.fileData(this.sent, Math.min(this.config.segmentSize, this.size - this.sent), true);
    }
    this.eof = { type: 'eof', condition: Condition.NO_ERROR, checksum: this.checksumValue(), fileSize: this.size };
    return this.sendEof(this.eof);
  }

  /** Takes a PDU from the receiver. False if it is not a PDU of this transaction. */
  receive(input: Uint8Array | Pdu, nowMs: number): boolean {
    const pdu = input instanceof Uint8Array ? decodePdu(input) : input;
    if (!pdu) return false;
    const h = pdu.header, body = pdu.body;
    if (!h.toSender || h.sourceId !== this.localId || h.sequence !== this.sequence || h.destinationId !== this.peerId) return false;
    if (h.unacknowledged === this.acknowledged) return false;
    this.tick(nowMs);
    // Class 1 without closure expects nothing back.
    if (!this.acknowledged) return true;
    this.idleElapsed = 0;
    if (body.type === 'finished') this.receiveFinished(body);
    else if (this.ended) return true;
    else if (body.type === 'ack') this.receiveAck(body);
    // While canceling, only the positive acknowledgment procedures go on (4.11.2.2.2).
    else if (body.type === 'nak' && this.state !== 'canceling') this.receiveNak(body);
    else if (body.type === 'keepAlive') this.peerProgress = body.progress;
    return true;
  }

  private receiveFinished(body: Finished): void {
    // Terminated only once an earlier Finished, or a fault or cancel, has ended the transaction (5.2.4).
    const status = this.ended ? TransactionStatus.TERMINATED : TransactionStatus.ACTIVE;
    this.ackDue = { type: 'ack', directive: Directive.FINISHED, condition: body.condition, status };
    if (this.ended || this.state === 'canceling') return;
    this.finished = body;
    this.condition = body.condition;
    const good = (body.condition === Condition.NO_ERROR || body.condition === Condition.UNSUPPORTED_CHECKSUM) && !body.incomplete;
    this.end(good ? 'completed' : this.canceledState());
  }

  private receiveAck(body: Ack): void {
    if (!this.eof || !this.awaitingAck || body.directive !== Directive.EOF || body.condition !== this.eof.condition) return;
    this.awaitingAck = false;
    this.eofDue = false;
    if (this.state === 'canceling') this.end(this.canceledState());
  }

  /** Queues what was asked for, as far as it has been sent (4.6.4.2.1); the rest is still to go. */
  private receiveNak(body: Nak): void {
    const wanted: Range[] = [];
    for (const { start, end } of body.requests) {
      if (start === 0 && end === 0) this.metadataAgain ||= !this.metadataDue;
      else if (start < Math.min(end, this.sent)) wanted.push([start, Math.min(end, this.sent)]);
    }
    this.resend.addAll(wanted);
  }

  /** Asks the receiver for a NAK sequence, or for a Keep Alive (4.6.4.5, 4.6.5). */
  prompt(keepAlive: boolean): void { if (this.acknowledged && !this.ended) this.promptDue = keepAlive; }

  /** The link to the receiver is gone: nothing is sent and no timer runs (4.12.2.1). */
  freeze(nowMs: number): void { this.tick(nowMs); this.frozen = true; }
  thaw(nowMs: number): void { this.tick(nowMs); this.frozen = false; }
  suspend(nowMs: number): void { this.tick(nowMs); if (!this.ended && this.state !== 'canceling') this.suspended = true; }
  resume(nowMs: number): void { this.tick(nowMs); this.suspended = false; }
  cancel(nowMs: number): void { this.tick(nowMs); if (!this.ended && this.state !== 'canceling') this.notifyCancel(Condition.CANCEL_REQUEST); }

  /** Both default faults here cancel; one during the cancel abandons the transaction (4.8, 4.11.2.2.3). */
  private fault(code: number): void {
    if (this.state === 'canceling') this.end('abandoned');
    else this.notifyCancel(code);
  }

  /** Notice of Cancellation at the sending entity (4.11.2.2). */
  private notifyCancel(code: number): void {
    this.clear();
    this.condition = code;
    this.state = 'canceling';
    this.eof = { type: 'eof', condition: code, checksum: this.checksumValue(), fileSize: this.sent, faultLocation: this.localId };
    this.eofDue = true;
    this.retries = 0;
    this.metadataDue = false;
  }

  private sendEof(body: Eof): Uint8Array {
    this.eofDue = false;
    this.ackElapsed = 0;
    const bytes = this.pdu(body);
    if (!this.acknowledged) {
      this.end(this.state === 'canceling' ? this.canceledState() : 'completed');
      return bytes;
    }
    if (!this.awaitingAck && this.state === 'sending') {
      this.state = 'waiting';
      this.idleElapsed = 0;
    }
    // The repeat to a silent receiver waits for no ACK: the EOF has had one.
    if (!(this.probed && this.state === 'waiting')) this.awaitingAck = true;
    return bytes;
  }

  private canceledState(): SenderState { return this.condition === Condition.CANCEL_REQUEST ? 'canceled' : 'failed'; }
  private end(state: SenderState): void { this.clear(); this.state = state; this.file = null; }
  private clear(): void {
    this.suspended = this.eofDue = this.awaitingAck = this.metadataAgain = false;
    this.eof = null;
    this.promptDue = null;
    this.resend.clear();
  }
  private checksumValue(): number { return this.config.checksumType === ChecksumType.MODULAR ? this.checksum.value : 0; }

  private metadata(): Uint8Array {
    return this.pdu({
      type: 'metadata', fileSize: this.size, sourceName: textBytes(this.sourceName), destinationName: textBytes(this.destinationName),
      closureRequested: false, checksumType: this.config.checksumType, options: this.options,
    });
  }

  private canceled(code: number): Uint8Array | null {
    this.fault(code);
    return this.eof && this.sendEof(this.eof);
  }

  private fileData(offset: number, length: number, first: boolean): Uint8Array | null {
    let data: Uint8Array | null = null;
    try { data = this.file!.read(offset, length); } catch { /* handled as a short read */ }
    // The file cannot be read: filestore rejection, whose default handler cancels (4.8). The EOF (cancel) goes out at once.
    if (data?.length !== length) return this.canceled(Condition.FILESTORE_REJECTION);
    if (first) {
      this.checksum.add(offset, data);
      this.sent += length;
    }
    return this.pdu({ type: 'fileData', offset, data });
  }

  private pdu(body: PduBody): Uint8Array {
    const { crc, entityIdLength, sequenceLength } = this.config;
    const ids = { sourceId: this.localId, sequence: this.sequence, destinationId: this.peerId };
    return encodePdu({ header: pduHeader({ ...ids, unacknowledged: !this.acknowledged, crc, entityIdLength, sequenceLength }), body });
  }
}

type Range = [start: number, end: number];

/** Disjoint ranges in file order, merged as they come in and never more than [max] of them. */
class Ranges {
  private list: Range[] = [];
  private readonly max: number;
  constructor(max: number) { this.max = max; }
  get count(): number { return this.list.length; }
  clear(): void { this.list = []; }

  /** Merges [more] in with one sort, whatever their number and order. */
  addAll(more: Range[]): void {
    const merged: Range[] = [];
    for (const range of [...this.list, ...more].sort((a, b) => a[0] - b[0])) {
      const last = merged.at(-1);
      if (last && range[0] <= last[1]) last[1] = Math.max(last[1], range[1]);
      else if (merged.length < this.max) merged.push(range);
      else break;
    }
    this.list = merged;
  }

  /** Removes up to [limit] octets from the front of the first range. */
  take(limit: number): { start: number; length: number } {
    const first = this.list[0], start = first[0], length = Math.min(limit, first[1] - start);
    first[0] += length;
    if (first[0] === first[1]) this.list.shift();
    return { start, length };
  }
}
