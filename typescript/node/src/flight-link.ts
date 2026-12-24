import WebSocket from 'ws';
import { Mode } from '@klsat/core';
import type { FlightClock, FlightCore, FlightSink } from '@klsat/core';

/** Whole milliseconds, as on the phone. */
export const systemClock: FlightClock = { monoMs: () => Math.trunc(performance.now()), utcMs: () => Date.now() };

/** Writes to the open connection and drops output while there is none. */
export class SocketSink implements FlightSink {
  socket: WebSocket | null = null;
  sendText(json: string): void { this.socket?.send(json, ignore); }
  sendBinary(packet: Uint8Array): void { this.socket?.send(packet, ignore); }
  backlog(): number { return this.socket?.bufferedAmount ?? 0; }
}
/** A lost connection is reported by its close event, so a failed send needs nothing more. */
const ignore = (): void => {};

export interface FlightLinkOptions {
  clock?: FlightClock;
  log?: (text: string) => void;
  /** Called after each tick with its monotonic time. */
  onTick?: (now: number) => void;
  tickMs?: number;
  /** First pause before a new try. It doubles up to 30 s, or 5 s in power save. */
  retryMs?: number;
  pingMs?: number;
}

/**
 * Connects [core] to the ground over WebSocket and ticks it every 50 ms, as the phone does: the craft dials out. The core
 * keeps running while there is no connection. Build the core with the same [sink].
 */
export class FlightLink {
  private readonly core: FlightCore;
  private readonly sink: SocketSink;
  private readonly url: string;
  private readonly clock: FlightClock;
  private readonly log: (text: string) => void;
  private readonly onTick: (now: number) => void;
  private readonly tickMs: number;
  private readonly firstRetryMs: number;
  private readonly pingMs: number;
  private running = false;
  private timer: NodeJS.Timeout | undefined;
  /** The connection of this link, open or on its way. */
  private socket: WebSocket | null = null;
  private retryMs: number;
  private nextConnectAt = -Infinity;
  private closed: () => void = () => {};

  constructor(core: FlightCore, sink: SocketSink, url: string, options: FlightLinkOptions = {}) {
    this.core = core; this.sink = sink; this.url = url;
    this.clock = options.clock ?? systemClock; this.log = options.log ?? (() => {}); this.onTick = options.onTick ?? (() => {});
    this.tickMs = options.tickMs ?? 50; this.retryMs = this.firstRetryMs = options.retryMs ?? 1000; this.pingMs = options.pingMs ?? 15_000;
  }

  start(): void {
    if (this.running) return;
    this.running = true;
    this.loop();
  }

  /** Stops the ticks at once. Resolves when what waits in the connection has gone out and it is closed, or after 2 s. */
  async stop(): Promise<void> {
    this.running = false;
    clearTimeout(this.timer);
    const ws = this.socket;
    if (!ws) return;
    if (ws.readyState === WebSocket.CONNECTING) return ws.terminate();
    let limit: NodeJS.Timeout | undefined;
    await new Promise<void>((resolve) => { this.closed = resolve; limit = setTimeout(resolve, 2000); ws.close(1000, 'stop'); });
    clearTimeout(limit);
    ws.terminate();
    this.core.linkClosed(ws);
    if (this.sink.socket === ws) this.sink.socket = null;
  }

  private loop(): void {
    if (!this.running) return;
    const now = this.clock.monoMs();
    if (!this.socket && now >= this.nextConnectAt) this.connect();
    this.guard('tick error', () => this.core.tick(now));
    // The usual close and retry. What waits in the connection goes out first.
    this.guard('close error', () => (this.core.connectionToClose as WebSocket | null)?.close(1000, 'space link numbers'));
    this.guard('tick hook error', () => this.onTick(now));
    if (this.running) this.timer = setTimeout(() => this.loop(), this.tickMs);
  }

  private guard(what: string, work: () => void): boolean {
    try { work(); return true; } catch (e) { this.log(`${what}: ${e}`); return false; }
  }

  private connect(): void {
    this.log('connecting');
    const ws = this.socket = new WebSocket(this.url, { handshakeTimeout: 10_000, followRedirects: true, perMessageDeflate: false });
    let failure: string | null = null, answered = true, ping: NodeJS.Timeout | undefined;
    // A handler that throws ends the connection and not the program.
    const handle = (work: () => void): void => { if (!this.guard('message error', work)) { failure = 'message error'; ws.terminate(); } };
    ws.on('open', () => {
      this.log('connected');
      this.sink.socket = ws; this.retryMs = this.firstRetryMs;
      // Without this, a ground that vanished without a close would look connected for many minutes.
      ping = setInterval(() => {
        if (!answered) { failure = 'no answer to a ping'; ws.terminate(); return; }
        answered = false; ws.ping();
      }, this.pingMs);
      handle(() => { this.core.sendHello(); this.core.linkOpened(ws); });
    });
    ws.on('pong', () => { answered = true; });
    // The core gets its own plain bytes: slicing a Buffer would share memory that Node uses again.
    ws.on('message', (data, isBinary) => handle(() => (isBinary ? this.core.onBinary(new Uint8Array(data as Buffer)) : this.core.onText(String(data)))));
    ws.on('error', (e) => { failure ??= e.message || (e as NodeJS.ErrnoException).code || e.name; });
    ws.on('close', (code, reason) => { clearInterval(ping); this.lost(ws, failure === null ? `closed ${code} ${reason}` : `failure ${failure}`); });
  }

  private lost(ws: WebSocket, why: string): void {
    if (this.sink.socket === ws) this.sink.socket = null;
    this.socket = null;
    this.core.linkClosed(ws);
    this.closed();
    if (!this.running) return this.log(why);
    this.nextConnectAt = this.clock.monoMs() + this.retryMs;
    this.log(`${why}; retry in ${this.retryMs} ms`);
    // In power save the radio has just come back and the pass is short: retry soon.
    this.retryMs = Math.min(this.retryMs * 2, this.core.mode === Mode.POWER_SAVE ? 5000 : 30_000);
  }
}
