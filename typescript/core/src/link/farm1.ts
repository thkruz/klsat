/** Communications Link Control Word of COP-1 (232.0 4.2). */
export interface Clcw {
  vcid: number; noRf: boolean; noBitLock: boolean; lockout: boolean; wait: boolean; retransmit: boolean;
  farmB: number; reportValue: number;
}

/** Control word type 0, version 00, status field 000, COP in effect 01. */
export function encodeClcw(c: Clcw): Uint8Array {
  const flags = (c.noRf ? 0x80 : 0) | (c.noBitLock ? 0x40 : 0) | (c.lockout ? 0x20 : 0) | (c.wait ? 0x10 : 0) | (c.retransmit ? 0x08 : 0) | ((c.farmB & 3) << 1);
  return Uint8Array.of(0x01, (c.vcid & 0x3f) << 2, flags, c.reportValue);
}

/** The control commands of a Type-BC frame (232.0 4.1.3.3). */
export type ControlCommand = { type: 'unlock' } | { type: 'set-vr'; vr: number };

/** Null for any other bit combination. */
export function decodeControl(data: Uint8Array): ControlCommand | null {
  if (data.length === 1 && data[0] === 0) return { type: 'unlock' };
  if (data.length === 3 && data[0] === 0x82 && data[1] === 0) return { type: 'set-vr', vr: data[2] };
  return null;
}

/**
 * FARM-1 of one virtual channel (232.1 section 6, table 6-1). Only valid frames come here: an invalid one (E9)
 * changes nothing. Each call that takes a frame says whether its data is accepted.
 */
export class Farm1 {
  state: 'open' | 'wait' | 'lockout';
  lockout: boolean;
  wait = false;
  retransmit = false;
  farmB: number;
  /** V(R), the sequence number expected next. */
  vr: number;
  private readonly window: number;

  /** [vr], [lockout] and [farmB] are kept from before a restart. There is no wait state to keep: the craft always has room. */
  constructor(o: { window?: number; vr?: number; lockout?: boolean; farmB?: number } = {}) {
    this.window = o.window ?? 20;
    if (this.window < 2 || this.window > 254 || this.window % 2) throw new RangeError(`FARM window ${this.window}`);
    this.vr = o.vr ?? 0;
    this.lockout = o.lockout ?? false;
    this.farmB = o.farmB ?? 0;
    this.state = this.lockout ? 'lockout' : 'open';
  }

  /** A Type-AD frame with sequence number [ns]. [buffer]: there is room for its data. */
  typeAd(ns: number, buffer = true): boolean {
    const ahead = (ns - this.vr) & 0xff;
    const half = this.window / 2; // PW = NW = W/2
    if (ahead === 0) {
      if (this.state !== 'open') return false;
      if (buffer) { // E1
        this.vr = (this.vr + 1) & 0xff;
        this.retransmit = false;
        return true;
      }
      this.retransmit = this.wait = true; // E2
      this.state = 'wait';
    } else if (ahead < half) { // E3
      if (this.state === 'open') this.retransmit = true;
    } else if (ahead < 256 - half) { // E5; the rest is E4
      this.lockout = true;
      this.state = 'lockout';
    }
    return false;
  }

  /** E6: a Type-BD frame is accepted in every state. */
  typeBd(): boolean { this.count(); return true; }

  /** E7 and E8: a Type-BC frame with a legal command. */
  control(command: ControlCommand): void {
    this.count();
    if (command.type === 'unlock') this.lockout = false;
    else if (this.state === 'lockout') return;
    else this.vr = command.vr & 0xff;
    this.retransmit = this.wait = false;
    this.state = 'open';
  }

  /** E10. */
  bufferRelease(): void {
    this.wait = false;
    if (this.state === 'wait') this.state = 'open';
  }

  /** E11. The RF and bit lock flags belong to the physical channel, not to FARM. */
  report(vcid: number, noRf = false, noBitLock = false): Clcw {
    return { vcid, noRf, noBitLock, lockout: this.lockout, wait: this.wait, retransmit: this.retransmit, farmB: this.farmB & 3, reportValue: this.vr };
  }

  private count(): void { this.farmB = (this.farmB + 1) & 0xff; }
}
