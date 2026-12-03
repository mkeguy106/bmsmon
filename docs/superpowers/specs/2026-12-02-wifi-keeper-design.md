# Wi-Fi keeper: the chair Pixel gets back on Wi-Fi by itself

Date: 2026-12-02. Status: design, awaiting approval.

## Why

The chair Pixel must be on Wi-Fi to do its jobs: bmsmon's uploads, and since 2026-11-27 the
door auto-unlock (`~/pixel-agent/door-scan`: a beacon is heard, door-scan clicks ButterflyMX's
widget, and ButterflyMX's widget unlock is **internet-only**). The Pixel has no cellular by design
(airplane mode ON, Wi-Fi + Bluetooth on top). It has exactly two networks: the condo Wi-Fi and the
user's iPhone hotspot. The user wants: **whenever it drops off either one, it keeps trying until it
is on one again, without interfering with Bluetooth.**

## What exists, and why it can't do this

`~/pixel-agent/termux/wifi-switch-loop.sh` (2026-11-27) already picks between the two networks
(condo weak at the garage → hotspot; condo good again → condo; on nothing → whichever is seen). It
drives Wi-Fi with `cmd wifi …` over **Termux's adb, i.e. Wireless debugging — and Android turns
Wireless debugging off when Wi-Fi drops.** So the watcher is blind exactly when it is needed. Its
logs show it: Wireless debugging gone 2026-12-02 18:59 → 20:00 (adb-wifi log), and on 2026-11-30
18:15–18:18 "home weak, hotspot not seen" four times, then nothing until morning. It cannot be
patched in place.

## The iPhone hotspot window (the constraint that shapes "aggressive")

iOS stops advertising the hotspot ~90 s after its last client leaves, unless its Personal Hotspot
settings screen is open; once quiet, the Pixel cannot find it however often it tries. The user's
iPhone Shortcut **bounces the hotspot when the iPhone leaves the condo Wi-Fi** (and again on
arriving home, to kick devices off it). So when the Pixel loses the condo Wi-Fi on the way out, the
hotspot has just come up, and the Pixel must join **within roughly the first minute**. Fast retry
matters most in the first ~2 minutes after a drop; after that, slower retry is enough (and is the
only thing that can catch the hotspot when the user re-bounces it or opens the hotspot screen).

## Approaches considered

- **A. Inside bmsmon (chosen by the user, 2026-12-02).** bmsmon is the phone's device owner, and
  device-owner apps are exempt from the Android 10 restriction on `WifiManager.enableNetwork`,
  `getConfiguredNetworks` and friends. So bmsmon can say "join this saved network now" with no adb
  and no stored passwords, and a user-initiated connect also clears Android's per-network failure
  back-off. Cost: non-battery code in the safety app, and updates need the usual install-while-pinned
  dance. bmsmon's uploads need Wi-Fi too, so it is not foreign there.
- B. In door-scan, built against targetSdk 28 so the legacy calls still work. Rejected: unclear that
  Android 17 honours it for networks the app did not create, it would need its own copy of both
  passwords, and Play Protect already flags door-scan.
- C. Termux:API Wi-Fi off/on to force a rejoin. Rejected: cannot pick a network, and it toggles a
  radio, against the phone's standing rules.

## Goals

1. Not on Wi-Fi → join the condo or the hotspot as soon as either is in range, retrying until one
   sticks: **every ~10 s for the first 2 min after the drop, then every 60 s, indefinitely.**
2. Take over the Termux watcher's switching policy (thresholds below), so exactly one thing decides
   which network the Pixel is on.
3. Bluetooth unaffected in practice: bmsmon's 8 pack links and door-scan's beacon scan keep working.

## Non-goals

- Cellular, other networks, captive portals, Tailscale.
- Anything about adb reachability (adb-keeper and the adb-wifi loop stay as they are).
- Uploading Wi-Fi state to the server or showing it on the WebUI.
- A settings screen. The lock strip's existing Wi-Fi icon is the on-screen indicator.

## Anti-goals (a failure even if it "works")

- **Never toggles a radio**: no `setWifiEnabled`, no airplane mode, nothing touching Bluetooth.
  Never `disconnect()` to force a switch: a switch is a direct `enableNetwork(id, true)`.
- **Never harms monitoring**: every Wi-Fi call is guarded; a throw or a refused call is logged and
  the keeper carries on or stops itself, never the process. It shares no lock with the BLE path.
- **No network names or passwords in the repo** (bmsmon is public; the condo SSID names a unit).
- No hopping that makes Google Wifi refuse the phone (it did on 2026-11-27): at most one switch
  between networks per 60 s, and no attempt on the condo network while it is weaker than FAIR.

## Design

### Where it lives

A new `wifi/` package in the Android app: a `WifiKeeper` owned by `BmsApp` (process lifetime, like
`engine`), started from `BmsApp.onCreate`, independent of whether monitoring is on. It runs while
the process runs; the monitoring foreground service is what keeps the process (and, via its
`PARTIAL_WAKE_LOCK`, the CPU) alive, so in practice it runs whenever monitoring does. That is
accepted: with monitoring off the phone's purpose is suspended anyway.

Pure decision logic in `model/WifiPolicy.kt` (no Android imports, no clock, JVM-tested, the house
style of `PowerPolicy`/`BatterySaver`): `step(state, observation, nowMs) -> (state, action)` where
the observation is {current SSID or none, its RSSI, best fresh RSSI per known network from scan
results} and the action is one of {nothing, scan, join(condo), join(hotspot)}. The Android shell
(`wifi/WifiKeeper.kt`) only gathers observations, applies actions and logs.

### Which networks

Two roles, **condo** (preferred) and **hotspot** (fallback), each bound to an SSID of a network
already saved on the phone. The SSIDs are set at runtime over the existing DUMP-guarded agent
receiver (new op, e.g. `--es op wifi-roles --es condo <ssid> --es hotspot <ssid>`) and stored in
`SettingsStore`; never in source. The keeper looks the saved network ids up with
`getConfiguredNetworks()` (device-owner access) on each use, so a re-saved network is found again.
Unconfigured roles → the keeper does nothing but log once.

### Policy (thresholds carried over from the Termux watcher's field use)

| State | Rule |
|---|---|
| On condo | RSSI below **WEAK -78** for **5 s** and hotspot seen → join hotspot |
| On hotspot | condo seen at **GOOD -65** or better for **30 s** → join condo |
| On nothing | condo seen at **FAIR -75** or better → join condo; else hotspot seen → join hotspot; else, if neither appears in the scan, still attempt the hotspot (a connect attempt is itself a probe, and the scan may have missed a just-bounced hotspot) |
| Any | at most one condo↔hotspot switch per **60 s** (GAP); the on-nothing retries are not bound by GAP but by the retry cadence |

Retry cadence while on nothing: an attempt (scan + join) every **10 s for the first 120 s** after
the drop, then every **60 s**. Association with either network resets it.

**Joined counts as on a network, internet or not (designer's call).** The keeper never drops a
link for failing Android's internet check: acting on it means `enableNetwork` cutting a hotspot
that is slow to validate, or hopping condo ↔ hotspot, the hopping Google Wifi punished on
2026-11-27. The useless-link case that matters (the condo at -83 dBm by the garage door) is already
caught by the RSSI rule. Accepted gap: condo internet down with a strong condo signal, or a
hotspot whose iPhone has no data, leaves the door unlock broken until it recovers. Validation state
is logged, so this can be revisited from evidence.

**Switches the keeper didn't make** (Android's own auto-join, or the user in Settings) are
observed, not fought: any change of the current network starts the 60 s GAP, exactly as if the
keeper had made it.

### Scans and Bluetooth

Wi-Fi scans share the Pixel's combo radio with Bluetooth (door-scan's notes already found the radio
is the bottleneck for hearing the beacon), so the keeper scans only when its decision needs it:
- on nothing: once per retry (10 s, then 60 s);
- on a weak condo link: every 6 s while weak (to find the hotspot);
- on the hotspot: every 15 s (to notice home), the same rate the Termux watcher ran with since
  2026-11-27 without visible harm to beacon unlocks;
- on a good condo link: none of its own (Android's own scans suffice).

Android throttles app scans to 4 per 2 min. Device owners are not known to be exempt, so the
one-time setup turns throttling off from adb (`settings put global wifi_scan_throttle_enabled 0`,
the developer option "Wi-Fi scan throttling"). The keeper must still work, just slower, if that
setting is ever reset: a throttled `startScan()` returns false and the keeper uses the cached
results.

### Observations and timing

Event-driven where Android offers it (a `NetworkCallback` on Wi-Fi transport for drop/join, the
`SCAN_RESULTS_AVAILABLE` broadcast), plus a coroutine tick (3 s, like the watcher) for the RSSI
dwell rules. Current SSID/RSSI from `WifiManager.getConnectionInfo()` (device owner + fine location
→ real SSID, not `<unknown ssid>`).

### Permissions

Add `ACCESS_WIFI_STATE` and `CHANGE_WIFI_STATE` (normal permissions). Fine + background location
are already granted for GPS.

### Logging

Logcat tag `WifiKeeper`: every decision that acts (scan, join, switch, with RSSI), every refused or
failed call, and a line when Wi-Fi comes back with how long it was down. Rate-limited like the
writer's `FailureLogThrottle` so a long outage cannot flood logcat.

### Retiring the Termux watcher (pixel-agent)

Once the keeper is verified on device: stop `~/.wifi-switch-loop.sh` on the phone, remove the boot
script `termux/boot/wifi-switch` and its start in `bash_profile`, delete `~/.wifi-creds` from the
phone (plaintext passwords no longer needed), and update `~/pixel-agent/CLAUDE.md`. Keep the script
in git history only. Commit in pixel-agent separately from bmsmon.

### Rollout

1. **First, prove the premise on the device** (before building the policy): a debug build call of
   `enableNetwork(<hotspot id>, true)` while on the condo network, confirming device-owner apps
   targeting SDK 34 are still allowed on Android 17. If refused, stop and come back: the design falls.
   Also note whether that join leaves a lasting "user connect choice" (Android preferring the
   hotspot afterwards); the Termux watcher's `cmd wifi connect-network` likely did the same and
   worked in the field, so it is a thing to know, not a blocker.
2. Build, JVM tests for `WifiPolicy`, install with the lock-task procedure in bmsmon's CLAUDE.md,
   `am start`, confirm `LOCKED`, set the roles over the agent receiver, turn scan throttling off,
   and **reset Android's network selection to normal**
   (`cmd wifi set-network-selection-config enabled enabled -a 0`, designer's call). The
   2026-11-27 setting made Android keep re-picking networks while connected, a stopgap for getting
   back to the condo that the keeper now does with its own GAP and FAIR rules; left on, Android
   would switch on its own thresholds and the field checks could not tell who did the work. It is
   probably lost at reboot anyway, with no way to read it back, so set it explicitly.
3. Run the keeper with the Termux watcher stopped. Field checks: leaving home (joins the hotspot
   within the bounce window), garage edge (condo → hotspot), coming home (hotspot → condo), and a
   door unlock on each network. Watch pack links and beacon packet rate for regressions.
4. Retire the Termux watcher; update bmsmon's CLAUDE.md (new section) and the Obsidian note.

## Left to the builder

Exact class shapes, how the tick and callbacks feed `step`, how the roles are encoded in
`SettingsStore`, test cases beyond the table above, and log wording.
