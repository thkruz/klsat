import { createServer } from 'node:http';
import type { RequestListener, Server } from 'node:http';
import type { AddressInfo } from 'node:net';
import { afterEach, describe, expect, it } from 'vitest';
import type { CaptureResult } from '@klsat/core';
import type { CameraView } from '@klsat/craft';
import { MAX_BYTES, pictureResult, renderedPictures, requestBody, TIMEOUT_MS } from '../src/rendered-pictures.ts';

const view: CameraView = { utcMs: 1_797_638_400_000, positionKm: [6900, 0, 0], look: [-1, 0, 0], up: [0, 0, 1], fovDeg: 37, widthPx: 1280, heightPx: 720 };
const jpeg = new Uint8Array([0xff, 0xd8, 1, 2, 3]);

const take = (url: string, v: CameraView | null = view): Promise<CaptureResult> => new Promise((resolve) => renderedPictures(url)(v, resolve));
const failure = (r: CaptureResult): string => { if (!('failure' in r)) throw new Error('not a failure'); return r.failure; };

let server: Server | null = null;
const close = async (): Promise<void> => {
  const s = server;
  server = null;
  if (s) await new Promise((resolve) => { s.close(resolve); s.closeAllConnections(); });
};
afterEach(close);

async function serve(handler: RequestListener): Promise<string> {
  server = createServer(handler);
  await new Promise<void>((resolve) => server!.listen(0, '127.0.0.1', resolve));
  return `http://127.0.0.1:${(server.address() as AddressInfo).port}/capture`;
}

/** One renderer that answers with [status] and [answer]; returns the capture result and the request it received. */
async function withRenderer(status: number, answer: Uint8Array): Promise<[CaptureResult, string]> {
  let body = '';
  const url = await serve((req, res) => {
    req.on('data', (d) => { body += d; });
    req.on('end', () => { res.writeHead(status); res.end(answer); });
  });
  const result = await take(url);
  await close();
  return [result, body];
}

describe('rendered pictures', () => {
  it('sends the view and keeps the JPEG', async () => {
    const [result, body] = await withRenderer(200, jpeg);
    expect(result).toEqual({ jpeg });
    expect(JSON.parse(body)).toEqual({
      utcMs: view.utcMs, positionKm: [6900, 0, 0], look: [-1, 0, 0], up: [0, 0, 1], fovDeg: 37, width: 1280, height: 720,
    });
    expect(body).toBe(requestBody(view));
  });

  it('a renderer that fails is a failed capture', async () => {
    expect(failure((await withRenderer(500, new TextEncoder().encode('no')))[0])).toBe('renderer answered 500: no');
    expect(failure((await withRenderer(200, new TextEncoder().encode('not a picture')))[0])).toBe('renderer did not send a JPEG');
    // A port that was just closed refuses the connection.
    const url = await serve(() => {});
    await close();
    expect(failure(await take(url))).toMatch(/^renderer: .*ECONNREFUSED/);
    expect(failure(await take(url, null))).toBe('the craft profile has no camera block');
  });

  it('refuses a picture over the limit without waiting for the rest', async () => {
    const big = new Uint8Array(MAX_BYTES + 1);
    big.set(jpeg);
    // The answer is never ended, so only the size limit can finish the capture.
    const url = await serve((_req, res) => { res.writeHead(200); res.write(big); });
    expect(failure(await take(url))).toBe(`the renderer's picture is larger than ${MAX_BYTES} bytes`);
  });

  it('follows a redirect', async () => {
    const url = await serve((req, res) => {
      if (req.url === '/capture') { res.writeHead(307, { location: '/there' }); res.end(); } else { res.writeHead(200); res.end(jpeg); }
    });
    expect(await take(url)).toEqual({ jpeg });
  });

  it('takes a picture of exactly the limit, and waits less than the core', () => {
    const full = new Uint8Array(MAX_BYTES);
    full.set(jpeg);
    expect('jpeg' in pictureResult(200, full)).toBe(true);
    expect(TIMEOUT_MS).toBe(9000);
  });

  it('refuses an address that is not http when it is made', () => {
    expect(() => renderedPictures('ftp://127.0.0.1/capture')).toThrow(/not an http address/);
    expect(() => renderedPictures('not an address')).toThrow();
  });
});
