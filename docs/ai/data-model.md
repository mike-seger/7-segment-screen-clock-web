# Data model

## Primary persisted state
- The main runtime state is stored in localStorage under screenClock_state.
- The default shape is defined in [web/configuration/persistedState.js](../../web/configuration/persistedState.js) and includes clock appearance, NTP/sleep settings, visibility flags, and battery/presence sub-objects.

## Battery automation data
- Battery automation is represented by the sub-object batterySettings inside screenClock_state and by the separate key screenClock_batteryAutomation in the Android server state map.
- The desktop app persists history to per-user files named battery_events.json, battery_threshold_events.json, and battery_switch_events.json.

## Presence data
- Presence config is stored in screenClock_presenceSettings.
- Presence history is stored in screenClock_presenceHistory and is pruned by [web/presence/presence-service.js](../../web/presence/presence-service.js).

## Discovery / sync data
- The Android server keeps a discoveredClocks map and exposes it via /api/clocks.
- Clock discovery includes id, name, url, battery, milliWatts, ipAddress, macAddress, and isAsleep.

## Generated artifacts
- The Android build writes build_info.json into app assets during build.
- The desktop app writes battery event JSON files under the OS user-data directory.
