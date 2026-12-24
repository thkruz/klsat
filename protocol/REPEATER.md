# Repeaters, version 1

A repeater receives a signal, moves it to another frequency and sends it on. It does not decode, store or change what it carries. This page says how one is described as data and what it does to a signal. [`vectors/repeater.json`](vectors/repeater.json) has the test cases for it.

Nothing here goes over the link between KLSAT and its ground, so it does not change protocol v2. Like the protocol, it is only added to: a field keeps its name, unit and meaning.

## Description

A satellite with a repeater has `id`, `name`, `lonDeg` and `repeater`. It is geostationary, and `lonDeg` is its longitude, east positive. A reader ignores fields that it does not know. [`relays/klsat-relay-1.json`](../relays/klsat-relay-1.json) is an example.

`repeater.sides` holds two sides under names of your choice. A plain geostationary channel has both sides toward the ground; a relay for other spacecraft has one of each.

| Field of a side | Meaning |
|---|---|
| `toward` | `ground` or `spacecraft` |
| `gOverTDbK` | Receiving gain over noise temperature toward the other end, dB/K |
| `eirpDbw` | Radiated power toward the other end at saturation, dBW |
| `fieldOfViewDeg` | For a steered antenna: the largest angle between its direction and the center of the Earth. Without it the antenna is fixed. A steered antenna is taken as pointed exactly. |
| `extraLossDb` | Polarization mismatch and pointing, in each direction. 0 without it. |
| `terminal` | The one ground terminal that this side works with, if it is part of the system: `latDeg`, `lonDeg`, `altM` |

`repeater.channels` is a list. Each channel goes one way.

| Field of a channel | Meaning |
|---|---|
| `id` | Unique in this repeater |
| `from`, `to` | Names of the sides |
| `receiveHz`, `sendHz` | Center frequencies, as the satellite receives and sends |
| `bandwidthHz` | Width that passes, also around the center on the other frequency |
| `receivePolarization`, `sendPolarization` | `H`, `V`, `RHCP` or `LHCP` |
| `gOverTDbK`, `eirpDbw` | Only if they differ from those of the side |
| `sfdDbwM2` | Saturation flux density: the flux of one carrier that drives the amplifier to saturation, dBW/m² |
| `amplifier` | `twta` or `sspa` |
| `gainMode` | `fgm`: fixed gain. `alc`: automatic level control. |
| `alcOboDb`, `alcRangeDb` | For `alc`: the output back-off that it holds, and how much gain it can add for that, dB |
| `groundHopCn0DbHz` | C/N0 of the hop between the ground terminal and the satellite alone, dB-Hz |

A channel is described in one of two ways:

- **With its amplifier**: both frequencies, `sfdDbwM2`, `amplifier` and `gainMode`. The sections up to "Output" apply.
- **With `groundHopCn0DbHz`**: the equipment of the ground hop is not described, and this one number stands for it. The amplifier then always gives the full `eirpDbw`. The frequency on the ground side may be missing. "Relay" applies.

## Input

All levels are the power that an isotropic antenna at the satellite would receive, dBW. `k` is Boltzmann's constant, 1.380649e-23 J/K, and λ belongs to `receiveHz`.

- Level of a carrier: `P = EIRP of the sender − path loss − other losses`
- Flux density to level: `P = flux + 10 log(λ² / 4π)`
- Noise density: `N0 = 10 log k − G/T`
- C/N0 of a carrier as received: `P − N0`
- Input back-off: `IBO = SFD level − (all carriers + N0 × bandwidth)`, the sum in watts. A negative value is overdrive.

## Amplifier

x is the input power and y the output power, both relative to saturation. Output back-off is `OBO = −10 log y`, never less than 0.

| `amplifier` | Power | Phase |
|---|---|---|
| `twta` | `y = 4x / (1 + x)²` (Saleh 1981) | `(π/3) x / (1 + x)` |
| `sspa` | `y = x / (1 + x^s)^(1/s)` (Rapp 1991), with s so that y is −1.5 dB where the compression is 1 dB | none |

For `sspa`, x = 1 is where the straight line of small signals meets saturation. The 1.5 dB, and the phase of `twta`, are assumed values of a usual amplifier.

With `fgm`, `x = −IBO` in dB. With `alc`, H is the IBO that gives `alcOboDb`. The amplifier runs at H while `IBO ≤ H + alcRangeDb`, and at `IBO − alcRangeDb` beyond that.

**Intermodulation.** With two or more carriers over −10 dB C/N in their own bandwidth, third-order products appear as noise spread evenly over the channel. Their total is the output power less C/IM3. C/IM3 is that of two equal tones with the same total input: the ratio of the first to the third harmonic of the output envelope over one beat. For `sspa` it is at most `2 (OIP3 − output of one tone)`, with OIP3 10 dB over the output at 1 dB compression, because Rapp's curve alone is too clean at low level.

## Output

- All output: `eirpDbw − OBO`. Carriers and received noise share it in proportion to their input.
- C/N0 that a carrier leaves with: received noise and intermodulation, added as noise: `1/total = 1/a + 1/b`, as ratios.
- The receiver adds its own noise in the same way.

## Relay

The hop between the satellite and the other spacecraft: `C/N0 = EIRP + G/T − path loss − extraLossDb − 10 log k`, with the EIRP of the sending end and the G/T of the receiving end. The whole way is this hop and `groundHopCn0DbHz`, added as noise.

The satellite is at 42,164 km from the center of the Earth over the equator. It serves a spacecraft when the straight line between the two does not pass through a sphere of 6378.137 km, and when the spacecraft is inside `fieldOfViewDeg`. The atmosphere is left out.

## Test cases

`tolerance` gives the allowed difference for dB, km and degrees. Levels are in dBW, and `null` means that there is no such noise.

| `op` | Given | Expected |
|---|---|---|
| `operate` | `channel` and the `carriers` that arrive | Back-offs, C/IM3, and what each carrier leaves with |
| `relay` | One hop to a spacecraft, and the ground hop | C/N0 of the hop and of the whole way |
| `view` | A relay and a spacecraft at `craftKm`, Earth-fixed: x to longitude 0, z north | Distance, angle from the center of the Earth, and whether it is served |

`conformance/repeater_reference.py` writes the file from the formulas on this page, apart from any port. Change that script, not the file.
