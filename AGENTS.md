# Working in klsat

This repository is meant to be public under AGPL-3.0-or-later, so treat every commit as public. No credentials, network addresses, real session recordings or real coordinates. Do not commit PROJECT_STATE.md; it is ignored and stays local.

- `kotlin/core` owns flight state, onboard command validation, duplicate handling, effects and telemetry generation. The build fails if it imports Android.
- `kotlin/craft` owns the spacecraft's true orbit and environment, and which hardware is simulated. A component set to `phone` never falls back to the model. Test physics against another program's values or a closed-form result, not this code's own output. `Vehicle` moves in fixed steps of mission time, so results never depend on how often the core ticks.
- `typescript/core` and `typescript/craft` are second ports of `kotlin/core` and `kotlin/craft`, not generated from them. Change behavior in both, with a case in `conformance` or `protocol` that both run. They use no browser or Node types, and the host controls time. A value that changes while a craft flies must be in what `save()` returns, or a restored craft goes on differently.
- `typescript/node` is the desktop simulator (`kotlin/sim`) as a Node program. Both take the same arguments and share the format and locks of the state files. Change them together.
- Spacecraft profiles are in `profiles`. The Kotlin build copies them into its resources.
- `protocol` is the only source of the wire protocol. Ground software copies it. Follow "Protocol changes" in the README.
- `conformance` holds the test cases that every port must pass. Add a case there when behavior or physics changes, with its source. Do not change an expected value only to make a port pass.
- The spacecraft validates every command itself, whatever the ground approved. Keep acceptance, progress, completion and observed effect distinct, and keep unknown outcomes unknown across contact gaps.
- Never import code from `klgs`. The two repositories share only the protocol files.
- Build with JDK 21: `./gradlew build`. For TypeScript: `npm ci`, then `npm run build`, in `typescript`.

If the division checkout is available, read ARCHITECTURE.md, DEPENDENCIES.md and SIMULATION-CONTRACTS.md one folder up.
