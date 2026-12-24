import { daysJ2000 } from './orbit.ts';
import { clamp, dot, norm, scale, sub } from './vectors.ts';
import type { Vec3 } from './vectors.ts';

export const AU_KM = 149_597_870.7;
const RADIUS_KM = 695_700;
const EARTH_KM = 6378.137;
/** Equatorial over polar radius: stretching z by this turns the ellipsoid into a sphere for the shadow test. */
const STRETCH = 1 / (1 - 1 / 298.257223563);

/** Sun position in the inertial frame of date, km. Low-precision series of the Astronomical Almanac, about 0.01 degree. */
export function sunPosition(utcMs: number): Vec3 {
  const { sin, cos } = Math, d = daysJ2000(utcMs), rad = Math.PI / 180;
  const g = (357.529 + 0.98560028 * d) * rad;
  const lon = (280.459 + 0.98564736 * d + 1.915 * sin(g) + 0.02 * sin(2 * g)) * rad;
  const eps = (23.439 - 0.00000036 * d) * rad;
  const r = (1.00014 - 0.01671 * cos(g) - 0.00014 * cos(2 * g)) * AU_KM;
  return [r * cos(lon), r * cos(eps) * sin(lon), r * sin(eps) * sin(lon)];
}

/** Fraction of the solar disc that [craft] (km, inertial) sees past the Earth: 1 sunlit, 0 umbra. No atmosphere. */
export function visibleFraction(craft: Vec3, sun: Vec3): number {
  const { acos, asin, sqrt, PI } = Math;
  const c: Vec3 = [craft[0], craft[1], craft[2] * STRETCH], toSun = sub([sun[0], sun[1], sun[2] * STRETCH], c);
  const a = asin(RADIUS_KM / norm(toSun)), b = asin(Math.min(EARTH_KM / norm(c), 1));
  const sep = acos(clamp(dot(scale(c, -1), toSun) / (norm(c) * norm(toSun)), -1, 1));
  if (sep >= a + b) return 1;
  if (sep <= b - a) return 0;
  const x = (sep * sep + a * a - b * b) / (2 * sep), y = sqrt(Math.max(a * a - x * x, 0));
  const hidden = a * a * acos(clamp(x / a, -1, 1)) + b * b * acos(clamp((sep - x) / b, -1, 1)) - sep * y;
  return clamp(1 - hidden / (PI * a * a), 0, 1);
}
