import { join } from 'node:path';
import { FlightCore, MemoryImageStore, Policy, PROTOCOL_VERSION, scidOf } from '@klsat/core';
import type { FlightClock, FlightConfig } from '@klsat/core';
import { Craft } from '@klsat/craft';
import { SimAttitude, SimGps, SimNetPos, SimSensors, testPattern } from './bench.ts';
import { FlightLink, SocketSink, systemClock } from './flight-link.ts';
import type { FlightLinkOptions } from './flight-link.ts';
import type { SimOptions } from './options.ts';
import { SimPowerPlatform } from './power-platform.ts';
import { renderedPictures } from './rendered-pictures.ts';
import { FileKeyValueStore } from './state-files.ts';

const EVERYTHING = { rotation: true, camera: true, light: true, pressure: true, proximity: true, accel: true, gyro: true, mag: true, gps: true };

export interface Simulator { core: FlightCore; craft: Craft | null; power: SimPowerPlatform; start(): void; stop(): Promise<void> }

/** A spacecraft in this process that dials out to the ground, as the Android app does. [start] connects it. */
export function createSimulator(o: SimOptions, log: (text: string) => void, clock: FlightClock = systemClock, linkOptions: FlightLinkOptions = {}): Simulator {
  const { profile } = o, sink = new SocketSink();
  // Without a profile this is KLSAT-1 on its bench, with the same state as KLSAT-1 in orbit.
  const craftId = profile?.id ?? 'klsat-1';
  const bench: Partial<FlightConfig> = {
    target: 'sim', capabilities: EVERYTHING, batteryDefaultPolicy: Policy.SIMULATED, attitudeSource: 2, sensorsSource: 2, gpsSource: 2,
    device: { manufacturer: 'KLSAT', model: 'Simulator' }, link: o.link ? { scid: scidOf('klsat-1'), keys: o.keys, allowReset: true } : undefined,
  };
  const camera = testPattern(o.captureDelayMs), pictures = o.cameraUrl === undefined ? null : renderedPictures(o.cameraUrl);
  const store = new FileKeyValueStore(o.stateFolder, craftId, o.link ? scidOf(craftId) : null);
  try {
    const craft: Craft | null = profile ? new Craft(profile, clock, () => core.missionUtcMs(), { pictures: pictures ?? ((_, done) => camera.capture(done)) }) : null;
    const host = { clock, sink, store, images: new MemoryImageStore(), log };
    const core: FlightCore = craft ? new FlightCore(craft.config(bench), { ...host, ...craft.providers }) : new FlightCore(bench, {
      ...host, camera, attitude: new SimAttitude(clock), sensors: new SimSensors(clock, () => core.sun),
      gps: new SimGps(clock, join(o.stateFolder, 'gps-no-fix')), netPos: new SimNetPos(clock),
    });
    const url = `ws://${o.host}:${o.port}/flight?token=${encodeURIComponent(o.token)}`;
    const power = new SimPowerPlatform(core, clock, log, join(o.stateFolder, 'power-save.csv'), (onTick) => new FlightLink(core, sink, url, { ...linkOptions, clock, log, onTick }), o.power);
    const sources = craft && Object.entries(craft.inUse).map(([k, v]) => `${k}=${v}`).join(', ');
    log(`klsat sim, protocol v${PROTOCOL_VERSION}, boot ${core.bootCount}, target ${o.host}:${o.port}${profile ? `, craft ${profile.displayName}, sources {${sources}}` : ''}`);
    return { core, craft, power, start: () => power.startLink(), stop: async () => { try { await power.stopAll(); } finally { store.close(); } } };
  } catch (e) { store.close(); throw e; }
}
