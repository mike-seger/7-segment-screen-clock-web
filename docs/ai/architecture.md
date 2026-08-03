# Architecture

## Verified scope
- The repository is a multi-surface clock project: web UI in [web/](../../web), Android wrapper in [mobile/wv-clock/](../../mobile/wv-clock), and Electron desktop app in [desktop/](../../desktop).
- The web app is the shared source of truth for the clock rendering and configuration UI; the Android and desktop apps bundle or serve that web tree.
- The Android app uses a local NanoHTTPD server to expose the web assets and sync state to remote browsers via HTTP and Server-Sent Events.

## High-level components
- Web UI: [web/index.html](../../web/index.html), [web/configuration/persistedState.js](../../web/configuration/persistedState.js), [web/presence/presence-service.js](../../web/presence/presence-service.js), [web/remote-bridge.js](../../web/remote-bridge.js)
- Android wrapper: [mobile/wv-clock/app/src/main/java/com/github/mikeseger/wvclock/MainActivity.kt](../../mobile/wv-clock/app/src/main/java/com/github/mikeseger/wvclock/MainActivity.kt), [mobile/wv-clock/app/src/main/java/com/github/mikeseger/wvclock/ClockServer.kt](../../mobile/wv-clock/app/src/main/java/com/github/mikeseger/wvclock/ClockServer.kt)
- Desktop app: [desktop/main.js](../../desktop/main.js)
- Web contract tests: [web-test/gap-contract-runner.mjs](../../web-test/gap-contract-runner.mjs)

## Data flow
1. The web UI stores runtime state in localStorage keys prefixed with screenClock_. The main persisted key is screenClock_state.
2. In the Android app, [mobile/wv-clock/app/src/main/assets/remote-bridge.js](../../mobile/wv-clock/app/src/main/assets/remote-bridge.js) intercepts localStorage mutations and POSTs them to /api/state on the embedded server.
3. The server in [mobile/wv-clock/app/src/main/java/com/github/mikeseger/wvclock/ClockServer.kt](../../mobile/wv-clock/app/src/main/java/com/github/mikeseger/wvclock/ClockServer.kt) keeps a server-side map of the same keys and broadcasts updates over SSE at /api/events.
4. Remote browsers and the on-device WebView converge on the same shared state snapshot, while the Android host also handles battery automation, presence sensing, and clock discovery.
5. The desktop app uses Electron plus Express to host the same web assets and maintain battery/presence state history in per-user data files.

## Important boundaries
- Generated or build-managed directories should not be edited manually: [mobile/wv-clock/app/build/](../../mobile/wv-clock/app/build), [mobile/wv-clock/.gradle/](../../mobile/wv-clock/.gradle), [node_modules/](../../node_modules), [web-test/node_modules/](../../web-test/node_modules).
- The web source is copied into Android assets by the Gradle task syncWebAssets in [mobile/wv-clock/app/build.gradle.kts](../../mobile/wv-clock/app/build.gradle.kts).

## Uncertain / inferred
- The web app appears to be designed as a shared UI substrate, but the exact runtime ownership of some state keys is partly implicit in the bridge code rather than formalized in a schema.
