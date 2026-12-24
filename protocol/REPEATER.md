# Repeaters, version 1

A repeater receives a signal, moves it to another frequency and sends it on. It does not decode, store or change what it carries. This page says how one is described as data and what it does to a signal. [`vectors/repeater.json`](vectors/repeater.json) has the test cases for it.

Nothing here goes over the link between KLSAT and its ground, so it does not change protocol v2. Like the protocol, it is only added to: a field keeps its name, unit and meaning.

## Description

A satellite with a repeater has `id`, `name`, `lonDeg` and `repeater`, and may have `sources`, which says where the values come from. It is geostationary, and `lonDeg` is its longitude, east positive. [`relays/klsat-relay-1.json`](../relays/klsat-relay-1.json) is an example.

`repeater` has `version`, `sides` and `channels`. `version` is 1. A reader refuses a version that it does not know, and ignores other fields that it does not know: a new field that changes a result comes with a new version.

`repeater.sides` holds two or more sides under names of your choice, one for each beam or antenna. A plain geostationary channel joins two sides toward the ground; a relay for other spacecraft joins one of each. One satellite can have both.

| Field of a side | Needed | Meaning |
|---|---|---|
| `toward` | yes | `ground` or `spacecraft` |
| `gOverTDbK` | see below | Receiving gain over noise temperature toward the other end, dB/K |
| `eirpDbw` | see below | Radiated power toward the other end at saturation, dBW |
| `maxOffNadirDeg` | toward `spacecraft` | The largest angle between the direction of the antenna and the center of the Earth. The antenna is steered, and pointed exactly. |
| `extraLossDb` | no, 0 | A fixed allowance for losses with no field of their own, in each direction. Polarization mismatch is not in it: that follows from the polarization of both ends, where those are known. |
| `terminal` | no | The one ground terminal that this side works with, if it is part of the system: `latDeg`, `lonDeg`, and `altM` over the ellipsoid, all WGS 84 |

`repeater.channels` is a list. Each channel goes one way, so a relay for both directions has two.

| Field of a channel | Needed | Meaning |
|---|---|---|
| `id` | yes | Unique in this repeater |
| `from`, `to` | yes | Names of the sides |
| `receiveHz`, `sendHz` | see below | Center frequencies, as the satellite receives and sends |
| `bandwidthHz` | yes | Width that passes, also around the center on the other frequency |
| `inverted` | no, `false` | A signal at `receiveHz` + f leaves at `sendHz` + f, or at `sendHz` − f if `true` |
| `receivePolarization`, `sendPolarization` | no, unknown | `H` (in the plane of the equator), `V`, `RHCP` or `LHCP` |
| `gOverTDbK`, `eirpDbw` | no | Only if they differ from those of the side |
| `sfdDbwM2` | with amplifier | Saturation flux density: the flux of one carrier at x = 1 (see "Amplifier"), dBW/m² |
| `amplifier` | with amplifier | `twta` or `sspa` |
| `gainMode` | with amplifier | `fgm`: fixed gain. `alc`: automatic level control. |
| `alcOboDb`, `alcRangeDb` | with `alc` | The output back-off that it holds, over 0, and how much gain it can add for that, dB |
| `groundHopCn0DbHz` | without amplifier | C/N0 of the hop between the ground terminal and the satellite alone, dB-Hz |

A channel is described in one of two ways:

- **With its amplifier**: both frequencies, `sfdDbwM2`, `amplifier` and `gainMode`, the G/T of `from` and the EIRP of `to`.
- **With `groundHopCn0DbHz`**: the equipment of the ground hop is not described, and this one number stands for it. It carries one signal, and the amplifier always gives the full `eirpDbw`. Only the frequency, and the G/T or EIRP, on the side toward the spacecraft are needed. See "Relay".

A carrier goes through a channel when all of its bandwidth is inside `bandwidthHz`. This page does not say what happens to one that is partly inside.

## Input

- Path loss, dB: `20 log(4π d f / c)`, with d in m, f the frequency of that hop, and c = 299,792,458 m/s
- Level of a carrier, `P`: the power that an isotropic antenna at the satellite would receive, dBW. `P = EIRP of the sender − path loss − extraLossDb of the side − other losses on the way`
- Flux density to level: `P = flux + 10 log(λ² / 4π)`, λ = c / `receiveHz`
- Noise density: `N0 = 10 log k − G/T`, k = 1.380649e-23 J/K
- C/N0 of a carrier as received: `P − N0`
- Input back-off: `IBO = SFD level − (all carriers + N0 × bandwidthHz)`, the sum in watts. A negative value is overdrive.

## Amplifier

x is the input power and y the output power, both as ratios to saturation. Output back-off is `OBO = −10 log y`, never less than 0.

| `amplifier` | Power | Phase, rad |
|---|---|---|
| `twta` | `y = 4x / (1 + x)²` (Saleh 1981) | `(π/3) x / (1 + x)` |
| `sspa` | `y = x / (1 + x^s)^(1/s)` (Rapp 1991), s = 2.4425 | none |

For `sspa`, x = 1 is where the straight line of small signals meets saturation; the output there is 1.23 dB under it. s is the value for which y is −1.5 dB where the compression is 1 dB. That 1.5 dB, and the phase of `twta`, are assumed values of a usual amplifier.

With `fgm`, the drive is the IBO: `x = 10^(−IBO/10)`. With `alc`, H is the IBO that gives `alcOboDb`, the larger one where two do. The drive is H while `IBO ≤ H + alcRangeDb`, and `IBO − alcRangeDb` beyond that.

**Intermodulation.** With two or more carriers over −10 dB C/N as received, each in its own bandwidth, third-order products appear as noise spread evenly over the channel. Weaker carriers still count in the total power. The power of the products is the output power less C/IM3, taken from two equal tones with the same total input:

- The input envelope over one beat is `√(2x) cos t`. The complex output has the amplitude and phase from the table at each moment, and the sign of `cos t`. `c1` and `c3` are its Fourier parts at `cos t` and `cos 3t`.
- `C/IM3 = 20 log(|c1| / |c3|)`
- For `sspa` it is at most `2 (8.5 − 20 log(|c1| / 2))`. `|c1| / 2` is the output of one tone, and 8.5 dB over saturation is the third-order intercept: 10 dB over the output at 1 dB compression. Rapp's curve alone is too clean at low level.

## Output

- All output: `eirpDbw − OBO`. Carriers and received noise share it in proportion to their input.
- C/N0 that a carrier leaves with: received noise and intermodulation, added as noise: `1/total = 1/a + 1/b`, as ratios.
- The next receiver adds its own noise in the same way, from the carrier's share of the output, less path loss and the `extraLossDb` of the side that sends.

These are simplifications. With many carriers the products are stronger than those of two tones. Near saturation several carriers get less output than one carrier does, and a weak carrier beside a strong one loses more than its share.

## Relay

The hop between the satellite and the other spacecraft: `C/N0 = EIRP + G/T − path loss − extraLossDb − 10 log k`, with the EIRP of the sending end and the G/T of the receiving end. The frequency is `sendHz` toward the spacecraft and `receiveHz` from it. The whole way is this hop and `groundHopCn0DbHz`, added as noise. With a described amplifier, use the C/N0 that the carrier leaves with, and its share of the EIRP, in the same way.

The satellite is at 42,164 km from the center of the Earth over the equator. It serves a spacecraft when the straight line between the two does not pass through a sphere of 6378.137 km, and when the angle to the spacecraft is not over `maxOffNadirDeg`. The atmosphere is left out.

## Test cases

`tolerance` gives the allowed difference for dB, km and degrees. `null` means that there is no such noise. The channel fields are those of this page.

| `op` | Given | Expected |
|---|---|---|
| `operate` | `channel`; for each of the `carriers`, its level P in `isotropicDbw` and its `bandwidthHz` | `inputBackoffDb`, the IBO before level control; `outputBackoffDb` and `carrierToIm3Db`, after it. For each carrier: `eirpDbw`, its share of the output; `receiveCn0DbHz`, against received noise; `intermodulationCn0DbHz`, against the products; `upstreamCn0DbHz`, both together. |
| `relay` | `eirpDbw` of the sending end, `gOverTDbK` of the receiving end, `rangeKm`, the `frequencyHz` between satellite and spacecraft, `extraLossDb`, `groundHopCn0DbHz` | `spaceHopCn0DbHz`, that hop alone; `cn0DbHz`, the whole way |
| `view` | `lonDeg` and `maxOffNadirDeg` of the satellite; the spacecraft at `craftKm`, Earth-fixed: x to longitude 0, z north | `rangeKm`; `offNadirDeg`, the angle at the satellite between the center of the Earth and the spacecraft; `behindEarth`; `inView`, whether it is served |

`conformance/repeater_reference.py` writes the file from the formulas on this page, apart from any port. Change that script, not the file.
