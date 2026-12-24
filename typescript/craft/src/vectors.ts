export type Vec3 = readonly [x: number, y: number, z: number];
/** Unit quaternion x, y, z, w that takes body vectors to inertial vectors. */
export type Quat = readonly [x: number, y: number, z: number, w: number];

export const ZERO: Vec3 = [0, 0, 0];
export const clamp = (v: number, from: number, to: number): number => Math.min(Math.max(v, from), to);

export const add = (a: Vec3, b: Vec3): Vec3 => [a[0] + b[0], a[1] + b[1], a[2] + b[2]];
export const sub = (a: Vec3, b: Vec3): Vec3 => [a[0] - b[0], a[1] - b[1], a[2] - b[2]];
export const scale = (a: Vec3, k: number): Vec3 => [a[0] * k, a[1] * k, a[2] * k];
/** Each axis times that of [b]: a diagonal matrix applied to a vector. */
export const times = (a: Vec3, b: Vec3): Vec3 => [a[0] * b[0], a[1] * b[1], a[2] * b[2]];
export const dot = (a: Vec3, b: Vec3): number => a[0] * b[0] + a[1] * b[1] + a[2] * b[2];
export const cross = (a: Vec3, b: Vec3): Vec3 => [a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0]];
export const norm = (a: Vec3): number => Math.sqrt(dot(a, a));
export const unit = (a: Vec3): Vec3 => scale(a, 1 / norm(a));
/** Limits every axis to plus or minus [limit]. */
export const clampAxes = (a: Vec3, limit: number): Vec3 => [clamp(a[0], -limit, limit), clamp(a[1], -limit, limit), clamp(a[2], -limit, limit)];
/** Angle between two directions in radians. */
export const angleBetween = (a: Vec3, b: Vec3): number => Math.acos(clamp(dot(unit(a), unit(b)), -1, 1));
/** Rotates about the z axis by [angle] radians (the vector turns, not the frame). */
export const rotZ = ([x, y, z]: Vec3, angle: number): Vec3 => {
  const c = Math.cos(angle), s = Math.sin(angle);
  return [c * x - s * y, s * x + c * y, z];
};
/** The value along +X, -X, +Y, -Y, +Z and -Z. */
export const alongFaces = ([x, y, z]: Vec3): number[] => [x, -x, y, -y, z, -z];
/** Single precision, as the packets and the sensors carry it. */
export const floats = (a: readonly number[]): number[] => a.map(Math.fround);

export const IDENTITY: Quat = [0, 0, 0, 1];
export const conjugate = ([x, y, z, w]: Quat): Quat => [-x, -y, -z, w];
export const qAdd = (a: Quat, b: Quat): Quat => [a[0] + b[0], a[1] + b[1], a[2] + b[2], a[3] + b[3]];
export const qScale = (a: Quat, k: number): Quat => [a[0] * k, a[1] * k, a[2] * k, a[3] * k];
export const qMul = ([x, y, z, w]: Quat, o: Quat): Quat => [
  w * o[0] + x * o[3] + y * o[2] - z * o[1], w * o[1] - x * o[2] + y * o[3] + z * o[0],
  w * o[2] + x * o[1] - y * o[0] + z * o[3], w * o[3] - x * o[0] - y * o[1] - z * o[2],
];
export const qNorm = ([x, y, z, w]: Quat): number => Math.sqrt(x * x + y * y + z * z + w * w);
export const qUnit = (a: Quat): Quat => qScale(a, 1 / qNorm(a));
export const rotate = (q: Quat, v: Vec3): Vec3 => {
  const u: Vec3 = [q[0], q[1], q[2]], c = cross(u, v);
  return add(add(v, scale(c, 2 * q[3])), scale(cross(u, c), 2));
};
/** The rotation about [axis] by [angle] radians. */
export const about = (axis: Vec3, angle: number): Quat => [...scale(unit(axis), Math.sin(angle / 2)), Math.cos(angle / 2)];

/** The rotation that takes [a] to [toA] exactly and [b] as near to [toB] as that allows. */
export function fromPairs(a: Vec3, b: Vec3, toA: Vec3, toB: Vec3): Quat {
  const axes = (p: Vec3, q: Vec3): Vec3[] => { const x = unit(p), z = unit(cross(p, q)); return [x, cross(z, x), z]; };
  const f = axes(a, b), t = axes(toA, toB);
  // Columns of the rotation matrix, then the usual conversion from the largest of the four parts.
  const [x, y, z] = [0, 1, 2].map((k) => add(add(scale(t[0], f[0][k]), scale(t[1], f[1][k])), scale(t[2], f[2][k])));
  const sum = x[0] + y[1] + z[2];
  if (sum > 0) return qUnit([y[2] - z[1], z[0] - x[2], x[1] - y[0], 1 + sum]);
  if (x[0] >= y[1] && x[0] >= z[2]) return qUnit([1 + x[0] - y[1] - z[2], x[1] + y[0], x[2] + z[0], y[2] - z[1]]);
  if (y[1] >= z[2]) return qUnit([x[1] + y[0], 1 + y[1] - x[0] - z[2], y[2] + z[1], z[0] - x[2]]);
  return qUnit([x[2] + z[0], y[2] + z[1], 1 + z[2] - x[0] - y[1], x[1] - y[0]]);
}
