import { IGRF14 } from './igrf14.ts';
import { toFixed, toInertial } from './orbit.ts';
import { norm } from './vectors.ts';
import type { Vec3 } from './vectors.ts';

const N = 13;
const A_KM = 6371.2;
const EPOCH_UTC_MS = 1_735_689_600_000;
const at = (n: number, m: number): number => n * (N + 1) + m;
const table = (): Float64Array => new Float64Array((N + 1) * (N + 1));
const G = table(), H = table(), G_DOT = table(), H_DOT = table();
for (const [type, n, m, value, variation] of IGRF14) {
  (type === 'g' ? G : H)[at(n, m)] = value;
  (type === 'g' ? G_DOT : H_DOT)[at(n, m)] = variation;
}

/**
 * Earth's main magnetic field from IGRF-14, degree and order 13, in nanotesla at a geocentric point: radial (up), south,
 * east. Valid 2025 to 2030; other dates use the nearest end of that range. Currents in the ionosphere and magnetosphere
 * are not included.
 */
export function fieldSpherical(rKm: number, colat: number, lon: number, utcMs: number): Vec3 {
  const years = Math.min(Math.max((utcMs - EPOCH_UTC_MS) / (365.25 * 86_400_000), 0), 5);
  const c = Math.cos(colat), s = Math.max(Math.sin(colat), 1e-10), p = table(), d = table();
  p[0] = 1;
  let br = 0, bt = 0, bp = 0, scale = (A_KM / rKm) * (A_KM / rKm);
  for (let n = 1; n <= N; n++) {
    scale *= A_KM / rKm;
    for (let m = 0; m <= n; m++) {
      const i = at(n, m), one = at(n - 1, m);
      if (m === n) {
        const k = n === 1 ? 1 : Math.sqrt((2 * n - 1) / (2 * n)), before = at(n - 1, n - 1);
        p[i] = k * s * p[before]; d[i] = k * (s * d[before] + c * p[before]);
      } else {
        const q = Math.sqrt(n * n - m * m), e = Math.sqrt(Math.max((n - 1) * (n - 1) - m * m, 0));
        const p2 = n > 1 ? p[at(n - 2, m)] : 0, d2 = n > 1 ? d[at(n - 2, m)] : 0;
        p[i] = ((2 * n - 1) * c * p[one] - e * p2) / q;
        d[i] = ((2 * n - 1) * (c * d[one] - s * p[one]) - e * d2) / q;
      }
      const g = G[i] + G_DOT[i] * years, h = H[i] + H_DOT[i] * years, cm = Math.cos(m * lon), sm = Math.sin(m * lon);
      br += scale * (n + 1) * (g * cm + h * sm) * p[i];
      bt -= scale * (g * cm + h * sm) * d[i];
      bp -= (scale * m * (h * cm - g * sm) * p[i]) / s;
    }
  }
  return [br, bt, bp];
}

/** Field in nanotesla, in the inertial frame, at an inertial position in km. */
export function fieldInertial(r: Vec3, utcMs: number): Vec3 {
  const { sin, cos } = Math, f = toFixed(r, utcMs);
  const colat = Math.atan2(Math.hypot(f[0], f[1]), f[2]), lon = Math.atan2(f[1], f[0]);
  const [up, south, east] = fieldSpherical(norm(f), colat, lon, utcMs);
  const horizontal = up * sin(colat) + south * cos(colat);
  return toInertial([horizontal * cos(lon) - east * sin(lon), horizontal * sin(lon) + east * cos(lon), up * cos(colat) - south * sin(colat)], utcMs);
}
