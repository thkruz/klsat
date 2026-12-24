# Shared test cases

KLSAT has more than one port. Every port must pass every case here, so that they behave as the same spacecraft. The tests of a port read these files; none of them holds a copy.

[`protocol`](../protocol) has the cases for packets, commands, the hello message and encryption. Those are part of the wire protocol, and ground software uses them too. It also has `vectors/repeater.json`, which `repeater_reference.py` in this folder writes. The ports of KLSAT do not calculate repeaters yet, so they do not read it. The cases here are about the spacecraft only.

| File | What it holds | How exact |
|---|---|---|
| `flight/commands.json` | Commands and the replies to them | Exact |
| `flight/uplink.json` | Framed uplink out of contact | Exact |
| `flight/schedule.json` | Schedules, modeled power, position | Exact; numbers within `tolerance` |
| `flight/battery.json` | Low battery limits and policies | Exact; numbers within `tolerance` |
| `craft/environment.json` | Orbit, Earth, Sun, shadow, magnetic field | Within the tolerance of each group |
| `craft/thermal.json` | Heat | Within the tolerance of each group |
| `craft/vehicle.json` | Turning, wheels, power, faults, pointing | Within the tolerance of each value |
| `craft/trace.json` | Whole runs of KLSAT-2 | Within the tolerance of each value |

## Where the values come from

Each case or group has a `source`: a section of the protocol, a formula, or another program. `craft/reference.py` calculates the formulas and integrations apart from any port, with only the Python standard library, and writes `environment.json`, `thermal.json` and `vehicle.json`. Change that script, not those three files.

A `source` that starts with "own code" was recorded from a port or describes what the code does where the protocol does not decide. It shows whether ports agree, not whether they are right.

When a port fails a case, find out which of the two is wrong. Do not record the case again or widen a tolerance to make it pass.

## Flight cases

Each case starts a new spacecraft with empty storage.

| Field | Meaning |
|---|---|
| `craft` | A spacecraft profile such as `klsat-2`. Without it: the flight core alone. |
| `lowBattery` | `safeBelowPct` and `nominalFromPct` |
| `batteryPolicy` | Where the reported battery values come from: 0 measured, 1 modeled, 2 measured while recent and otherwise modeled. 1 without it. |
| `tolerance` | For measurements, which the packets carry as floating-point numbers. 0.001 without it. Whole numbers such as counts, codes, IDs and checksums must be equal. |
| `steps` | One action each, then what to `expect` from it |

The clock starts at monotonic time 1,000,000 ms and UTC 1797638400000 ms, and the core ticks every 100 ms.

| Action | Meaning |
|---|---|
| `schedule` | A schedule message arrives |
| `command` | A command with `id`, `op` and `args` in hex |
| `runMs` | Time passes |
| `camera` | `ok`, `fail`, or `hold`: keep pictures waiting until `release`. A picture is 10,000 bytes; byte i is 7i mod 256. |
| `battery` | A battery reading, taken now |
| `restart` | The program starts again with the same storage |

`expect` compares only what its own step caused.

| Field | Meaning |
|---|---|
| `replies` | All replies in order: ID, stage, reason, payload in hex |
| `texts` | The types of the text messages in order, without `sim_state` |
| `chunks` | The number of picture packets; their bytes must match the picture |
| `count` | Packets of a kind: a number, or the lowest and highest |
| `playbackFirst` | The first recorded housekeeping packet |
| `housekeeping`, `gps`, `craftStatus` | Some fields of the last such packet, named as in `protocol/fixtures.json`. `null` is a NaN. |

## Uplink cases

`flight/uplink.json` runs the flight core alone with the space link and the test keys (every octet of a key is its ID), and
a ground of the port's tests that builds and reads frames. The connection begins with `paired` taking the link. `link: false`
gives a craft without it; with `files: true` the ground also takes pictures as files, and never answers one. Clock and ticks are as in the flight cases, and every action that sends is followed by one tick.

| Action | Meaning |
|---|---|
| `schedule` | A schedule message arrives |
| `runMs` | Time passes |
| `command` | A plain command packet, as in the flight cases |
| `frame` | A command in a Type-AD frame; with `forged`, under a wrong key |
| `procedure` | A link security PDU in hex, in a frame |
| `expedited` | A command in a Type-BD frame on VC 1 |
| `picture` | GET_IMAGE in a Type-AD frame, for a new picture of `bytes` octets |
| `unlock` | The COP-1 control command Unlock |
| `replay` | The last `frame` or `expedited` again, octet for octet |

`expect` holds `replies` as above, `procedureReplies` (the PDUs in hex) and `downlink`: whether any frame came down.

## Craft cases

`environment.json` and `thermal.json` are groups of single calculations. Units are in the names. `earthView` is the share of a plate's view that the Earth fills; the angle is between the plate's normal and the direction to the Earth's center.

`vehicle.json` and `trace.json` are runs of the profile `klsat-2` with the fields of `change` merged into it. The group `cases` has no onboard control; `control` and the trace do. In each step:

| Field | Meaning |
|---|---|
| `faults` | Failures to start, by the numbers in the protocol |
| `wheelTorqueNm` | Torque of the wheel motors from now on |
| `pointing` | 0 nothing, 1 the Sun, 2 the Earth |
| `runS`, `mode` | Seconds to run, and the flight mode for the power use |
| `repeat` | Do the step this many times, with the checks after each |
| `expect` | Values within `tolerance` |
| `atMost`, `whileLit` | Highest values; `whileLit` only in full sunlight |

An attitude is x, y, z, w from the body to the inertial frame. All four numbers with the opposite sign are the same attitude. `sunAngleDeg` and `nadirAngleDeg` are the true angles, not what the spacecraft believes.

After an intended change of the model, record the trace again and look at the difference:

```sh
KLSAT_WRITE_TRACE=1 ./gradlew :flight:craft:test --rerun --tests '*CraftConformanceTest.trace'
```
