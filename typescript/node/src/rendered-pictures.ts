/**
 * Pictures from a renderer: a program that draws the Earth. The camera's view goes to it as a JSON POST (README, "Pictures
 * of the Earth"); the answer is the JPEG. A renderer that is missing, slow or wrong is a failed capture, never a stand-in.
 */
import { CAPTURE_TIMEOUT_MS } from '@klsat/core';
import type { CaptureResult } from '@klsat/core';
import type { CameraView, PictureSource } from '@klsat/craft';

/** Under the core's own limit, so that the log names the renderer. */
export const TIMEOUT_MS = CAPTURE_TIMEOUT_MS - 1000;
export const MAX_BYTES = 4_000_000;

export function requestBody(v: CameraView): string {
  return JSON.stringify({ utcMs: v.utcMs, positionKm: v.positionKm, look: v.look, up: v.up, fovDeg: v.fovDeg, width: v.widthPx, height: v.heightPx });
}

export function pictureResult(status: number, body: Uint8Array): CaptureResult {
  if (status !== 200) return { failure: `renderer answered ${status}: ${new TextDecoder().decode(body.subarray(0, 200))}` };
  if (body.length > MAX_BYTES) return { failure: `the renderer's picture is larger than ${MAX_BYTES} bytes` };
  if (body.length < 4 || body[0] !== 0xff || body[1] !== 0xd8) return { failure: 'renderer did not send a JPEG' };
  return { jpeg: body };
}

/** One byte over the limit is enough to refuse the answer without reading the rest. */
async function readLimited(response: Response): Promise<Uint8Array> {
  const chunks: Uint8Array[] = [];
  let size = 0;
  const reader = response.body?.getReader();
  while (reader && size <= MAX_BYTES) {
    const { done, value } = await reader.read();
    if (done) break;
    chunks.push(value);
    size += value.length;
  }
  if (size > MAX_BYTES) await reader?.cancel();
  return new Uint8Array(Buffer.concat(chunks).subarray(0, MAX_BYTES + 1));
}

async function post(url: URL, view: CameraView): Promise<CaptureResult> {
  try {
    const response = await fetch(url, {
      method: 'POST', headers: { 'content-type': 'application/json' }, body: requestBody(view), signal: AbortSignal.timeout(TIMEOUT_MS),
    });
    return pictureResult(response.status, await readLimited(response));
  } catch (e) {
    // fetch says only "fetch failed"; the reason, such as a refused connection, is in the cause.
    const cause = e instanceof Error && e.cause instanceof Error ? ` (${e.cause.message})` : '';
    return { failure: `renderer: ${e}${cause}` };
  }
}

/** Throws when [url] is not an http address, so that a typing mistake stops the program at its start. */
export function renderedPictures(url: string): PictureSource {
  const address = URL.canParse(url) ? new URL(url) : null;
  if (address?.protocol !== 'http:' && address?.protocol !== 'https:') throw new Error('not an http address');
  // fetch refuses such an address at every picture, with the password in its message.
  if (address.username || address.password) throw new Error('an address with a user name or password cannot be used');
  return (view, done) => {
    if (view === null) return done({ failure: 'the craft profile has no camera block' });
    void post(address, view).then(done);
  };
}
