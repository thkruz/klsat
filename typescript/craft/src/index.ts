/** Simulated KLSAT spacecraft for a browser page or Node: orbit, attitude, power, heat and sensors behind the providers of @klsat/core. */
export * from './attitude-control.ts';
export * from './camera.ts';
export * from './craft.ts';
export { darkJpeg } from './dark-picture.ts';
export { fieldInertial, fieldSpherical } from './magnetic-field.ts';
export { geodetic, gmst, Orbit, toFixed, toInertial } from './orbit.ts';
export type { OrbitState } from './orbit.ts';
export * from './profile.ts';
export { restoreSession, saveSession } from './session.ts';
export type { Session } from './session.ts';
export { sunPosition, visibleFraction } from './sun.ts';
export { earthView, Thermal } from './thermal.ts';
export type { ThermalSpec, ThermalState, ThermalSurroundings } from './thermal.ts';
export type { Quat, Vec3 } from './vectors.ts';
export * from './vehicle.ts';
