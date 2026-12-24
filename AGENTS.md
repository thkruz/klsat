# Working in klsat

This repository is meant to be public under AGPL-3.0-or-later, so treat every commit as public. No credentials, network addresses, real session recordings or real coordinates. Do not commit PROJECT_STATE.md; it is ignored and stays local.

- `kotlin/core` owns flight state, onboard command validation, duplicate handling, effects and telemetry generation. The build fails if it imports Android.
- `kotlin/craft` owns the spacecraft's true orbit and environment, and which hardware is simulated. A component set to `phone` never falls back to the model. Test physics against another program's values or a closed-form result, not this code's own output. `Vehicle` moves in fixed steps of mission time, so results never depend on how often the core ticks.
- `typescript/core` is a second port of `kotlin/core`, not generated from it. Change flight behavior in both, with a case in `conformance` or `protocol` that both run. It uses no browser or Node types, and the host controls time. It has no craft model yet, so its tests skip the cases that need one.
- `protocol` is the only source of the wire protocol. Ground software copies it. Follow "Protocol changes" in the README.
- `conformance` holds the test cases that every port must pass. Add a case there when behavior or physics changes, with its source. Do not change an expected value only to make a port pass.
- The spacecraft validates every command itself, whatever the ground approved. Keep acceptance, progress, completion and observed effect distinct, and keep unknown outcomes unknown across contact gaps.
- Never import code from `klgs`. The two repositories share only the protocol files.
- Build with JDK 21: `./gradlew build`. For TypeScript: `npm ci`, then `npm run build`, in `typescript`.

If the division checkout is available, read ARCHITECTURE.md, DEPENDENCIES.md and SIMULATION-CONTRACTS.md one folder up.
