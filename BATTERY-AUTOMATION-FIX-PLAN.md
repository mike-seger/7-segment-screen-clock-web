# Battery Automation Fix Plan

Two Android WV-Clock tablets (Redmi 15c, Lenovo Tab M9) drained to 2 %/3 % and shut off, even though battery automation was configured with `thresholdOffPct = 80` and `thresholdOnPct = 50` and both settings panels still showed `SWITCH: ON` / `Charging: YES|WAIT`. Post-reboot logcat is gone.

This plan makes the system tolerate the failure regardless of the exact cause, and adds persistent on-device evidence so we can identify the cause next time.

---

## 1. Symptom & scope

- Battery automation had been working for both tablets.
- Both drained to power-off during the same window.
- Tasmota switches are addressed by DNS name (`xy-wfusb-01`, `xy-wfusb-04`).
- Wi-Fi signal at the switch is borderline: RSSI −76 to −79 dBm in the current console log.
- Both tablets' `SWITCH: ON` label at drain time was almost certainly the last-known cached state, not the live one — the app cannot reach a switch that has stopped responding.

## 2. Candidate root causes

Ordered by structural risk. We cannot prove which one hit without evidence, so the plan closes the deterministic gap (#1) and adds instrumentation for the rest.

1. **Server-side automation config is not persisted to disk.** `state["screenClock_batteryAutomation"]` lives only in the in-memory `ConcurrentHashMap` in `ClockServer.kt`. Any process restart (crash, OOM-kill, reboot, `WatchdogService` PowerVR restart) makes `getBatterySettingsFromState()` return the fallback `BatterySettings(enabled=false, switchIp="", 40, 85)`, so `evaluateBatteryAutomation()` returns early ("disabled") until the WebView reloads and `configuration.js` POSTs `/api/battery-automation/config`. `screenClock_batteryAutomation` is in `EXCLUDE_KEYS` in `remote-bridge.js`, so it never rehydrates via `/api/state`.
2. **Battery Saver / Doze at low battery.** Some OEM builds auto-enable Battery Saver at 15 %/20 % and restrict background network. Even foreground apps see socket timeouts.
3. **Wi-Fi / DNS.** DNS names + weak signal (RSSI ≈ −79 dBm) → transient resolution or association failure. `tasmotaCommand` throws → caught → logged to logcat only → lost on reboot.
4. **Tasmota device drops off Wi-Fi.** Not visible in the UI because it only shows cached last-known state.
5. **Scheduler task stall.** `heartbeat.scheduleAtFixedRate` runs both SSE ping and battery loop. `RuntimeException` is caught; `Error` (OOM, StackOverflow) would kill the schedule. `tasmotaCommand` runs sync on the heartbeat thread — a hung TCP connect can delay ticks.
6. **Watchdog-triggered process kill** for PowerVR CBUF reset. Post-restart, #1 applies until the WebView is fully back.

## 3. Strategy

Three defensive layers, from cheapest to most invasive:

- **Layer 0 — Hardware fail-safe** (one-time Tasmota config): the switch auto-reverts to ON if the tablet goes silent. Guarantees no drain-to-death even if the tablet is completely dead.
- **Layer 1 — App reliability**: persist config across restarts; convert the OFF command into a heartbeat that kicks the switch's fail-safe timer; track the target state through the hysteresis band.
- **Layer 2 — Persistent on-device log** with an HTTP endpoint so post-mortem is possible without adb/logcat.

Explicitly out of scope (revisit only if the log proves it is needed): provisioning the app as Device Owner, moving to `AlarmManager.setExactAndAllowWhileIdle`, a foreground service, retry/backoff inside a tick.

---

## Phase 0 — Tasmota dead-man's-switch (manual, one-time per switch)

Configured via the Tasmota web UI **Console** (not the Timers page).

Commands (paste both lines):

```
Rule1 ON Rules#Timer=1 DO Power1 1 ENDON
Rule1 1
```

Semantics: whenever `RuleTimer1` counts down to 0, Power1 is turned ON. `RuleTimer1` only advances if a value is set; the tablet sets it every tick while it wants the switch OFF (see Phase A). If the tablet goes silent for the timeout duration, the switch turns itself back ON autonomously — no tablet involvement required.

Verify:

```
Rule1         → should reply with the rule text and "active"
RuleTimer1    → shows the current countdown value
Status 0      → double-check firmware supports Rules (all modern Tasmota does)
```

Nothing on the **Timers** page (the cron-style scheduler) needs to change. `Enable Timers` stays off.

Timeout choice: **900 s (15 min)**. Rationale: with a 60 s automation tick, up to ~14 consecutive missed ticks are tolerated before the safety fires. Tighten later to 300 s if the persistent log shows the network is reliable enough to warrant it.

## Phase A — App changes (`ClockServer.kt`)

### A.1 Persist automation config on-device (root-cause fix for #1)

- Add `batteryAutomationFile = File(context.filesDir, "battery_automation_config.json")` next to the existing `batteryFile`, `thresholdFile`, `switchStateFile`.
- Add `loadBatteryAutomationConfig()` invoked from `init` before the automation loop starts, adjacent to `loadBatteryHistory()`. If the file exists and parses, seed `state["screenClock_batteryAutomation"]` with its contents so `getBatterySettingsFromState()` returns real settings from tick #1.
- In `handleBatteryAutomationConfig`, after `state["screenClock_batteryAutomation"] = payload`, write `payload` atomically to `batteryAutomationFile` (temp file + rename).
- No changes to `remote-bridge.js` (`screenClock_batteryAutomation` stays in `EXCLUDE_KEYS` — it's per-device by design).
- No changes to `configuration.js` — its POST becomes idempotent on subsequent boots.
- Verify no interaction with `clearThresholdHistoryForFreshInstallIfNeeded()` — the install marker is unaffected.

### A.2 Heartbeat OFF command + hysteresis-band tracking

Two edits inside `evaluateBatteryAutomation`:

1. Compute `targetState` explicitly using both the battery level and `lastAutomationAction`:
   - `battery >= thresholdOffPct` → target OFF.
   - `battery <= thresholdOnPct` → target ON.
   - inside band + `lastAutomationAction == "off"` → target OFF (descending from OFF).
   - inside band + `lastAutomationAction == "on"` or blank → target ON (ascending or initial).
   - `battery < 0` → no target, exit.

2. Act on `targetState`:
   - **OFF**: unconditionally send `Backlog Power1 0; RuleTimer1 900` every tick. This resets the switch's fail-safe timer. Drop the "already OFF → skip" short-circuit for the OFF direction. Update `lastAutomationAction = "off"` and `lastAutomationActionAtMs` on success.
   - **ON**: keep the existing behaviour — query `Power`, and only send `Power1 1` if the switch reports it is not already ON. No heartbeat needed for ON, because ON is the safe default and the fail-safe rule cannot make it "more on".

Net semantics:

| Battery level    | Descending (last=OFF)        | Ascending (last=ON) |
| ---------------- | ---------------------------- | ------------------- |
| ≥ 80 %           | OFF heartbeat every tick     | OFF heartbeat every tick (transition) |
| 50–80 % (band)   | OFF heartbeat every tick     | ON one-shot if needed |
| ≤ 50 %           | ON one-shot                  | ON one-shot if needed |
| No tick for 15 min in any OFF state | switch auto-turns ON via Rule1 | n/a |

Cooldown/rate-limit code is removed for the OFF direction (heartbeat by design) and simplified for the ON direction (only needed to avoid re-issuing when already ON, which the state query already handles).

### A.3 Persistent structured log (Layer 2)

- Add an `AutomationLogger` object (single-threaded `Executors.newSingleThreadExecutor` writing to `File(context.filesDir, "automation.log")`, size-based rotation to `automation.log.1` at ~256 KB, keep 2 files ≈ 500 KB total). All writes off the network/heartbeat threads.
- Record schema (JSON-lines):
  ```json
  {"ts": 1751635987000, "isoTs": "2026-07-04T13:53:07Z", "event": "automation_tick",
   "batteryPct": 63, "settingsEnabled": true, "switchIp": "xy-wfusb-01",
   "thOn": 50, "thOff": 80, "targetState": "off", "lastAction": "off",
   "querySucceeded": true, "queriedPower": "OFF",
   "commandSent": "Backlog Power1 0; RuleTimer1 900", "commandOk": true,
   "wifiLockHeld": true, "powerSaveMode": false,
   "defaultNetwork": "WIFI", "networkValidated": true, "rssiDbm": -78,
   "err": null}
  ```
- Event points to add:
  - `server_start` — once from `init`. Fields: `serverStartMs`, `serverId`, `pid`, `buildVersion`, `androidRelease`, `apiLevel`.
  - `config_loaded_from_disk` — from A.1. Fields: `existed`, `parsedOk`, `enabled`, `switchIp`, `thOn`, `thOff`.
  - `config_received` — from `handleBatteryAutomationConfig` after successful save.
  - `automation_tick` — every 60 s at entry. Fields: settings + battery + targetState + lastAction.
  - `switch_query` — outcome of the pre-command `Power` query (ok/error, normalized power).
  - `switch_command_sent` — action taken (heartbeat OFF / one-shot ON), tasmota host, raw response, ok/err, elapsedMs.
  - `automation_skip` — reason enum: `disabled`, `no_switch_ip`, `battery_unavailable`.
  - `manual_switch` — from `handleBatterySwitchAction`, action + result.
  - `sample_battery` — piggyback on `sampleSelfBattery`, once per 10-min bucket. Fields: level, charging state, voltage/current if cheap.
  - `network_available` / `network_lost` / `network_capabilities_changed` — from `ConnectivityManager.registerDefaultNetworkCallback`. Fields: transport, validated, rssi if Wi-Fi.
  - `power_save_mode` — per tick, from `PowerManager.isPowerSaveMode()`. Only log when it changes, plus once per hour heartbeat.
  - `error` — any caught exception in the automation loop or Tasmota calls (message + short stack head).

### A.4 HTTP endpoints in `ClockServer.serve`

- `GET /api/automation-log` — concatenates `automation.log.1` (if present) then `automation.log`. `text/plain; charset=utf-8`, `Cache-Control: no-store`. Query params:
  - `?tail=N` — return only the last N lines.
  - `?since=<epoch-ms>` — filter to lines with `ts >= since`.
- `POST /api/automation-log/clear?confirm=1` — truncates both files. Used before a fresh test run.

### A.5 Ancillary

- Log the `ConnectivityManager` default-network callbacks and `PowerManager.isPowerSaveMode()` value on every tick. No permission changes needed — `ACCESS_NETWORK_STATE` is already declared.
- Do **not** attempt to toggle Wi-Fi programmatically (`setWifiEnabled` is a no-op for non-Device-Owner apps on Android 10+; the manifest doesn't declare `CHANGE_WIFI_STATE` either). Deferred until logs prove Wi-Fi is being turned off rather than just associating poorly.

### A.6 Fix threshold-line oscillation in the battery history chart

**Symptom (pre-existing since day 1):** the red 80 % / green 50 % horizontal reference lines in the settings-panel battery chart occasionally step up/down and back, even though the user has never changed the threshold values. The battery yellow line is unaffected.

**Root cause:** `recordThresholdSnapshot()` in [ClockServer.kt](mobile/wv-clock/app/src/main/java/com/github/mikeseger/wvclock/ClockServer.kt) is invoked from **five** unrelated code paths, each of which passes `settings` reconstructed via `getBatterySettingsFromState()`:

1. `init` (line ~205) at server start.
2. `handlePostState` (line ~710) whenever a `screenClock_state` update arrives.
3. `evaluateBatteryAutomation` (line ~1003) every 60 s tick.
4. `handleBatteryAutomationConfig` (line ~760) on explicit config POST — the only *authoritative* source.
5. `handleGetInfo` (line ~1587) on every settings-panel refresh.

`getBatterySettingsFromState()` returns the fallback `(enabled=false, switchIp="", 40, 85)` whenever `state["screenClock_batteryAutomation"]` is momentarily missing (e.g. after a process restart, before the WebView has re-POSTed the config, or during a very brief write race). The `hasPersistedBatterySettingsInState()` guard prevents recording fallback in the *empty-state* case, but does **not** protect against a payload that was valid but written by a different actor (e.g. `screenClock_state` still carrying an older nested `batterySettings` mirror). Each call that observes a differing value adds a new `ThresholdPoint`. Later calls observing the correct value add another point. `buildThresholdSeries` then step-plots the history exactly as recorded — hence the wobble.

**Fix (three parts, all in `ClockServer.kt`):**

1. **Restrict recording to the single authoritative path.** Remove `recordThresholdSnapshot()` calls from `init`, `handlePostState`, `evaluateBatteryAutomation`, and `handleGetInfo`. Keep it **only** in `handleBatteryAutomationConfig` (the explicit `/api/battery-automation/config` POST) and add one deliberate call in the new `loadBatteryAutomationConfig()` from A.1 (so the on-disk config produces exactly one snapshot at boot).
2. **Reject spurious writes at the source.** In `recordThresholdSnapshot`, add a guard that ignores writes where the settings still match the fallback values *and* `hasPersistedBatterySettingsInState()` disagrees with the current in-memory payload. Log any rejected write via `AutomationLogger` as `threshold_snapshot_rejected` with the observed vs. current values so we can confirm the fix from the log.
3. **Compact existing history on load.** Extend `loadThresholdHistory()` to collapse consecutive points with identical `(thresholdOnPct, thresholdOffPct)` values (already partly guarded on write, but existing on-disk history may contain duplicates from before this fix). Also drop points whose `(on, off)` pair equals the hard-coded fallback `(40, 85)` when the neighbouring points on both sides are the *current* configured values — those are the historical spurious recordings and are safe to remove.

**Verification:**

- `curl http://<tablet>:8765/api/info | jq '.chart.thresholdOn, .chart.thresholdOff'` — every value should be identical to the currently configured threshold once history is compacted.
- Battery chart in the settings panel: both horizontal reference lines are perfectly straight across the full timeline.
- `automation-log` shows exactly **one** `threshold_snapshot_recorded` event per explicit config change, and zero on server restart / state POST / automation tick / info fetch.
- Existing bogus points already on the two tablets are cleaned up automatically on the next app start (via the load-time compaction).

**Non-goals:** we do not add a UI to edit historical snapshots, and we do not migrate the on-disk format. The load-time compaction is idempotent and one-way (only removes; never adds).

## Phase B — Local helper script

`desktop/scripts/pull-clock-automation-log.sh <host>`:

```bash
#!/usr/bin/env bash
set -euo pipefail
host="${1:?usage: pull-clock-automation-log.sh <host[:port]>}"
port_default=8765
[[ "$host" == *:* ]] || host="$host:$port_default"
ts="$(date +%Y%m%d-%H%M%S)"
mkdir -p tmp
out="tmp/${host//[:.]/-}-${ts}-automation.log"
curl -fsS "http://${host}/api/automation-log" -o "$out"
echo "$out"
```

Mirrors the style of the existing scripts in `desktop/scripts/`.

## Phase C — Verification & rollout

1. `./gradlew :app:assembleDebug` builds cleanly.
2. Install on one tablet first.
3. Apply Phase 0 to that tablet's Tasmota switch and verify `Rule1` reports `active`.
4. `adb shell am force-stop com.github.mikeseger.wvclock` → cold start → within 60 s:
   ```
   curl http://<tablet>:8765/api/automation-log?tail=50
   ```
   Expect: `server_start` → `config_loaded_from_disk{parsedOk:true}` → `automation_tick` **before** any `config_received`. Confirms A.1.
5. `curl http://<tablet>:8765/api/battery-automation/debug` — `settings.enabled=true` immediately after boot (previously would have been `false` until the WebView synced).
6. `adb shell run-as com.github.mikeseger.wvclock ls files/` shows `battery_automation_config.json`, `automation.log`.
7. On the Tasmota Console, while the tablet is heartbeating OFF, watch `RuleTimer1` — it should hover near 900 and never reach 0.
8. Simulate tablet failure: `adb shell am force-stop ...` while the switch is OFF. Within ~15 min, watch the Tasmota Console log a `POWER = ON` transition triggered by the rule. **This is the critical safety-net check.**
9. Simulate Tasmota unreachable (bad `switchIp`) → `automation-log` shows `switch_command_sent{ok:false, err:...}` every tick.
10. Toggle automation off/on in the UI → `config_received` events land in the log.
11. Manual UI checks: `SWITCH: ON`/`OFF` buttons still work; battery chart still populated.
12. Run both tablets through one full charge/discharge cycle. If a drain event ever recurs, `pull-clock-automation-log.sh` will reveal the last successful tick, the last failing tick, whether the network dropped, and whether Battery Saver activated.
13. Roll out to the second tablet + switch.

## 4. Relevant files

- `mobile/wv-clock/app/src/main/java/com/github/mikeseger/wvclock/ClockServer.kt` — persistence (A.1), heartbeat + hysteresis logic (A.2), `AutomationLogger` (A.3), routes `/api/automation-log[/clear]` (A.4), `ConnectivityManager` + `PowerManager` logging (A.5), single-source `recordThresholdSnapshot` + on-load history compaction (A.6).
- `mobile/wv-clock/app/src/main/java/com/github/mikeseger/wvclock/MainActivity.kt` — wire `ConnectivityManager.registerDefaultNetworkCallback` to `ClockServer` (or register directly in `ClockServer`, whichever fits the existing lifecycle).
- `mobile/wv-clock/app/src/main/assets/remote-bridge.js` — no change; `screenClock_batteryAutomation` remains in `EXCLUDE_KEYS`.
- `web/configuration/configuration.js` — no change; `scheduleBatteryAutomationConfigSync` remains the UI's source of truth.
- `desktop/scripts/pull-clock-automation-log.sh` — new helper.
- Repo memory note `battery-automation-logic.md` — update after Phase A lands: server-side config persists to `battery_automation_config.json`; OFF is a heartbeat resetting `RuleTimer1`; hysteresis band uses `lastAutomationAction` to decide target.

## 5. Decisions & assumptions

- Persisting the config on-device is safe: it is already excluded from LAN sync. Server load happens first, WebView re-POST is idempotent.
- Log format is JSON-lines; no external framework.
- ~500 KB log cap covers roughly 1.5 days at worst-case verbosity (~1440 ticks/day × ~200 B ≈ 280 KB/day).
- No PII in log entries (battery %, switch host, action names, error strings).
- `logcat` remains untouched; the file log is additive.
- The Tasmota rule survives switch reboots (stored in flash by the `Rule1 1` second command).
- The heartbeat sends `Backlog Power1 0; RuleTimer1 900` even when the switch is already OFF. This is intentional — every send resets the safety timer.
- ON commands stay one-shot. There is no fail-safe direction for ON because ON is already the safe state.

## 6. Deferred / further considerations

1. **Surface a "switch-unreachable" state in the UI.** Today the UI shows last-known state. Deferred; the persistent log covers the diagnostic need.
2. **Switch-side observability.** Consider enabling MQTT + retained `LWT` on the Tasmota devices so a separate monitor can see when a switch drops off Wi-Fi. Deferred; out of scope for this fix.
3. **Wi-Fi placement.** RSSI −79 dBm at the switch is borderline. Physically moving the AP or the switch closer would cut false safety-net triggers to near zero. Not code work, but the biggest lever left after this plan.
4. **Device Owner provisioning.** Only worth it if logs prove the OS is actively turning Wi-Fi off (e.g. `network_lost` with `TRANSPORT_WIFI` gone and no reassociation). Requires factory reset per tablet plus `adb shell dpm set-device-owner`. Deferred.
5. **Alarm-based scheduling.** If the scheduled executor gets throttled by Doze, move the tick to `AlarmManager.setExactAndAllowWhileIdle` or a foreground service. Deferred until proven.
6. **Tighter safety timer.** After a week of clean logs, consider dropping `RuleTimer1` from 900 s to 300 s to reduce the worst-case drain window from ~15 min to ~5 min.
