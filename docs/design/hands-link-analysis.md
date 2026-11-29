# Companion ↔ Hands link: audit and fix plan

Date: 2026-11-29. Read-only audit; nothing was run against a phone or host. Companion side read from the snapshot `/Users/nyx/Projects/hca-wt-read` (= `builder/release-revamp` @ aa40bc6). Newest Hands code read from the main checkout (`builder/companion-studio` @ e689f17, which has commits 1f702d9 and 6c5f42a). "Verified" means read in code; "unverified" means it needs the S22 or a real Hands session.

## 1. Current-state map

```
                      ┌────────────────────────── same phone ───────────────────────────┐
 Hermes host          │  Companion app                          Hands app               │
 (lab / raj)          │                                                                  │
 ┌──────────┐  ws     │  DeviceNodeCoordinator ──HandsClient──► HandsHttpServer          │
 │ relay +  │◄───────►│   (device lane, backoff 1–30 s)  http://127.0.0.1:8765           │
 │ plugin   │ ticket  │   forwardExternalCommand()       Bearer token, /v1/status        │
 │ broker   │ caps    │   (pass-through, no allowlist)   /v1/commands  /v1/events (SSE)  │
 └──────────┘         │  HandsNotificationRelay (poll 2 s)  ◄── device.notifications.*   │
      ▲               │  HandsTranscriptRelay  (poll 30 s)  ◄── device.recorder.* (OFF)  │
      │ MCP over      │  MainActivity: status poll 3 s (foreground only)                 │
      │ pinned TLS    │  Pairing: ConnectActivity (exported) ──token in activity result─►│
      └───────────────┼──────────────────────────────────────────► Hands :8766 (remote) │
   (second, separate  └──────────────────────────────────────────────────────────────────┘
    control path)
```

- **Two control paths exist.** (a) Agent → host relay → Companion's device lane → loopback → Hands. (b) Agent/MCP → Hands directly over Tailscale with pinned TLS and its own token. They have separate tokens and leases. Companion knows nothing about (b).
- **Pairing.** Companion starts `app.hermes.hands/.ConnectActivity` for result. Hands shows "Allow <app label> to connect?", issues a new client token, returns `hands_token` + `hands_endpoint` in the activity result (`MainActivity.kt:68-76`, `ConnectActivity.kt`). Companion stores it in `EncryptedSharedPreferences` (`HandsConnectionStore.kt`).
- **Install detection** uses `getLaunchIntentForPackage("app.hermes.hands")` (`MainActivity.kt:109-121`). It works only because `hands-client/src/main/AndroidManifest.xml:3` declares `<queries><package android:name="app.hermes.hands"/>` and the library manifest merges into the app. Fragile (see R9) but correct today.
- **State** (`HandsClientState`): configured, reachable, armed, backend, target, a11yBound, screenControlAvailable, privacyActive, agentScreen, capabilities, protectedPackages, keepAwake, error.

## 2. Findings, ranked

Severity: **BROKEN** = wrong or unsafe behaviour today. **STALE** = out of date against the newest Hands. **ROUGH** = works but poor UX or fit and finish. **NICE** = improvement.

### BROKEN

**B1. Raw error codes shown to people.** `HandsClient` sets `error` to codes such as `hands_unauthorized`, `hands_unavailable`, `hands_credentials_unavailable`, `hands_release_uncertain`, `hands_owner_active`, `hands_command_in_progress`, `hands_invalid_response` (`HandsClient.kt:206,224,231,247,257,303,328`). They flow unmapped through `DeviceNodeCoordinator.kt:115` into `DeviceScreen.kt:217` (`StatusStrip(it)`). A grep of app, feature-device, domain and core-model finds no mapping. Scenario: Hands is force-stopped, the strip says "hands_unavailable". Breaks the AGENTS.md copy rule.

**B2. "Unreachable" erases the control state.** Every request failure sets `reachable=false, armed=false` (`HandsClient.kt:255,304,326`). The Device tab then says "Can't reach Hands. Open it to reconnect." (`DeviceScreen.kt:204`), and `publishPrivacyStatus()` tells the host `armed:false` (`DeviceNodeCoordinator.kt:176-183`). Hands can still hold an armed lease while Companion cannot reach it for a moment (Doze, process restart, 5 s connect timeout). The newest Hands also **re-arms unattended by default** (`allowUnattendedRearm = true`, `HandsRuntime.kt:38,72`), so "unknown" must not read as "off". Status is polled only every 3 s while Companion is in the foreground (`MainActivity.kt:134-140`); in the background it is stale. Fix: add a third state, "control state unknown", and say so.

**B3. Disconnect does not revoke the token, and every reconnect adds another client.** `disconnectExternalHands()` calls `stopAll()` then `disconnect()` (`DeviceNodeCoordinator.kt:139-142`), which only clears Companion's copy (`HandsConnectionStore.clear`). Hands keeps the client and a valid token: `ClientTokens.issue()` adds a new row each time, no de-duplication, cap 32, then fails with "Revoke an existing client before adding another" (`ClientTokens.kt:23-31`); Companion shows only "Open Hands and approve Companion again." (`DeviceNodeCoordinator.kt:133`). Scenario: "Disconnect" looks like access is removed, but the old token still works for anything that copied it. Fix: Hands replaces any client issued to the same calling package on approval, and a new `device.client.revoke_self` command (or ConnectActivity "disconnect" mode) lets Companion revoke on Disconnect.

### STALE (against the newest Hands, 1f702d9 + 6c5f42a)

**S1. Companion registers an outdated capability list.** `DeviceLanePolicy.CAPABILITIES` (`domain/.../DeviceLanePolicy.kt:16`) is hard-coded and `filterCapabilities` drops anything else (`:288`). **45 of the roughly 54 new Hands actions are missing** (device.audio.route, bluetooth.*, wifi.*, calls.state/control, calendar/contacts create/update/delete, camera.capture/scan_qr, ocr_snapshot, events.*, webhooks.*, sensors.*, scheduler.*, intent.launch, open_uri, packages.*, ui.batch/wait_for/scroll_until, long_press, double_tap, pinch, haptics, location.current, mediastore.recent, network.control, …). Verified on the host: the relay only echoes registered capabilities (`relay.py:1235,1826`; `tickets.py:84-93`, empty falls back to `device.noop`) and `broker.dispatch` checks only the global `ALLOWLIST` (`broker.py:507`), so agents can still call the new tools; the practical effect today is a wrong advertised list. It becomes a hard failure the moment the host gates on it.
  - Related: capabilities are read only when a lane (re)opens (`DeviceNodeCoordinator.kt:564`). A cold start registers before the first Hands status arrives, so the list is empty (host shows `device.noop`). The lane is bounced only when `externalHands` flips (`:123`), not when reachability or capabilities change. A Hands update that adds tools is not advertised until the lane reconnects.
  - There are now three hand-kept lists that must agree: Hands `CAPABILITIES` (`HandsRuntime.kt:1261`), Companion `DeviceLanePolicy.CAPABILITIES`, plugin `broker.ALLOWLIST`/`hands-mcp/tool_catalog.json`. No test checks parity.

**S2. No version or capability negotiation.** Hands reports `protocol_version: 1` (`HandsRuntime.kt:481`); nothing in Companion reads it. An older or newer Hands is never detected, so there is no "Update Hands" message and no behaviour switch.

**S3. Companion ignores most of what Hands now says about itself.** Status fields that exist and are dropped: `always_on`, `allow_unattended_rearm`, `battery_unrestricted`, `consent_approved`, `expires_in_seconds`, `permissions`, `shizuku{installed,running,permission_granted,bound,message}`, `effective_target`, `client`. So Companion cannot show lease time left, "Hands may be killed by battery optimisation", "unattended re-arm is on", or which permissions are missing.

**S4. New Hands event system is unused.** Hands now serves `GET /v1/events` (SSE with `types=` filter, heartbeat, ring buffer) and webhooks (`HandsEventEngine`). Companion still polls: status 3 s (foreground only), notifications 2 s (`HandsNotificationRelay.kt:364`), transcripts 30 s. Costs battery and still lags.

**S5. Transcript forwarding is dead code behind a hidden section.** The recorder is detached (`RecorderSettingsActivity` is a "Recorder disabled" stub; `RECORDER_ACTIONS` returns `recorder_disabled`), and Companion hides the UI with `transcriptForwardingAvailable = false` (`CompanionShell.kt:804`) and force-clears the flag at start (`DeviceNodeCoordinator.kt:122`). Still shipped: `HandsTranscriptRelay` (322 lines), `TranscriptOutboxStore`, 4 test files, the "Open in Hands" recorder deep link (`hands_page=recorder`), and ~15 Device-screen parameters. Decide: revive (the Companion now bundles sherpa-onnx for on-device speech) or delete.

**S6. Branch state.** `builder/release-revamp` has none of 1f702d9/6c5f42a (always-on host, unattended re-arm, 8 new tool files, event engine, tile service, plugin schemas +303 lines). See section 5.

**S7. A stale duplicate repository.** `/Users/nyx/Projects/hands` (GitHub `coding-nyx/hands`, last commit 2026-11-18) holds its own `hands-app`, `hands-client`, `hands-engine`, `hands-mcp`. `HandsRuntime.kt` is 1015 lines there against about 1280 in the Companion repo; `HandsHttpServer.kt` differs. Fixes land in one copy only.

**S8. Docs and strings still carry old names.** `docs/protocol/hermes-hands.md:128,17` and `mobile-control.md:352` say "Hybrid" (the UI now says "Automatic control"); `DeviceNodeCoordinator.kt:601` says "host rejected device (unauthorized) · please tap PAIR" (the button is "Pair this phone"); `hands-mcp/README.md` and the main README still describe pre-revamp Hands screens; sherpa-onnx is 2.0.3 in the recorder module and 2.0.1 in Companion.

### ROUGH (UX and fit and finish)

**R1. Setup is four disconnected steps with dead ends.** (1) Install Hands: the only guidance is "ask whoever set up your Hermes for the Hands app" (`DeviceScreen.kt:213-215`), no link or file. (2) "I've installed Hands" re-checks the same package query and shows "Hands still isn't installed" (`MainActivity.kt:458`). (3) "Connect Hands" opens another app for approval; cancelling shows nothing (`MainActivity.kt:68-76` ignores non-OK). (4) "Pair this phone" is a separate section **below**, with its own text; (5) permissions are granted inside Hands. No checklist, no "what's left", and the order on screen is not the order of the steps.

**R2. Jargon in user-facing strings.** "Stop the active controller in Hands before reconnecting." (`DeviceNodeCoordinator.kt:135`); "Approve this Companion client and notification apps in Hands." (`HandsNotificationRelay.kt:138`); "Waiting for a gateway with passive notification ACK support." (`:220`); "Host does not support passive transcripts" (`HandsTranscriptRelay.kt:293`); "Notification route changed; queue discarded." These appear in the Delivery row.

**R3. Status row is ambiguous.** Not-connected, unreachable and unknown all use the `help` icon (`DeviceScreen.kt:195-199`); `stateDescription` says "Control off" even when Hands is not installed or unreachable (`:209`); the section title is "Phone control" but the first line is just "Hands".

**R4. Battery and "Hands was stopped" has no story.** Hands knows `battery_unrestricted` and `always_on`; Companion shows only "Can't reach Hands. Open it to reconnect." and cannot start the Hands service itself.

**R5. Many controls just open Hands without saying so.** `onEnableA11y`, `onEnableOverlay`, `onRequestSmsPermission`, `onOpenSmsSettings`, `onArm`, protected-app edits and notification-app picking all map to `openHands` (`MainActivity.kt:441,460-466`; `DeviceNodeCoordinator.kt:154-158,214-217`). No "Opens Hands" affordance, no return path.

**R6. Approval dialog can be spoofed by name.** Hands titles the approval with the calling app's **label**; the package id appears only in the body (`ConnectActivity.kt`, `getApplicationLabel`). A different app labelled "Hermes Companion" looks identical in the title. Companion also sends a `caller_label` extra (`MainActivity.kt:452`) that Hands never reads.

**R7. Unattended re-arm is on by default and invisible in Companion** (see B2/S3). Needs a deliberate default decision and a visible line in Companion.

**R8. Test gaps.** Render tests cover connected/external light, dark, large and identity states (`ExternalHandsRenderTest`), plus not-installed and not-connected in `DeviceScreenRenderTest`; there are none for unreachable, unknown, privacy-paused, armed, error strip, or a unit test that raw codes never reach the UI. `HandsClientTest` has two reachability assertions and nothing for the B2 case.

**R9. Package visibility is declared in a library manifest.** If `hands-client` is ever removed from the app module, `isHandsInstalled()` silently becomes false everywhere. Declare the `<queries>` in the app manifest and test the merged manifest (a device test exists: `HandsClientInstallationDeviceTest`).

### SECURITY and PRIVACY of the link

- **Good:** loopback only (`isHandsEndpoint`: `http://127.0.0.1:8765`), bearer tokens SHA-256 hashed in encrypted prefs on the Hands side, token store encrypted on the Companion side, browser `Origin` and chunked requests rejected, Host-authority check, request size/time limits, 5 pairing attempts per window on the remote server, `FLAG_SECURE` on the approval screen, local approval requires an unlocked phone and screen on.
- **Needs a decision/fix:**
  1. Webhook secrets are stored in plain `SharedPreferences` (`HandsEventEngine.kt:46,229`); URLs may be `http://` and any host (`:212`). Registration needs an armed lease, but nothing limits the destination, so an agent with control can point phone events (battery, network, screen, notification events) at any server. Suggest https-only by default, a local allowlist consented in Hands, encrypted secret storage.
  2. `GET /v1/events` needs only a valid token: no lease, no per-client consent. Notification events are emitted from `n.onAcceptedEvent` (`HandsRuntime.kt:90`). Unverified: what payload content is allowed there. Review before Companion relies on it.
  3. R6 label spoofing; add a signature check that marks "Hermes Companion" as verified only for the real package and certificate.
  4. `MasterKeys`/`EncryptedSharedPreferences` are deprecated; fine today, plan a migration.
  5. B3 (orphaned valid tokens).

## 3. What must change to support the new Hands (update list)

1. **Merge** the Hands work from `builder/companion-studio` (section 5) and restyle its one UI block onto the shared design system.
2. **Single source of truth for capabilities.** Generate Hands' action list, Companion's `CAPABILITIES`/`L0_PASSIVE`/`L0_NO_A11Y` and the plugin allowlist from `hands-mcp/tool_catalog.json` (or advertise exactly what Hands' `/v1/status` reports intersected with the host allowlist). Add a parity test across the three. Re-register the lane whenever the capability set or reachability changes, and delay first registration until the first status answer (or retry within seconds).
3. **Negotiate versions.** Read `protocol_version` and add `min_companion` / `app_version` to the Hands status. Companion shows "Update Hands" or "Update Companion" instead of failing quietly.
4. **Model the full Hands status** in `HandsClientState`: always-on, unattended re-arm, battery restriction, lease time left, permission summary, Shizuku, consent. Use it for the link screen (section 4).
5. **Consume `/v1/events`** (SSE) for armed/privacy/permission changes with the poll as fallback; drop the 3 s and 2 s loops when the stream is healthy.
6. **Revoke on disconnect** and de-duplicate clients by calling package (B3).
7. **Decide transcripts:** revive on top of the on-device speech stack, or remove the dead code (S5).

## 4. Fine-tuning list (UX, copy, states, reliability)

- Replace the Hands block with one **"Phone control" link screen** that shows a setup checklist (Hands installed → Connected → This phone paired with Hermes → Permissions ready) with the next action highlighted, then a status area when ready.
- A mapping of every Hands error code and relay message to plain sentences (B1/R2), with a unit test that fails if a raw `hands_*`/`snake_case` code reaches the UI.
- States: Not installed · Not connected · Connecting · Connected, control off · Control on (with time left) · Paused for private entry · **Can't reach Hands (control state unknown)** · Hands needs an update · Hands was stopped (battery) with a "Fix in Hands" action.
- "Opens Hands" subtitle and a back-to-Companion affordance on every control that defers to Hands.
- Cancel/denied/failed approval shows a plain message and a retry.
- Show lease time, last agent action (`lastAudit` exists and is unused in the UI) and a one-tap "Stop control" at the top.
- Honest note under the title about the unattended re-arm setting and a link to change it in Hands.
- Test and doc refresh (section 7).

## 5. Merge advice: `builder/companion-studio` into `builder/release-revamp`

- A `merge-tree` dry run reports **4 conflicts in 2 areas**:
  - `app/.../VoiceDock.kt`, `StudioVoiceRenderTest.kt`, `backend/BackendWorkspaceScreen.kt`: the voice safe-area fix exists on both sides. Release-revamp already carries the adapted version (commit c4f4f5a). **Take release-revamp's side.** `CompanionShell.kt` auto-merged.
  - `hands-app/.../MainActivity.kt`: **one hunk** (of 1228 lines). Companion-studio added the "Unattended re-arm" switch to the Session area that WP-H restructured. The block uses `HandsTheme.colors.*` and `HandsType.*`, which no longer exist (WP-H0 removed them): rewrite it with the shared `PreferenceToggle`.
- Both sides also touched `Models.kt` (+12 lines on studio), `HandsRuntime.kt`, `HandsHostService.kt` and the Hands manifest; they auto-merge, but compile and run the Hands suite after merging. Expect build breaks only where new Hands files use removed theme types: grep the 8 new files (`HandsConnectivityTools`, `HandsPimTelephonyTools`, `HandsPackageIntentTools`, `HandsCameraOcrTools`, `HandsEventEngine`, `HandsUiMacros`, `HandsTileService`, `ClipboardOverlayProbe`): they appear to be non-UI.
- Ownership: Hands app files and `hermes-plugin/` follow whoever merges (one coder, one worktree, one reviewer); Companion-side link code (DeviceNodeCoordinator, HandsClient, DeviceScreen) belongs to WP-HL1/2 below. **Deploy the plugin (+303 schema lines) to lab and raj together with the app**, as AGENTS.md requires.
- Do the merge **before** any Hands-link work so that every later change lands once.

## 6. Work packages

| WP | Scope | Est. | Acceptance |
| --- | --- | --- | --- |
| **HL0 Merge** | Merge studio into revamp; resolve 4 conflicts; restyle the re-arm switch; fix any new-file compile errors; run all suites incl. hands-app and plugin tests | 0.5 d | All unit suites, lint, both APK builds, androidTest compile and `hermes-plugin` tests green; Hands screens render with no old theme types |
| **HL1 Link model and contract** | Full status model, protocol_version and min-version negotiation, capability single source and parity test, lane re-registration on change, unknown-control state, error-code mapping (+ test), SSE consumer with poll fallback | 2–2.5 d | Fake-Hands tests for every state; parity test fails if any list drifts; no raw codes reach UI (test); background staleness test with SSE up/down |
| **HL2 Link UX** | New "Phone control" link screen: checklist, states, copy, "Opens Hands", battery/always-on line, re-arm line, approval retry, renders (light/dark/1.5×) in both shells | 1.5–2 d | Every state rendered and read by the PM; TalkBack names and state descriptions; AGENTS.md copy sweep clean |
| **HL3 Hands-side hardening** (Hands app) | Revoke on disconnect and per-package de-dup (`device.client.revoke_self`); signature-verified caller badge; webhook https-only + allowlist + encrypted secrets; `/v1/events` lease/consent decision; expose `app_version`/`min_companion` | 1.5–2 d | Contract tests in `hands-app`; Companion disconnect leaves zero valid tokens (device check); hostile-label test |
| **HL4 Transcripts decision** | Revive (needs recorder + speech engine wiring) or remove S5 dead code and tests | 0.5 d remove / 3–4 d revive | Depends on the decision |
| **HL5 Repo/docs hygiene** | Archive or sync `/Users/nyx/Projects/hands`; update hermes-hands.md, mobile-control.md, READMEs, strings ("Hybrid", "PAIR"); align sherpa versions | 0.5 d | Grep sweep for old labels is clean; one source of truth for Hands |

Total about 6.5–8 days of work, 2–3 days elapsed with the agent team; HL0 first, then HL1 and HL3 in parallel (different apps), then HL2.

## 7. Tests and docs that need refreshing

- `ExternalHandsRenderTest`, `DeviceScreenRenderTest`, `TranscriptForwardingRenderTest` (S5), `ExternalHandsForwardingTest`, `HandsClientTest`: add the missing states (R8) after HL2.
- Add: capability parity test, error-mapping test, version-negotiation test, SSE tests.
- Docs: `docs/protocol/hermes-hands.md`, `mobile-control.md`, `hands-http-api.md` (document `/v1/events`, webhooks, new status fields, `protocol_version`), `hands-mcp/README.md` and root `README.md` labels, `docs/WORK_ITEMS.md` status.

## 8. Needs the S22 or a real Hands session to verify

- B2: what the Device tab shows when Hands is force-stopped, Dozing, or restarted, and whether Hands re-arms by itself afterwards.
- S1: that capability re-registration works after a Hands update, and what the host shows as the phone's capabilities at cold start (unverified; code says empty until the first status).
- R1: the real first-run flow with Hands installed and not installed, cancel at the approval screen, and the 32-client cap.
- B3: Hands' Approved agents list after several Disconnect/Connect cycles.
- S4/security 2: what `/v1/events` actually carries for notification events.
- Battery: whether the 2 s and 3 s polling is measurable on the S22.
- The new Hands tools end to end through lab with the deployed plugin (only after the merge and a plugin deploy, with Nyx present).

## 9. Open questions for Nyx

1. **Transcripts:** revive on the new on-device speech stack, or remove the dead code?
2. **Unattended re-arm:** should the default stay on? (Hands defaults it to on; I would default it off and show it in Companion.)
3. **Webhooks:** allow `http://` and any host, or https-only with an allowlist you approve in Hands?
4. **Stale `hands` repo:** archive it, or keep it in sync (subtree)? Is anything else deployed from it?
5. **Install source:** where should the "Get Hands" step point (Play, a sideload link, an in-app share of the APK)?
6. **Merge now?** I recommend doing HL0 (merge) before the UI review work starts.
