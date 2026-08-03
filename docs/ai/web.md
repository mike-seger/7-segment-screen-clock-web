# Web

## Verified facts
- The browser app is rooted in [web/index.html](../../web/index.html) and the shared assets under [web/](../../web).
- The main persisted state model is implemented in [web/configuration/persistedState.js](../../web/configuration/persistedState.js).
- Presence handling is implemented in [web/presence/presence-service.js](../../web/presence/presence-service.js).
- Remote-state bridge is implemented in [web/remote-bridge.js](../../web/remote-bridge.js).

## Core responsibilities
- Render the seven-segment clock and configuration UI.
- Persist user configuration in localStorage under keys such as screenClock_state, screenClock_batterySettings, and screenClock_presenceSettings.
- Support presence-based dimming and activity tracking.
- Support remote control through the injected bridge when served by the Android app.

## Key state keys
- screenClock_state: the main configuration object.
- screenClock_batterySettings: battery automation settings.
- screenClock_presenceSettings: presence behavior settings.
- screenClock_presenceHistory: presence event history (excluded from some sync paths to reduce churn).
- screenClock_menuOpen and screenClock_menuPosition: UI-only state.

## Important entry points
- [web/index.html](../../web/index.html): page shell, clock DOM, and startup wiring.
- [web/configuration/persistedState.js](../../web/configuration/persistedState.js): defaults, normalization, and persistence helpers.
- [web/remote-bridge.js](../../web/remote-bridge.js): sync layer for the Android server.

## Local run
- Start a local web server to avoid CORS issues: `python3 ./web/no-cache-server.py`
- The web UI is also served by the Android app at its local HTTP endpoint.
