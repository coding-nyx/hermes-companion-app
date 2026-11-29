# Release revamp: Companion and Hands — 2026-11-26

Branch `builder/release-revamp`. Spec: `docs/design/release-revamp.md`. Mockup: `docs/design/release-revamp-mockup.html`.

## Why

A full design review on 2026-11-26 judged both apps not ready to share, despite passing the Studio checklist: Hands used its own iOS-style theme and a cyberpunk icon, and Companion read as a grey wireframe (identical letter avatars, outlined send, full-width user bands, empty tabs, zero counts, leaked internal names).

## What shipped

| Work package | Scope |
| --- | --- |
| WP-H0 | Hands on core-design Studio tokens (Geist, stone, ink, one accent); adaptive Hands icon paired with Companion's; status shown once; light renders fixed |
| WP-DS | `ActionKind` (primary, secondary, tertiary, danger, danger-confirm), identity tints (bots 0–6, stone for groups), `IdentityAvatar`, `EmptyState`, `SegmentedControl`, `FilterChipRow`, `StatusChip`, `TopScrollEdge`, `HeaderContext`; AGENTS.md rules |
| WP-C1 | Chat: right-aligned user bubbles, speaker runs, actions only under the latest reply (long-press elsewhere, including read aloud), one-line tool rows, floating composer with a circular send; one-row room bar with full names; voice call screen with a level orb and round controls |
| WP-C2 | Shared header with status word and host/agent chips; tinted roster rows with a structured-output preview rule; filter chips without zero counts; empty states with actions; Device, More (three groups, "Agent profiles" folded into the agent chip), Connect (segmented runtime picker, labels inside fields); chat headers |
| WP-H | Every Hands screen: one status chip (safety first), sticky one-row tabs, a single Access list, remote access as a switch, approved agents with avatars, Remove all behind a confirm, pairing sheet without nested boxes |

Safety fixes found during review: Hands no longer hides who is in control during private entry, discloses that starting the service turns on remote access, accepts a pairing code typed with spaces (wrong codes still count), and no longer denies a pending pairing request on a scrim tap or Back.

## Verification

- Every work package was reviewed by an independent code reviewer before merge; no blockers remained.
- Unit and Robolectric suites green on the merged branch: app, domain, core-backend, core-design, feature-chat, feature-threads, feature-device, feature-desk, desk-app, hands-app. androidTest sources compile for app, hands-app and desk-app.
- Renders inspected in light, dark, 1.5× and 2.0× text for every changed screen.
- Emulator (integrated build, live host): Bots, Chats, chat, Device, More and every Hands tab in light and dark, 1.5× text, and the launcher icon pair.

## Not yet done — S22 acceptance (required before release)

- [ ] Both apps installed from this branch; icons read as a pair on the Samsung launcher, including themed icons.
- [ ] Light, dark and 1.5× walk of Bots, Chats, a chat, a room, Device, More, Connect.
- [ ] Voice call: orb reacts to speech, captions, Mute / Speaker / End.
- [ ] Hands: start service, pair an agent (code typed with a space), Allow and Deny, agent in control, Stop control, private entry, Remove all (cancel and confirm), permission Allow rows.
- [ ] TalkBack pass on the main tabs, Hands tabs ("tab 2 of 4") and the chat composer.

Follow-ups are listed in the spec, §10.

## Round 2 and handoff (2026-11-26, end of session)

After installing on the S22 the user reported that Companion's icons and layout were still wrong (the S22 shows the **classic shell**, which round 1 rendered too little) and that voice recognition was poor. Lab only ever transcribed with faster-whisper `base`; the user decided STT moves onto the phone (see `docs/design/on-device-stt.md`). The user approved the cream launcher pair and pull-to-refresh.

| Branch | Worktree | State |
| --- | --- | --- |
| `builder/release-revamp` | `../hca-wt-revamp` | Integration. Round 1 + round-2 spec + STT research + Speech lab (WP-S0, debug only) merged; suites green |
| `revamp/r2-icons` | `../hca-wt-r2i` | **Merged** (`e1d781c`): weight-400 vector symbols, cream launcher pair, app status-bar silhouettes for Companion and Hands, review fixes done; suites, lint and builds green |
| `revamp/r2-shell` | `../hca-wt-r2s` | **Merged** (`ddd6880`/`ffda940`): classic-shell fixes with review fixes (room delete confirm, Device lane status, ThreadTime 24h/zone, Console +, failed refresh keeps list, Edit bot in chat menu); shared goldens re-recorded |
| `revamp/stt-ondevice` | `../hca-wt-stt2` | **Merged** (`0757b37`, `5ebe279`): on-device Parakeet transcription for calls and dictation (default "On this phone"), model download, ABI gate, no host STT in the default mode; two independent reviews, all blockers fixed. Release APK 88.7 MB |

### Next steps, in order

1. Finish the R2-ICON WIP and merge it; then re-run the R2-SHELL review, fix, and merge. Both re-recorded overlapping goldens (`chat-list-*`, `studio-header-*`, `appearance-*`, `device-*`), so re-record on the merged branch and inspect.
2. ~~Fix the pre-existing `:app:lintDebug` errors~~ done (`cd6388f`: VIBRATE declared, permission-removal rules ignored).
3. Install on the S22 (`-PhermesDeviceAbi=arm64-v8a`): check the launcher and themed icons, the classic shell in light, dark and 1.5×, and the status-bar icons.
4. The user records the 40 Speech lab utterances (More › Settings › Developer › Speech lab; steps in `docs/design/on-device-stt-probe.md`) and exports the zip. Go/no-go for Parakeet, then WP-S1–S4.
5. After the S22 pass, merge into `builder/companion-studio` and remove the temporary worktrees (`git worktree list`).

## 2026-11-27 update

- Lab no longer runs speech models: its Whisper models were purged and `stt.enabled: false` is set for the default, ash, coder and knight profiles (backups `config.yaml.bak-before-stt-off-20261127`). The three `s22-*` profiles have no config and still read as enabled. Telegram voice notes are therefore not transcribed.
- `builder/release-revamp` at `5ebe279`+ passes every unit suite, lint, debug and release builds and the androidTest compile. **Not yet on the S22** (wireless debugging dropped; reconnect with `adb connect <ip:port>`; never kill the adb server).
- S22 checks still owed: launcher and themed icons, classic shell in light/dark/1.5×, status-bar icons, TalkBack Refresh action, then the speech model download on Wi-Fi, call latency/memory/heat, accuracy on Nyx's voice, dictation, and the **release** build (R8). The Speech lab (More › Settings › Developer) records and benchmarks.
- After the S22 pass: merge `builder/release-revamp` into `builder/companion-studio` and remove the worktrees (`git worktree list`).

## 2026-11-27 evening: features added since the S22 install at 13:51

All merged into `builder/release-revamp` (tip `1773215`), each reviewed independently; the full unit suites, lint, debug and release builds and the androidTest compile pass. **Not yet on the S22 and not pushed** (wireless debugging was off; 29 commits ahead of origin).

- **Voice safe-area fix** applied to the revamped voice screen (same fix as `e689f17` on `builder/companion-studio`; merging that branch will now conflict only trivially).
- **Delete schedule** (confirm dialog, host-aware failures; 404 resolved by re-reading the list).
- **Session fence:** deleting, renaming, pinning and archiving chats failed with 409 `client_upgrade_required` because the host (Hermes 0.22.5) requires `request_id` + `expected_revision` (+ `expected_generation`) from `GET /api/sessions/{id}/mutation-snapshot`. The app now sends the fence, retries once on a stale revision, replays uncertain writes idempotently, and falls back unfenced only on hosts without the snapshot route. **Needs a live check on a throwaway chat** (integer generation, busy-after-interrupt timing, exact stale wording).
- **Hermes update in Companion:** Software section on the host screen (confirm, second tap when busy, receipt-based result, post-update probe, badge). The result is decided only by the receipt for OUR action id; `exit_code` never overrides a success/partial outcome (partial exits 1). **Needs live acceptance (U5)** on a throwaway host; lab has `pre_update_backup: false`.
- Flaky `OnDeviceTranscriberTest` fixed (waits for the asynchronous release).

Worktrees: only the main checkout (`builder/companion-studio`, `e689f17`, not merged with release-revamp) and `../hca-wt-revamp`. Four old `worktree/*` branches (unmerged commits from 20 Nov) were left untouched.

Next: S22 install + checklist, live session-delete and update acceptance with Nyx present, the UI review Nyx asked for (layout breakages and design problems, from real S22 screenshots, classic shell first), then merge into `builder/companion-studio` and push.

## 2026-11-29: layout, audio routing and Hands link merged

All three merged into `builder/release-revamp` (tip `c77b3ff`) after the full suites, lint, debug and release builds, androidTest compile and the plugin and mock tests passed. Local only; origin is at `aa40bc6`.

- **Layout and insets:** a shared inset harness found 21 bottom sheets under the status bar at 2x text, backend headers under the notch, the Hands pairing dialog under the nav bar and the deep-link prompt; all fixed. A new test (`sheetsUseTheSharedWrapper`) requires every sheet to use `CompanionSheet`, which also caught the audio route picker.
- **Audio routing:** headset and Bluetooth auto-select, call speaker default, earpiece by hand, 1.2 s removal hysteresis, route picker, stop never skipped, mic follows the first confirmed route, echo guard while a route settles.
- **Hands link (Companion side):** typed link errors, `unknown` control state (armed still sent false), capability parity 91 to 144, protocol negotiation, `/v1/events` stream with poll fallback. Hands-side hardening and the unattended re-arm default are still open (see `docs/design/hands-link-backlog.md`).
- Hands `HandsHttpTransferBoundsTest` now tolerates the early-rejection connection reset the server can produce.

Still open: voice conversation app side (A1 to A7, in review queue), host-side voice fixes (ash TTS provider, SOUL.md spoken section, `auxiliary.voice_chat`), calls feature, S22 install and UI review.

## 2026-11-29 evening: Hands hardening, calls and voice conversation merged

Tip `8a50b07`, local only (origin still `aa40bc6`). Every merge passed the full gate (all unit suites, lint, debug and release builds of both apps, androidTest compile, plugin, mock and hands-mcp tests) and had independent reviews whose blockers were fixed first.

- **Hands hardening:** revoke on disconnect and one client per package; https-only webhooks (plain http only to loopback, LAN, Tailscale) with owner approval per destination and encrypted secrets; token-only `/v1/events` with redacted notification text and scheduler args; protected-package guard for launch, open_app and install/uninstall (`device.shell.exec` cannot be filtered, documented); caller badge. Not done: port-squatting challenge, sherpa-onnx version alignment, transcripts decision (HL4), stale `hands` repo decision.
- **Calls (B0-B4):** `companion_call_me` host tool, invitation store and guards, CallStyle notification and full-screen call screen, Settings > Incoming calls, UnifiedPush/ntfy delivery. **B5 device acceptance not done.** Needs: whether Hermes passes a `cron_<job>_<ts>` session id for scheduled runs (otherwise scheduled calls are refused), One UI full-screen ringing and locked-screen Answer, push with the app killed against a real ntfy server, app-lock gate, Keystore-backed EncryptedSharedPreferences, Bluetooth prompt, headset route.
- **Voice conversation (A1-A7):** `voice_turn`, whole-call phone-voice fallback, prebuffered playback with timing logs (`VoiceTiming`), adaptive end-of-speech and hold-and-merge, speech text cleaning, soft thinking cue. Targets to measure on the S22: end of speech to first audio p50 <= 2.5 s, sentence gaps p50 <= 250 ms, underruns <= 1 per 10 replies.
- **Host (lab):** ash's `SOUL.md` has a "Spoken conversation" section (backup `SOUL.md.bak-before-spoken-20261129`). Still open: ash's TTS provider (xAI returns 403 without a key; Edge would work), optional fast `auxiliary.voice_chat` model.
- Found: standalone plugin `create_session` ids are `sess-{profile}-{epoch ms}`, so two sessions created in the same millisecond collide. Test-only workaround in place; the product fix is open.
- Phone: last install 16:09 (before these three); wireless debugging was off at 19:30, APKs are built and ready.
