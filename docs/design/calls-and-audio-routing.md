# Audio routing and "Hermes calls you": analysis and design

Status: ANALYSIS AND DESIGN ONLY (2026-11-29). No code, host config or device was touched. Code snapshot: `builder/release-revamp` at `aa40bc6`, read from `/Users/nyx/Projects/hca-wt-read`. Host facts were read read-only from lab (Hermes 0.22.5). Platform facts come from Android's own documentation (sources at the end); anything I could not verify is marked **unverified**.

## 0. Summary

**Part A, audio routing.** The "voice goes to the loudspeaker even with headphones" complaint has a precise cause: the Speaker control defaults to **on** (`CompanionState.kt:213`), and turning it on calls `setCommunicationDevice(BUILTIN_SPEAKER)` (`VoiceAudioSession.kt:64-66`), which overrides any connected headset for both playback and microphone. Turning it off only calls `clearCommunicationDevice()` (`:60`), so Bluetooth is never explicitly selected and the headset mic is never chosen on purpose. There is no device list, no route-change callback and no `BLUETOOTH_CONNECT` permission. Fix: replace the on/off Speaker toggle with a **route picker** (Phone / Speaker / Headphones / named Bluetooth device) built on `getAvailableCommunicationDevices()` + `setCommunicationDevice()` + an `AudioDeviceCallback`, default to the headset when one is present, and rebuild the recorder when the route changes. About **3 to 4 days** of work in three packages, plus a half day of S22 checks with real headsets.

**Part B, Hermes calls you.** Build it in two phases. **Phase 1:** the host creates an *invitation* (authoritative record, strict guards), the phone is woken, fetches the invitation over authenticated HTTP, and shows a **CallStyle incoming-call notification with a full-screen call screen** (Answer / Decline). Answer opens the existing voice session in the right conversation. **Phase 2 (optional, later):** move the call under **Core-Telecom** for system call UI, Bluetooth answer buttons and car integration. Delivery in Phase 1: the existing device WebSocket when connected, plus a dedicated **ntfy topic provisioned at pairing**, with UnifiedPush as the robust option for a killed app. FCM is the best-reliability option but needs a Firebase project and a host-side service account that do not exist today. About **7 to 10 days** of work for Phase 1 across host and app.

**Key platform facts that drive the design** (all cited below):
1. A microphone foreground service **cannot be created from the background**; it can be created when the user interacts with a notification, or when a visible activity starts it. So the right shape is "ring first, start the mic when the user taps Answer".
2. A high-priority FCM message may start a foreground service, but that exemption does **not** cover microphone access.
3. On Android 14+, `USE_FULL_SCREEN_INTENT` is only default-granted to calling/alarm apps; otherwise the user must allow it. A heads-up notification is the required fallback.
4. During a Telecom call you must **not** use `setCommunicationDevice`; Telecom hands you the audio endpoints. So the router must be an abstraction with two implementations.

## 1. Current state

### 1.1 Audio routing (Part A)

| # | Finding | Where |
| --- | --- | --- |
| F1 | **Speaker defaults to on.** `voiceSpeaker: Boolean = true`. | `CompanionState.kt:213` |
| F2 | Speaker on = `setCommunicationDevice(TYPE_BUILTIN_SPEAKER)`. This explicitly overrides a connected wired or Bluetooth headset, for output and for the VOICE_COMMUNICATION input route. | `VoiceAudioSession.kt:64-66` |
| F3 | Speaker off = `clearCommunicationDevice()` only. Nothing selects a headset; for Bluetooth the platform default may leave audio on the earpiece (**unverified on the S22**). | `VoiceAudioSession.kt:57-62` |
| F4 | `acquire()` sets `MODE_IN_COMMUNICATION` and takes `AUDIOFOCUS_GAIN_TRANSIENT` with `USAGE_VOICE_COMMUNICATION`; it refuses to start if another call owns the mode. Reasonable and worth keeping. | `VoiceAudioSession.kt:23-55` |
| F5 | Route changes are only **logged** (`ACTION_AUDIO_BECOMING_NOISY` receiver). No `AudioDeviceCallback`, no UI update, no re-selection. | `VoiceAudioSession.kt:40-49` |
| F6 | `AudioRecord` uses `VOICE_COMMUNICATION` with AEC and NS, no preferred device. A dead recorder (route change, audioserver restart) is rebuilt up to 3 times per 30 s of good audio. This already tolerates a route switch, but with a gap and a detector reset. | `ContinuousSpeechCapture.kt:46-52, ~86-93` |
| F7 | Playback: `AudioTrack` and the system TTS both use `VoiceAudioSession.attributes` (voice communication / speech), so they follow the communication route. | `AndroidPcmSpeechPlayer.kt:157`, `TextToSpeechEngine.kt:102`, `VoiceAudioSession.kt:83-85` |
| F8 | The realtime (WebRTC) path routes through the same `audio.useSpeaker`; its audio device module is built with the same attributes. Any route logic must cover it. | `NativeWebRtcPeer.kt:94, 126` |
| F9 | Call controls are Mute / Speaker / End. The Speaker button is a boolean, so there is nowhere to show a route name or pick a device. | `VoiceDock.kt:~347` |
| F10 | Manifest has `MODIFY_AUDIO_SETTINGS` but **no `BLUETOOTH_CONNECT`**. On Android 12+ listing and selecting Bluetooth devices needs it at runtime. | `AndroidManifest.xml:3-19` |
| F11 | Tests: the route code is exercised only through `VoiceSessionControllerTest` with a fake session; nothing tests real routing logic. | `app/src/test/.../voice/VoiceSessionControllerTest.kt` |

Dictation (`AndroidSpeechMedia`, source `VOICE_RECOGNITION`) is a separate, non-call path and out of scope here.

### 1.2 Calls (Part B): what already exists

- **A placeholder row** "Incoming calls: Agents calling you. Coming later." (`SettingsBottomSheet.kt:202`).
- **An earlier plan** (2026-10-13) already chose the shape: host-side durable invitation with a state machine, opt-in per profile, rate limits and quiet hours, push abstraction, **Core-Telecom + CallStyle**, and "start with a notification containing Talk/Open, then add native ringing". See `docs/reviews/2026-10-13-conduit-feature-and-architecture-review.md:260-300` and `docs/reviews/2026-10-13-phased-implementation-status.md:17-18` ("Not implemented"). `docs/design/gateway-integration-audit.md:93` calls production push/incoming calls "a separate design and authorization gate". This document is that design.
- **`VoiceCallService` is deliberately gesture-started.** It requires a launch nonce and is "started by an operator gesture while the activity is visible; never sticky or boot-started" (`VoiceCallService.kt:17, 29`). Foreground types: microphone + mediaPlayback (`:37`). A host-initiated call needs a new, equally strict entry path.
- **No Telecom, CallStyle, full-screen-intent, `MANAGE_OWN_CALLS` or `phoneCall` code anywhere** (repo-wide search).
- **Push today:**
  - *FCM:* the service exists but only handles a debug-only test message (`CompanionMessagingService.kt:11-20`). The build reads `app/firebase-client.json`, which is gitignored and absent here (`app/build.gradle.kts:10-21`). No FCM token is ever sent to the host (no `onNewToken`/`getToken` in app or plugin). The host has no FCM sender.
  - *ntfy:* the phone can subscribe per host to a user-pasted topic over SSE (`SyncManager.kt:69-100`, Settings "Push alerts via ntfy"); the host publishes room wakes to every paired device's `wake_topic` (`hermes-plugin/relay.py:349-370`, `pairing.py:41`). **On lab, none of the 9 paired devices has a wake topic set**, so this path is dormant. The SSE subscription lives inside the app's background bridge, so it dies when Android or Samsung kills the app (`docs/protocol/background-connection.md`).
  - *Device WebSocket lane:* instant host-to-phone commands while the phone's lane is up (`relay.py:392-415`, `send_command`). Those commands execute in **Hands** (the phone-control owner), so a call must use a separate Companion-owned invitation channel, not a `device.*` command.
- **Host tool guards worth reusing:** `_room_guard()` blocks `mobile_*` tools during a room turn (`hermes-plugin/tools.py:393-418`); `mobile_notifications_inject` is deliberately never automatic (`AGENTS.md`, notification-stream section).

## 2. Platform facts (cited)

1. **Routing API.** `startBluetoothSco`, `setSpeakerphoneOn` and friends are deprecated; apps should list `getAvailableCommunicationDevices()`, pass the chosen `AudioDeviceInfo` to `setCommunicationDevice()`, check the boolean result, and wait for `getCommunicationDevice()` to match, with a timeout. Android 13+ requires this path for LE Audio headsets. Hearing aids appear as selectable devices from Android 14. [Android 14 audio routing for VoIP](https://developer.android.com/develop/connectivity/telecom/voip-app/api-updates), [LE Audio and AudioManager](https://developer.android.com/develop/connectivity/bluetooth/ble-audio/audio-manager). A future Android release moves SCO management into the audio framework but keeps `setCommunicationDevice` as the control point ([Audio managed SCO](https://source.android.com/docs/core/audio/sco-audio-mgmt)); that page is a preview, so re-check it before relying on details.
2. **Telecom owns routing during a Telecom call.** The Telecom guidance says not to use `setCommunicationDevice` or `startBluetoothSco` for routing when using Telecom; the library lists available endpoints instead. A Telecom call also needs `MANAGE_OWN_CALLS` and a foreground service of type `phoneCall`, hosted by the app. [Core-Telecom](https://developer.android.com/develop/connectivity/telecom/voip-app/telecom), [self-managed calls](https://developer.android.com/develop/connectivity/telecom/selfManaged).
3. **Foreground service from the background.** Apps targeting Android 12+ can't start foreground services from the background except for listed exemptions. A **high-priority FCM message** is an exemption (and can be downgraded by the system). But services needing *while-in-use* permissions (microphone, camera, location) cannot be **created** from the background even then, except in listed cases, including "the service starts by interacting with a notification" and "started as a PendingIntent from a visible app". So the safe design is: a notification tap (or a visible activity) starts the microphone service. [Background-start restrictions](https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start).
4. **`phoneCall` service type** requires `FOREGROUND_SERVICE_PHONE_CALL` plus `MANAGE_OWN_CALLS` (or the dialer role) and is meant for `ConnectionService`/Telecom calls. (The "about 3 minutes" limit belongs to `shortService`, not `phoneCall`.) The `microphone` type needs `RECORD_AUDIO`. [Foreground service types](https://developer.android.com/develop/background-work/services/fgs/service-types).
5. **Full-screen intents.** Android 14+: default-granted only to calling/alarm apps; others must be allowed by the user. Check `NotificationManager.canUseFullScreenIntent()` and send the user to `ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT` if false. [Full-screen intent limits](https://source.android.com/docs/core/permissions/fsi-limits), [Play policy](https://support.google.com/googleplay/android-developer/answer/13392821).

**Unverified, to test on the S22 (Android 16, One UI):** default routing after `clearCommunicationDevice()` with Bluetooth connected; Galaxy Buds auto-switch and "call and text on other devices" interfering with the route; LE Audio vs classic SCO behaviour on the specific buds; whether the capture source follows the selected Bluetooth device without `setPreferredDevice` on One UI.

## 3. Part A: audio routing design

### 3.1 Model

```kotlin
enum class RouteKind { EARPIECE, SPEAKER, WIRED, USB, BLUETOOTH, HEARING_AID }
data class AudioRoute(val id: Int, val kind: RouteKind, val name: String)          // name: "Galaxy Buds2", "Wired headset"
data class RouteState(val available: List<AudioRoute>, val active: AudioRoute?, val pending: AudioRoute?, val problem: RouteProblem?)

interface CallAudioRouter {                       // replaces useSpeaker(Boolean)
    val state: StateFlow<RouteState>
    fun select(route: AudioRoute): Boolean        // async result via state
    fun autoSelect()                              // apply the rules in 3.2
}
```

Two implementations behind it:
- **`AudioManagerRouter`** (Phase A, calls the phone starts): `getAvailableCommunicationDevices()`, `setCommunicationDevice()`, `AudioDeviceCallback` (+ `OnCommunicationDeviceChangedListener`), wait for the active device with a timeout (about 2 s; Bluetooth up to about 4 s).
- **`TelecomRouter`** (Phase B2, optional): maps Core-Telecom's available endpoints and `setAudioRoute` to the same `RouteState`. The UI never knows which one is in use. This also removes the current "future Telecom needs its own audio owner" TODO (`VoiceAudioSession.kt:15`).

A thin `AudioPort` interface around `AudioManager` keeps the router testable on a plain JVM (Section 3.6).

### 3.2 Selection rules

1. **Auto on call start and on device arrival:** headset wins. Order: Bluetooth headset (with mic) > wired/USB headset > hearing aid > speaker. *Earpiece is never auto-selected* (it's an assistant, not a phone call), except when the user picks it.
2. **No headset connected:** Speaker, as today. This keeps hands-free behaviour and the current default.
3. **Manual pick wins for the rest of the call.** The pick is remembered **per route kind** (so "Speaker" stays the choice with no headset; "Headphones" is automatic when present).
4. **Device removed mid-call** (unplug, buds out of range): fall back to the rule-1 order and say so ("Switched to the phone speaker"). Never end the call (the code already promises this at `VoiceAudioSession.kt:40`).
5. **A2DP-only headphones (no mic):** they don't appear as communication devices. Say so once: "These headphones don't have a microphone. Using the phone's mic." Playback still goes to the headphones only if Android routes it there; **unverified** whether VOICE_COMMUNICATION playback follows A2DP-only buds on One UI. Test.
6. **Proximity/raise-to-ear auto-earpiece: not recommended** (adds a sensor owner and surprising switches).

### 3.3 UX

- The call screen's Speaker button becomes a **route chip** showing the active route: `Speaker`, `Phone`, `Headphones`, or the Bluetooth device name. Tap opens a small sheet listing only available routes with a check mark; 48 dp rows; TalkBack: "Audio output: Galaxy Buds2, double tap to change".
- The compact dock shows the route's icon only. The Settings > Voice page gets "Default audio output: Automatic (headset when connected) / Phone speaker / Earpiece".
- **States and copy:** "Switching to Galaxy Buds2…" (pending), "Couldn't switch. Using the phone speaker." (failed), "Bluetooth is off. Turn it on to use your headset." (with a Settings action), "Allow nearby devices to use Bluetooth headsets." (permission rationale for `BLUETOOTH_CONNECT`), "This headset doesn't have a microphone. Using the phone's microphone."
- **Permission:** request `BLUETOOTH_CONNECT` the first time a Bluetooth device is present at call start (not at app launch). Without it, show only wired/phone routes and a one-line prompt. Add `<uses-permission android:name="android.permission.BLUETOOTH_CONNECT"/>` (Android 12+; no legacy `BLUETOOTH` permission is needed at the app's minSdk 31).

### 3.4 Capture, playback and echo on a route change

- **Recorder:** keep `VOICE_COMMUNICATION` (the framework follows the selected communication device for this source). Add `setPreferredDevice(inputDeviceMatching(selected))` after `setCommunicationDevice` succeeds as a belt-and-braces measure, and on any route change **proactively rebuild** the recorder (do not wait for `ERROR_DEAD_OBJECT`), resetting the detector and the noise-floor estimator (the minimum-statistics floor learned on the old mic is wrong for the new one). Do not count planned route changes against the 3-recovery budget (`ContinuousSpeechCapture.kt:~86`).
- **Echo and barge-in:** with a headset the speaker-echo problem mostly disappears, so the echo-transcript filter and the "output audible" ducking thresholds can relax **only if** the active route is a headset; keep them as-is on Speaker/Phone. Switching Speaker to Headset mid-reply must not leave `outputAudible` stuck (reset it on route change).
- **Playback:** no change to the `AudioTrack`/TTS code; they follow the communication route through the shared attributes. On a route change, flush nothing, but expect a short glitch; the router should pause the output queue for the switch (about 150 ms) rather than let Android drop frames.
- **Realtime path:** `NativeWebRtcPeer.speaker()` becomes `route(selected)`; the WebRTC audio device module needs `setPreferredInputDevice`/`setPreferredOutputDevice` equivalents (**unverified** in the bundled WebRTC build; check `JavaAudioDeviceModule` version).
- **System voice backend (Android recogniser):** has no route control today; apply the same router while the session is active.
- **Ducking by notifications:** unchanged (already tolerated by `setWillPauseWhenDucked(false)` and the lost-focus rule at `VoiceAudioSession.kt:29-33`).

### 3.5 Failure states

| Situation | Behaviour |
| --- | --- |
| `setCommunicationDevice` returns false | Stay on the previous route, show "Couldn't switch…", keep the call. |
| Device chosen but never becomes active (timeout) | Revert, same message. |
| Bluetooth permission denied | Only phone routes listed; one-line prompt. |
| Bluetooth off | Chip shows "Bluetooth is off" with a Settings action. |
| Another app takes the audio mode | Existing behaviour (`acquire` refusal / lost focus ends with a message). |
| Headset has no mic | See rule 5. |

### 3.6 Tests

- **Plain JVM:** `CallAudioRouter` against a fake `AudioPort`: device lists, ordering rules, arrival and removal, manual pick persistence, timeout and failure paths, `Telecom`-style endpoint mapping. This is the bulk of the logic.
- **Robolectric:** the router's `AudioManager` adapter against `ShadowAudioManager` (communication-device support is limited, which is why the thin port exists); route chip and sheet renders in light, dark and 1.5× text; TalkBack semantics.
- **Controller tests:** `VoiceSessionController` with a fake router: route change rebuilds the capture, resets echo state, never ends the call, realtime and system paths receive the route.
- **Needs the S22 with real hardware:** wired headset (USB-C), Galaxy Buds / any Bluetooth headset (classic and LE Audio if available), A2DP-only headphones, plug and unplug mid-reply, buds into the case mid-call, a notification sound during a call with a headset, mic quality on the headset, barge-in with a headset, Samsung "call and text on other devices".

### 3.7 Work packages (Part A)

| WP | Scope | Owner / files | Depends on | Est. |
| --- | --- | --- | --- | --- |
| A1 | `CallAudioRouter` + `AudioManagerRouter` + `AudioPort`, replace `useSpeaker(Boolean)` in `VoiceAudioSessionControl`/`VoiceSessionController`/`CompanionViewModel.toggleVoiceSpeaker`, `BLUETOOTH_CONNECT`, persisted default, JVM tests | app: `core-voice/VoiceAudioSession.kt`, `VoicePorts.kt`, new `voice/route/*`, `VoiceSessionController.kt`, `CompanionViewModel.kt`, manifest | none | 1.5 d |
| A2 | Route chip and sheet, dock icon, Settings default, copy, renders, TalkBack | app: `VoiceDock.kt`, `SettingsBottomSheet.kt`, `CompanionState.kt` | A1 | 1 d |
| A3 | Capture on route change (proactive rebuild, preferred device, detector reset), echo thresholds by route, realtime and system paths | app: `ContinuousSpeechCapture.kt`, `NativeWebRtcPeer.kt`, `VoiceSessionController.kt` | A1 | 1 d |
| A4 | S22 acceptance with real headsets (checklist above) | you + me | A1–A3 | 0.5 d |

Total about **4 days** (3 to 4 with the agent team in parallel on A2/A3).

## 4. Part B: Hermes calls you

### 4.1 Options compared

| | **(1) CallStyle notification + full-screen call screen** | **(2) Telecom self-managed (Core-Telecom)** | **(3) Plain notification** |
| --- | --- | --- | --- |
| What the user sees | Heads-up "Hermes is calling" with Answer / Decline; on a locked screen a full-screen call screen if allowed | System-integrated incoming call UI | A normal notification with a Talk button |
| Permissions | `POST_NOTIFICATIONS`, `USE_FULL_SCREEN_INTENT` (user must allow on Android 14+; check `canUseFullScreenIntent()`), existing mic | Above, plus `MANAGE_OWN_CALLS`, `FOREGROUND_SERVICE_PHONE_CALL`, `BLUETOOTH_CONNECT` | `POST_NOTIFICATIONS` |
| Microphone start | Answer = notification/activity interaction, which is a documented while-in-use exemption | Framework-managed; service type `phoneCall` + `microphone` | Tap opens the app; normal path |
| Audio routing | Our `CallAudioRouter` (Part A) | Telecom endpoints; `setCommunicationDevice` must **not** be used | Part A |
| Bluetooth/car/wearable answer buttons | No | Yes | No |
| Lock screen / DND | Honors the channel and DND rules; full-screen only if allowed, heads-up otherwise | System call handling; DND "calls" rules apply | Heads-up only |
| Doze / battery | Needs the push to wake the app (Section 4.2) | Same | Same |
| Samsung behaviour | Standard notification and activity rules (**unverified** for full-screen on lock screen) | **Unverified**; self-managed calls are well supported on Samsung but the interplay with Buds and "call on other devices" must be tested | Standard |
| Effort / risk | Medium / low | High / medium (restructures `VoiceCallService` and the router) | Low / low |

**Recommendation:** **Phase 1 = option (1).** It delivers the feature ("my phone rings, I answer, we talk") without taking audio ownership away from the router built in Part A, matches the project's earlier plan ("start with a notification, add native ringing later"), and keeps every rule in this document testable before touching Telecom. **Phase 2 = option (2)** only if you want Bluetooth answer buttons, car integration or system call UI. Option (3) stays as the fallback when full-screen intents are not allowed: the same notification at high importance, still with Answer and Decline.

### 4.2 Delivery: how the phone hears about a call when the app is closed

The host is Tailscale-only; the phone's app is usually not running. Three transports exist or are feasible:

| Transport | Reaches a killed app? | Exists today | Notes |
| --- | --- | --- | --- |
| **Device WebSocket lane** | No (only while Stay connected runs) | Yes (`relay.py` lanes) | Instant and free; use first when the lane is up. |
| **ntfy** | Only if something holds the connection. Our own SSE subscription dies with the app. | Dormant (no `wake_topic` set on lab) | Best fit with the project's earlier decision "ntfy/gotify first" (`docs/PLAN.md:769`). Provision a **dedicated, unguessable per-device topic at pairing** and send with ntfy priority `urgent`. |
| **UnifiedPush via the ntfy Android app** | Yes: the ntfy app is the persistent distributor and wakes our receiver | No | Adds the UnifiedPush connector library to Companion (one dependency, a receiver, an endpoint registration sent to the host). Self-hosted, no Google. Receiving a push lets us **post a notification** (allowed from the background); the microphone starts on Answer (allowed). |
| **FCM** | Yes (most reliable on Samsung) | Service and Gradle wiring exist, no host sender, no token registration, no `firebase-client.json` | Needs a Firebase project, a service account on the host, token registration at pairing, and data privacy review (metadata passes through Google). Use *high-priority data messages* and verify the delivered priority (`RemoteMessage.getPriority()`), since the system can downgrade them. |

**Recommended path:** lane first, then **ntfy with UnifiedPush** as the self-hosted killed-app path; keep **FCM** as an optional second transport behind the same `CallPush` interface if you later want maximum reliability. The push carries **only an invitation id and type**, never the reason text; the phone then fetches the invitation over authenticated HTTP (as the earlier plan specifies). This also means a forged or stale push cannot ring: the phone only rings for invitations the host confirms as *live and addressed to this device*.

Be honest about reliability: on One UI, background restrictions can still delay or drop pushes; the call design treats a missed ring as a normal outcome (Section 4.6).

### 4.3 Host side: invitations and the tool

**Invitation record** (host-authoritative, persisted next to `companion-devices.json`):

```
id, created_at, expires_at, device_id, profile, agent (display), session_id (target conversation),
reason (<=140 chars), context (<=1000 chars, handed to the voice session), urgency (normal|urgent),
state: queued -> delivered -> ringing -> answered | declined | missed | expired | cancelled | failed | busy | blocked
```

**Plugin tool** (not part of the Hands/`mobile_*` control family; it is a notification-class action): `companion_call_me(reason, urgency="normal", expires_in=45, context="")` returns `{ok, invitation_id, state}`; `companion_call_status(invitation_id)` returns the state; the agent sees outcomes and **cannot** retry inside the cooldown.

**Routes** (relay; same auth model as other `/companion/*` routes: loopback for the tool, `Authorization: Companion <device_id>:<credential>` for the phone):
`POST /companion/calls/invite` (tool, loopback only) · `GET /companion/calls/{id}` (phone fetches details) · `POST /companion/calls/{id}/state` (phone reports ringing/answered/declined/missed) · `GET /companion/calls/history` (app history) · `POST /companion/calls/policy` (phone writes consent). Capabilities advertised in relay health (`incoming_calls_v1`) so an old phone or old host degrades cleanly.

**Guards (all enforced on the host, none bypassable by the agent):**

1. **Consent lives on the phone and is off by default.** Only the phone can change it (`POST /policy`, device-authenticated). The tool cannot. Policy: master switch, per-agent allowlist, quiet hours, daily and hourly caps.
2. **Defaults:** at most 3 rings per hour and 10 per day per device; cooldown of 10 minutes after a decline or miss; after **2 consecutive unanswered** invitations from an agent, that agent is **auto-paused for 24 hours** until you re-enable it.
3. **One active ring at a time** (a second invitation is queued or refused as `busy`); no ring while the phone reports an active call (`busy`).
4. **Quiet hours** (default 22:00 to 08:00, editable) and Do Not Disturb are respected: the host skips ringing and records `blocked: quiet_hours`; the phone additionally never bypasses DND.
5. **Max call length** is enforced on the phone (default 20 minutes, extendable by tapping), and the invitation's `expires_in` is capped at 120 s.
6. **Trusted triggers only.** The tool refuses during a room turn (same mechanism as `_room_guard`, `tools.py:393-418`), during a scheduled or webhook-triggered run unless that schedule was created by you with "may call me" enabled, and when the turn's context contains injected notification content. Honest limit: the plugin cannot prove a model's decision was not influenced by text it read, so the **real** protections are items 1 to 5, the fact that a ring grants **no authority** (answering never approves a pending action, arms Hands or reveals the full UI), and the rate limits that bound the worst case to a few spurious rings per day.
7. **Displayed text is untrusted:** `reason` is length-capped, control characters stripped, rendered as plain text with the agent's name ("coder: …"), never as an action.
8. **Audit and kill switch:** every invitation (agent, profile, reason, time, outcome, guard that blocked it) is appended to an audit log, shown in the app under Settings > Incoming calls > History. Kill switches: the master switch on the phone, and a host command that sets the host-side global off flag.
9. **Deploy rule:** the plugin, its skill/`_prompt()` text and the app ship together to lab and raj (AGENTS.md rule); an old app against a new plugin simply never receives invitations.

### 4.4 Phone side

Components (all new, in the app module, kept out of `VoiceCallService`'s gesture-only path):

- **`CallInviteReceiver`** (push or lane event) → fetches the invitation → validates: live, addressed to this device, consent on, quiet hours, not mid-call, local rate limit, not already answered elsewhere. Anything else is dropped silently (and reported as `blocked`).
- **Notification channel `incoming_calls`** (importance high, `CATEGORY_CALL`, ringtone and vibration of the system default ring, user-adjustable in system settings). Notification built with `Notification.CallStyle.forIncomingCall` (caller = agent name and identity avatar, text = the reason), Answer and Decline actions, full-screen intent when `canUseFullScreenIntent()` is true.
- **`IncomingCallActivity`** (shows over the lock screen with `setShowWhenLocked`/`setTurnScreenOn`): large agent avatar in its identity tint, "coder is calling", the reason, Answer / Decline, a countdown to the expiry. It does **not** unlock the rest of the app; the app lock still applies to everything else.
- **Answer** is a `PendingIntent.getActivity` to `IncomingCallActivity` with `answer=true` (a visible activity, so the microphone service may start; avoid broadcast-receiver "trampolines"). It then starts the **existing `VoiceSessionController`/`VoiceCallService` flow** through a new nonce-bound entry for "answer an invitation", pinned to the invitation's host, profile and session. `RECORD_AUDIO` must already be granted; if not, the call screen asks first (the ring was already shown, so the permission is requested at onboarding, not at ring time).
- **Context handoff after answer:** the host adds the `reason` as a visible assistant message in the target session before ringing, and on answer the phone submits the first turn through the existing submission path with `surface=voice` and `voice_context: {call: "agent_initiated", reason}`; the plugin's `_prompt()` voice instructions tell the agent to open with a short natural greeting that references the reason. (This is also where the natural-voice style work belongs; coordinate with the voice-conversation analysis.)
- **Decline** reports `declined` and silences; **expiry** (host or local timer, whichever first) cancels the notification and shows a "Missed call from coder" notification with Call back (which just opens a normal chat/voice for that agent).
- **Mid-call or locked:** mid-call, no ring (state `busy`); optionally a quiet in-call banner "coder wants to talk" for a later version. Locked: the full-screen call screen only if allowed; otherwise the heads-up notification with Answer.
- **Settings > Incoming calls** replaces the "Coming later" row: master switch; per-agent switches (agents appear after their first invitation or from the profile list); quiet hours; "Full-screen calls: allowed / Allow" status with a deep link; a **Test call** button (the host rings you once; invaluable for verification); History.

### 4.5 Phase 2: Core-Telecom owner (optional)

Register with `CallsManager`, add the incoming call with `CallAttributesCompat` (`DIRECTION_INCOMING`), host `CallsManager` in a foreground service of types `phoneCall|microphone`, map Answer/Reject/Disconnect/Mute/endpoint changes to the voice controller, and switch the router to `TelecomRouter`. Gains: Bluetooth answer buttons, car and wearable integration, system call UI and audio focus. Costs: `MANAGE_OWN_CALLS` and `FOREGROUND_SERVICE_PHONE_CALL`, restructuring `VoiceCallService`, a second routing implementation to keep in sync, and Samsung-specific testing. About 3 to 4 days after Phase 1 is accepted. Not recommended before then.

### 4.6 Ring lifecycle and failure handling

`queued` (host) → `delivered` (push/lane accepted) → `ringing` (phone confirms) → `answered` or `declined` or `missed`/`expired`. The host owns the truth and every transition is idempotent (the phone may report twice). Rules: a push for an invitation that is expired, answered or cancelled **never rings**; "answered on another device" cancels the ring (multi-device arbitration: first answer wins); the agent learns the outcome from `companion_call_status` and a short note in the session; there is **no automatic retry**, and the cooldown in 4.3 blocks the agent from ringing again right away. If the push never arrives, the invitation expires on the host and the agent sees `expired` (not "failed", so it does not escalate).

### 4.7 Work packages (Part B, Phase 1)

| WP | Scope | Owner / files | Depends on | Est. |
| --- | --- | --- | --- | --- |
| B0 | Decisions (Section 6) and a short protocol spec in `docs/protocol/calls.md` | docs | Nyx | 0.5 d |
| B1 | Host: invitation store, state machine, tool + status tool, guards, routes, audit log, capability flag, Python tests (incl. every guard, rate limits, expiry, idempotency, authz) | `hermes-plugin/{calls.py,tools.py,relay.py,schemas.py,__init__.py}`, skill + `_prompt()` | B0 | 2 d |
| B2 | App core: policy sync, invitation fetch/validate, state reporting, local limits, history, `incoming_calls` channel, CallStyle notification, `IncomingCallActivity`, Answer → voice session pinned to the invitation, expiry/missed handling | app: new `calls/*`, `VoiceCallService.kt` (new gated entry), `MainActivity.kt`, manifest (`USE_FULL_SCREEN_INTENT`) | B0, A1 (route chip works in an answered call) | 3 d |
| B3 | Settings > Incoming calls screen (master, agents, quiet hours, full-screen status, test call, history), renders, copy | app: `settings/*` | B2 | 1 d |
| B4 | Delivery: invite event on the device lane; per-device ntfy topic provisioned at pairing and a `CallPush` interface; UnifiedPush receiver and registration | host `pairing.py`/`relay.py`; app `SyncManager`, new `push/*` | B1, B2 | 2 d (FCM adds 2 d) |
| B5 | Acceptance on the S22: ring on a locked screen, app killed, Doze, full-screen allowed/denied, decline, miss, expiry, busy, answer from the shade, headset answer path, test call | you + me | B1–B4, A4 | 1 d |
| B6 (optional) | Phase 2 Core-Telecom owner | app | B5 | 3–4 d |

Total Phase 1 about **9 to 10 days** of work, **4 to 6 days elapsed** with host and app packages in parallel.

## 5. Acceptance and what cannot be tested without hardware

Automated: every guard (consent off by default, caps, cooldown, auto-pause, quiet hours, one active ring, room-turn and cron refusal, size/sanitising of `reason`), expiry and idempotent state transitions, authz (a device cannot read another device's invitations), notification builder contents, the Answer path starting the voice flow for the pinned session, locked-screen intent flags, router and route-chip behaviour.

Needs the S22 and a real ring: lock-screen full-screen behaviour on One UI; notification priority with the app killed and with Samsung's sleeping-apps setting on; push latency over Tailscale/ntfy; whether `canUseFullScreenIntent()` is true for a sideloaded build; microphone start from the Answer tap on Android 16; Bluetooth headset behaviour for answer and routing; DND behaviour; the first-ring experience when `RECORD_AUDIO` is already granted vs not.

## 6. Risks

- **Spurious or unwanted rings** (prompt injection, a runaway agent): bounded by consent, caps, cooldown, auto-pause, quiet hours and the audit log; no authority is granted by answering.
- **Delivery reliability** on Samsung with a killed app: UnifiedPush or FCM improves it, nothing guarantees it; design treats misses as normal.
- **Full-screen intent not granted:** degrades to a heads-up notification; onboarding must make the state visible.
- **Two routing owners** if Phase 2 lands: mitigated by the router abstraction; never call `setCommunicationDevice` inside a Telecom call.
- **Mid-call route changes** can cause echo or a transcript glitch: mitigated by proactive recorder rebuild and a short output pause; verify with real buds.
- **Privacy:** a push provider sees only an invitation id; the reason text is fetched over the authenticated host connection; FCM would add Google as a metadata processor.
- **Dependencies on other work:** the voice-conversation quality work decides the call's first line and tone; do not build B2's greeting logic before that analysis lands.

## 7. Decisions for Nyx

1. **Call style:** CallStyle notification now (recommended) and Telecom later, or Telecom from the start?
2. **Delivery:** device lane + ntfy/UnifiedPush (self-hosted, recommended), or also FCM (needs a Firebase project and a host service account)? If ntfy, which server: the public ntfy.sh or your own?
3. **Consent defaults:** off by default with per-agent opt-in (recommended). Caps: 3 per hour, 10 per day, 10-minute cooldown, 24-hour auto-pause after 2 misses. Acceptable, or different numbers?
4. **Quiet hours:** 22:00 to 08:00 default, and never bypass Do Not Disturb (recommended)?
5. **Who may trigger a call:** only agents answering you in your own chats, plus schedules you mark "may call me"; never rooms, notification content or untrusted triggers (recommended)?
6. **Ring length:** 45 seconds, and max call length 20 minutes?
7. **Audio default with no headset:** Speaker (today's behaviour, recommended) or Earpiece?
8. **Bluetooth permission:** OK to ask for "Nearby devices" the first time a Bluetooth headset is present at call start?
9. **Naming:** `companion_call_me` is proposed so it isn't confused with the planned `mobile_call_*` phone-call tools. OK?

## Sources

- [Audio routing API updates in Android 14 for VoIP apps](https://developer.android.com/develop/connectivity/telecom/voip-app/api-updates)
- [BLE Audio and AudioManager](https://developer.android.com/develop/connectivity/bluetooth/ble-audio/audio-manager)
- [Audio managed SCO re-architecture (AOSP)](https://source.android.com/docs/core/audio/sco-audio-mgmt)
- [Core-Telecom](https://developer.android.com/develop/connectivity/telecom/voip-app/telecom) and [self-managed calling](https://developer.android.com/develop/connectivity/telecom/selfManaged)
- [Restrictions on starting foreground services from the background](https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start)
- [Foreground service types](https://developer.android.com/develop/background-work/services/fgs/service-types)
- [Full-screen intent limits (AOSP)](https://source.android.com/docs/core/permissions/fsi-limits) and [Google Play: foreground service and full-screen intent requirements](https://support.google.com/googleplay/android-developer/answer/13392821)
- In-repo: `docs/reviews/2026-10-13-conduit-feature-and-architecture-review.md` (lines 55 and 260-300), `docs/reviews/2026-10-13-phased-implementation-status.md`, `docs/design/gateway-integration-audit.md` (line 93), `docs/protocol/background-connection.md`, `docs/PLAN.md` (line 769).
