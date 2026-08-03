# API contracts

## HTTP endpoints exposed by the Android server
- GET /api/clocks: returns discovered clocks and the local clock as JSON.
- GET /api/info: returns device info and metadata used by the bridge.
- GET /api/time: returns current clock time with offset correction.
- GET /api/state: returns the server-side public state snapshot.
- POST /api/state: accepts a JSON body with key/value and stores the server-side state entry.
- POST /api/wake and POST /api/sleep: control screen wake/sleep behavior.
- GET /api/events: SSE stream of state updates.
- GET /api/url: returns the local URL.
- GET /api/battery-switch/state: returns current Tasmota switch state.
- POST /api/battery-switch/on and /api/battery-switch/off: send power commands.
- GET /api/battery-automation/config and POST /api/battery-automation/config: manage per-device automation config.
- GET /api/automation-log and POST /api/automation-log/clear: read or clear the automation log.

## State payload conventions
- The server stores state values as a map keyed by the same localStorage keys used by the web app.
- Per-client UI keys are intentionally ignored/stored locally only and are scrubbed from public snapshots.
- The main state object is the screenClock_state JSON payload.

## Web-side bridge behavior
- [web/remote-bridge.js](../../web/remote-bridge.js) posts state changes to /api/state and consumes /api/events for remote updates.
- It excludes several keys from cross-client sync, including battery/presence settings, UI navigation state, and menu-open state.

## Notes
- The server adds CORS headers to /api/ responses.
- The contract is effectively local-network only; the Android app does not provide authentication.
