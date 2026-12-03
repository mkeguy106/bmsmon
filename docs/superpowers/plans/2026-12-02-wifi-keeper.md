# Wi-Fi keeper Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** bmsmon, as device owner, keeps the chair Pixel on the condo Wi-Fi or the iPhone hotspot: fast retries after a drop, the condo ↔ hotspot switching the Termux watcher did, no adb, no radio toggles.

**Architecture:** A pure, JVM-tested policy (`model/WifiPolicy.kt`: state + observation + clock → state + scan/join) driven by a thin Android shell (`wifi/WifiKeeper.kt`, a 3 s tick owned by `BmsApp`) over a `WifiControl` wrapper around the device-owner-exempt `WifiManager` calls. Network roles (which saved SSID is condo, which is hotspot) are set over the DUMP-guarded agent receiver and stored in `SettingsStore`.

**Tech Stack:** Kotlin, coroutines, `WifiManager`/`DevicePolicyManager`, DataStore, JUnit 4.

**Spec:** `docs/superpowers/specs/2026-12-02-wifi-keeper-design.md`

## Global Constraints

- Never `setWifiEnabled`, never airplane mode, never anything Bluetooth, never `WifiManager.disconnect()`. A switch is `enableNetwork(id, true)` only.
- No network names or passwords in source, tests or docs in this repo (public). Tests use made-up SSIDs; commands use `<condo-ssid>` / `<hotspot-ssid>` (the real ones are `HOME_SSID` / `HOT_SSID` in `~/pixel-agent/termux/wifi-switch-loop.sh`).
- Every Wi-Fi call is wrapped so a throw is logged (throttled) and never reaches the process; the keeper shares no lock with BLE.
- Thresholds: WEAK -78 dBm / 5 s, GOOD -65 dBm / 30 s, FAIR -75 dBm, GAP 60 s between condo ↔ hotspot switches; retry on nothing every 10 s for the first 120 s, then every 60 s; scans every 6 s on a weak condo link, every 15 s on the hotspot; scan results count only when < 30 s old.
- Joined counts as on a network, internet or not. Network changes the keeper didn't make start the GAP too.
- Gradle runs outside the Bash sandbox (`cd android && ./gradlew …`). Phone installs follow bmsmon CLAUDE.md "Installing while the app is in lock mode": agent session `op start`, `adb install -r`, `am start -n dev.joely.bmsmon/.MainActivity`, confirm `mLockTaskModeState=LOCKED`. Never uninstall, force-stop or clear bmsmon.
- Work on branch `feat/wifi-keeper`; commit messages without any AI attribution (repo CLAUDE.md).

## Review Focus

1. Android itself is mid-association (supplicant ASSOCIATING…GROUP_HANDSHAKE) when the keeper's retry is due → the keeper must not cut it off with a join. Pinned in Task 2 (`noJoinWhileAndroidIsConnecting`).
2. On nothing at the garage edge, the condo seen at -77 (below FAIR) and no hotspot seen → no join at all (a blind hotspot attempt would abort Android's own condo attempt every 10 s). Blind hotspot attempts only when the condo is not seen at all. Pinned in Task 2 (`weakCondoAndNoHotspotOnlyScans`).
3. Phone on a third, unknown network (e.g. someone joined a café Wi-Fi in Settings) → leave it alone. Pinned in Task 2 (`otherNetworkIsLeftAlone`).
4. Roles never set, or a role's SSID not among saved networks → no joins, one log line, no crash. The policy never sees roles, so this lives in the keeper: Task 4 Step 1 (skip ticks while roles are null) and Task 1's `NOT_SAVED`; checked on device in Task 4 Step 5 before the roles are set.
5. SSID handling: Android reports SSIDs quoted (`"name"`) and `<unknown ssid>` without location access; an apostrophe in an SSID must survive the adb broadcast. Pinned in Task 1 (`unquoteSsid` tests) and Task 3's exact adb command.

---

### Task 1: WifiControl + `wifi-join` agent op, and the premise check on the phone

**Files:**
- Create: `android/app/src/main/java/dev/joely/bmsmon/wifi/WifiControl.kt`
- Create: `android/app/src/main/java/dev/joely/bmsmon/wifi/WifiOps.kt`
- Modify: `android/app/src/main/java/dev/joely/bmsmon/agent/AgentSessionReceiver.kt`
- Modify: `android/app/src/main/AndroidManifest.xml` (add `ACCESS_WIFI_STATE`, `CHANGE_WIFI_STATE`)
- Test: `android/app/src/test/java/dev/joely/bmsmon/wifi/WifiOpsTest.kt`

**Interfaces:**
- Produces (`WifiOps.kt`, pure): `enum class WifiRole { CONDO, HOTSPOT }`; `sealed interface WifiOp { data class SetRoles(val condo: String, val hotspot: String); data class Join(val role: WifiRole?, val ssid: String?); data object Status }`; `fun parseWifiOp(op: String?, condo: String?, hotspot: String?, role: String?, ssid: String?): WifiOp?`; `fun unquoteSsid(raw: String?): String?`.
- Produces (`WifiControl.kt`, Android): `class WifiControl(context: Context)` with `fun isDeviceOwner(): Boolean`, `fun current(): WifiNow` (`data class WifiNow(val ssid: String?, val rssi: Int?, val connecting: Boolean)`), `fun scanResults(): List<SeenAp>` (`SeenAp` is defined in Task 2's `WifiPolicy.kt`; for this task define it there already: `data class SeenAp(val ssid: String, val rssi: Int, val ageMs: Long)`), `fun startScan(): Boolean`, `fun join(ssid: String): JoinResult` (`enum class JoinResult { REQUESTED, REFUSED, NOT_SAVED }`), `fun validated(): Boolean?`.

- [ ] **Step 1: Write the failing tests** — `parseWifiOp`: `"wifi-roles"` with condo `"Net A"`, hotspot `"Net B"` → `SetRoles("Net A","Net B")`; blank, missing, equal or > 32-char names → `null`; `"wifi-join"` with role `"condo"` → `Join(CONDO, null)`, with ssid `"Net C"` → `Join(null, "Net C")`, with neither or an unknown role → `null`; `"wifi-status"` → `Status`; `"start"` → `null` (not a Wi-Fi op). `unquoteSsid`: `"\"Net A\""` → `"Net A"`, `"Net A"` → `"Net A"`, `"<unknown ssid>"` → `null`, `""`/`null` → `null`, `"\"Roll'n B\""` → `"Roll'n B"`.
- [ ] **Step 2: Run, expect FAIL** — `cd android && ./gradlew :app:testDebugUnitTest --tests 'dev.joely.bmsmon.wifi.WifiOpsTest'` → compilation failure.
- [ ] **Step 3: Implement `WifiOps.kt`** to the signatures above.
- [ ] **Step 4: Run, expect PASS** (same command).
- [ ] **Step 5: Implement `WifiControl`.** `join`: find the saved config whose `SSID` unquotes to `ssid` in `wifiManager.configuredNetworks`, else `NOT_SAVED`; `enableNetwork(networkId, true)` true → `REQUESTED`, false → `REFUSED`. `connecting`: `connectionInfo.supplicantState` in {AUTHENTICATING, ASSOCIATING, ASSOCIATED, FOUR_WAY_HANDSHAKE, GROUP_HANDSHAKE}. `ssid`/`rssi` only when `COMPLETED`. `scanResults` maps `ScanResult` to `SeenAp` with `ageMs = elapsedRealtime − timestamp/1000`. `validated`: `NET_CAPABILITY_VALIDATED` of the active network when it has `TRANSPORT_WIFI`, else null. Each method catches `Throwable` (SecurityException included) and returns the empty/negative value; the caller logs. Deprecation warnings: `@Suppress("DEPRECATION")` with a comment citing the device-owner exemption.
- [ ] **Step 6: Wire the receiver.** In `AgentSessionReceiver.onReceive`, try `parseWifiOp(op, extras "condo", "hotspot", "role", "ssid")` before `parseAgentOp`. `Join` → resolve role to SSID from the stored roles (Task 3; until then only `ssid` works) and log `WifiKeeper` tag: `join <ssid>: <JoinResult>`. `Status` → log `isDeviceOwner`, `current()`, top 5 `scanResults()` by RSSI. (`SetRoles` is wired in Task 3; log "not yet supported" here.)
- [ ] **Step 7: Build and install.** `cd android && ./gradlew :app:testDebugUnitTest :app:assembleDebug`; install per Global Constraints.
- [ ] **Step 8: Premise check on the phone (GATE).** With the phone on the condo Wi-Fi and the iPhone hotspot on:
  `adb shell "am broadcast -n dev.joely.bmsmon/.agent.AgentSessionReceiver --es op wifi-status"` then
  `adb shell "am broadcast -n dev.joely.bmsmon/.agent.AgentSessionReceiver --es op wifi-join --es ssid \"<hotspot-ssid>\""`,
  `adb logcat -d -s WifiKeeper`. Expected: `isDeviceOwner=true`, a real SSID (not `<unknown ssid>`), `join …: REQUESTED`, and `adb shell cmd wifi status` then shows the hotspot. Wireless debugging will drop with the network change; reconnect with `~/pixel-agent/scripts/adb-port.sh connect` (or `ssh`). Then join the condo back the same way. Also note whether Android now keeps preferring the hotspot (a lasting "user connect choice"): watch `cmd wifi status` for 2 min after rejoining the condo. **If the join is `REFUSED` or `NOT_SAVED` with the network saved: stop and report to the user; the design does not hold.**
- [ ] **Step 9: Commit** — `git add android/app/src/main/java/dev/joely/bmsmon/wifi android/app/src/main/java/dev/joely/bmsmon/agent/AgentSessionReceiver.kt android/app/src/main/AndroidManifest.xml android/app/src/test/java/dev/joely/bmsmon/wifi && git commit -m "wifi: device-owner Wi-Fi control and the wifi-join/wifi-status agent ops"`

### Task 2: WifiPolicy (pure)

**Files:**
- Create/extend: `android/app/src/main/java/dev/joely/bmsmon/model/WifiPolicy.kt` (holds `SeenAp` from Task 1)
- Test: `android/app/src/test/java/dev/joely/bmsmon/model/WifiPolicyTest.kt`

**Interfaces:**
- Consumes: `WifiRole` (Task 1).
- Produces:
  - constants `WEAK_DBM = -78`, `WEAK_HOLD_MS = 5_000L`, `GOOD_DBM = -65`, `GOOD_HOLD_MS = 30_000L`, `FAIR_DBM = -75`, `SWITCH_GAP_MS = 60_000L`, `FAST_RETRY_MS = 10_000L`, `FAST_WINDOW_MS = 120_000L`, `SLOW_RETRY_MS = 60_000L`, `SCAN_WEAK_MS = 6_000L`, `SCAN_HOTSPOT_MS = 15_000L`, `SCAN_FRESH_MS = 30_000L`, `TICK_MS = 3_000L`.
  - `sealed interface OnNet { data object None; data object Other; data class Known(val role: WifiRole) }`
  - `data class WifiObs(val on: OnNet, val rssi: Int?, val connecting: Boolean, val condoSeen: Int?, val hotspotSeen: Int?)`
  - `data class WifiKeeperState(val on: OnNet? = null, val changedAtMs: Long? = null, val downSinceMs: Long? = null, val lastAttemptAtMs: Long? = null, val lastScanAtMs: Long? = null, val weakSinceMs: Long? = null, val goodSinceMs: Long? = null)` (`on = null` = first step, nothing observed yet)
  - `data class WifiStep(val state: WifiKeeperState, val scan: Boolean, val join: WifiRole?)`
  - `fun wifiStep(prev: WifiKeeperState, obs: WifiObs, nowMs: Long): WifiStep` (`nowMs` = elapsedRealtime)
  - `fun bestRssi(seen: List<SeenAp>, ssid: String?): Int?` (strongest with `ageMs < SCAN_FRESH_MS`; null ssid → null)

Rules (from the spec, refined by the Review Focus):
- A change of `on` versus `prev.on` (not on the first step) sets `changedAtMs = now` and clears `weakSinceMs`/`goodSinceMs`; a change to `None` sets `downSinceMs = now`, `lastAttemptAtMs = null`; leaving `None` clears `downSinceMs`. A join also sets `changedAtMs = now` (GAP from the request).
- `connecting == true` → no join this step (state still updates).
- `None`: an attempt is due when `lastAttemptAtMs == null` and `now − downSinceMs ≥ TICK_MS`, or when `now − lastAttemptAtMs ≥` (`FAST_RETRY_MS` if `now − downSinceMs < FAST_WINDOW_MS` else `SLOW_RETRY_MS`). A due attempt sets `scan = true`, `lastAttemptAtMs = now`, and `join` = `CONDO` if `condoSeen ≥ FAIR_DBM`; else `HOTSPOT` if `hotspotSeen != null`; else `HOTSPOT` if `condoSeen == null`; else (condo seen but weak, no hotspot) no join. GAP does not apply.
- `Known(CONDO)`: `rssi < WEAK_DBM` starts/keeps `weakSinceMs`, else clears it. While weak, `scan` when `lastScanAtMs` is null or ≥ `SCAN_WEAK_MS` old. Join `HOTSPOT` when weak for ≥ `WEAK_HOLD_MS`, `hotspotSeen != null`, and `changedAtMs` null or ≥ `SWITCH_GAP_MS` old.
- `Known(HOTSPOT)`: `scan` every `SCAN_HOTSPOT_MS`. `condoSeen ≥ GOOD_DBM` starts/keeps `goodSinceMs`, else clears it. Join `CONDO` when good for ≥ `GOOD_HOLD_MS` and GAP allows.
- `Other`: nothing.
- `scan = true` sets `lastScanAtMs = now`.

- [ ] **Step 1: Write the failing tests** (`WifiPolicyTest`), one per rule, each a short sequence of `wifiStep` calls with explicit `nowMs`:
  - `firstStepOnCondoDoesNothing`; `dropToNothingAttemptsAfterOneTick` (drop at 0 → at 2_999 no attempt, at 3_000 `scan` and `join == HOTSPOT` with nothing seen);
  - `nothingPrefersCondoAtFair` (condo -75 → `CONDO`; condo -76 + hotspot -50 → `HOTSPOT`);
  - `weakCondoAndNoHotspotOnlyScans` (condo -77, hotspot null → `scan`, `join == null`);
  - `retryCadenceFastThenSlow` (attempts at 3 s, 13 s, …, none between; after 120 s since the drop the next attempt comes 60 s after the previous one);
  - `noJoinWhileAndroidIsConnecting`; `rejoinResetsRetries` (None → Known(HOTSPOT) → None again restarts the fast window);
  - `weakCondoSwitchesAfterHoldWhenHotspotSeen` (-79 at 0, 3_000 → no join; 5_000 with hotspot -40 → `HOTSPOT`; hotspot null → none);
  - `weakCondoRecoveringClearsHold`; `hotspotToCondoAfterGoodHold` (-65 for 30 s → `CONDO`; -66 never);
  - `gapBlocksSecondSwitch` (a switch at t, the reverse condition met at t+40 s → no join until t+60 s); `externalChangeStartsGap` (Android moves condo → hotspot by itself; condo good right after → no join before 60 s);
  - `scanCadenceOnHotspotAndWeakCondo` (15 s and 6 s; none on a good condo link);
  - `otherNetworkIsLeftAlone`; `bestRssiIgnoresStaleAndOtherSsids` (age 29_999 counts, 30_000 doesn't; strongest wins).
- [ ] **Step 2: Run, expect FAIL** — `cd android && ./gradlew :app:testDebugUnitTest --tests 'dev.joely.bmsmon.model.WifiPolicyTest'`.
- [ ] **Step 3: Implement `wifiStep` and `bestRssi`** to the rules above.
- [ ] **Step 4: Run, expect PASS**; then the whole unit suite `./gradlew :app:testDebugUnitTest` passes.
- [ ] **Step 5: Commit** — `git commit -m "wifi: pure keeper policy (retry cadence, condo/hotspot switching, gap)"`

### Task 3: Roles in SettingsStore + `wifi-roles` op

**Files:**
- Modify: `android/app/src/main/java/dev/joely/bmsmon/data/SettingsStore.kt`
- Modify: `android/app/src/main/java/dev/joely/bmsmon/agent/AgentSessionReceiver.kt`
- Test: `android/app/src/test/java/dev/joely/bmsmon/wifi/WifiOpsTest.kt` (extend)

**Interfaces:**
- Produces: `data class WifiRoles(val condo: String, val hotspot: String)` in `WifiOps.kt` with `fun ssidFor(role: WifiRole): String` and `fun roleOf(ssid: String?): WifiRole?`; `SettingsStore.wifiRoles: Flow<WifiRoles?>` (keys `wifi_condo_ssid`, `wifi_hotspot_ssid`, null unless both set; same `retryOnIoError` + `distinctUntilChanged` shape as `serverFaultSkips`); `suspend fun SettingsStore.setWifiRoles(roles: WifiRoles)`.

- [ ] **Step 1: Failing tests** — `roleOf` maps each SSID to its role, anything else (and null) to null; `ssidFor` round-trips.
- [ ] **Step 2: Run, expect FAIL.** Step 3: implement. Step 4: run, expect PASS.
- [ ] **Step 5: Receiver.** `SetRoles` → `goAsync()`, write with `setWifiRoles` on `Dispatchers.IO`, log `roles set` (no SSIDs needed in the log, but fine on-device), `finish()` in `finally`. `Join(role, null)` now resolves via the stored roles (`wifiRoles.first()`); none set → log `roles not set`.
- [ ] **Step 6: Commit** — `git commit -m "wifi: condo/hotspot roles stored on the phone, set over the agent receiver"`

### Task 4: WifiKeeper loop, started by BmsApp; install and set up

**Files:**
- Create: `android/app/src/main/java/dev/joely/bmsmon/wifi/WifiKeeper.kt`
- Modify: `android/app/src/main/java/dev/joely/bmsmon/BmsApp.kt` (add `onCreate`, `val wifiKeeper by lazy { WifiKeeper(applicationContext, settings) }`, start it)

**Interfaces:**
- Consumes: `WifiControl`, `wifiStep`, `bestRssi`, `TICK_MS`, `WifiRoles`, `SettingsStore.wifiRoles`, `warnThrottled`/`FailureLogThrottle`.
- Produces: `class WifiKeeper(context: Context, settings: SettingsStore) { fun start() }` (idempotent).

- [ ] **Step 1: Implement.** `start()` launches on a `SupervisorJob() + Dispatchers.Default` scope: if `!isDeviceOwner()` log once and return. Collect `wifiRoles` into a volatile; roles null → log once ("roles not set") and skip ticks. Each tick (`delay(TICK_MS)`): build `WifiObs` (`current()` → `OnNet` via `roleOf`, `Other` for an unknown SSID, `None` for no SSID; `bestRssi(scanResults(), roles.condo/hotspot)`), `wifiStep`, apply `scan` → `startScan()` (false → throttled WARN "scan throttled; turn Wi-Fi scan throttling off"), `join` → `join(ssid)` and an INFO line with role, result, rssi and the seen RSSIs. Log on each `on` change: `down` (from what), `up on <role> after <s> s, validated=<validated()>`. The whole tick body is in `try { } catch (t: Throwable)` (rethrow `CancellationException`) → `warnThrottled`.
- [ ] **Step 2: Build** — `cd android && ./gradlew :app:testDebugUnitTest :app:assembleDebug` passes.
- [ ] **Step 3: Stop the Termux watcher** so the two don't fight during the trial: `~/pixel-agent/scripts/adb-port.sh ssh 'pgrep -f wifi-switch-loop | xargs -r kill; mv ~/.termux/boot/wifi-switch ~/.termux/boot/wifi-switch.off'` (pkill -f would match the ssh command itself; `.bash_profile` also starts it, so check `pgrep -f wifi-switch-loop` is empty afterwards and after the next Termux start).
- [ ] **Step 4: Install** per Global Constraints, `am start`, confirm `LOCKED`.
- [ ] **Step 5: Set up on the phone** (first `adb logcat -d -s WifiKeeper` shows one "roles not set" line and no joins):
  ```bash
  adb shell "am broadcast -n dev.joely.bmsmon/.agent.AgentSessionReceiver --es op wifi-roles --es condo '<condo-ssid>' --es hotspot \"<hotspot-ssid>\""
  adb shell settings put global wifi_scan_throttle_enabled 0
  adb shell cmd wifi set-network-selection-config enabled enabled -a 0
  adb logcat -d -s WifiKeeper   # expect no "roles not set", ticks quiet on a good condo link
  ```
  (Use double quotes around an SSID that contains an apostrophe, single quotes otherwise.)
- [ ] **Step 6: Bench check at home** (iPhone hotspot on): `adb shell "am broadcast … --es op wifi-join --es role hotspot"`; within ~30 s of good condo signal the keeper must log a join back to the condo after the GAP (≥ 60 s from the forced switch). Confirm `dumpsys bluetooth_manager` still lists the 8 pack connections and bmsmon's stage is live.
- [ ] **Step 7: Commit** — `git commit -m "wifi: keeper loop started with the app"`

### Task 5: Field checks, retire the Termux watcher, docs

**Files:**
- Modify (bmsmon): `CLAUDE.md` (new "Wi-Fi keeper" section in the Android part: what it does, device-owner reliance, setup commands, the never-toggle rule, logcat tag), `docs/checkins/NEXT.md` (an item for anything not field-verified)
- Modify (pixel-agent, separate commit there): `CLAUDE.md` Wi-Fi watcher paragraph → retired, points at bmsmon; delete `termux/boot/wifi-switch`, `termux/wifi-switch-loop.sh` and its start in `termux/bash_profile`
- Modify: `~/GoogleDrive/obsidian/notes/Bmsmon.md` (one line)

- [ ] **Step 1: Field checks with the user** (they ride; we read `adb logcat -d -s WifiKeeper` afterwards, or over Termux's sshd): (a) leaving home: joined the hotspot within the bounce window, log shows `up on HOTSPOT after <s> s`; (b) garage edge: condo → hotspot via the WEAK rule; (c) arriving home: hotspot → condo; (d) one door unlock on each network; (e) pack links and beacon packet rate no worse than before (door-scan `auto-*.csv`).
- [ ] **Step 2: Retire on the phone** — `adb-port.sh ssh 'rm -f ~/.termux/boot/wifi-switch.off ~/.wifi-switch-loop.sh ~/.wifi-creds'`; confirm `~/.wifi-creds` is gone.
- [ ] **Step 3: Docs and commits** — bmsmon: `git commit -m "docs: Wi-Fi keeper"`; pixel-agent: `git commit -m "Retire the Termux Wi-Fi watcher; bmsmon keeps Wi-Fi now"`. Merge `feat/wifi-keeper` per the user's choice (superpowers:finishing-a-development-branch).
