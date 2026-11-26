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
