import { decodePdu, Directive, encodePdu, pduHeader, TransactionStatus } from './pdu.ts';
import { Sender, senderConfig } from './sender.ts';
import type { SenderConfig, Transfer } from './sender.ts';

const HISTORY = 8;

/**
 * The sending CFDP entity: a few transactions that take turns, and the answers owed to ones that have ended.
 * [nextSequence] gives out transaction numbers; the caller keeps the counter across restarts.
 */
export class SenderEntity {
  readonly localId: bigint;
  private readonly nextSequence: () => bigint;
  private readonly config: SenderConfig;
  private readonly maxTransactions: number;
  private readonly running: Sender[] = [];
  /** Ended transactions, kept to answer a repeated Finished (727.0 4.7.2). */
  private readonly history: Sender[] = [];
  private unread: Sender[] = [];
  /** ACKs for transactions that are not remembered. */
  private readonly strays: Uint8Array[] = [];
  private turn = 0;
  frozen = false;

  constructor(localId: bigint, nextSequence: () => bigint, config: SenderConfig = senderConfig(), maxTransactions = 4) {
    this.localId = localId; this.nextSequence = nextSequence; this.config = config; this.maxTransactions = maxTransactions;
  }

  /** The running transactions, oldest first. */
  get transactions(): readonly Sender[] { return this.running; }

  /** The transaction that is sending [sourceName]. One being canceled sends it no more, though it keeps its place. */
  find(sourceName: string): Sender | undefined { return this.running.find((s) => s.sourceName === sourceName && s.state !== 'canceling'); }

  /**
   * Starts sending a file, or returns the transaction that is already sending it. Null when all places are taken.
   * Names are at most 255 octets of UTF-8.
   */
  start(file: Omit<Transfer, 'localId' | 'sequence'>, nowMs: number): Sender | null {
    this.tick(nowMs);
    const already = this.find(file.sourceName);
    if (already) return already;
    if (this.running.length >= this.maxTransactions) return null;
    const sender = new Sender({ ...file, localId: this.localId, sequence: this.nextSequence() }, this.config);
    if (this.frozen) sender.freeze(nowMs);
    else sender.tick(nowMs);
    this.running.push(sender);
    return sender;
  }

  /** One PDU from whoever's turn it is, or null. */
  nextPdu(nowMs: number): Uint8Array | null {
    this.tick(nowMs);
    if (this.frozen) return null;
    const stray = this.strays.shift();
    if (stray) return stray;
    let pdu = (this.history.find((s) => s.hasAck) ?? this.running.find((s) => s.hasAck))?.nextPdu(nowMs) ?? null;
    for (let i = 0; i < this.running.length && !pdu; i++) {
      const at = (this.turn + i) % this.running.length;
      pdu = this.running[at].nextPdu(nowMs);
      if (pdu) { this.turn = at + 1; break; }
    }
    this.sweep();
    return pdu;
  }

  /** Takes a PDU from a receiver. False if it is not for this entity or nothing could be done with it. */
  receive(bytes: Uint8Array, nowMs: number): boolean {
    const pdu = decodePdu(bytes);
    if (!pdu) return false;
    const h = pdu.header, body = pdu.body;
    if (!h.toSender || h.sourceId !== this.localId) return false;
    const sender = this.running.find((s) => s.sequence === h.sequence) ?? this.history.find((s) => s.sequence === h.sequence);
    if (sender) {
      const taken = sender.receive(pdu, nowMs);
      this.sweep();
      return taken;
    }
    if (body.type !== 'finished' || h.unacknowledged) return false;
    const { crc, entityIdLength, sequenceLength, sequence, destinationId } = h;
    if (this.strays.length >= this.maxTransactions) this.strays.shift();
    this.strays.push(encodePdu({
      header: pduHeader({ sourceId: this.localId, sequence, destinationId, crc, entityIdLength, sequenceLength }),
      body: { type: 'ack', directive: Directive.FINISHED, condition: body.condition, status: TransactionStatus.UNDEFINED },
    }));
    return true;
  }

  /** An ACK is due: it is what [nextPdu] gives next. */
  get hasAck(): boolean { return this.strays.length > 0 || this.history.some((s) => s.hasAck) || this.running.some((s) => s.hasAck); }

  tick(nowMs: number): void {
    for (const s of this.running) s.tick(nowMs);
    this.sweep();
  }
  freeze(nowMs: number): void {
    this.frozen = true;
    for (const s of [...this.running, ...this.history]) s.freeze(nowMs);
  }
  thaw(nowMs: number): void {
    this.frozen = false;
    for (const s of [...this.running, ...this.history]) s.thaw(nowMs);
  }

  /** Transactions that ended since the last call. */
  takeEnded(): Sender[] {
    this.sweep();
    const ended = this.unread;
    this.unread = [];
    return ended;
  }

  private sweep(): void {
    for (let i = 0; i < this.running.length;) {
      const sender = this.running[i];
      if (!sender.ended) { i++; continue; }
      this.running.splice(i, 1);
      if (i < this.turn) this.turn--;
      for (const list of [this.history, this.unread]) {
        list.push(sender);
        if (list.length > HISTORY) list.shift();
      }
    }
  }
}
