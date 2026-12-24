# KLSAT protocol v2

One contract for flight (Kotlin) and ground (TypeScript). Byte fixtures in `fixtures.json`
are the test authority for both sides. All multi-byte fields are big-endian. Floats are
IEEE 754 binary32. A float NaN means "no sample".

## Transport

The flight target opens one WebSocket to the ground: `ws://<host>:8787/flight?token=<token>`.
The token is shown by the ground console, expires after 10 minutes and is single-use.

- **Binary message** = exactly one space packet, or, when both sides use the space link, one CADU or one CLTU (see Space link).
- **Text message** = one JSON control object (`hello`, `paired`, `schedule`, `schedule_ack`, `playback_ack`, and the contact handshake below).

### Control messages

    flight -> ground  {"type":"hello","protocol":2,"target":"sim"|"phone","build":"0.1.0",
                       "capabilities":{"battery":true,"batteryCurrent":true,"rotation":true,
                                       "camera":true,"cameraSizes":["1280x720"],
                                       "light":true,"pressure":true,"proximity":true,
                                       "accel":true,"gyro":true,"mag":true}}
    ground -> flight  {"type":"paired","missionId":"<id>","playbackAck":true}
    ground -> flight  {"type":"schedule", ...see Schedule}
    flight -> ground  {"type":"schedule_ack","missionId":"<id>"}
    ground -> flight  {"type":"playback_ack","apid":1,"seqs":[120,121,122]}

`playbackAck` is optional. A ground that sends it as true confirms every recorded frame it receives (playback flag set,
APID 1 or 2) with `playback_ack`, by APID and packet sequence count. The craft then keeps a recorded frame until it is
confirmed. It keeps at most 64 frames on the way, housekeeping before sensors and oldest first, and sends a frame again,
with a new sequence count, when no confirmation arrives in 1 s. Live frames continue meanwhile. What is not confirmed at
loss of signal waits for the next contact. A confirmation can be lost too, so the ground must confirm a repeated frame
again and store it once: everything but the sequence count is equal. Without `playbackAck` the craft sends each recorded
frame once at AOS and forgets it.

Optional `device` object, added after the sensor flags:

    "device":{"manufacturer":"LGE","model":"Nexus 5"}

It is `android.os.Build.MANUFACTURER` and `Build.MODEL` of the phone and nothing else: no serial number, Android ID,
account, network name or address. The simulator reports `{"manufacturer":"KLSAT","model":"Simulator"}`. The ground
matches `manufacturer/model` (case-insensitive, whole strings) against the `match` lists in `profiles/devices/*.json`
and uses that device profile's limits; a `hello` without `device` (older flight side) or with a model no profile lists
gets `generic.json`. The ground reads it on every `hello`, so a changed model rebuilds the limits. Protocol version stays 2: an
older ground ignores the unknown field. Examples are in `hello-fixtures.json`.

Optional `craft` object, sent by a craft that has a spacecraft profile of its own:

    "craft":{"id":"klsat-2","name":"KLSAT-2","attitudeReference":"inertial"}

`attitudeReference` is `inertial` or `bench` and says what APID 3 is relative to. Without the object the craft is KLSAT-1
and its attitude is bench-relative.

A simulated craft may add its radio to the `craft` object. The ground then models the radio link and decides per frame
whether it arrives; without it every frame arrives, as over a cable.

    "radio":{"downlink":{"frequencyHz":2245000000,"powerW":1,"bitRateBps":1000000,"requiredEbN0Db":6},
             "uplink":{"frequencyHz":2067000000,"systemTemperatureK":500,"bitRateBps":32000,"requiredEbN0Db":11},
             "lineLossDb":1,
             "antennas":[{"boresight":[0,0,1],"peakGainDbi":6,"beamwidthDeg":90,"floorGainDbi":-12}]}

`powerW` is at the transmitter output, `systemTemperatureK` at the receiver input, and `lineLossDb` lies between either one
and the antennas. `boresight` is a unit vector in body axes and `beamwidthDeg` the full width at half power. A direction
gets the gain of the best antenna for it, never less than `floorGainDbi`. `downlink` may also hold `lowBitRateBps`, a
second rate that SET_EQUIPMENT can choose, and beside it `relayBitRateBps`, a third and lowest rate for the way over a relay
satellite. `bitRateBps` is always the high one.

Such a craft also sends its true state, after every `hello` and `schedule_ack`, when its transmitter goes on or off, and
otherwise every 500 ms while it is awake:

    flight -> ground  {"type":"sim_state","utcMs":1797638400000,"rate":12,"linkMode":"MISSION","transmitting":true,
                       "rKm":[x,y,z],"vKmS":[x,y,z],"q":[x,y,z,w]}

`utcMs` is mission time and `rate` how fast it runs. Position and velocity are inertial (equator and equinox of date, as
SGP4 gives them) and `q` turns body vectors into that frame. This message stands in for physics and is not a transmission:
it is sent in and out of contact, does not pass the modeled link, and must never be shown to an operator. In ENGINEERING
link mode the ground treats the link as a cable. The craft's contact flag still follows its schedule. Protocol version
stays 2: an older ground logs `sim_state` as an unknown message.

While the craft sends at its low or relay rate, `sim_state` also holds that rate, such as `"downlinkBitRateBps":125000`; without the field the rate is
the one in the hello. It is sent at once when the rate changes. An older ground ignores it and works out the link for the
high rate.

Optional `link` object in `capabilities`, sent by a craft that can use the space link:

    "link":{"version":1,"scid":162,"listensAlways":true}

A ground that wants it adds `"link":1` to `paired`. See Space link.

With `link`, and only with it, the craft also offers to send pictures by CFDP:

    "files":{"version":1,"entity":162}

`entity` is the craft's CFDP entity ID, its spacecraft ID. A ground that receives files adds `"files":1` to `paired`, beside
`"link":1`. See Pictures by CFDP.

The six sensor flags (`light`, `pressure`, `proximity`, `accel`, `gyro`, `mag`) were added with APID 2; a
`hello` without them means the sensor is absent. `rotation` covers APID 3.

The ground closes the socket with code 4001 for a bad or expired token and 4002 for a
protocol version mismatch. The ground accepts versions 1 and 2 (`protocolsAccepted` in `dictionary.json`), so an older flight program and old session logs still work.

## Space packet

CCSDS Space Packet primary header, 6 bytes:

| Bits | Field | Value |
|---|---|---|
| 3 | version | 0 |
| 1 | type | 0 telemetry, 1 telecommand |
| 1 | secondary header flag | 1 |
| 11 | APID | see below |
| 2 | sequence flags | 0b11 (unsegmented) |
| 14 | sequence count | per APID, per sender, wraps 16383 -> 0 |
| 16 | packet data length | data-field bytes minus one |

The data field is the secondary header followed by application data.

- **Telemetry secondary header (9 bytes):** `u64 utcMs` (Unix epoch milliseconds, time the
  packet content was sampled) then `u8 flags`. Flag bit 0 = playback (recorded during loss of
  contact and sent later). Other bits zero.
- **Telecommand secondary header (8 bytes):** `u64 utcMs` (time of issue).

A decoder rejects: fewer than 6 bytes, version not 0, secondary header flag 0, length field
not matching the actual byte count, unknown APID, and application data shorter than the layout.

| APID | Name | Type | Rate |
|---|---|---|---|
| 1 | Housekeeping | TM | 1 Hz |
| 2 | Sensors | TM | 1 Hz |
| 3 | Attitude | TM | 5 Hz |
| 5 | Command | TC | on demand |
| 8 | Image chunk | TM | on demand |
| 9 | Verification | TM | on demand |
| 10 | GPS | TM | 0.2 Hz |
| 11 | Craft status | TM | 1 Hz |
| 12 | Link security | TM and TC | on demand, only inside the space link |
| 13 | File PDU | TM and TC | on demand, only inside the space link |

APID 13 has no secondary header (see Pictures by CFDP).

## APID 1 Housekeeping

| Field | Type | Notes |
|---|---|---|
| mode | u8 | 0 SAFE, 1 NOMINAL, 2 POWER_SAVE (added without a version change: an old decoder shows an unknown mode value, old logs never contain 2) |
| missionElapsedS | u32 | scaled mission seconds since schedule start; 0 without a schedule |
| contact | u8 | 0 no, 1 yes, 2 unknown |
| sun | u8 | 0 umbra, 1 penumbra, 2 sunlit, 3 unknown |
| linkMode | u8 | 0 ENGINEERING, 1 MISSION |
| channels | 7 x Channel (6 in protocol 1) | fixed order below |
| imageCount | u8 | |
| lastImageId | u16 | 0 = none |
| captureState | u8 | 0 idle, 1 capturing, 2 stored, 3 failed |
| recorderDepth | u16 | frames held for playback |
| bootCount | u16 | |

**Channel (19 bytes):** `f32 physical`, `f32 simulated`, `f32 effective`, `u8 source`
(0 none, 1 physical, 2 simulated), `u8 policy` (0 PHYSICAL, 1 SIMULATED, 2 AUTO, 3 OVERRIDE),
`u8 quality` (0 good, 1 stale, 2 unavailable), `u32 sampleAgeMs` (age of the effective sample).

Channel order and units (also in `dictionary.json`):

| Index | ID | Unit | Default policy |
|---|---|---|---|
| 0 | BATT_SOC | % | PHYSICAL on phone, SIMULATED on sim |
| 1 | BATT_V | V | same |
| 2 | BATT_I | A (positive = charging) | same |
| 3 | BATT_T | degC | same |
| 4 | EPS_GEN | W | SIMULATED (modeled only) |
| 5 | EPS_LOAD | W | SIMULATED (modeled only) |
| 6 | SUN_ILLUM | lx | SIMULATED (protocol 2) |

Source resolution: PHYSICAL uses the physical sample or reports unavailable. SIMULATED uses the
model. AUTO uses physical when fresh, otherwise simulated, and `source` says which. OVERRIDE
reports the injected value with `source` = simulated until it expires, then the previous policy
returns. Physical and simulated fields are always filled when a sample exists, whatever the
policy. A sample older than 5 s is stale; its last value and age are kept, never zeroed.
Modeled state of charge is the `simulated` field of BATT_SOC. Phone protection decisions read
physical samples only.

### Sun sensor channel (protocol 2)

SUN_ILLUM is the KLSAT-1 sun sensor. It is a housekeeping channel and not part of APID 2 because
the channel record already carries what a simulated input needs: physical, simulated and effective
values, source, policy, quality and age, and SET_OVERRIDE / CLEAR_OVERRIDE act on it like on the power
channels. APID 2 has no policy or override, so a sun sensor there would have needed a second mechanism.

- `physical`: the phone light sensor in lux, only when the sensor source is the phone and the
  phone has a light sensor. NaN on the desktop simulator. It is not used unless the policy asks for it.
- `simulated`: from the sun state that also drives EPS_GEN. Sunlit (2) and penumbra (1) give
  128000 lx; umbra (0) and unknown (3) give 0. The same `SunModel` code in the flight core computes both,
  so the sun sensor and generation cannot disagree.
- `effective`: simulated by default (policy SIMULATED). Policy PHYSICAL reports the phone light, AUTO uses it
  while fresh, OVERRIDE reports the injected value until it expires.
- With no schedule loaded the sun state is sunlit, as in the power model, so the channel reads 128000 lx.
  When a schedule expires the sun state becomes unknown, so the channel reads 0 and generation is 0 together.
- The 128000 lx figure is a round classroom value for sunlight outside the atmosphere, not a reference
  constant. It was recalled, not taken from a source. Checked 2026-12-20: the paper that defines reference
  values (Darula, Kittler and Gueymard, "Reference luminous solar constant and solar luminance for illuminance
  calculations", Solar Energy 79(5), 559-565, 2005) could not be read in full; its abstract gives no number.
  Later papers citing it give an average of 133.8 klx, which is about 4.5 percent above the value used here.
  Do not quote 128000 lx as the luminous solar constant.
- The raw ambient light stays in APID 2 as `light` and is plotted as the measurement (`SENS_LIGHT`).
  Driving the simulated sunlight from the real light sensor is future work.

**Version detection.** Protocol 1 housekeeping carries 6 channels, protocol 2 carries 7. A decoder
reads the channel count from the packet data length (13 fixed bytes after the secondary header
plus 19 per channel), so old logs decode with no SUN_ILLUM and new frames decode in full.

## APID 2 Sensors

Since the sensors addition. A decoder built before it rejects APID 2 as an unknown APID;
it keeps working on APIDs 1, 3, 5, 8 and 9. Sent at 1 Hz, same secondary header as other telemetry (flag bit 0 =
playback). Application data, 53 bytes after the secondary header, big-endian:

| Offset | Field | Type | Notes |
|---|---|---|---|
| 0 | lightLux | f32 | lux |
| 4 | pressureHpa | f32 | hPa |
| 8 | proximityCm | f32 | cm; the Nexus 5 reports only 0 (near) or 5 (far) |
| 12 | accel x, y, z | 3 x f32 | m/s^2, phone frame, includes gravity |
| 24 | gyro x, y, z | 3 x f32 | rad/s, phone frame |
| 36 | mag x, y, z | 3 x f32 | microtesla, phone frame |
| 48 | source | u8 | 1 physical, 2 simulated; applies to the whole packet |
| 49 | sampleAgeMs | u32 | age of the oldest field that has a sample; 0 when none has one |

Field sources, optional, 6 bytes appended after `sampleAgeMs` (same version, same APID):

| Offset | Type | Field |
|---|---|---|
| 53 | 6 x u8 | source of light, pressure, proximity, accel, gyro and mag: 0 not fitted, 1 physical, 2 simulated |

A craft that can mix phone and simulated sensors sends the block. `source` is then 1 only when every fitted sensor is
physical, so an older ground never takes a modeled value for a measured one. A decoder reads the block only when at least
6 bytes follow `sampleAgeMs`. Fixtures `sens-mixed-sources`, `sens-field-sources-simulated`.

A float NaN means no sample for that field (sensor absent, not yet reported, or switched off). `utcMs` is the
emission time minus the oldest sample age, like attitude. There are no overrides and no policy on these fields:
they are raw readings, not modeled. Light and proximity report on change only, so a held value counts as current
while the sensor is registered. The simulator fills every field, marks the packet `source` 2, and ties light to
the schedule (sunlit about 12000 lx, penumbra about 1500 lx, umbra about 0.4 lx, sun unknown no sample), pressure
to a steady 1013.25 hPa, and gyro, magnetometer and accelerometer to its 0.1 rad/s rotation.

Recording during loss of signal: in MISSION link mode without contact the flight records one Sensors frame per
second in a bounded recorder of its own, 600 frames with the oldest dropped, apart from the 600 housekeeping
frames (two recorders, so up to 1200 recorded frames in total). On AOS it sends the recorded housekeeping frames,
then the recorded sensors frames, each with the playback flag (see `playback_ack`). `recorderDepth` in
housekeeping still counts housekeeping frames only.

## APID 3 Attitude

`f32 qx, qy, qz, qw` (body to bench reference, unit quaternion), `u8 source` (1 physical,
2 simulated), `u8 quality`, `u32 sampleAgeMs`. Bench-relative, not orbital attitude, unless `hello` has a `craft`
object with `attitudeReference` `inertial`: then it is body to the inertial frame (equator of date).

## APID 5 Command

`u32 commandId` (chosen by ground, unique per mission), `u8 opcode`, then arguments.

| Opcode | Name | Arguments | Rules |
|---|---|---|---|
| 1 | PING | none | always allowed |
| 2 | SET_MODE | `u8 mode`, or for mode 2 optionally `u8 mode`, `u16 engineeringIntervalS` | mode 0, 1 or 2; the interval form is valid for mode 2 only, 0 to 65535 s, the u16 limit (0 = no engineering samples), kept across restarts; the mode 2 flag is kept across restarts too; mode 1 may be refused with reason 10, see Low battery |
| 3 | CAPTURE | none | requires NOMINAL |
| 4 | LIST_IMAGES | none | |
| 5 | GET_IMAGE | `u16 imageId`, then optionally 1 to 32 x (`u16 firstChunk`, `u16 chunks`) | without ranges the whole image is sent; with ranges only those chunks, each once, for a craft with the `imageRanges` capability; an empty range or one past the last chunk is rejected as bad arguments |
| 6 | SET_OVERRIDE | `u8 channel`, `f32 value`, `u16 durationS` | instructor channel only; 1 to 600 s |
| 7 | CLEAR_OVERRIDE | `u8 channel` | instructor channel only |
| 8 | SET_GPS | `u8 receiver` (0 or 1), `u8 realCoordinates` (0 or 1) | instructor channel only; both values persist across restart; defaults receiver 1, real coordinates 0 |
| 9 | SET_FAULT | `u8 fault`, `u8 active` (0 or 1) | instructor channel only; only a craft that models its hardware, others reject it as unknown; see Simulated failures |
| 10 | SET_POINTING | `u8 target` (0 off, 1 Sun, 2 nadir) | only a craft with the `pointing` capability, others reject it as unknown; off or nadir may be refused with reason 10, see Pointing |
| 11 | SET_EQUIPMENT | `u8 item`, `u8 setting` | only a craft with a list in the `equipment` capability, others reject it as unknown; see Equipment |

A commandId already seen (kept across restarts, last 256) is answered with its stored final
verification and has no second effect. In MISSION link mode, operator commands (1 to 5, 10 and 11) are
rejected without contact; the ground refuses to send them and the flight refuses to act on them. A command in an
authenticated frame of the space link is the exception: see Authenticated frames out of contact.
Instructor commands (6, 7, 8, 9) ignore contact.

### Pointing

SET_POINTING chooses what the onboard attitude control turns to. It completes when the target is set, not when the craft
has turned: a turn takes minutes, and APID 11 shows the angle that is left. Added without a version change.

| Target | Name | Effect |
|---|---|---|
| 0 | OFF | wheels and magnetorquers rest and the craft drifts; it still stops a fast tumble, then drifts again |
| 1 | SUN | the solar panels face the Sun; the target after a start of the flight program |
| 2 | NADIR | the camera looks straight down, with the flight direction at the top of its picture |

The target stays until the next command, a restart of the flight program or a low battery (see Low battery).

### Equipment

SET_EQUIPMENT sets one piece of equipment. The `equipment` capability in the hello lists the items a craft has, such as
`[1,2,3,4]`; a hello without it means none. An item the craft does not have, and a setting it does not know, are rejected
with reason 2. Added without a version change.

| Item | Name | Setting 0 | Setting 1 | Setting 2 |
|---|---|---|---|---|
| 1 | HEATER | AUTO: the thermostat of the battery heater decides | ON | OFF |
| 2 | GYRO | MAIN | SPARE | |
| 3 | DOWNLINK_RATE | HIGH: `bitRateBps` of the hello | LOW: `lowBitRateBps` | RELAY: `relayBitRateBps`; rejected with reason 2 by a craft without it |
| 4 | CAMERA_COVER | OPEN | CLOSED: pictures come out black | |

The command completes when the setting is made. APID 11 reports the settings, and other telemetry shows whether the
equipment follows: a heater with a failed switch keeps the setting it was given and does not obey it. Both gyros answer in
the same field of APID 2.

Setting 0 is what the craft has after a start of the flight program. Settings stay until the next command, through a new
schedule too. A low battery puts the heater back to AUTO (see Low battery).

A craft with a radio in MISSION link mode sends image chunks at its downlink rate, counted in real seconds whatever the
schedule's rate. GET_IMAGE then completes when the last chunk is out. A change of the rate acts on a picture already on its
way. Up to 4 pictures wait for the transmitter, the one being sent included, and one more is rejected with reason 6. When
contact ends first, GET_IMAGE is rejected with reason 4 after its acceptance, and the ground asks again for the chunks it
misses. When the connection closes first, the rest is dropped without a final answer, and the same command id can run again.
Without a radio, and in ENGINEERING link mode, the chunks go out at once.

### Simulated failures

SET_FAULT breaks or repairs one part of the modeled hardware. The craft carries out the command and says nothing more about
it: no packet names a fault, and the operator has to find it from its effects. Several can be active together. They stay
until they are switched off or the flight program restarts. Added without a version change.

| Fault | Name | Effect |
|---|---|---|
| 1 | WHEEL_X | reaction wheel x: the motor gives no torque and the wheel keeps its speed |
| 2 | WHEEL_Y | reaction wheel y, the same |
| 3 | WHEEL_Z | reaction wheel z, the same |
| 4 | TORQUERS | all magnetorquers give nothing |
| 5 | PANEL_PX | solar panel +X gives no power |
| 6 | PANEL_PY | solar panel +Y gives no power |
| 7 | HEATER_STUCK_OFF | the battery heater never switches on |
| 8 | HEATER_STUCK_ON | the battery heater never switches off |
| 9 | GYRO_DRIFT | the main gyro reads 0.2 deg/s too much about body x; the spare one is not affected |
| 10 | BATTERY_HALF | half of the battery cells are lost, with their charge |
| 11 | POWER_LEAK | something draws 2.5 W more than it should |

### Low battery

A craft may carry a battery rule with two limits. When BATT_SOC (the effective value, whatever its source) falls below
the lower limit in NOMINAL, the craft goes to SAFE by itself, in contact or not. It never returns by itself: the ground
commands NOMINAL. Below the upper limit it refuses that command with reason 10. The rule does nothing while BATT_SOC is
stale or unavailable. A craft without the rule changes mode only on command. KLSAT-2 uses 30 and 40 percent.

In every mode, a fall below the lower limit also sets the pointing target to SUN and the battery heater to AUTO. From then
until BATT_SOC reaches the upper limit, SET_POINTING OFF and NADIR and SET_EQUIPMENT HEATER ON are rejected with reason 10.
HEATER OFF is allowed: it saves power, but the battery may freeze, and then it takes no charge. A repeated SET_MODE SAFE
leaves the reason of the mode at low battery while BATT_SOC is below the upper limit.

### Power save (mode 2)

POWER_SAVE is a duty-cycled mode for a MISSION link with a loaded schedule. In contact (AOS to LOS) the craft
behaves as in NOMINAL, except that CAPTURE is rejected (WRONG_MODE, as in SAFE) and the power model uses the SAFE load.
Out of contact it closes the radio link and sleeps, though not while an authenticated frame holds the transmitter on
(see Authenticated frames out of contact). Every `engineeringIntervalS` (default 600) it wakes
briefly, with no link, and appends one housekeeping frame (mode 2, contact 0) to the on-board recorder. About 20 s
before the next AOS it wakes, reconnects (a new `hello`), and after AOS sends the recorded frames with the playback
flag, oldest first, as for any loss of signal. If the next AOS is under 60 s away at LOS the craft stays awake. In
ENGINEERING link mode, without a schedule, or after the schedule expires the craft never sleeps. The ground
treats a closed link as expected while the last live housekeeping said mode 2 and the schedule says out of contact.
Sensors frames are not recorded while asleep (sensors are unregistered). The alarm wake is set about 45 s before AOS.

Where the device lets the app switch it (Android 8.1), the radio itself is off while asleep and on again at the
pre-AOS wake; the engineering wakes leave it off. It is not switched off when the ground is reached over loopback
(adb reverse). The radio is turned on when the flight service starts, when power save is left and when the service
stops. A pass without a link keeps the craft on to the end of that pass; after two passes in a row without one, or
one with the next AOS over 3 h away, the radio also comes on for 2 min every 30 min until a link succeeds.

### Contact handshake (mode 2)

    flight -> ground  {"type":"contact_request","missionId":"<id>"}
    ground -> flight  {"type":"contact_instruction","action":"HOLD","holdS":300}
    ground -> flight  {"type":"contact_instruction","action":"RELEASE"}
    flight -> ground  {"type":"sleep_notice","reason":"los"|"released"|"hold-expired","radioOff":true,"wakeInS":1200}

The craft sends `contact_request` once at each contact while the link is up. RELEASE, or no answer in 20 s, lets it
finish the recorder playback and any command in progress (at most 60 s more for playback) and sleep without waiting
for LOS, until the wake for the next pass. HOLD keeps the link and the radio up for `holdS` seconds (1 to 1800, on the
craft's monotonic clock), also past LOS; the contact flag and the rules that depend on it are unchanged. The ground may
send HOLD again (renew) or RELEASE at any time. An accepted command during contact keeps a released craft awake for
another 60 s. `sleep_notice` precedes the link closing; `wakeInS` is absent when the schedule has no further contact.

No protocol version change: an older ground never answers (the craft releases itself) and logs the unknown messages; an
older flight program never asks, and the ground sends it nothing unless an operator uses HOLD or a procedure runs while it
is in mode 2, which it ignores. The ground holds a craft when FLIGHT or the instructor sets "hold" (at once if the craft
is awake, else at the next contact, once) and automatically while a procedure runs on that target. With any
console open it otherwise answers HOLD 60 s, so an operator has time to act; with none open it answers RELEASE. Examples are in
`control-fixtures.json`.

## APID 10 GPS

Added without a version change (as Sensors and POWER_SAVE were): the protocol stays at version 2, an old decoder
rejects APID 10 as unknown and opcode 8 is answered REJECTED by an old flight side. Hello capability: `gps`.
Fixtures: `gps-*` (including `gps-net-*`), `cmd-set-gps-*`, `invalid-short-gps`. All fixture values are fake.

Application data after the secondary header, 44 bytes, big-endian:

| Offset | Type | Field |
|---|---|---|
| 0 | f32 | simLatDeg (NaN = no sample) |
| 4 | f32 | simLonDeg |
| 8 | f32 | simAltKm |
| 12 | f32 | simSpeedKmS |
| 16 | u8 | receiverState: 0 OFF, 1 PERMISSION_DENIED, 2 NO_FIX, 3 FIX_2D, 4 FIX_3D |
| 17 | u8 | flags: bit 0 real coordinates sent, bit 1 receiver switch on, bit 2 the receiver itself is simulated |
| 18 | u8 | satsInView |
| 19 | u8 | satsUsed |
| 20 | f32 | meanCn0DbHz (NaN without a fix) |
| 24 | f32 | hAccM (NaN without a fix) |
| 28 | f32 | fixAgeS (NaN when never fixed) |
| 32 | f32 | realLatDeg |
| 36 | f32 | realLonDeg |
| 40 | f32 | realAltM |

Network (Wi-Fi) position block, optional, 21 bytes appended after `realAltM` (same version, same APID):

| Offset | Type | Field |
|---|---|---|
| 44 | u8 | netState: 0 OFF, 1 NO_POSITION, 2 POSITION, 3 PERMISSION_DENIED, 4 UNAVAILABLE |
| 45 | f32 | netAccM (NaN without a position) |
| 49 | f32 | netAgeS (NaN without a position) |
| 53 | f32 | netLatDeg |
| 57 | f32 | netLonDeg |
| 61 | f32 | netAltM |

This is the phone network positioning (Wi-Fi), a different sensor from the GPS receiver; the ground never fills the GPS
`real` fields from it. State, accuracy and age are always sent; the three coordinates are NaN unless the real-coordinates
switch is on and the state is POSITION. A decoder reads the block only when at least 21 bytes follow `realAltM`, so a
44-byte packet (older flight side, every existing fixture and log) decodes with the block absent, and an older decoder
ignores the trailing bytes (both codecs check only a minimum length). Fixtures `gps-net-position`,
`gps-net-position-real`, `gps-net-no-position`.

One packet every 5 s while the link is live. It is not recorded during loss of signal.

Simulated position: the orbit position (latitude, longitude, altitude, inertial speed) comes from the same TLE and
`ootk` propagation that produces the pass schedule. The ground computes it and uploads it in the schedule as `track`
(see Schedule); the flight side only interpolates, so it carries no orbit model. Without a schedule, without a
track or after the schedule expires the simulated fields are NaN.

Physical receiver: the phone GPS (state, satellites, C/N0, accuracy, fix age). Indoors there may be no fix; the state
says so and nothing is invented. The real fields are NaN unless the real-coordinates switch is on and the state is
2D or 3D. The switch is off by default and set only by SET_GPS (instructor).

Power: the receiver (and the network position provider, on the same switch) runs only while the craft is awake, the link is live and the receiver switch is on. It is released
before power-save sleep, when the flight service stops and on a SET_GPS receiver 0.

Privacy: real coordinates are the location of the owner. `packets.jsonl` in a ground session folder keeps raw hex and
holds them when the switch was on; session folders are gitignored. The ground never writes coordinates into events,
packet summaries or subsystem rows.

## APID 11 Craft status

Actuators and solar panels of a craft that models them. Added without a version change: an older decoder rejects APID 11
as unknown. Sent at 1 Hz while the link is live, not recorded during loss of signal. Application data after the secondary
header, 49 bytes, 55 with the control block, 84 with the thermal block too, 89 with the pointing block too, or 93 with the
equipment block too:

| Offset | Type | Field |
|---|---|---|
| 0 | 3 x f32 | reaction wheel speed x, y, z, rpm; positive turns about the positive body axis |
| 12 | 3 x f32 | magnetorquer dipole x, y, z, A m^2, body axes |
| 24 | 6 x f32 | solar panel power +X, -X, +Y, -Y, +Z, -Z, W |
| 48 | u8 | source: 1 physical, 2 simulated |
| 49 | u8 | attitude control: 0 off, 1 detumbling, 2 pointing at the Sun, 3 waiting for sunlight, 4 pointing at the Earth, 5 drifting by command |
| 50 | u8 | why the operating mode last changed: 0 start of the flight program, 1 command, 2 low battery |
| 51 | f32 | angle between the pointing axis and the Sun, deg, as the craft's own sensors give it; NaN while not known |
| 55 | 6 x f32 | temperature of the faces +X, -X, +Y, -Y, +Z, -Z, degC |
| 79 | f32 | temperature inside, degC |
| 83 | u8 | battery heater: 0 off, 1 on |
| 84 | u8 | commanded pointing target: 0 off, 1 Sun, 2 nadir |
| 85 | f32 | angle between the camera side and the center of the Earth, deg, as the craft works it out; NaN while not known |
| 89 | 4 x u8 | equipment settings in the order of the items of SET_EQUIPMENT; 255 not fitted |

The control block (offsets 49 to 54) was added without a version change: an older decoder ignores the bytes after 48,
and a packet without the block says nothing about control. The thermal block (offsets 55 to 83) follows the same rule and
comes only after a control block, the pointing block (offsets 84 to 88) only after a thermal block, and
the equipment block (offsets 89 to 92) only after a pointing block. The battery temperature is BATT_T in housekeeping. A battery below 0 degC takes no charge.

EPS_GEN in housekeeping is the sum of the panels. When the battery is full the panels could give more than the craft
takes; the packet reports what they could give. Fixtures `craft-*`, `invalid-short-craft`.

## APID 9 Verification

`u32 commandId`, `u8 stage` (1 accepted, 2 completed, 3 rejected), `u8 reason`, then payload.

Reasons: 0 none, 1 unknown opcode, 2 bad arguments, 3 wrong mode, 4 no contact, 5 duplicate,
6 busy, 7 not found, 8 environment unknown, 9 hardware failure, 10 low battery.

Every command gets `accepted` then `completed`, or one `rejected`. Payloads on `completed`:

- CAPTURE: `u16 imageId`.
- LIST_IMAGES: `u8 n`, then n x (`u16 imageId`, `u32 length`, `u32 crc32`, `u64 capturedUtcMs`).
- GET_IMAGE: `u16 imageId`, `u16 chunkCount` (of the whole image, also when only some chunks were asked for); sent after the last chunk.
  By CFDP: `u16 imageId`, `u16 0`, `u32 transaction number`; sent as soon as the transaction exists (see Pictures by CFDP).
- A duplicate replays the stored final stage with reason 5.

## APID 8 Image chunk

`u16 imageId`, `u16 chunkIndex`, `u16 chunkCount`, `u32 totalLength`, `u32 crc32` (IEEE CRC-32
of the whole image), then up to 4096 data bytes. The ground reassembles by imageId, checks
length and CRC before display, and may reissue GET_IMAGE (new commandId) after an interruption. When some chunks have
arrived and the craft's hello has the `imageRanges` capability, the ground asks only for the missing ones.

## Pictures by CFDP

Used when the link is in use and `paired` had `"files":1`. GET_IMAGE without ranges then starts a CFDP (727.0-B-5) class 2
transaction and no APID 8 is sent. With ranges, or without `files`, everything is as under APID 8. We implement the parts
described here and do not claim conformance.

**Answer.** `accepted`, then `completed` with `u16 imageId`, `u16 0`, `u32 transaction number`. The command is done then; the
file is the matter of CFDP and can last over several passes. A GET_IMAGE for a picture whose transaction has not ended and is not
being canceled gets the same number; while one is being canceled, a new transaction starts. Up to 4 transactions, those
being canceled among them, run at once and take turns, PDU by PDU; one more is rejected with reason 6. Reason 9:
no working VC 2, or the transaction number cannot be stored.

**Packet.** APID 13, one PDU in a packet, no secondary header (flag 0), unsegmented (sequence flags 0b11). Type 0 down,
type 1 up. Down on VC 2. Up on VC 0 MAP 0 under COP-1; packets on VC 1 are ignored.

**PDU.** Entity IDs of 2 octets (craft = spacecraft ID, ground = 1), transaction numbers of 4 octets, small file size, no
PDU CRC, at most 1024 octets of file data, modular checksum (type 0). Transaction numbers go up from 1 and are kept across
restarts of the craft.

**Names.** Source and destination are both `images/<imageId>.jpg`.

**Message to user** in the Metadata, 24 octets: ASCII `KLIM`, `u64` real time and `u64` mission time of the capture (Unix epoch
milliseconds), `u32` CRC-32 (IEEE) of the picture.

**The craft sends** Metadata, File Data, EOF, then what a NAK asks for, and ACK (Finished). It takes ACK (EOF), NAK, Finished
and Keep Alive. While File Data is still unsent, repeats and new segments take turns. The ground acknowledges EOF, sends NAK in deferred mode (after EOF) and repeats Finished until it is
acknowledged. A Finished for a transaction that the craft does not know gets an ACK with status undefined; a NAK for one gets
nothing.

**Timers** count only time in contact: positive ACK 5 s with 119 repeats (ten minutes; EOF (cancel) 5 repeats), inactivity 600 s on both sides, NAK 10 s on the
ground. At a fault the craft sends EOF with the condition (cancel). A picture that cannot be read is condition 4.

The craft's inactivity timer runs once its EOF is out and no repeat is waiting to be sent; any PDU of the transaction
starts it again. When it runs out after the EOF was acknowledged, the craft sends the EOF once more without waiting for an
ACK (an addition to 727.0, for a ground that restarted), and the next expiry is the fault (condition 8). Since a ground
that keeps asking would keep the timer from running out, repeats are limited: once the whole file has gone out, at most 8
file sizes plus 262,144 octets are sent again, then the craft faults with condition 7 (NAK limit reached).

**Pace and contact.** File data goes at the bit rate of the radio, like image chunks, and waits behind chunks asked for with
ranges, except that ACKs and one file PDU go with each chunk. Out of contact, with the transmitter off, while the connection is closed, or until a new connection's `paired` has
`files`, the transactions stand still with their timers and go on where they were. SAFE mode and a low battery do not stop
them, as with image chunks.

**Restart.** The craft forgets running transactions. The ground sees the new boot, or its inactivity fault, and asks again.

## Space link

Optional. It puts transfer frames, link security and error correction of the CCSDS kind between the packets and the
WebSocket. Tests compare both sides with the shared cases in `vectors/`; nothing beyond those cases is claimed.

### Agreement

The craft offers it with `capabilities.link`: `version` is 1 and `scid` the spacecraft ID (KLSAT-1 0x0A1, KLSAT-2 0x0A2,
any other craft 0x0A0), and `listensAlways` is described under Authenticated frames out of contact. The ground accepts with `"link":1` in `paired`. From then until the connection closes every binary
message is one CADU (flight to ground) or one CLTU (ground to flight). Each new connection needs its own `paired`. Without
the offer or the answer, or with another version, everything is as without this section. Protocol version stays 2.

SAFE must always be able to arrive. A craft that does not allow `link_reset`, such as a phone, therefore decides anew for each
hello. It leaves the offer out, and ignores a `"link":1`, when

- its stored state is damaged or cannot be read, or the numbers belong to other keys,
- no association for uplink VC 1 works, or
- it cannot store its numbers. Before each hello it stores those of its first downlink frames, even when earlier ones are
  left, and offers the link only if that works. They count from the last number used, so a new connection takes no more.

Then all packets are plain, SAFE among them. A write that fails during a connection does not end the link at once: SAFE is
still carried out. When the stored downlink numbers of a channel run out and no more can be stored, such a craft closes the
connection itself, with code 1000. It does so while some 250 numbers are left, so that answers, that to SAFE too, still go
out. Pictures on their way end without a final answer, and recorded frames wait. The craft connects again after its usual
pause. If it still cannot store numbers, that hello has no offer, and telemetry and answers go on as plain packets. A craft that allows `link_reset` always makes the offer, because the ground can
repair its state.

### Downlink

- **CADU, 1279 octets:** marker 1ACFFC1D, then five interleaved Reed-Solomon (255,223) codewords, randomized.
- **TM frame, 1115 octets:** 6-octet header, security header of 14 (SPI 2, IV 12), data, MAC of 16, control word (OCF) of 4,
  CRC-16. No secondary header. AES-256-GCM; the frame header is authenticated.
- **Bit rate:** `bitRateBps` counts the bits of transfer frames, 8920 a frame. The coding around them does not count.

| VC | Content |
|---|---|
| 0 | Live telemetry, verification, link security replies |
| 1 | Recorder playback |
| 2 | Image chunks, file PDUs |
| 7 | Idle data, without security |

Packets run over from one frame to the next. At the end of each tick, and of an image transfer, an idle packet (APID 2047)
fills the last frame. While the transmitter is on a frame leaves at least once a second. When it stops, packets that have not
left are lost. The OCF holds the CLCW of uplink VC 0. On VC 0 it changes between the CLCW and the frame security report,
the newer one first; if VC 0 has no working security association, the idle frames do this instead.

At the relay rate a frame takes longer than a tick: 1.115 s at 8000 bit/s. In MISSION link mode frames then leave one at a
time and back to back, with these differences:

- Attitude is sent once a second at most. All other telemetry keeps its rate.
- A frame goes when it is full. When none is, live telemetry goes with an idle packet as fill, and without any packets an
  idle frame goes. Answers do not wait for their frame to be full.
- Recorded frames go by turns with image chunks and file PDUs in what is left. A recorded frame is repeated after 8 s without a
  confirmation, not after 1 s.
- When contact ends, what waits is lost: usually the live telemetry of the last two or three seconds, and up to two frames
  of recorded data that nobody confirms.
- A packet can arrive some frames after its time stamp. A ground needs longer timeouts at this rate.

### Uplink

- **CLTU:** start sequence, BCH (63,56) codeblocks, randomized, tail sequence. One wrong bit in a codeblock is corrected.
- **TC frame, at most 1024 octets:** 5-octet header, segment header, security header of 6 (SPI 2, sequence number 4), data,
  MAC of 16, CRC-16. AES-256-CMAC; the data is authenticated, not encrypted.

| VC | MAP | Content |
|---|---|---|
| 0 | 0 | Command packets (APID 5) and file PDUs (APID 13), under COP-1 with a window of 20 |
| 0 | 1 | Link security procedures (APID 12), under COP-1 |
| 1 | 0 | Command packets without COP-1, Type-BD only: SAFE gets through while VC 0 is locked out |

FARM-1 looks at a frame before security does. A frame that fails security has used up its frame number.

### Authenticated frames out of contact

A craft that announces `"listensAlways":true` in `capabilities.link` listens to every signal it can authenticate, not
only during its contact list. The contact list stays the plan of its transmitter.

- A TC frame is authenticated once link security accepts it. Control commands, frames that FARM-1 or link security
  refuses and anything that does not decode are not, and leave the transmitter as it is.
- An authenticated frame that arrives in MISSION link mode without contact turns the transmitter on, before what the frame
  holds is carried out, until 60 s later on the craft's monotonic clock. Each further one starts the 60 s again. The
  duration is an assumed value, which a craft may be configured to change. At its end the transmitter goes off as at LOS.
  While it is on, the craft sends as in contact, recorder playback included, and does not sleep.
- While a picture that the ground asked for is on its way, the 60 s start again all the time, so they run from its end. This
  holds for image chunks and for files, a file until its transaction ends. The ground has nothing to send in that time, and at
  the relay rate most pictures take longer than 60 s. The limit is 30 min after the last authenticated frame, also an
  assumed value. A ground that needs longer sends any command. An older craft stops 60 s after the last authenticated frame.
- A command in such a frame is not rejected with reason 4, and a security procedure is carried out. After the schedule has
  expired the rule of reason 8 stays, and the answer is sent.
- The `contact` flag, passes, the contact handshake and scheduled events follow the contact list as before.
- A repeated Type-AD frame that FARM-1 discards does not turn the transmitter on, so a ground that missed the answers
  sends a new command. If a new command also gets no answer, the ground sends a Type-BD command on VC 1; it turns the
  transmitter on and the CLCW then shows the state of FARM-1.

An older ground may go on refusing to send out of contact. An older craft does not announce `listensAlways` and rejects
with reason 4. Plain packets, from a craft without the space link or on a connection not using it, are unchanged.

### Security associations

| SPI | Channel | Key |
|---|---|---|
| 1, 2, 4 | uplink VC 0 MAP 0, VC 0 MAP 1, VC 1 MAP 0 | 128, 129, 130 |
| 11, 12, 14 | standby for the same three | none |
| 17, 18, 19 | downlink VC 0, 1, 2 | 131, 132, 133 |
| 27, 28, 29 | standby for the same three | none |

Key 1 is the master key for key upload. A sequence number must be above the last one by at most the window, 1024 at first.
A started downlink association takes its channel over at once.

Without a key file of its own a craft starts with public training keys, which both sides compute for each spacecraft ID:

    key(scid, id) = SHA-256( ASCII "KLGS-PUBLIC-TRAINING-KEY" | scid, 16 bits | id, 16 bits | the 32 octets of key id in the
                             bundled training key file )

Numbers are big endian; `trainingKeys` in `vectors/security.json` has examples. Anybody can compute these keys, so they protect
nothing. They only keep craft with different IDs apart: two copies of the same craft still share keys and numbers. Never use
them, or keys derived from them, for anything real. A key file is used as it is. Its session keys 128 to 133 must be active.

### APID 12 Link security

One procedure PDU in each packet: tag, 16-bit length in bits, data.

- **Procedure (TC):** no secondary header (that flag is 0), unsegmented. Only on uplink VC 0 MAP 1.
- **Reply (TM):** the usual 9-octet secondary header, then the PDU. Only on downlink VC 0.

A PDU counts only when its frame passed security. A procedure that is refused changes nothing and has no reply. The craft
refuses these on top of what the procedures themselves ask for:

- a change after which no association for uplink VC 1 would work, and any new number or window for associations 4 and 14 or
  another one that serves that channel;
- a key with the octets of any key it has ever held, under any key ID;
- a downlink number below one already used with the key;
- a number in the upper half of the range for any association, that is above 2^31 - 1 uplink or 2^61 - 1 downlink;
- an association other than the two forms above;
- Key Destruction and Key Inventory, which it does not support.

### Resynchronization (simulator only)

For when one side lost its keys or numbers. It is no transmission: it works out of contact and before `paired`.

    ground -> flight  {"type":"link_reset","keys":{key file},"tcNumbersFrom":{"1":2000,"2":3000,"4":1}}
    flight -> ground  {"type":"link_reset_ack","ok":true,"tcNumbersFrom":{"1":2000,"2":3000,"4":1,"11":1,"12":1,"14":1}}
    flight -> ground  {"type":"link_reset_ack","ok":false,"reason":"TM key 131 is not new"}

`keys` is a whole key file. `tcNumbersFrom` is the first number that the ground will use on uplink SPI 1, 2 and 4, each from 1
to 2^31 - 1. With `ok` true the new state is stored, and `tcNumbersFrom` in the answer holds the first number the craft takes
on each of the six uplink SPIs. The standby associations are without keys again, and parts of commands that wait for the rest
are dropped. With `ok` false nothing has changed, and `reason` is a text for people. The ground changes over only on `ok` true
with a valid number for all six SPIs.

- Keys 131 to 133 must be new to the craft.
- An uplink key that is new starts with the number asked for, however high the last one was.
- An uplink key that the craft has had before only goes forward, so the number in the answer can be higher than asked. It is
  refused when the last number taken with it is 2^31 - 1 or higher.
- If the stored state was damaged, all session keys must be new. The craft then knows only its first keys as old ones, so it
  cannot refuse others that it had before. The ground must always send keys it has never used.

A craft that does not allow the reset, such as a phone, answers with `ok` false. One without the link ignores the message.

A craft that lost its state starts again with its first keys and takes any number inside the window, so it cannot tell an old
frame from a new one. Send `link_reset` before the first command to it.

**A phone** has no `link_reset`. When its state is damaged it does not offer the link, and everything goes as plain packets.
When its keys or numbers no longer match those of the ground, the phone cannot know that, and still offers the link: the ground
then has to answer without `link`, which gives plain packets. To use the link again after either fault, clear the app's data
and the ground's link state for that craft, so that both start with the first keys. Clearing only one of them does not work.
Clearing the app's data also deletes what else the app has stored.

### What the craft remembers

FARM-1, frame counts, associations, numbers and keys outlive a connection and a restart. Keys, associations and limits are
stored in one write, and each procedure that changes them is stored before its reply leaves.

- **Uplink numbers** are stored with each frame that passes security. While that fails the craft carries out only SAFE. It
  rejects other commands with reason 9 and leaves procedures without a reply, until a number can be stored again. A command
  rejected in this way can still run if the craft restarts and the same frame is sent again, because its number was not kept.
- **Downlink numbers** are used only when a limit at or above them has been stored, up to 4096 ahead, so after a restart they
  may jump. The next limit is stored when half of that is used up. If that keeps failing until the rest is used up, the
  channel stops until it succeeds. A craft without `link_reset` closes the connection before that (see Agreement).
- **Frame counts** are stored up to 128 ahead. After the end of a connection they go on without a gap; after a crash they jump.
- **FARM-1** is stored with frames that pass security, and at the end of a connection. Refused frames cause no write.

If the stored numbers belong to other keys than the stored keys, or the stored state is damaged, a craft that allows
`link_reset` sends only idle frames and refuses every uplink frame until then. Plain packets, SAFE too, work as before on a
connection without the link. A craft without `link_reset` does not offer the link (see Agreement).
A stored state that is there but empty, or without the keys and numbers, is damaged and never a new one.
Damaged frame counts or FARM-1 start from zero.

### Channels without an association

- **Images (VC 2):** GET_IMAGE gets `accepted`, then `rejected` with reason 9. Running file transactions stand still.
- **Recorder (VC 1):** recorded frames stay in the recorder, and the log says so. They go out when the channel works again.
- **Live (VC 0):** its packets are lost.

A large image goes out in pieces of at most 16 chunks, with other packets between them. The chunks keep their order, and
`completed` follows the last one.

### What stays plain

- All text messages, `sim_state` among them.
- Command packets with SET_OVERRIDE, CLEAR_OVERRIDE, SET_GPS or SET_FAULT, and their verification packets. They act on the
  simulation, so a ground sends them as plain space packets also while the link is in use. Any other plain packet is ignored.

## Schedule

    {"type":"schedule","missionId":"m-20261219-01","linkMode":"MISSION"|"ENGINEERING",
     "tle":["1 ...","2 ..."],"startUtcMs":1797638400000,"rate":60,"validForS":5400,
     "initial":{"contact":true,"sun":2},
     "events":[{"tS":300,"kind":"LOS"},{"tS":420,"kind":"ECLIPSE_ENTER"},
               {"tS":600,"kind":"CAPTURE"},{"tS":900,"kind":"ECLIPSE_EXIT"},{"tS":1500,"kind":"AOS"}],
     "track":{"stepS":10,"samples":[[latDeg,lonDeg,altKm,speedKmS],...]},
     "power":{"capacityWh":8.7,"loadW":{"SAFE":0.8,"NOMINAL":1.6},"generationSunlitW":2.4,
              "initialSocPct":80},
     "keepState":true}

`keepState` is optional and false when absent. True means that only the time changes: a craft that models its hardware goes on with its
battery charge, temperatures, wheels and body rate, and keeps its attitude relative to its pointing target (the Earth and the flight
direction for nadir, else the Sun and the orbit plane). Otherwise such a craft starts over: tumbling, with its initial charge. A craft
without this field ignores it.

`track` is optional. Sample i is the orbit position at mission second `i * stepS`; the flight side interpolates linearly (longitude the short way round the antimeridian). `tS` and `validForS` are simulated mission seconds from `startUtcMs`. `rate` is simulated seconds
per real second. The flight side runs the schedule from its own monotonic clock starting at
receipt of the schedule, so it keeps running with no link. Event kinds: AOS, LOS, ECLIPSE_ENTER,
ECLIPSE_EXIT, PENUMBRA_ENTER, PENUMBRA_EXIT, CAPTURE. Penumbra counts as sunlit for generation.
When mission time passes `validForS`, contact and sun become unknown, operator commands are
rejected with reason 8 and charging hardware is left alone. PING is the exception: the flight still accepts it then.

Behavior without contact in MISSION link mode (unless an authenticated frame holds the transmitter on, see
Authenticated frames out of contact): the flight side stops sending live packets,
records housekeeping and sensors at 1 Hz in two bounded recorders (600 frames each, oldest dropped), still runs
scheduled CAPTURE events, and on AOS sends the recorded frames with the playback flag and
resumes live frames. In ENGINEERING link mode packets flow regardless of contact.

Modeled power: state of charge integrates `(generation - load)` watts over simulated time into
watt-hours against `capacityWh`, clamped to 0..100 %. Generation is `generationSunlitW` when sun
is sunlit or penumbra, otherwise 0. Simulated rate never changes real battery readings.

## Readings both sides implement

Recorded after the simulator and the ground station ran together (the end-to-end mission test in the ground console).

- PING follows the operator rule: in MISSION link mode without contact it is rejected (reason 4) by the flight and refused by the ground. Not so in an authenticated frame (see Authenticated frames out of contact).
- With no schedule loaded the flight reports ENGINEERING link mode, contact yes and sun sunlit (the sun sensor reads 128000 lx), with the default power model at real time.
- A scheduled CAPTURE needs NOMINAL; in SAFE it is skipped and `captureState` reports failed.
- CAPTURE is asynchronous: `accepted` is sent at once, housekeeping and attitude continue with `captureState` 1 while the picture is taken, then `completed` (with the image id) or `rejected` reason 9 (hardware failure, also after a 10 s timeout) follows. A CAPTURE during a running capture is rejected with reason 6 (busy); a repeated commandId while it runs gets `accepted` with reason 5.
- A duplicate commandId replays the stored final verification with reason 5 and the stored payload; the ground marks the command record duplicate and shows no second effect.
- The restart of a flight program keeps the last 256 command ids; a replayed id after restart is a duplicate even though the mode returned to SAFE.
- A new schedule resets mission time, power (unless `keepState`), contact and sun and keeps overrides and the recorder. Link mode travels only in the schedule, so changing it re-sends the schedule.
- The ground derives contact from the freshest live housekeeping frame (at most 3 s old); older means NO SIGNAL and values are shown frozen with their age.
- LIST_IMAGES completes with the last 255 images; the ground shows id, length, CRC-32 and capture time, and checks the CRC of a retrieved image against both the list and the chunk header.
- The ground records every period in which the flight socket was down as a link gap and shows it in the operator view.

## Reference fixtures

PING, commandId 1, issued 2026-12-19T00:00:00.000Z, sequence count 0:

    1805c000000c000001a28b9928000000000101

`fixtures.json` holds `{name, hex, decoded}` entries for every packet kind plus invalid cases
(truncated, bad length, sequence wrap, duplicate command). The `sens-*` entries and `invalid-short-sensors` are last. The ground package writes it; the
Kotlin tests read it.
