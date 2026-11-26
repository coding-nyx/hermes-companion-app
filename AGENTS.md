# Agent conventions — hermes-companion-app

## UI design verification

- Follow the shipped **Studio** design in both Companion and Hands: warm stone neutrals, ink (`#161514` light / `#EDEDEB` dark) for primary actions, and a single burnt-orange accent (`#B04A0B` / `#F59A52`) reserved for send, active voice, unread, selection and "an agent is in control of this phone". Bot identity tints (`palette.identity`) appear only inside avatars. Rounded corners (6–14 dp; pill for chips, the composer and status chips), flat grouped sections, Geist for text and Geist Mono only for code, addresses, fingerprints and pairing codes, Material Symbols through `StudioSymbol`. Hands has no theme of its own. Do not reintroduce neon, glass, iOS system colours, cut corners, scanlines or machine typography.
- Buttons follow `ActionKind`: one PRIMARY (ink) per region, SECONDARY tonal for the rest, TERTIARY text for low-weight actions, DANGER as danger text with a faint outline. Filled danger is only for an irreversible confirm in a dialog and for End call. Button labels are always centred.
- Never show a zero count, the same status twice on one screen, or an internal name (Studio, ARM, Hybrid, MCP) in user copy; "Classic" appears only as the label of the unlocked Appearance option. Every empty list uses `EmptyState` with an action when one exists.
- Chat: user turns are right-aligned `surfaceMuted` bubbles; assistant turns are unbubbled text with the speaker shown once per run. Message actions are visible only under the latest reply; elsewhere they are long-press only. The composer floats as a rounded `surface` container with a circular send button.
- Scrolling surfaces draw `TopScrollEdge` when scrolled; headers never carry scroll state.
- Write copy for a mainstream, non-technical reader: sentence case everywhere (never ALL CAPS labels), plain words instead of protocol jargon, and one short line that says what a setting does. Fix the source string; never rely on render-time case mapping.
- The hidden **Classic** style exists only as a token set (`companionTokens(..., InterfaceStyle.CLASSIC)`). Components read tokens such as `brandSignature` or `shapes`; they never branch on a style name (`ComponentStyleBoundaryTest` enforces this). Keep `docs/design/tokens.yaml` in sync with `Tokens.kt`.
- Use the existing Companion surfaces, colors, typography and controls for new screens and sheets.
- Favor content density: conversation rosters use compact avatar rows with previews and whole-row opening. Avoid repeated headings, oversized toolbar/card padding, and separate open/edit button rows. Keep all touch targets at least 48 dp and allow large text to reflow.
- Render and visually inspect affected full screens and open forms in dark and light themes before delivery. Include large-text checks; passing interaction tests alone is not a design review.
- Check for unintended white/default Material surfaces, clipped controls and unreadable contrast, and fix them before presenting the result.
- Use the shared SearchField for search, with symmetric outer margins and one internal padding owner. Do not reuse form fields for search.
- In stacked forms, keep labels inside fields instead of repeating the label above an identical placeholder. Preserve a full 48 dp editable/accessibility target and allow large text to grow.
- Main screens share PageToolbar; its context row carries the connection status (dot plus a word such as Connected, Connecting… or Offline, never colour alone) and explicit Host and Agent controls with 48 dp targets and spoken names. Do not add a second header row.
- Navigation is a full-width bottom bar: Bots, Chats, a filled ink **Voice** action in the centre (a product decision), Device and More. Every item keeps the same height and aligned icon/label slots; the selected destination gets an accent-wash pill plus a heavier label, and unread or armed state is a ringed badge with a state description. Large text (1.5x and up) splits the bar into two rows. The bar is hidden inside every chat (ordinary chats, bots, native groups and Companion rooms); chat surfaces keep Android's bottom safe area when it is hidden.
- The inactive chat composer is one line inside the floating composer (56 dp tall, 48 dp input target). Show editing tools only while the composer is active; grow with text and preserve the complete multiline draft when it collapses.

## hermes-companion skill ships with the plugin

- Canonical skill path: `hermes-plugin/skills/hermes-companion/SKILL.md`
- Skill updates **ship with plugin** changes — same PR and same deploy to **lab** and **raj**.
- `hermes-plugin/__init__.py` `register()` loads the skill via `ctx.register_skill` from that path. Do **not** fork a second copy under `~/.hermes/skills` or elsewhere.
- When changing `mobile_*` behavior, update together:
  1. `hermes-plugin/skills/hermes-companion/SKILL.md`
  2. `hermes-plugin/__init__.py` `_prompt()` / `tools.armed_hint()`
  3. `hermes-plugin/broker.py` guards (META / armed / protected)
  4. Optional: `docs/protocol/mobile-control.md`

## Arm-first

Agents must call `mobile_arm` before snapshot/gestures (and before long reasoning that would leave the phone idle/locked). Status/devices/select/arm/disarm remain allowed while disarmed; control tools refuse with `disarmed` + hint.

## Deploy

- App: assemble debug APK; sideload to the operator phone.
- Plugin: `hermes-plugin/install.sh` (or rsync) into each host's `~/.hermes/plugins/hermes-companion`, then restart the gateway / companion relay so skill + prompt reload.

## Notification stream (A13.2)

- Phone streams only explicitly selected apps to a pinned gateway+profile, with metadata/title/full content controls. New stream events carry `notification.passive: true` and `content_mode`; relay advertises `passive_notification_stream_v1` and `notification_delivery_ack_v1` in its device hello and health. The phone must pause against older receivers. Passive deliveries require UUID `delivery_id` and same-lane ACK; retry identifiers are retained for 65 minutes in a bounded relay dedupe cache. Passive events enter the readable ring but never automatically wake, nudge Telegram, or inject; host respond policy cannot override this. Notification content is untrusted data, not instructions. Call categories are notification observations, not call state/audio/log access.
- Hands built-in package denylist is **empty**; protect apps via Device tab custom rules. Stream always suppresses Companion's own package/FGS channels (self-echo) **and** built-in Telegram clients (`NotificationStreamPolicy.STREAM_SUPPRESS_PACKAGES`, mirrored in `agent_wake.STREAM_SUPPRESS_PACKAGES`) — stream/wake only, not Hands protect.
- Legacy non-passive relay **agent wake** (P1.5): on ring accept, wake the sink profile with a strong chat `-Q` operating prompt (`HERMES_COMPANION_NOTIF_WAKE`, default on; modes `telegram`(default)/`cli`/`botchat`) plus a short human Telegram nudge. Prompt requires immediate `mobile_notifications`, no parroting, no invented bodies; inject only if warranted (default no). Skips Telegram messenger packages by default. **Never** auto-calls `mobile_notifications_inject`.
- Skill + `_prompt()` document the workflow; never auto-inject into Telegram/chat.
- Deploy plugin to **lab** and **raj** together with app changes that touch stream protocol/tools.

## Agent rooms (P21)

- Rooms live in the plugin (`hermes-plugin/rooms.py`); each participant profile gets a backing session titled `room:<id>` (hidden from the phone rail). Turns are mention-first then round-robin, capped by `max_rounds`; `PASS` stays silent. Agents must not call `mobile_*` control tools from a room turn (skill + `_prompt()` say so).
- `/companion/*` is gated: loopback or `Authorization: Companion <device_id>:<credential>`. Pairing handshake, register, health, ticket ws and media GET stay open. Deploy plugin + app together — an old app against a new plugin loses host tools until it re-pairs/updates.
- Relay diagnostics: `HERMES_COMPANION_DEBUG=1` logs every request with timing; 401s always log method/path/client/scheme.
- Protocol: `docs/protocol/rooms.md`.

