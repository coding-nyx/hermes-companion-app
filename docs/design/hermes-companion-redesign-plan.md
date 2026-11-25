# Hermes Companion production UI/UX redesign plan

- **Date:** 2026-11-24 (Asia/Calcutta)
- **Decisions locked:** 2026-11-24 (Asia/Calcutta), from Nyx. See §7.
- **Status:** design and migration plan only. No implementation in this pass.

> **Status update 2026-11-25.** The shipped **Studio** direction supersedes the muted-teal default described below: warm stone neutrals, ink (`#161514` / `#EDEDEB`) for primary actions, a single burnt-orange accent (`#B04A0B` / `#F59A52`) for send, active voice, unread and selection, Geist and Geist Mono, 6–14 dp rounded corners and Material Symbols. Signal Deck stays available only as the hidden Classic token set. Treat the teal palette and the §3 token tables as historical; `Tokens.kt` and `docs/design/tokens.yaml` are the source of truth.
>
> The Studio finishing pass completed:
> - **Copy:** sentence case and plain words across Device, Hosts (gateway), Settings, connection mode, agent rooms, coding agents, code review, system notifications and overlays; day groups (`Today`, `Pinned`) come from the domain; the render-time `studioLabel()` case mapping is removed.
> - **First run:** "Connect to your Hermes" with one sentence explaining the address, an example placeholder, a primary Connect button, a lighter "Try the sample workspace" action and plain-language connection errors.
> - **Header:** status dot plus a word (Connected, Connecting…, Offline) and explicit Host and Agent chips with 48 dp targets in the PageToolbar context row; a single "Switching to {host}…" line.
> - **Empty states:** New chat on an empty chat list (profile display name, not the id), a dashboard link for empty profiles and an explanation of how schedules are created.
> - **Navigation:** accent-wash pill for the selected destination, ringed unread or armed badge with a state description, Material Symbol `smart_toy` for Bots; the filled centre Voice action is kept as a product decision.
> - **App lock:** brand mark, "Unlock Companion" and a primary Unlock button.
> - **Hands:** the Device tab explains how to get Hands when it is not installed.
> - **Conventions:** `AGENTS.md` UI rules now describe Studio rather than the cyberpunk direction.
- **Repo (verified):** `/Users/nyx/Projects/hermes-companion-app` on mini (`77accb02-57c2-4f4a-823a-d8970b129b6f`)
- **Scope of this plan:** the phone Companion app (`:app` + feature modules + `core-design`) only. **Hands and Desk are out of this cut** (see §6.5 Later).
- **Evidence rule:** items marked **verified** were read from current source on 2026-11-24. Items marked **decided** were locked by Nyx. Items marked **guessed** are still recommendations or inferences.

This plan supersedes the *default* visual direction in `docs/design/cyberpunk-redesign.md` (2026-10-20, “Signal Deck”) and the stale `docs/design/tokens.yaml`. Signal Deck is retained only as a hidden **Classic** interface style (§3.9). It does **not** reopen pairing, arm/disarm, delivery, or host-contract behavior. Those contracts stay as implemented.

---

## 1. Current-state audit

### 1.1 Stack (verified)

Native **Android** app, **Kotlin + Jetpack Compose + Material 3**.

| Fact | Value | Source |
| --- | --- | --- |
| Module | Multi-module Gradle project | `settings.gradle.kts`, repo root |
| App ID / package | `app.hermes.companion` (preview flavor `app.hermes.companion.preview`) | `README.md` |
| minSdk / compileSdk | 31 (Android 12) / 35 | `app/build.gradle.kts` |
| Design system | Shared `:core-design` | `core-design/src/main/java/app/hermes/companion/design/` |
| Theme entry | `CompanionTheme` wraps Material 3 `colorScheme` / `typography` / `shapes` | `Theme.kt` |
| Appearance | Follows **system** light/dark. No in-app theme toggle found in `MainActivity.kt` | `Tokens.kt` `CompanionColor.dark` via `Resources.getSystem()`; `MainActivity` applies `CompanionTheme` |
| Related apps in the same repo | Standalone **Hands** (`hands-app`, `app.hermes.hands`) with its own `HandsTheme.kt`; **Desk** tablet app (`desk-app`, Android 16+) | `README.md`, module tree |

This is not SwiftUI, not a web app, and not a first-party Android-framework UI written in Views/XML for the main chrome (Compose throughout the screens audited).

### 1.2 What the app is for (verified)

The phone app is the mobile interface for a self-hosted Hermes Agent. The agent runs on the host (lab); the app talks to the Hermes dashboard (typically port 9119) and, for rooms / Hands / console, an optional companion relay (port 9120).

Device control is explicit and optional: pair the phone, grant permissions, then **Arm**. The bundled plugin exposes `mobile_status`, `mobile_arm`, and `mobile_disarm` (`hermes-plugin/plugin.yaml`). Current Device UI states that **Hands owns** mobile permissions, SMS, files, notifications and screen control; Companion forwards authorized commands (`DeviceScreen.kt`).

Do not treat “Companion directly drives the S22” as the only path: Hands is the control owner in the current UI. Companion still has pairing, arm/disarm affordances, and notification-forwarding setup on the Device tab.

### 1.3 Screens and information architecture (verified)

`MainTab` in `CompanionState.kt`: `THREADS`, `CONSOLE`, `REVIEW`, `REMINDERS`, `PROFILES`, `BOTS`, `GATEWAY`, `DEVICE`.

Compact bottom bar in `AppNavigation.kt` is **not** a 1:1 map of those tabs. It is:

| Position | Visible label | Route |
| --- | --- | --- |
| 1 | Bots | `MainTab.BOTS` |
| 2 | Chats | `MainTab.THREADS` (also selected when a chat or room is open) |
| Center | Voice | Action, not a tab. Tap starts/opens voice; long-press dictates |
| 4 | Device | `MainTab.DEVICE` |
| 5 | More | Sheet |

**More** (`moreDestinations`): Gateways, Code review, Schedules, Coding agents, Agent profiles, plus Settings. This differs from the October 2026 Signal Deck plan, which put **Gateway** in the primary bar and **Bots was not yet a primary tab**. The current bar promotes Bots and buries Gateway.

Shell routing lives in `app/src/main/java/app/hermes/companion/CompanionShell.kt` (~1049 lines). Bottom navigation is hidden while an individual chat is open (`inChat`).

Primary UI surfaces:

| Surface | Path |
| --- | --- |
| Boot | `core-design/.../BootScreen.kt` |
| Connect / sign-in | `feature-connect/.../ConnectScreen.kt` |
| Shell, nav, host/context chrome | `CompanionShell.kt`, `AppNavigation.kt`, `ContextSwitchSheet.kt` |
| Bots workspace | `BotsScreen.kt`, `backend/BackendWorkspaceScreen.kt` |
| Chats list | `feature-threads/.../ThreadsScreen.kt` |
| Chat / rooms / composer | `feature-chat/.../ChatScreen.kt` (~1419 lines), `MarkdownComposer.kt`, `ComposerButton.kt` |
| Voice dock / call | `VoiceDock.kt`, voice package under `app/.../voice/` |
| Device / pair / Hands / arm | `feature-device/.../DeviceScreen.kt` |
| Gateways | `feature-gateway/.../GatewayScreen.kt` |
| Profiles | `feature-profiles/.../ProfilesScreen.kt` |
| Coding agents / console | `console/AgentConsoleScreen.kt`, `ConsoleScreen.kt` |
| Code review | `review/CodeReviewScreen.kt` |
| Schedules | `reminders/RemindersScreen.kt` |
| Settings and session sheets | `settings/*.kt` |
| Biometric lock | `BiometricLockOverlay.kt` |
| Host-switch blocking pane | `Controls.kt` `SwitchingPane` |

### 1.4 Current theme, tokens, and components (verified)

Live tokens are **code**, not the YAML file.

- **Source of truth today:** `core-design/.../Tokens.kt`, `Type.kt`, `Theme.kt`
- **Stale doc:** `docs/design/tokens.yaml` still describes a dark-only, IBM Plex, teal `#00E5C3`, zero-radius, no-elevation system that the running app no longer uses. Treat it as historical.

Current `CompanionColor` (light / dark):

| Role in code | Light | Dark |
| --- | --- | --- |
| `Void` (background) | `#F3F7FF` icy blue-white | `#080D17` ink navy |
| `VoidElevated` (surface) | `#FFFFFF` | `#101A2A` |
| `VoidSurface` | `#E5EEFA` | `#17243A` |
| `CardBorder` / `Line` | `#CCD4E4` | `#2A3A54` |
| `LineStrong` | `#71839F` | `#657D9F` |
| `Text` | `#14253D` | `#EDF6FF` |
| `TextDim` | `#4B5F7C` | `#A9B8CE` |
| `TextMute` | `#556780` | `#91A2BC` |
| `Signal` (primary accent, cyan) | `#00677D` | `#5BE7FF` neon cyan |
| `Accent` (secondary, violet) | `#6744B8` | `#B9A0FF` |
| `SignalDim` / `AccentDim` | `#DDF4FA` / `#EEE8FF` | `#0C2C3B` / `#29233E` |
| `Warn` | `#80520A` | `#FFC46B` |
| `Danger` | `#AA2948` | `#FF899F` |

There is **no dedicated success / ok color**. Status “good” reuses `Signal` (same idea as the old YAML).

Typography (`Type.kt`): `FontFamily.SansSerif` (platform default, typically Roboto). Roles: Display 28/34 Bold, Title 18/24 Medium, Body 16/24, Label 14/20 Medium, Caption 12/18, Mono 13/20. Sizes are in `sp`. Mono is supposed to be reserved for code and exact machine values, but chrome still uses mono and uppercase in several places (`SignalSignature`, `ContextControl` labels, loading rows).

Spacing (`CompanionSpace`): 4 / 8 / 12 / 16 / 24 / 32, page 24, touch **48 dp**, hairline 1 dp. Radii exist (6–24) but are often overridden by **cut corners**.

Motion (`CompanionMotion`): Snap 120 ms, Crossfade 180 ms, Blink 420 ms, Scan 1400 ms. Decorative motion is **opt-in** and always yields to Android animator-duration scale (`Cyberpunk.kt` `CompanionAppearance`). This reduced-motion respect should be kept.

Shapes (`Theme.kt`): Material 3 shapes are `CutCornerShape` at 4 / 6 / 10 / 14 / 18 dp. Buttons, nav, grouped cards, and context chips also use clipped-corner shapes (`ActionButton`, `AppNavigationBar`, `GroupSurface`, `ContextControl`).

Component inventory already in `core-design`: `ActionButton` (PRIMARY / GHOST / DANGER), `SectionHeader`, `KeyValueRow`, `ToggleRow`, `StatusStrip`, `SwitchingPane`, `RobotMark`, `GroupedSection` / `GroupSurface`, `PreferenceRow` / `PreferenceToggle`, `SheetHeading`, `HairlineField`, `SearchField`, `PageToolbar`, `Hairline`, `ProfileGlyph`, `HudDot`, `MachineChip`, `SignalRow`, `SignalSignature`, `ContextControl`, `ProtocolStatus`, `SignalCursor`, `LiveDot`, `WalkingEllipsis`, `Scanline`, `FetchRow`, `FetchPane`, `FetchSkeleton`, `ControlIcon` (custom canvas glyphs).

### 1.5 What makes it feel “personal cyberpunk”

These are stylistic choices, not functional requirements:

1. **Ink-and-neon palette** — navy voids, icy blue light backgrounds, neon cyan `#5BE7FF` plus a second violet accent. The Type.kt / Tokens.kt comments still say “neon signal on ink.”
2. **Cut-corner chrome** — almost every control is a beveled plate, not a rounded Material surface. Spreads through `Theme.kt`, `Controls.kt`, `Grouped.kt`, `Cyberpunk.kt`, `AppNavigation.kt`, and several feature screens (`ChatScreen.kt`, `ThreadsScreen.kt`, composer).
3. **Machine voice in the chrome** — `HERMES / COMPANION`, `COMPANION / ESTABLISHING LINK` (`BootScreen.kt`); `SWITCHING HOST` and `// probe · auth · profiles · threads` (`SwitchingPane`); `LOADING THREADS` / `LOADING ROOMS` (`ThreadsScreen.kt`); Device actions in all caps (`CONNECT HANDS`, `PAIR`, `DISARM` in `DeviceScreen.kt`); `ContextControl` uppercase mono labels; optional glitch displacement in `SignalSignature` (160 ms).
4. **Scanline / block-cursor loading** — `SignalCursor`, `Scanline`, `FetchRow` look like a terminal, not a standard progress indicator (`FetchChrome.kt`).
5. **Custom stroked Canvas icons** in the nav bar rather than Material Icons (`AppNavigation.kt`).
6. **HUD leftovers** — `HudDot`, `MachineChip`, `ProtocolStatus` edge bar, live “LIVE” overlay copy in `LiveOverlay.kt`.

The October “Signal Deck” plan made this identity explicit: “Electric cyan, deep ink, restrained violet, clipped-corner accents, and a small static glitch signature.” That direction is what this redesign retires.

### 1.6 UX and accessibility pain points (with paths)

**Verified**

- **Two competing design docs.** `docs/design/tokens.yaml` and live `Tokens.kt` disagree. Implementers can easily “fix” the wrong file.
- **Two accents.** Cyan `Signal` plus violet `Accent` split personality (`Tokens.kt`, `Theme.kt` tertiary, `SignalSignature`, profile/bots marks). Harder to scan than one accent.
- **Navigation IA is power-user first.** Bots is the first tab; Chats is second; Gateway (how you connect a host) is under More (`AppNavigation.kt`). First-run and everyday chat use suffer.
- **Voice dictation is long-press only** in the nav Voice control (`AppNavigation.kt` `onLongClick`). The October plan already flagged this; it is still true in the bar. Composer may also expose dictation — do not assume the bar is the only path (**partially verified**).
- **All-caps and `//` hints** in operator-facing empty/loading states (`ThreadsScreen.kt`, `Controls.kt`, `DeviceScreen.kt`). These read as internal slang, not product UI.
- **Nav labels are locked at 10.sp** even when `fontScale >= 1.5`; only the reserved slot grows (`AppNavigation.kt` `NavigationLabel`). This fights Android scaling and is worse than wrapping or a larger target.
- **Hairline `Line` on dark void fails WCAG 3:1** for UI components: `#2A3A54` on `#080D17` is **1.70:1** (calculated 2026-11-24). Fine as a decorative rule, not as the only boundary or focus edge for a control. `LineStrong` on light `#71839F` on `#F3F7FF` is **3.59:1** (OK for UI, weak for text).
- **No success token**, so “paired / connected / sent” states must steal the cyan accent and can be confused with interactive focus.
- **Custom icons** are not standard Material Symbols, so TalkBack and future density/theme consistency are on us (`AppNavigation.kt`, `ControlIcon.kt`).
- **Color reads system configuration globally** (`CompanionColor.dark` uses `Resources.getSystem()`), not a CompositionLocal palette. This is fine only while appearance follows the phone. It **must** change in Phase 1 now that Light / Dark can be pinned in More → Appearance.

**Likely, not fully re-audited screen-by-screen (guessed from structure)**

- Chat chrome is dense: context controls, model sheet, voice, composer actions, and delivery labels compete in a long `ChatScreen.kt`.
- Device tab mixes Hands connection, pairing, permissions, notification routing, and arm/disarm. The information is necessary but the section language is operator-jargon heavy.
- Hidden destinations (code review, schedules, coding agents) are fine in More, but “More” is a weak name if Gateway lives there.

**Already in good shape (keep)**

- 48 dp minimum touch targets on shared actions (`ActionButton`, `ToggleRow`, preference rows).
- Decorative motion opt-in; system “remove animations” always wins.
- Many controls already have `contentDescription` / `stateDescription` / test tags (`AppNavigation.kt`, fetch chrome).
- Light and dark already exist in code, even if the palette is still cyberpunk.
- Platform sans for reading text is already the right family choice.
- Explicit Arm / Disarm and distinct permission vs pairing vs offline states are product requirements, not style. Keep the distinctions; only change the words and visuals.

---

## 2. Design direction

### 2.1 Decision: Calm Material Companion

**Default direction:** a production-ready, **platform-native Material 3** interface. Neutral cool-gray surfaces, **an in-app System / Light / Dark toggle** (default System), **a single muted teal accent** derived from today’s light Signal `#00677D`, rounded corners, sentence case, and standard Android patterns (top app bar, navigation bar, FABs, sheets, progress indicators, Material Symbols).

The app should feel like a trustworthy everyday tool — closer to Messages or a well-made productivity client — than a personal command deck. Personality stays in a **single brand mark** (the existing `RobotMark`, pending the open question in §7) and the teal accent, not in cut corners, scanlines, neon, or machine typography.

The current Signal Deck look is not the default. It is preserved as a hidden, opt-in **Classic** interface style that swaps an alternate token set over the same semantic roles (§3.9). Components never branch on “Classic” vs “Default.”

Principles:

1. **Clarity over atmosphere.** If a decoration can be mistaken for an error, a live signal, or a status, it goes.
2. **One accent, many neutrals.** Color is for state (selected, success, warning, danger) and the primary action, not for chrome texture.
3. **Platform conventions first.** Users already know Android nav, sheets, switches, and snackbars. Do not invent a parallel language.
4. **Readable in daylight and at night.** Light is a first-class mode. Appearance defaults to System and can be pinned to Light or Dark in More → Appearance.
5. **Sentence case, human words.** “Loading conversations”, “Connect Hands”, “Arm phone control”. Reserve monospace and raw IDs for code blocks, fingerprints, and copy-able origins.
6. **Keep the contracts.** Pairing, explicit arm, delivery labels (Sent / Retry / Check), and host-switch blocking remain behaviorally identical.

### 2.2 Why this is the most broadly appealing and easiest

- Neutral surfaces and one muted accent are a widely trusted pattern in productivity and messaging. They do not date as quickly as neon cyberpunk, and they do not exclude people who dislike “gamer” or “terminal” aesthetics.
- The accent keeps Hermes heritage by using `#00677D` itself in light (already AA) and a **muted**, not neon, teal in dark. Success, warning, and danger stay on separate green / amber / red hues so “connected” does not read as the brand color.
- Material 3 on Android 12+ is what the OS already teaches. Scaling, ripples, focus, and TalkBack behave as users expect.
- A single accent reduces decision fatigue in components and makes armed / error / success states easier to tell apart once they have their own semantic colors.
- System / Light / Dark in Appearance covers commute, desk, and night use, including a pinned preference that does not change when the phone does.

### 2.3 Alternatives rejected

| Alternative | Why not |
| --- | --- |
| **Signal Deck as the default** (cyan / ink / cut corners) | Distinctive, not broadly appealing, and at odds with a production-ready default. **Decided:** keep it only as hidden Classic, not as the shipped default. |
| **Calm blue accent** (`#155FA0` / `#8EC4F0`) | Rejected 2026-11-24 in favor of muted teal heritage from `#00677D`. |
| **Dark-only calibrated instrument** (old `tokens.yaml`) | Excludes daytime use; already abandoned in code. |
| **Terminal / mono UI** | Excellent for a subset of operators, poor for reading long chats and for first-run. Mono stays only for code and exact values. |
| **Glassmorphism / heavy blur and gradients** | Looks dated quickly, costs performance, harms contrast. |
| **Multi-accent “runtime colors”** (cyan Hermes, violet bots, etc.) | Pretty in a poster; noisy in a daily driver. If runtimes need a mark, use a small leading glyph or a text badge, not a second brand color. |
| **Custom display font** (IBM Plex, as in the old YAML) | Extra asset weight and licensing concern; platform sans is already correct and scales with the system. |
| **iOS-like dense typography and 44 pt only** | This is an Android app. Follow Material 48 dp targets and Android type roles. |

---

## 3. Token specification

Implement in `core-design` (`Tokens.kt`, `Type.kt`, `Theme.kt`) **and** rewrite `docs/design/tokens.yaml` so the doc cannot drift again. Prefer semantic names in new code (`Background`, `Surface`, `TextPrimary`, `Accent`, …) with temporary typealiases for `Void`, `Signal`, `TextDim` so screens can migrate without a flag-day rename.

All contrast figures below were calculated against WCAG 2.2 relative luminance on 2026-11-24. **AA normal text ≥ 4.5:1. UI component / large text / focus ≥ 3:1.**

### 3.1 Color

#### Light

| Semantic role | Hex | Notes / contrast |
| --- | --- | --- |
| `background` | `#F6F7F9` | Neutral cool gray, not icy blue. Text primary **15.94:1** |
| `surface` | `#FFFFFF` | Cards, bars, sheets. Text primary **17.09:1** |
| `surface-elevated` | `#FFFFFF` | Same fill; lift with shadow (see elevation) |
| `surface-muted` | `#ECEEF2` | Grouped wells, unread washes |
| `text-primary` | `#1A1C1E` | Almost-black neutral (not navy) |
| `text-secondary` | `#4A515A` | **7.49:1** on background |
| `text-tertiary` | `#5C656F` | **5.52:1** on background; captions, hints |
| `accent` | `#00677D` | Heritage teal (today’s light `Signal`). **6.05:1** on background; **6.49:1** on white; **5.59:1** on `surface-muted` |
| `accent-container` | `#E3EFF2` | Selected row / nav pill wash. Text primary **14.56:1**; accent on container **5.53:1** |
| `on-accent` | `#FFFFFF` | **6.49:1** on accent (primary button label) |
| `success` | `#157A43` | Connected, sent, paired — **green, not teal**. **5.03:1** on background |
| `success-container` | `#E3F6EB` | |
| `warning` | `#8A5300` | Armed, degraded, needs attention. **5.90:1** |
| `warning-container` | `#FFF3D6` | |
| `danger` | `#B42318` | Failed, destructive. **6.13:1** |
| `danger-container` | `#FDECEA` | |
| `border` | `#D8DCE3` | Decorative hairlines (may be < 3:1 — do not use as the only interactive outline) |
| `border-strong` | `#757B85` | Interactive outlines, unselected chips. **3.98:1** on background |
| `focus` | `#00677D` | 2 dp focus ring, same as accent. **6.05:1** |
| `scrim` | `#1A1C1E` at 48% | Sheets and modal dismiss area |
| `ripple` | accent at 12–16% | |

#### Dark

| Semantic role | Hex | Notes / contrast |
| --- | --- | --- |
| `background` | `#121417` | Neutral near-black, not navy ink. Text primary **16.88:1** |
| `surface` | `#1C1F24` | **15.12:1** with text primary |
| `surface-elevated` | `#262A31` | Tonal lift, no colored glow. **13.18:1** |
| `surface-muted` | `#22262C` | |
| `text-primary` | `#F3F5F7` | |
| `text-secondary` | `#B4BBC4` | **9.53:1** on background |
| `text-tertiary` | `#8D95A0` | **6.10:1** on background; **4.76:1** on elevated (still AA) |
| `accent` | `#77B7C5` | Muted teal (same hue as `#00677D`, sat ~0.40, not neon `#5BE7FF`). **8.23:1** on background; **7.37:1** on surface; **6.42:1** on elevated |
| `accent-container` | `#122F36` | Text primary **12.93:1**; accent on container **6.30:1** |
| `on-accent` | `#072228` | Dark teal ink, **7.38:1** on accent |
| `success` | `#5CC88A` | Connected, sent, paired — **green, not teal**. **8.86:1** |
| `success-container` | `#143325` | |
| `warning` | `#F0B54A` | **10.03:1** |
| `warning-container` | `#3A2A0A` | |
| `danger` | `#FF8A80` | **8.08:1** |
| `danger-container` | `#3A1716` | |
| `border` | `#3A4049` | Decorative only |
| `border-strong` | `#8A919B` | **5.80:1** on background — use for interactive edges |
| `focus` | `#77B7C5` | |
| `scrim` | `#000000` at 60% | |
| `ripple` | accent at 16% | |

Mapping from today’s names (migration aid): `Void` → `background`, `VoidElevated` → `surface`, `VoidSurface` → `surface-muted`, `Text` → `text-primary`, `TextDim` → `text-secondary`, `TextMute` → `text-tertiary`, `Signal` → `accent`, `Line` → `border`, `LineStrong` → `border-strong`, `Warn` / `Danger` stay, add `Success`. Retire `Accent` (violet) as a default brand color; if a second runtime badge is needed, use `text-secondary` plus a label, not a new accent. Classic may still map a secondary token for the old violet signature without exposing it in the default set.

User bubbles use `accent-container` / `text-primary` in light and `accent-container` in dark. Assistant bubbles use `surface` on `background`, not a second neon.

**Accent vs status (decided):** “Connected”, “Sent”, and “Paired” use `success` (green). “Armed” / degraded use `warning`. Failures use `danger`. Do not reuse `accent` teal for those states, even though luminance of `#00677D` and `#157A43` is similar (~1.2:1 apart). They are distinguished by **hue** and must always be paired with a label or icon, never color alone. Calculated 2026-11-24.

### 3.2 Typography

Use the **platform system font** (`FontFamily.SansSerif` / Roboto / the device default). Do not bundle IBM Plex or another display face.

Android equivalent of Dynamic Type: all sizes in **`sp`**, respect `fontScale`, do not lock nav or chrome to a fixed `sp` at large scale. Prefer wrapping or a stacked nav layout at `fontScale >= 1.5` instead of shrinking labels.

| Role | Size / line height | Weight | Use |
| --- | --- | --- | --- |
| Display | 28 / 36 | Bold | Boot wordmark, rare empty-state titles |
| Title | 22 / 28 | Semibold | Screen titles |
| TitleSmall | 18 / 24 | Semibold | Section headers, conversation title |
| Body | 16 / 24 | Regular | Chat transcript, settings summaries, body |
| BodyEmphasis | 16 / 24 | Medium | Row titles, selected labels |
| Label | 14 / 20 | Medium | Buttons, nav labels, chips |
| Caption | 12 / 16 | Regular | Timestamps, helper text, tertiary meta |
| Mono | 13 / 20 | Regular, tnum if available | Code blocks, origins, pairing codes, fingerprints only |

Minimum nav label size: **12 sp**, and it must scale. Letter-spacing stays near 0; no wide tracked uppercase.

### 3.3 Spacing

4 dp base, 8 dp rhythm (keep current scale, add 20 if a tight inset is needed):

`4, 8, 12, 16, 20, 24, 32, 40, 48`

- Page horizontal inset: **16 dp** on compact phones (24 felt large and “poster-like”; 16 is standard Material). Use 24 on width ≥ 600 dp.
- Touch target: **48 × 48 dp** (Material minimum; this already exceeds the 44 pt / ~44 dp cross-platform floor).
- Tight icon-only hits may visually be 24 dp icons **inside** a 48 dp target, never a 24 dp hit area.

### 3.4 Radius

Rounded, never cut-corner.

| Token | Value | Use |
| --- | --- | --- |
| `radius-sm` | 8 dp | Inputs, chips, small buttons |
| `radius-md` | 12 dp | Buttons, nav container, fields |
| `radius-lg` | 16 dp | Cards, grouped sections, bubbles (incoming) |
| `radius-xl` | 20 dp | Sheets (top corners), large empty-state cards |
| `radius-pill` | 999 dp | Nav selected pill, voice control, badges |
| User bubble | 16 dp, 4 dp on the trailing-bottom corner | Familiar messenger cue, not a bevel |

`MaterialTheme.shapes` must switch from `CutCornerShape` to `RoundedCornerShape` at these steps.

### 3.5 Elevation and shadow

- **Light:** `surface` at 0 dp; `surface-elevated` (top bar, bottom nav, floating voice, FAB) at **2 dp**. Suggested shadow: `0 1dp 2dp rgba(26,28,30,0.14)` + `0 2dp 8dp rgba(26,28,30,0.08)`. Hairline `border` may accompany the shadow on nav and fields.
- **Dark:** **no drop shadows.** Elevate by `surface-elevated` fill plus `border`. This avoids muddy grey halos on OLED.
- No neon glow, no signal bloom behind cursors or selected tabs.

### 3.6 Motion

| Token | Duration | Easing | Use |
| --- | --- | --- | --- |
| `motion-snap` | 150 ms | `(0.2, 0, 0, 1)` | Color/state, ripples settling |
| `motion-standard` | 200 ms | `(0.2, 0, 0, 1)` | Fade, short slides, nav selection |
| `motion-emphasized` | 300 ms | `(0.05, 0.7, 0.1, 1)` | Sheets, host-switch pane |

- Default **on**: standard Material transitions (these already respect animator duration scale).
- Default **off**: decorative loops (glitch, scanline, block-cursor blink). Replace in-flight cues with `CircularProgressIndicator` / `LinearProgressIndicator` and static skeleton bars.
- Default style: decorative loops (glitch, scanline, block-cursor blink) stay **off**. In-flight cues are `CircularProgressIndicator` / `LinearProgressIndicator` and static skeleton bars, selected through loading tokens — not hardcoded theme checks.
- Keep `CompanionAppearance` / `LocalCompanionMotion` as a reduced-motion gate. System animator-duration scale always wins, including in Classic.

### 3.7 Iconography

- **Material Symbols Outlined** (or Material Icons Outlined if Symbols are not already a dependency). 24 dp default, 20 dp in dense chips.
- Retire custom Canvas nav glyphs and most `ControlIcon` drawings, except **`RobotMark`** as the brand mark on boot, connect, and the launcher.
- Status is never color-only: pair a symbol + text (`CheckCircle`, `Warning`, `Error`, `PhonelinkLock`, etc.).
- Do not use SF Symbols; this is Android.

### 3.8 Appearance preference (decided)

Ship an in-app theme control. Do not leave appearance as “system only.”

| Decision | Value |
| --- | --- |
| Entry | **More → Appearance** (a row on the More sheet, not only a buried Settings subsection) |
| Options | **System**, **Light**, **Dark** |
| Default | **System** |
| Persistence | Jetpack **Preferences DataStore** (not the existing `SharedPreferences` file `companion_appearance`) |
| Keys | `appearance_mode` = `system` \| `light` \| `dark` (default `system`); plus Classic keys in §3.9 |

Resolution: `dark = (mode == dark) || (mode == system && isSystemInDarkTheme())`. Feed the resolved light/dark flag and the chosen interface style into a `CompositionLocal` token object. Stop reading `Resources.getSystem()` inside `CompanionColor` getters (`Tokens.kt` today) so a Light or Dark pin is correct in-app even when the phone is on the other mode, including multi-window.

The Appearance screen shows a short preview (surface + accent chip + sample button) and the three-mode selector. TalkBack names: “Appearance, System”, “Light”, “Dark.” Changing the mode must not restart the process; it should recompose `CompanionTheme`.

### 3.9 Classic (Signal Deck) interface style (decided)

The current cyberpunk Signal Deck look is retained as a hidden **Classic** style. The production Default style remains what most people see.

**Unlock and placement**

- Classic is **not** visible on first run and is not mentioned in onboarding.
- On More → Appearance, **long-press the “Appearance” heading** (fallback: long-press the theme preview) to reveal an **Interface style** row: Default / Classic.
- Once revealed, `classic_unlocked = true` is stored in DataStore so the row stays visible on that install. The chosen style persists across launches.
- DataStore keys: `interface_style` = `default` \| `classic` (default `default`); `classic_unlocked` = boolean (default false).
- Accessible equivalent of the long-press: a hidden “Show classic interface style” action on the heading via `contentDescription` / custom accessibility action, so TalkBack users can unlock it without a long-press.

**Architecture: alternate token set, no component branching**

Components must never write `if (style == Classic)`. All visual difference comes from a single `CompanionTokens` (or equivalent) object provided by `CompanionTheme`:

- Semantic **color** roles from §3.1 (Classic maps today’s `Tokens.kt` Signal Deck values onto those same roles).
- **Shape** tokens: corner family (`rounded` vs `cut`) and radii (Default uses §3.4; Classic uses current clipped-corner radii).
- **Elevation** tokens (Default: §3.5; Classic: hairline plates, no Material shadow, optional signal glow only where today’s chrome already has it).
- **Loading / decoration** tokens: `loadingIndicator` = `standard` \| `signal` (progress vs `SignalCursor` + `Scanline`); `brandSignature` = `none` \| `signal` (whether `SignalSignature` draws). Components choose a composable from the token, not from the style name.
- Shared typography scale and spacing from §3.2–3.3 (Classic may still use mono + uppercase in chrome if those are tokenized typography *roles* for “machine label,” but Default maps that role to sentence-case Label/Caption).

Classic light / dark color mapping (current live tokens, not the stale YAML):

| Role | Classic light | Classic dark |
| --- | --- | --- |
| `background` | `#F3F7FF` | `#080D17` |
| `surface` | `#FFFFFF` | `#101A2A` |
| `surface-muted` | `#E5EEFA` | `#17243A` |
| `text-primary` | `#14253D` | `#EDF6FF` |
| `text-secondary` | `#4B5F7C` | `#A9B8CE` |
| `text-tertiary` | `#556780` | `#91A2BC` |
| `accent` | `#00677D` | `#5BE7FF` (neon, Classic only) |
| `accent-container` | `#DDF4FA` | `#0C2C3B` |
| `on-accent` | `#F3F7FF` | `#080D17` |
| `success` | `#157A43` | `#5CC88A` |
| `warning` | `#80520A` | `#FFC46B` |
| `danger` | `#AA2948` | `#FF899F` |
| `border` / `border-strong` | `#CCD4E4` / `#71839F` | `#2A3A54` / `#657D9F` |
| `focus` | `#00677D` | `#5BE7FF` |

Classic **keeps** the known Signal Deck contrast debt rather than silently “fixing” it into the Default look: dark decorative `border` `#2A3A54` on `#080D17` is **1.70:1**. Interactive outlines in Classic should still use `border-strong` or `focus`. Success / warning / danger stay on the same distinct hues as Default so status is consistent across styles. Violet may appear in Classic brand signature tokens only, not as Default `accent`.

QA treats Default as the release bar. Classic gets a smaller screenshot pack (Appearance unlock, boot, chats, chat, device) in light and dark, plus a check that reduced motion still kills decorative loops.

---

## 4. Component inventory

Refactor in `core-design` first. Preserve `testTag`s and public composable names where tests already depend on them (`ActionButton`, `FetchPane`, `PreferenceRow`, `nav.*`, `threads.empty`, and so on).

| Component | After | Token usage |
| --- | --- | --- |
| **Primary button** | Filled, `radius-md`, 48 dp min height, sentence case | bg `accent`, label `on-accent`, disabled: tertiary text on muted surface |
| **Secondary / ghost button** | Outlined | border `border-strong`, label `accent` or `text-primary` |
| **Danger button** | Outlined or filled-tonal | border/fill `danger`, label `danger` or on-danger |
| **Text button** | No chrome, 48 dp hit | `accent` |
| **Cards / `GroupSurface`** | Rounded 16, no cut corner | light: `surface` + border or 2 dp shadow; dark: `surface` + `border` |
| **List / preference row** | 64 dp min (already), trailing chevron via Material icon | title `text-primary` BodyEmphasis, summary `text-secondary` Caption; selected wash `accent-container` |
| **Status chip** | Pill, icon + short text (`Connected`, `Armed`, `Offline`, `Needs permission`) | container = semantic container, label = semantic color; never color-only |
| **Inputs (`HairlineField`, search)** | 56 dp, outlined rounded field, floating or stacked label | border `border-strong` at rest, `focus` when focused, error `danger` |
| **Nav bar** | Full-width surface, top hairline or 2 dp elevation, **pill indicator** for the selected destination, 12 sp+ scalable labels | bg `surface`, selected `accent` on `accent-container` |
| **Voice control** | Circular 56 dp FAB-like in the bar or a clearly larger center target; state: idle / listening / in-call / failed-resume | idle: outline; active: `accent` fill; failed: `warning` |
| **Top app bar** | Title + optional context chip (Host, Agent) as a rounded button, not a disguised title tap | title `TitleSmall`, chip uses `surface-muted` |
| **Empty state** | Brand mark or a simple icon, title, one sentence, one primary action | Display/Title + Body + primary button. No `//` hints |
| **Loading** | Default: circular or linear progress + short sentence; list skeletons with 8 dp rounded bars. Classic may resolve the same slot to `SignalCursor` / `Scanline` via loading tokens | indicator `accent` |
| **Error** | `StatusStrip` or `FetchPane` with icon, plain-language error, Retry | `danger` / `warning` as appropriate |
| **Sheets** | Material 3 modal; 20 dp top radius; `SheetHeading` with a 48 dp close | bg `surface` |
| **Chat bubbles** | Incoming `surface`; outgoing `accent-container`; code blocks `surface-muted` + Mono | 16 dp radius |
| **Transcript cursor** | Replace blinking 7×13 block with a subtle typing indicator (three dots or a slim progress) that still honors reduced motion | `accent` / `text-tertiary` |
| **`RobotMark`** | Keep geometry; draw with `accent` in brand moments, `text-tertiary` when idle | |
| **`SignalSignature` / `Scanline` / `ProtocolStatus`** | Not used by Default tokens. Stay available behind Classic loading / brand-signature tokens; do not delete in Phase 2 | |

---

## 5. Key flow redesigns and IA

### 5.1 Navigation (decided)

**Keep the current order: Bots is the first tab.** Do not move Chats to position 1 and do not promote Gateway into the primary bar. Voice stays a center action; Device stays a primary safety surface.

| Position | Label | Route |
| --- | --- | --- |
| 1 | Bots | `MainTab.BOTS` |
| 2 | Chats | `MainTab.THREADS` (also selected when a chat or room is open) |
| Center | Voice | existing voice action |
| 4 | Device | `MainTab.DEVICE` |
| 5 | More | Gateways, Coding agents, Agent profiles, Code review, Schedules, **Appearance**, Settings |

Other IA rules:

- Connection state (host name + Connected / Connecting / Offline) stays visible in the shell header so Gateway does not need a primary tab.
- Appearance is a first-class More destination (§3.8), listed near Settings.
- New chat remains one tap from Chats (existing FAB). Keep it visible; do not bury it in chrome.
- Dictation must have a **visible control** in the composer. Long-press on Voice may remain as a shortcut, not the only path.
- At width ≥ 600 dp, use a navigation rail with the same destinations (already sketched in the October plan; still worth doing, still unvalidated on tablet).
- At `fontScale >= 1.5`, allow labels to wrap or move to a more spacious bar; never drop labels and never freeze them at 10 sp.
- In-chat, hiding the bottom bar is acceptable if Back, conversation title, and End voice remain reachable, and IME insets are applied once.

### 5.2 Screen-by-screen

**Boot (`BootScreen.kt`)**  
Calm background, `RobotMark` (pending the launcher question in §7), wordmark still open in §7 (“Companion” is a temporary Default if kickoff arrives first), and a standard indeterminate spinner. Drop `COMPANION / ESTABLISHING LINK` and the glitch signature in Default; Classic may restore the signature through brand tokens.

**Connect (`ConnectScreen.kt`)**  
A short explanation (“Connect to your Hermes host”), one origin field, username/password when required, one primary “Connect” button, and a plain error. Pairing code entry and QR remain secondary actions with normal buttons. No bevelled frames.

**Shell / host switch (`CompanionShell.kt`, `ContextSwitchSheet.kt`, `SwitchingPane`)**  
Labeled **Host** and **Agent** chips (already the right idea). While switching, block the stale roster with a full-screen pane: spinner + “Switching to {host}…”. Remove `// probe · auth · …`.

**Chats (`ThreadsScreen.kt`)**  
Standard list: avatar/glyph, title, preview, time, unread badge. Search field uses the new outlined style. Empty: “No conversations yet” + “New chat”. Loading: skeleton list or “Loading conversations” — never `LOADING THREADS`. Failed: typographic quotes already used in the error strip are fine; keep Retry.

**Chat (`ChatScreen.kt`, composer)**  
Transcript is the hero. Reduce chrome to: back, title (opens conversation options), one overflow if needed. Model control stays near the composer. Delivery labels stay in human words (Sent, Retry, Check). Markdown and code blocks keep Mono. Composer: rounded field, attach, dictate (visible), send as a 48 dp filled icon button in `accent`. Voice-in-chat uses the same state model as the bar (idle / live / resume).

**Voice (`VoiceDock.kt`)**  
A bottom sheet or dock with large End, mute if present, and a text status (“Listening”, “Hermes is speaking”, “Reconnect”). Failed state uses `warning`, not neon. Confirm before a host/profile change ends a live call (existing rule; keep).

**Device (`DeviceScreen.kt`)**  
Keep the current sections and contracts; rewrite the chrome:

- “Phone control” explains in two sentences that Hands owns control and Companion forwards commands.
- Primary actions in sentence case: Connect Hands, Open Hands, Arm, Disarm, Disconnect, Pair.
- Arm / Disarm remain explicit, high-contrast, and hard to do accidentally (danger/warning styling on Disarm / Arm as appropriate).
- Permissions are a checklist with system-settings deep links: granted / missing, not a wall of jargon.
- Status chips: Paired, Armed, Hands unavailable, Private entry — each with text + color.

**Gateways (`GatewayScreen.kt`)**  
Host list first, then models, notification routing, health. Loading copy already closer to human (“Reading host health…”) — keep that tone and apply it everywhere.

**Bots (`BotsScreen.kt`, backend workspace)**  
Treat as a workspace list (name, runtime, status), not a HUD. Violet runtime marks should become a short text badge or a neutral leading icon so they do not reintroduce a second brand accent.

**Profiles, coding agents, review, schedules, settings**  
Apply grouped sections, preference rows, and sheets. No unique visual language. Appearance lives under More → Appearance (System / Light / Dark; hidden Classic unlock), not as a silent system-only behavior. Do not ship a separate “Decorative motion” switch in Default; Classic decoration is gated by interface-style tokens and system reduced motion.

**Biometric lock**  
Simple full-screen: mark, “Unlock Companion”, system prompt. No scanline.

### 5.3 Accessibility

- Contrast as in the token tables; interactive borders use `border-strong` or `focus`, never decorative `border` alone.
- 48 dp hit targets; 44 pt is the floor, not the target.
- TalkBack: every icon button has a name (“Start voice conversation”, “Conversation options for {title}”, “Arm phone control”). Selected tabs expose selected state; unread and armed use `stateDescription` (already started in nav — keep and extend).
- Status is never color-only.
- Focus ring 2 dp `focus` on keyboard / d-pad / switch access.
- Reduced motion: honor animator duration scale; no blinking cursors or traveling scanlines.
- Font scale: preview at 1.0, 1.3, and 1.5+ in light and dark; nav labels and context chips must remain readable.
- Existing test tags stay stable so instrumented tests do not become a design casualty.

---

## 6. Migration plan

### 6.1 Phased steps

**Phase 0 — Product and design gate (no app code)**  
Lead writes or accepts a binding PRD cut using the decisions in §7: in-scope `:app` + `core-design` + feature modules; Hands and Desk out of this cut; Bots-first nav; muted teal tokens; Appearance DataStore toggle; hidden Classic token set. Remaining open questions (boot wordmark, RobotMark / launcher) can be defaulted in the cut if Nyx has not answered by kickoff — Design should not block the rest of the token work on those two. Critiquito reviews contrast, IA, Appearance, and Classic-token architecture before Builder starts.

**Phase 1 — Tokens, theme engine, and goldens**  
Rewrite `docs/design/tokens.yaml` with Default and Classic sets. Update `Tokens.kt`, `Type.kt`, `Theme.kt`: semantic colors (muted teal Default; Signal Deck Classic), shape/loading/elevation tokens, typography table, motion constants, and a `CompositionLocal` palette driven by resolved Appearance (not `Resources.getSystem()`). Add aliases so existing `CompanionColor.Signal` call sites compile and pick up the active style’s accent. Introduce Preferences DataStore for `appearance_mode`, `interface_style`, and `classic_unlocked`. Snapshot / specimen tests (`ComponentSpecimenRenderTest.kt` and related render tests) will change — update Default goldens here; add a small Classic specimen set.

**Phase 2 — Shared components**  
`Controls.kt`, `Grouped.kt`, `Chrome.kt`, `HairlineField.kt`, `SearchField.kt`, `PageToolbar.kt`, `FetchChrome.kt`, `Cyberpunk.kt`, `BootScreen.kt`, `ControlIcon.kt`. Replace cut corners, loading cues, and machine voice. Swap icons to Material Symbols. Keep composable APIs and tags.

**Phase 3 — Shell and primary flows**  
`AppNavigation.kt`, `CompanionShell.kt`, context sheets, Connect, Bots, Threads, Chat/composer, Voice dock, Device. Keep **Bots first** in the bar. This is the user-visible cut.

**Phase 4 — Remaining destinations and Appearance**  
Gateway, Profiles, Console, Review, Reminders, Settings sheets, biometric overlay, and the **More → Appearance** screen (System / Light / Dark, hidden Classic unlock, DataStore persistence). Sweep leftover Default-path `CutCornerShape`, all-caps chrome, and `//` hints (`rg`/`grep` gate) — Classic may still resolve those through tokens.

**Phase 5 — QA, review, release**  
Default style in Light, Dark, and System; font scale; TalkBack on a real device (S22 when available); screenshot pack for each primary tab, connect, chat, voice, and the Device arm/disarm path. Smaller Classic pack as in §3.9. Confirm a pinned Light/Dark mode does not flip with the system. Factory Review, then QA against this plan, then Nyx release gate. Do not treat emulator-only renders as device acceptance (the repo already records deferred S22 interaction checks). Note in the QA report that Hands and Desk were out of scope and may visually disagree with Companion until a later cut.

### 6.2 Effort estimate (guessed)

Assumes one Builder stream (Codex CLI on mini), existing tests kept green, no contract changes. Hands and Desk are not in this estimate.

| Phase | Effort |
| --- | --- |
| 0 Lead / Design / Critiquito | 0.5–1 day of review, not build |
| 1 Tokens + theme engine + DataStore + Default and Classic goldens | 2–3.5 days |
| 2 Shared components (token-driven shapes and loading) | 2.5–3.5 days |
| 3 Shell + Connect + Bots + Chats + Chat + Voice + Device | 4–6 days |
| 4 Remaining screens, Appearance screen, leftover sweep | 2.5–3.5 days |
| 5 QA (Default matrix + smaller Classic pack), TalkBack, fix-forward | 2.5–3.5 days |
| **Total** | **about 14–21 engineering days**, ~3 calendar weeks with factory handoffs |

Of that total, **Classic + Appearance/DataStore add about 2.5–4 days** versus a Default-only, system-following cut (theme engine, second token set, hidden unlock, extra goldens, wider QA matrix). Chat (`ChatScreen.kt` ~1419 lines) and Shell (~1049 lines) remain the schedule risks.

### 6.3 Risks

- **Render and device-test goldens** will break as soon as shapes and colors change. Budget updates into Phase 1–2; do not leave “fix screenshots later.”
- **Cut corners and machine copy are not fully centralized.** A theme change alone will not clean Chat, Threads, or Device action labels.
- **Stale YAML already drifted once.** The factory checklist should require tokens.yaml and `Tokens.kt` to change in the same PR.
- **Classic cost and leakage.** A second token set and hidden unlock add estimate and test surface. Risk: a component branches on style name, or Default accidentally keeps cut corners / scanlines. Gate with a Default-only screenshot bar and a grep for style-name branches.
- **Hands / Desk mismatch** is accepted for this cut (see §6.5). Companion, Hands, and Desk may disagree visually until a later pass.
- **Global `Resources.getSystem()` theme read** will be wrong once Light or Dark is pinned; Phase 1 must move the palette to a CompositionLocal driven by DataStore + `isSystemInDarkTheme()`.
- **Scope creep** into protocol, pairing, or Hands behavior. This project is visual and IA only.
- **Classic contrast debt.** Shipping Classic preserves the current weak dark hairline. Document it; do not “fix” Classic into Default.

### 6.4 Software factory routing

Route this as a design-led product change, not a silent styling PR:

1. **Lead** — binding cut: this plan’s in/out scope, AC IDs (Default teal tokens ship with contrast table, Bots-first nav, sentence-case Default chrome, 48 dp targets, TalkBack labels, test tags preserved, DataStore Appearance System/Light/Dark defaulting to System, hidden Classic token set with no component style-name branches, Default light+dark screenshot pack plus a smaller Classic pack), and unlock order (Phase 1 → 2 → 3 → 4 → 5). Hands and Desk are later.
2. **Design** — accept or amend remaining Default typography/wordmark frames. Accent, IA, Appearance, Classic, and scope are already decided.
3. **Critiquito** — independent critique of contrast, hit targets, reduced motion, and whether decoration still competes with status.
4. **Builder** — implement on mini via **Codex CLI**, in the phase order above, against the accepted cut. No contract or plugin changes unless the cut explicitly adds them.
5. **Review** — code review of token wiring, leftover cyberpunk call sites, and test updates.
6. **QA** — screenshot and interaction pass against the AC IDs, including light, dark, large text, and TalkBack; attach evidence.
7. **Nyx release gate** — no preview or production APK ships without Nyx’s release approval.

### 6.5 Later (out of this cut)

The following are **decided out of scope** for this redesign. Do not include them in the Lead cut, Builder estimate, or Default QA bar.

- **Hands** (`hands-app`, `HandsTheme.kt`, `app.hermes.hands`). Phone-control ownership and pairing/arm contracts in Companion stay as they are; only Companion chrome changes. Hands will keep its current look until a later, separate cut.
- **Desk** (`desk-app`, Android 16+ tablet companion). No Desk visual work in this cut.

QA should record the mismatch: a user with Companion and Hands on the same phone will see two visual languages until that later work. A follow-on plan can reuse Default `CompanionTokens` in Hands/Desk once this cut has landed.

---

## 7. Open questions

### Decided by Nyx on 2026-11-24 (Asia/Calcutta)

1. **Scope — decided:** this cut is phone Companion only (`:app` + feature modules + `core-design`). **Hands and Desk are later** (§6.5).
2. **Navigation — decided:** **keep Bots as the first tab.** Order remains Bots, Chats, Voice, Device, More. Gateway stays in More.
3. **Accent — decided:** muted teal heritage from `#00677D`, not calm blue. Default tokens: light accent / on-accent / container = `#00677D` / `#FFFFFF` / `#E3EFF2`; dark = `#77B7C5` / `#072228` / `#122F36`. Success, warning, and danger stay distinct hues so “connected” does not read as the accent (§3.1).
5. **Appearance — decided:** in-app **System / Light / Dark** toggle under **More → Appearance**, persisted in **DataStore**, default **System** (§3.8).
6. **Classic mode — decided:** keep Signal Deck as a hidden opt-in **Classic** interface style under Appearance (long-press / hidden accessibility action). Alternate token set over the same semantic roles; components never branch on theme (§3.9). Cost is included in §6.2 (~2.5–4 extra days).

### Still open (only Nyx can answer)

4. **Wordmark:** “Companion”, “Hermes Companion”, or keep “HERMES” on boot?
7. **Launcher / RobotMark:** Keep the current robot as the brand mark (recommended), or commission a new icon in the same workstream?

If these two are unanswered at kickoff, Builder should keep the current `RobotMark` geometry and use “Companion” as a temporary Default boot wordmark until Nyx says otherwise — that default is **guessed**, not decided.

---

## 8. Verified vs guessed

**Verified from source on mini, 2026-11-24:** repo path and Android/Compose stack; module and screen map; live tokens and typography; cut-corner theme; system light/dark; stale `tokens.yaml`; current five-item nav (Bots, Chats, Voice, Device, More); plugin tool names `mobile_status`, `mobile_arm`, `mobile_disarm`; Hands described as mobile-control owner on the Device tab; motion opt-in; 48 dp targets on shared actions; nav labels locked at 10 sp; contrast failures/passes listed in §1.6 and §3.1; minSdk 31 / compileSdk 35.

**Decided by Nyx (2026-11-24, Asia/Calcutta), not source-audited as already implemented:** muted teal Default accent; Bots-first nav kept; System/Light/Dark Appearance in DataStore, default System; hidden Classic Signal Deck token set; Hands and Desk out of this cut.

**Guessed or recommended, not a measured user study:** that calm Material + muted teal is “most appealing to most people”; the exact derived dark teal `#77B7C5` and container hexes (calculated for AA, not user-tested); 14–21 day effort and the 2.5–4 day Classic/Appearance adder; temporary boot wordmark “Companion” if still unanswered; page inset 16 dp; Material Symbols as the icon library (dependency not confirmed in the brief pass); composer dictation already existing besides the nav long-press; S22 as the QA device (documented historically, not re-confirmed this pass).
