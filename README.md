# KLSAT

Flight software core, desktop simulator and wire protocol for KLSAT, a classroom spacecraft simulator.

| Folder | What it holds |
|---|---|
| `kotlin/core` | Spacecraft state, command validation, duplicate handling, power, schedules, telemetry and the packet codec. Plain Kotlin, no Android. |
| `kotlin/craft` | Spacecraft profiles, the orbit, Sun and magnetic field models, and the choice of simulated or phone hardware for each component |
| `kotlin/sim` | The flight core as a desktop program |
| `typescript/core` | The same flight core in TypeScript, for a web page or Node: packets, commands, space link, file transfer and power save. |
| `typescript/craft` | The same spacecraft model as `kotlin/craft`, and saving and restoring a running craft |
| `typescript/node` | The desktop simulator as a Node program: it connects to KLGS as the Android app does |
| `profiles` | The spacecraft profiles, which both ports read |
| `relays` | Relay satellites that a craft can talk through, as data |
| `protocol` | The wire protocol: [PROTOCOL.md](protocol/PROTOCOL.md), the packet dictionary and test fixtures. [REPEATER.md](protocol/REPEATER.md) describes satellites that pass a signal on. |
| `conformance` | [Test cases](conformance/README.md) that every port of KLSAT must pass |

The Android app that runs the same core on a phone is a separate, private project.

## Run

You need JDK 21. Set `JAVA_HOME` to it.

```sh
./gradlew build
```

Start a KLGS ground server on the same computer with `KLSAT_DEV_TOKEN=dev`, then:

```sh
./gradlew -q :flight:sim:run --args="--host localhost --token dev"
```

The simulator offers the framed and encrypted space link of [the protocol](protocol/PROTOCOL.md#space-link). Set `KLSAT_LINK=0` to run without it. It starts with public training keys; `KLSAT_LINK_KEYS` names another key file for a first start. Keys and counters are then kept in `.klsat-sim`, and the kept ones are used from there on. Each spacecraft has its own files there. A second simulator for the same spacecraft, or for the same spacecraft ID, stops with a message. A copy of the same spacecraft in another folder repeats its keys and numbers, so use that only for separate tests. An older `kv.properties` is read when a spacecraft has no files yet, and left in place. To start again from new, delete it together with the other files.

## TypeScript port

You need Node 22.18 or later.

```sh
cd typescript
npm ci
npm run build
```

This checks the types and runs the tests. To run a spacecraft in Node, start a KLGS ground server as above, then:

```sh
npm run sim -- --host localhost --token dev
```

It takes the same arguments and environment variables as the Kotlin simulator, and its state has the same files in `.klsat-sim`. The two can use one folder in turn, not at the same time. `createSimulator` in `typescript/node` runs the same spacecraft inside another Node program.

`typescript/core` and `typescript/craft` also run without that program. The host page or program gives them the clock, storage, hardware and connection, and calls `tick`. They keep no global state, so several spacecraft can run side by side.

`saveSession` in `typescript/craft` returns a running spacecraft as plain data for JSON. `restoreSession` puts it into a new core and craft of the same profile, which then go on exactly as the saved one would have. Mission time does not pass in between while there is a schedule. Without one, the orbit moves to the present. For a flight core without a craft, use its `save` and `restore`.

These are not in the saved data:

- Pictures, capture times, link keys and link numbers. They stay in the stores of the host.
- The connection, and pictures on their way to the ground. The ground must request those again.
- A capture in progress. It ends as failed.

## Choose a spacecraft

Without `--craft`, the simulator is KLSAT-1: a phone on a bench, with its orbit taken from the ground's schedule.

`--craft klsat-2` runs a cubesat in orbit. It calculates its own position, sunlight and magnetic field, so it keeps flying when the ground's schedule runs out. The ground still predicts from its own elements, and the two drift apart by several kilometers over a few days.

```sh
./gradlew -q :flight:sim:run --args="--host localhost --token dev --craft klsat-2"
```

`--craft` also takes the path of a profile file. Start from [klsat-2.json](profiles/klsat-2.json). Each component in `sources` has one of these values:

| Source | Meaning |
|---|---|
| `simulated` | Always the model |
| `phone` | Always the phone. Without that hardware the component reports nothing; it never falls back to the model. |
| `auto` | The phone if it has the hardware, otherwise the model |
| `none` | Not fitted |

The desktop simulator has no phone, so `auto` means the model there. An Android host gives the craft its hardware and runs the same profiles.

`--sources` changes the profile's choices for one run, for example `--sources all=simulated,gyro=none`. `all` stands for every component the craft carries, and later entries win.

The gyro, accelerometer, magnetometer, sun sensor and pressure sensor share one packet. Each reading in it carries its own source, so a profile can mix phone and simulated sensors.

The cubesat has a mass, three reaction wheels, three magnetorquers, solar panels and a battery, all set in the profile. Gravity and its own small magnetism disturb how it turns, and the panels charge the battery only when they face the Sun.

The cubesat looks after itself. After release it stops a fast tumble with the magnetorquers. Below 1 degree per second the reaction wheels take over: the craft turns two solar panels to the Sun and holds them there. It works only from its own simulated sensors, so noise and shadow affect it as they would a real craft. Control is off when a phone supplies the attitude, gyro, magnetometer or sun sensor. Below 30 percent battery it goes to SAFE without waiting for the ground, and it refuses NOMINAL until the battery is back at 40 percent. The profile sets these limits.

The ground can choose what it points at with `SET_POINTING`: the Sun, the Earth or nothing. Pointing at the Earth turns the camera straight down; the panels then get less sunlight. With nothing to point at, the wheels and magnetorquers rest and the craft drifts, and only a fast tumble is stopped. A restart or a low battery sets it back to the Sun.

`SET_EQUIPMENT` sets the battery heater (automatic, on or off), the gyro in use (main or spare), the downlink rate and the camera cover. A profile lists the extra hardware under `equipment`, and the slower rates as `lowBitRateBps` and `relayBitRateBps` of its radio. The relay rate, 8 kbit/s on KLSAT-2, is for contacts over a relay satellite. In a contact, pictures go down at the rate of the radio.

Its faces, inside and battery each have a temperature. Sunlight, the Earth and the electronics warm them, and they cool to space. A heater keeps the battery above its limit, because a battery below 0 degC takes no charge.

An instructor can break parts of it with the `SET_FAULT` command: a wheel, the magnetorquers, a solar panel, the heater, the gyro or the battery. The cubesat does not report the failure, so the ground has to find it in the telemetry. `protocol/PROTOCOL.md` lists the failures.

The `radio` block of the profile gives its transmitter, receiver and two antennas. In MISSION link mode the ground works out the signal strength from the distance and from how the cubesat is turned, and drops the frames that would not arrive. Without the block every frame arrives.

If the phone supplies the attitude, turning the phone turns the panels and the simulated sensors with it.

### Pictures of the Earth

The `camera` block of the profile says which way the camera points and how wide it sees. Without a renderer every picture is a test pattern. With `--camera-url` the simulator asks a program that you run for the real view:

```sh
./gradlew -q :flight:sim:run --args="--host localhost --token dev --craft klsat-2 --camera-url http://127.0.0.1:8790/capture"
```

For each picture it sends an HTTP POST with this JSON, and expects status 200 with a JPEG within 9 seconds:

| Field | Meaning |
|---|---|
| `utcMs` | Mission time, for the sunlight |
| `positionKm` | Camera position in Earth-fixed axes: x to latitude 0 and longitude 0, z to the north pole |
| `look`, `up` | Directions of the view and of the top of the picture, same axes |
| `fovDeg` | Angle over the height of the picture |
| `width`, `height` | Size in pixels |

If the renderer does not answer, the capture fails; the test pattern does not take its place. While KLSAT-2 points at the Sun, its camera looks 135 degrees away from the Sun, so it sees sunlit ground for only part of each orbit, and the night side, the horizon or space for the rest. For pictures of the ground at any time, point it at the Earth first.

The orbit model includes the Earth's shape (J2 to J4) but no drag, Moon or Sun gravity. The magnetic field is IGRF-14, valid from 2025 to 2030.

## Protocol changes

This repository owns the protocol. The `klgs` repository keeps a copy and tests its TypeScript codec against the same fixtures.

1. Change `PROTOCOL.md`, `dictionary.json` and both codecs here (`kotlin/core` and `typescript/core`) together.
2. Update the TypeScript codec in `klgs` and run `npm run fixtures` there.
3. Copy the new `fixtures.json` here, run `./gradlew build` and `npm run build` in `typescript`, and commit.
4. Run `npm run protocol:sync` in `klgs` and commit.

## License

GNU Affero General Public License, version 3 or later. See [LICENSE](LICENSE). KLSAT and Kruczek Labs names and logos are trademarks and are not covered by that license.
