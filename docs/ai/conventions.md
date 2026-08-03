# Conventions

## Repository conventions
- Keep application source changes out of the knowledge pack; this pack is documentation-only.
- Prefer referencing the canonical source paths in [web/](../../web), [mobile/wv-clock/app/src/main/](../../mobile/wv-clock/app/src/main), and [desktop/](../../desktop) rather than duplicating implementation details.
- Distinguish verified facts from inferred conclusions; avoid over-claiming behavior that is not directly visible in code.

## Editing guidance for agents
- When changing the web UI, look first at [web/index.html](../../web/index.html), [web/configuration/persistedState.js](../../web/configuration/persistedState.js), and [web/remote-bridge.js](../../web/remote-bridge.js).
- When changing Android behavior, inspect [mobile/wv-clock/app/src/main/java/com/github/mikeseger/wvclock/MainActivity.kt](../../mobile/wv-clock/app/src/main/java/com/github/mikeseger/wvclock/MainActivity.kt) and [mobile/wv-clock/app/src/main/java/com/github/mikeseger/wvclock/ClockServer.kt](../../mobile/wv-clock/app/src/main/java/com/github/mikeseger/wvclock/ClockServer.kt).
- When changing desktop integration, inspect [desktop/main.js](../../desktop/main.js).
- Treat build outputs and copied asset directories as generated files.
