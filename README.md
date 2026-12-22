# KLSAT

Flight software core, desktop simulator and wire protocol for KLSAT-1, a classroom spacecraft simulator.

| Folder | What it holds |
|---|---|
| `flight/core` | Spacecraft state, command validation, duplicate handling, power, schedules, telemetry and the packet codec. Plain Kotlin, no Android. |
| `flight/sim` | The flight core as a desktop program, with simulated sensors and camera |
| `protocol` | The wire protocol: [PROTOCOL.md](protocol/PROTOCOL.md), the packet dictionary and test fixtures |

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

## Protocol changes

This repository owns the protocol. The `klgs` repository keeps a copy and tests its TypeScript codec against the same fixtures.

1. Change `PROTOCOL.md`, `dictionary.json` and the Kotlin codec together.
2. Update the TypeScript codec in `klgs` and run `npm run fixtures` there.
3. Copy the new `fixtures.json` here, run `./gradlew build` and commit.
4. Run `npm run protocol:sync` in `klgs` and commit.

## License

GNU Affero General Public License, version 3 or later. See [LICENSE](LICENSE). KLSAT and Kruczek Labs names and logos are trademarks and are not covered by that license.
