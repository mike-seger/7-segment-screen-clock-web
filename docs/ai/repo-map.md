# Repository map

## Top-level
- [README.md](../../README.md): project overview and local webserver instructions.
- [web/](../../web): shared browser-side clock app.
- [mobile/wv-clock/](../../mobile/wv-clock): Android WebView wrapper.
- [desktop/](../../desktop): Electron desktop app.
- [web-test/](../../web-test): contract-style browser tests.
- [doc/](../../doc): repository documentation and helper scripts.
- [tmp/](../../tmp): temporary logs and reports.

## Key files
- [web/index.html](../../web/index.html): page shell and clock rendering entry point.
- [web/configuration/persistedState.js](../../web/configuration/persistedState.js): state defaults and normalization.
- [web/remote-bridge.js](../../web/remote-bridge.js): bridge to the Android server.
- [mobile/wv-clock/app/src/main/java/com/github/mikeseger/wvclock/MainActivity.kt](../../mobile/wv-clock/app/src/main/java/com/github/mikeseger/wvclock/MainActivity.kt): WebView host and app lifecycle.
- [mobile/wv-clock/app/src/main/java/com/github/mikeseger/wvclock/ClockServer.kt](../../mobile/wv-clock/app/src/main/java/com/github/mikeseger/wvclock/ClockServer.kt): HTTP server, state sync, battery automation, and discovery.
- [desktop/main.js](../../desktop/main.js): Electron entrypoint and battery-history persistence.
- [web-test/gap-contract-runner.mjs](../../web-test/gap-contract-runner.mjs): runtime contract test runner.
