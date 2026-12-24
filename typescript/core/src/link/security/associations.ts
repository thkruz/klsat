/** SA states of 355.1 figure 5-11, with the two-bit value used there. */
export const SA_STATE = { unkeyed: 1, keyed: 2, operational: 3 } as const;
export type SaState = keyof typeof SA_STATE;

/** Baseline window sizes. */
export const TC_WINDOW = 1024;
export const TM_WINDOW = 1_048_576;

/** A GVCID/GMAP ID as 355.1 D5.2.2 packs it: TFVN 4, SCID 16, VCID 6, MAP 6 bits. TFVN is 0 for TC and TM. */
export const channelId = (scid: number, vcid: number, mapId = 0): number => (scid << 12) | (vcid << 6) | mapId;
export const channelVc = (channel: number): number => (channel >>> 6) & 0x3f;

/**
 * One security association of the craft. Uplink ones are TC with CMAC and a 32-bit number; the others are TM with GCM
 * and a 96-bit IV. [sequence] is the last number accepted (uplink) or sent (downlink). It can pass 2^53, so it is a bigint.
 */
export class SecurityAssociation {
  readonly spi: number;
  readonly uplink: boolean;
  state: SaState = 'unkeyed';
  keyId: number | null = null;
  sequence = 0n;
  window: number;
  channels: readonly number[] = [];
  /** Fingerprint of the key that [sequence] belongs to. */
  keyPrint: string | null = null;
  /** Procedure identification of the last state transition, for the SA status reply. */
  lastDirective: number | null = null;
  /** The newest start wins when two downlink SAs serve one channel. */
  startOrder = 0;

  constructor(spi: number, uplink: boolean) {
    this.spi = spi;
    this.uplink = uplink;
    this.window = uplink ? TC_WINDOW : TM_WINDOW;
  }
}
