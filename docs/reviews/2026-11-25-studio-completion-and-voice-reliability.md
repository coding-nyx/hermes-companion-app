# Studio completion, voice reliability and chat parity — 2026-11-25

Branch `builder/companion-studio`. Phone Companion only; Hands, Desk and the plugin are unchanged.

## Voice (root causes and fixes)

| Symptom | Root cause | Fix |
| --- | --- | --- |
| Speech not detected | Fixed 600 RMS gate; floor adapted on every sub-threshold frame, so soft speech raised its own threshold; strictly consecutive onset frames reset on every syllable dip | 1.5 s minimum-statistics floor, 120-in-240 ms onset window, absolute minimum 300 |
| Sentences split mid-way | One threshold for start and continue | Lower continue threshold relative to floor, room median and the utterance's own level |
| Two-minute noise uploads, hallucinated prompts | Steady noise above 600 was always "speech" | Floor learns steady noise; median-based endings; 4 s no-dip guard; 30 s cap |
| Reply vanished after a cough | Any onset suppressed the pending reply permanently | Onset only ducks; barge-in commits when STT returns words; echo of the reply is ignored |
| Spoken reply cut off after tool calls | Final text was only the last segment, so reconcile stopped playback | Final joins every segment; a revised final never stops audio |
| Call ended randomly | STT/TTS/agent errors, notification ducking, headset unplug, queue overflow all ended the call; timeouts silently killed the turn loop | Per-turn notices, STT retry, ducking tolerated, drop-oldest queue, explicit timeout handling, approval-aware watchdog |
| First words clipped | 200 ms record buffer and awaited main-thread hops in the capture loop | 1 s buffer, posted callbacks, silencing checks every 500 ms, dead-recorder rebuild |
| "Is it hearing me?" | Static waveform, no captions in host mode | Live level meter, "Hearing you…", captions of what was heard and replied, turn notices |

Details: `docs/protocol/voice.md` § Hermes speech.

## Design (Studio finishing pass)

Plain-language, sentence-case copy across Device, Hosts, Settings, Rooms, Coding agents, Review and system notifications; first-run Connect explains the address; header shows Connected / Connecting… / Offline with Host and Agent chips; empty states have actions; nav has a selected pill and labelled badges; app lock has a primary Unlock; markdown-free previews; launcher icon in Studio colours. `AGENTS.md` now describes Studio.

## Functionality added

- Message actions: Copy, Select text, Share, Edit and resend, Regenerate (long-press or More); visible Regenerate on the latest answer; draft preserved across edits; visible links.
- Studio workspace: New chat with an existing bot, rename / pin / delete chats, turns keep running after leaving a chat, correct segment and tool ordering.
- Share text from other apps into the open chat draft.

## Verification

- Unit and Robolectric suites green across app, core-voice, feature-chat, feature-threads, feature-device, core-design, core-backend, data-remote and domain. New goldens reviewed in light, dark and 1.5× text.
- Emulator: install, launch, roster, voice call start/listen/end, microphone release. No crashes.
- **Not yet done — S22 acceptance (required before release):** the emulator has no usable microphone, so spoken detection, barge-in and echo have not been exercised on hardware.

## S22 design review (2026-11-25, live host)

Installed on the S22 (SM-S901E) and walked Bots, Chats, a conversation, Device, More, Appearance and the voice dock in dark, light and 1.3× text. Fixed in `0d6a524`: scheduled runs hidden by default in Chats, Bots on the shared header without repeated host labels, one-line chat titles, an Agent icon instead of a text button, the model name on the composer chip, a muted Send when empty, a regrouped More sheet, aligned group rows, plain Hands wording, a status-bar band on full-screen dialogs, and "New chat" for untitled sessions. A short voice call on the S22 started in 1.1 s, detected two ambient sounds, transcribed them as empty in under 0.2 s, sent nothing, and released the microphone on End.

## S22 acceptance checklist

- [ ] Quiet room: normal and soft speech start a turn; a 900 ms pause ends it; no split sentences.
- [ ] Fan / TV / café noise: no phantom turns; speech over the noise still works.
- [ ] Speakerphone: Hermes' own voice never becomes a prompt; "no, stop" interrupts.
- [ ] Cough or tap during a reply: the reply dips and resumes at full volume.
- [ ] Reply with a tool call is spoken to the end.
- [ ] Approval mid-turn: the reply after approving is spoken.
- [ ] Notification sound and navigation prompt during a call: call continues.
- [ ] Wired and Bluetooth headset plug/unplug mid-call: call continues.
- [ ] Host STT down: notice shown, call continues, next turn works.
- [ ] Message actions, regenerate, Studio chat rename/pin/delete, share-to-Companion.
- [ ] Light, dark, 1.5× text, TalkBack pass on the main tabs.
