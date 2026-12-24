import type { CaptureResult } from '@klsat/core';
import type { Vec3 } from './vectors.ts';

/** A camera fixed to the body. [boresight] and [up] are unit body axes at a right angle; [fovDeg] covers the picture's height. */
export interface CameraSpec { boresight: Vec3; up: Vec3; fovDeg: number; widthPx: number; heightPx: number }

/**
 * What the camera looks at when a picture is taken, in Earth-fixed axes (see orbit.ts): x to latitude 0 and longitude 0,
 * z to the north pole. [look] and [up] are unit vectors.
 */
export interface CameraView { utcMs: number; positionKm: Vec3; look: Vec3; up: Vec3; fovDeg: number; widthPx: number; heightPx: number }

/**
 * Makes the pictures of a simulated camera. Starts one picture and returns at once; [done] is called once, now or later.
 * [view] is null for a craft whose profile describes no camera.
 */
export type PictureSource = (view: CameraView | null, done: (result: CaptureResult) => void) => void;
