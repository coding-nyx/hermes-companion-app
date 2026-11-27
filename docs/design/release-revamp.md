# Release revamp: Companion and Hands

Status: build-ready spec, 2026-11-26. Branch `builder/release-revamp`.
Mockup: [release-revamp-mockup.html](release-revamp-mockup.html) shows the target screens in light and dark.
Source review: the 2026-11-26 design review. Both apps were judged not ready to share, despite passing the Studio checklist.

## 1. Principles

1. **One product.** Companion and Hands share one design system (`core-design`): Geist, warm stone neutrals, ink actions and one burnt-orange accent. Nothing in Hands reads as iOS or cyberpunk.
2. **Quiet chrome, alive content.** Bots have identity tints. The orange accent marks the one thing that is live: send, active voice, unread, selection, or an agent controlling the phone.
3. **Say it once.** Each state appears in one place, in one sentence-case word. No zero counts, no repeated status, no internal names (Studio, ARM, Hybrid, MCP).
4. **Fill the screen with intent.** Every empty or near-empty surface gets an empty state with an action. No paragraph-and-button tabs.
5. **Controls look like what they do.** Buttons are centred and filled or tonal. Fields look like fields. Call controls look like a phone call.

**Release quality means:** every changed screen is rendered in light, dark and 1.5× text, with no clipped text, no default-Material surfaces, no truncated identifiers and no ALL CAPS. Body text contrast is at least 4.5:1, and every target is at least 48 dp. A person who has never seen the app can tell what each screen is for in 3 seconds.

## 2. Tokens (`core-design`)

All values are new or changed entries in `Tokens.kt` (`defaultLight` / `defaultDark`). Mirror every change in `docs/design/tokens.yaml`. Classic tokens are untouched unless stated.

### 2.1 Surface tiers (existing tokens, roles now fixed)

| Tier | Token | Light | Dark | Use |
| --- | --- | --- | --- | --- |
| Page | `background` | `#FAFAF9` | `#111110` | Screen ground |
| Raised | `surface` | `#FFFFFF` | `#1A1918` | Composer, sheets, menus, plated pairing code |
| Fill | `surfaceMuted` | `#F2F2F0` | `#232220` | User bubble, chips, tonal buttons, inputs, segmented track |
| Line | `border` | `#E5E3E0` | `#2E2C2A` | Hairlines, scroll edge, raised outlines |

Change `CompanionColor.BubbleUser` to alias `palette.surfaceMuted`. It currently aliases `accentContainer`; the accent stays rare.

### 2.2 Bot identity tints (new)

New immutable data class `IdentityTint(container: Color, content: Color)`, plus `CompanionPalette.identity: List<IdentityTint>` (8 entries) on the default palettes. Classic reuses the same list.

| # | Name | Light container / content | Dark container / content |
| --- | --- | --- | --- |
| 0 | Sage | `#E3EBDF` / `#4A6741` | `#2C3B27` / `#A9C49F` |
| 1 | Slate | `#E1E7EF` / `#3F5675` | `#27344A` / `#A3B6D1` |
| 2 | Plum | `#ECE1EA` / `#6B4562` | `#3D2938` / `#CDA6C3` |
| 3 | Ochre | `#F1E8D2` / `#7A5D1E` | `#3F331B` / `#D9C08A` |
| 4 | Lagoon | `#DDEAE8` / `#36625D` | `#213B37` / `#99C6C0` |
| 5 | Rosewood | `#EEDFDC` / `#7D4740` | `#412825` / `#DDAAA4` |
| 6 | Iris | `#E6E3F0` / `#4F4878` | `#302B48` / `#B5ADDC` |
| 7 | Stone | `#E9E6E1` / `#57534E` | `#33302D` / `#C9C3BC` |

Every content/container pair is ≥ 4.5:1. No tint is orange, so none competes with the accent.

**Hash rule (stable across devices and renames):** hash the bot id, not its display name.

```kotlin
fun identityIndex(id: String): Int {
    var h = 0x811C9DC5.toInt()                 // FNV-1a 32-bit
    for (b in id.encodeToByteArray()) { h = (h xor (b.toInt() and 0xFF)) * 0x01000193 }
    return Math.floorMod(h, 7)   // bots use 0–6
}
```

Groups and rooms always use tint 7 (Stone), which no bot can get, with the `groups` symbol. Hands clients use the same rule on the client id.

**Rule:** identity tints appear only inside avatars (and the room avatar stack). They never colour text, buttons or rows.

### 2.3 Typography (additions)

| Role | Size / line height / weight | Use |
| --- | --- | --- |
| `transcript` (new) | 16 / 24 / 400 | Assistant and user message bodies |
| `voiceCaption` (changed) | 22 / 30 / 500 (was 26/34) | Latest voice reply |
| `codeDisplay` (new) | Geist Mono 30 / 36 / 500, letterSpacing 4.sp, `tnum` | Pairing code |

Everything else is unchanged. Hands drops `HandsType` entirely (WP-H0).

### 2.4 Button hierarchy

Replace `enum class ActionKind { PRIMARY, GHOST, DANGER }` with:

```kotlin
enum class ActionKind { PRIMARY, SECONDARY, TERTIARY, DANGER, DANGER_CONFIRM }
@Deprecated("Use SECONDARY") val GHOST = ActionKind.SECONDARY   // keep source compatibility for one release
```

| Kind | Fill | Content | Border | When |
| --- | --- | --- | --- | --- |
| PRIMARY | `action` (ink) | `onAction` | none | One per screen region: Connect, Start service, Pair an agent, Allow |
| SECONDARY | `surfaceMuted` | `textPrimary` | none | Everything else that is a button |
| TERTIARY | none | `textPrimary`, underline none | none | Low-weight actions: Try the sample workspace, Sign in with a password, Deny |
| DANGER | none | `danger` | 1 dp `danger` at 40% alpha | Stop control, Turn off remote access, Revoke, Stop sharing |
| DANGER_CONFIRM | `danger` | `onDanger` | none | Only the confirm button inside an irreversible confirmation dialog (Delete chat, Revoke all) |

Shared geometry: min 48 × 48 dp, horizontal padding 16 dp, radius `shapes.medium` (10 dp), label `button` role, **always centred** (today GHOST is left-aligned, which made buttons read as fields). Disabled is the same shape with `surfaceMuted` fill and `textTertiary` content, never an outline. Busy keeps the label and adds a 16 dp spinner before it.

Exactly one filled-danger control exists outside dialogs: the **End call** button in voice (the universal phone convention).

### 2.5 Scroll edge (new)

`@Composable fun TopScrollEdge(visible: Boolean, modifier: Modifier = Modifier)`: a 1 dp `border`-coloured line that fades in and out over `CompanionMotion.SnapMs`. Each scrolling surface draws it at its own top edge, so headers never need scroll state. Use `listState.canScrollBackward` (or `scrollState.value > 0`). Content inside a list gets `contentPadding(top = 8.dp)` so the first line never touches the header.

### 2.6 Call controls

`CallControl(symbol, label, active, onClick, danger = false)` lives in `app/VoiceDock.kt` (WP-C1).

- 64 dp circle, 28 dp symbol, `meta` label 6 dp below, 72 dp column width, 56 dp gutters.
- Inactive: `surfaceMuted` fill, `textPrimary` symbol.
- Active (muted, speaker on): `ink` fill, `onInk` symbol.
- Danger (end): `danger` fill, `onDanger` symbol.

### 2.7 Avatar (new shared component)

`@Composable fun IdentityAvatar(id: String, name: String, size: Dp = 40.dp, group: Boolean = false)` in `core-design/Chrome.kt`.

- A circle in the tint container, with the first grapheme of `name` uppercased in the tint content colour.
- Text size is 0.42 × the avatar size, SemiBold.
- When `group` is true it shows the `groups` symbol instead, at 0.5 × size.
- Sizes: 40 dp in rosters, 28 dp in the chat header, 20 dp beside speaker names, 24 dp in the room stack (overlapping by 8 dp, 2 dp `background` ring).
- This replaces `ProfileGlyph`, `BotAvatar` (BotsScreen.kt:308) and the 32 dp letter tile in `BackendRosterRow`.

### 2.8 Other shared components (core-design, WP-DS)

- `EmptyState(symbol: String, title: String, body: String, action: String?, onAction: (() -> Unit)?)`, placed at the top 30% of the available height:
  - Symbol: 32 dp inside a 64 dp `surfaceMuted` circle.
  - Title: `titleSmall`, 16 dp below the symbol.
  - Body: `secondary`, centred, max width 280 dp, 6 dp below the title.
  - Action: PRIMARY button, 20 dp below the body.
- `SegmentedControl(options: List<String>, selected: Int, onSelect: (Int) -> Unit)`:
  - Track: `surfaceMuted`, radius 12 dp, 4 dp inner padding.
  - Selected segment: `surface` fill with a 1 dp `border` outline, radius 9 dp. Labels are `label`; selected uses `textPrimary` SemiBold, others `textSecondary`.
  - Each segment is ≥ 48 dp tall. No radio dots.
  - At ≥ 1.3× font scale it becomes a vertical list with a trailing check.
  - Used by Connect (runtime picker) and Hands (tabs).
- `FilterChipRow(options: List<Pair<String,Int?>>, selected, onSelect)`:
  - Horizontally scrolling chips, 32 dp visual inside a 48 dp target, pill shape, 8 dp gaps.
  - Selected: `ink` fill, `onInk` label. Unselected: `surfaceMuted`.
  - The count shows only when it is > 0 and the chip is Unread ("Unread 3").
- `HeaderContext(status: ConnectionStatus, host: String, agent: String?, onHost, onAgent, agentEnabled)`: move the private `ConnectionContext` and `ContextChip` from CompanionShell.kt:1117 into core-design unchanged, so the backend workspace shell uses the same header row.

## 3. Companion screens

Page inset is 20 dp (`CompanionSpace.Page`) throughout. ASCII frames are 360 dp wide.

### 3.1 Shared header (both shells)

```
┌──────────────────────────────────────────┐
│ Bots                          (⌕)  (+)    │  title role 22/28, actions 48dp
│ ● Connected   [▭ Hermes ▾]                │  HeaderContext, 48dp chips
└──────────────────────────────────────────┘
```

- **Backend workspace:** replace the `backend.sample.banner` row ("▭ Hermes ›", BackendWorkspaceScreen.kt:114–135) with `PageToolbar(context = { HeaderContext(...) })`.
  - Status: CONNECTING while `state.connecting`, OFFLINE when `state.error` is a connection error, else CONNECTED.
  - Host chip opens Connections. No agent chip on Bots.
  - Sample mode: the status word is "Sample", with a hollow dot.
- **Classic shell:** unchanged apart from the move to core-design.
- **Remove:**
  - `titleSuffix` counts ("Bots 4", "Chats 0").
  - The `groups`/`tune` profile-switch icon on Bots. The roster is the picker; the agent chip stays on Chats and in chat.
- **New:** one `add` symbol labelled "New" on both Bots and Chats (no pencil). Its menu is unchanged.

### 3.2 Bots roster (`BackendRoster` + classic `BotsScreen.ConversationRow`)

```
│ (A)  ash                          2:14 PM │  row min 72dp, avatar 40dp
│      Inbox: 3 new from Priya · …          │  secondary, 1 line, ellipsis
│      ──────────────────────────────────── │  hairline inset 72dp (aligned to text)
│ (C)  coder                                │
│      No messages yet                      │  textTertiary
```

- **Row:** 72 dp minimum, 12 dp vertical padding, and an avatar–text gap of 12 dp.
  - Title is `rowTitle`. Unread rows use Bold weight and an accent unread pill ("3") at the end of the row.
  - The timestamp is `meta` `textSecondary`, top-aligned with the title.
- **Preview rule** (both shells; implement as `MessagePreview.rosterLine(text, fromUser)` in core-model or domain):
  1. Strip markdown (existing `MessagePreview.plain`).
  2. Take the first non-blank line.
  3. Collapse whitespace.
  4. If the line contains 3 or more ` · ` separators or an email address, treat it as structured output and show the first segment only, followed by "…".
  5. Prefix "You: " when the last message is the user's.
  6. Show 1 line with ellipsis.
  7. Blank → "No messages yet" in `textTertiary`.
- **Tabs:** show the "All / Bots / Groups" `FilterChipRow` only when the host has at least one group; otherwise no tab row at all. Counts never appear here.
- **Sort:** remove the `backend.sort` reverse button. The roster is always sorted by last activity, then name.
- **Hairlines:** inset 72 dp, not full width. No hairline under the last row.
- **Empty:** `EmptyState("smart_toy", "No bots on this host", "Create a bot in Hermes, then refresh.", "Refresh")`.
- **Search empty:** `EmptyState("search", "No matches", "Try another name or word.", null)`.

### 3.3 Chats roster (`BackendThreadRoster` + classic `ThreadsScreen`)

```
│ Chats                          (⌕)  (+)   │
│ ● Connected  [▭ Hermes ▾] [🤖 coder ▾]     │
│ (All) (Unread 3) (Rooms) (Archived)       │  FilterChipRow, one row
│ (C) Ticket mint fails after 30s     2:14  │  title = chat title
│     coder · You: can you pull the journal │  bot name · preview
```

- **Filters:** one `FilterChipRow`: All, Unread, Rooms, Archived.
  - Rooms appears only if any room exists; Archived only if any chat is archived.
  - Classic `SortRow` (ThreadsScreen.kt:365) collapses into this row: the two stacked "Recently created ▾ / Your conversations ▾" buttons are removed. Sort becomes the last chip, "Sort: Recent ▾", opening the existing dropdown. The ownership filter moves into the same dropdown as a second group.
- **Row:** same row spec as Bots. The avatar is the bot's tint and the title is the chat title. The second line is `bot name · preview` (bot name is `meta` Medium).
- **Empty:** `EmptyState("chat_bubble", "No chats yet", "Start a conversation with one of your bots.", "New chat")`. The action opens the existing New menu.

### 3.4 Chat (`feature-chat/ChatScreen.kt`)

```
┌──────────────────────────────────────────┐
│ ←  (K) knight                    (🤖) (⋯) │  BarTitle 16, avatar 28dp, subtitle hidden
├──────────────────────────────────────────┤  TopScrollEdge when scrolled
│                 ┌──────────────────────┐ │
│                 │ Hi Knight, Rook here.│ │  user bubble, right, max 80%
│                 └──────────────────────┘ │
│                              Sending…    │  meta, only when not Sent
│ (K) knight                               │  20dp avatar + label, first of run only
│ what'z up                                │  transcript 16/24, no bubble
│ [⧉] [🔊] [↻] [⋯]                          │  only under the latest reply
│                                          │
│ ╭──────────────────────────────────────╮ │
│ │ Message knight…              🎤  (↑) │ │  floating composer
│ ╰──────────────────────────────────────╯ │
└──────────────────────────────────────────┘
```

**Header:**
- Leading back; a 28 dp `IdentityAvatar` + title (`barTitle`, 1 line).
- No host subtitle in a 1:1 chat. Rooms show "3 bots" as the subtitle.
- At most two trailing icons: agent switch (`smart_toy`) and more (`more_horiz`, holding the existing tune/session items).

**User message (`UserRow`, ChatScreen.kt:682):**
- Right-aligned `Box`, `widthIn(max = 0.8f × container)`, `surfaceMuted` fill.
- Shape `RoundedCornerShape(14.dp, 14.dp, 6.dp, 14.dp)`; padding 14 dp horizontal × 10 dp vertical; `transcript` text.
- Remove the "You" label, the full-width band and the trailing `Hairline()`.
- **Delivery:** nothing when SENT. Otherwise a right-aligned `meta` line under the bubble, 4 dp gap:
  - "Sending…" with a 12 dp spinner.
  - "Waiting to send · host offline" (queued).
  - "Checking delivery" (uncertain), plus a TERTIARY "Check".
  - "Not sent" in `danger`, plus a TERTIARY "Retry".
- Long-press keeps the actions sheet.

**Assistant message (`AssistantRow`, ChatScreen.kt:780):**
- No bubble, full width, `transcript` text.
- Speaker line (20 dp avatar + name, `label` `textSecondary`) only on the first message of a speaker run, using `transcriptGap`. 1:1 chats show it on the first reply after each user turn.
- State captions ("streaming", "passed", "summary", "@You") move onto the speaker line as `meta` after the name: "knight · writing…". The word "streaming" becomes "writing…".
- **Actions row:** only on the latest completed assistant message (`message.id == regenerableId`, or the last non-streaming assistant message when regenerate is unavailable).
  - Row: 4 dp above, left-aligned, 40 dp visual icons inside 48 dp targets, `textTertiary`.
  - Order: copy, read aloud, regenerate, more.
  - Every other message gets actions only through long-press (`messageActions` modifier, already present).

**Tool row (`ToolRow`, ChatScreen.kt:1012):**
- One line, `surfaceMuted`, radius 8 dp, 8 × 6 dp padding, a 16 dp symbol and `meta` text.
- Format: "Ran terminal · journalctl -u hermes-gateway · 1.2s". While running: "Running terminal…".
- Remove the trailing lone dot. Expanding stays as is.

**Rhythm:** `transcriptGap` becomes 20 dp between turns (user↔assistant, or a speaker change) and 6 dp within a turn. The list gets 8 dp top padding and draws `TopScrollEdge(listState.canScrollBackward)`.

**Composer (`MarkdownComposer`, MarkdownComposer.kt:135):**
- Container: `surface` fill, 1 dp `border`, `RoundedCornerShape(24.dp)`, horizontal margin 12 dp, bottom margin 8 dp above the safe area.
- The chat background shows around it; drop the `VoidSurface` full-width band.
- Inner padding: 16 dp start, 4 dp end, 4 dp vertical. Inactive height is 56 dp.
- Placeholder: "Message knight…" (`composer` role, `textTertiary`).
- Leading `+` only while active (existing rule). The Model and Reasoning chips show the real values ("Sonnet 5.5", "Medium"), not the words "Model ▾", as SECONDARY chips 32 dp tall.
- **Send (`ComposerButton` for `chat.send`):** a 40 dp **circle** inside the 48 dp target. Remove the borders on all composer buttons.
  - Has content → `accent` fill, `onAccent` arrow.
  - Empty → `surfaceMuted` fill, `textTertiary` arrow, still the same circle (so it no longer reads as an empty checkbox).
  - Streaming interrupt → `ink` fill, `onInk` stop square (replaces the tan warn square).
  - Steer → `accent` fill with the steer glyph.
- Mic: a plain 48 dp icon button, `textSecondary`. When listening, an `accentContainer` circle with an `accent` stop glyph.

**Room bar (`RoomBar`, ChatScreen.kt:1251):** one row, 56 dp.

```
│ (C)(O)(A) +   Paused · turn limit reached   Continue  (⋯) │
```

- Room avatar stack: up to 4 avatars, then a "+N" `meta`. Tapping the stack opens the member list (the existing add flow).
- Status: `meta`. "Paused · turn limit reached" replaces "Paused · budget" and "paused · budget of 12 turns reached". Live rooms show "coder is replying…".
- One TERTIARY "Continue", shown only when paused. It continues 6 turns; the "+6" suffix is dropped. `RoomFloorStrip` is removed; its info lives in the status text.
- Overflow holds Summarize, Summary options and Rename.
- **Mention chips:** full bot name in lowercase as stored ("@coder", not "@COD").
  - Remove every `name.take(3).uppercase()` (3 sites, incl. BackendWorkspaceScreen.kt:157 and 221). Only `ProfileRef.code` stays as an internal id, and it must never be displayed.
  - The "To" label is vertically centred with the chips.

### 3.5 Voice call (`VoiceControlsSheet`, VoiceDock.kt:106)

```
┌──────────────────────────────────────────┐
│ ✕   coder                          (💬)   │  title = bot, subtitle = chat title (meta)
│     Release notes review                  │
│                                          │
│                ╭──────╮                   │
│              ╭─┤      ├─╮                 │  level orb 160dp, halo up to 1.35×
│              ╰─┤  ●   ├─╯                 │
│                ╰──────╯                   │
│              Hearing you…                 │  label role, textSecondary
│                                          │
│  You: Check the Companion prototype.      │  secondary, textSecondary, 2 lines
│  Ready to review: a compact bot roster,   │  voiceCaption 22/30, ≤ 4 lines
│  correct speaker names and …              │
│                                          │
│              Stop speaking                │  TERTIARY, only while speaking
│     ( 🎤 )       ( 🔊 )       ( ☎ )        │  CallControl 64dp
│      Mute        Speaker       End        │
└──────────────────────────────────────────┘
```

**Orb** (`VoiceOrb(state)`, replaces `VoiceLevelMeter`): a 160 dp circle centred at 34% of the height. It reads `VoiceInputLevel.value`.

| Stage | Fill | Halo | Motion |
| --- | --- | --- | --- |
| Preparing / connecting | `surfaceMuted` | none | none |
| Listening | `surfaceMuted` with a 2 dp `borderStrong` ring | none | none |
| Hearing you | `accent` | `accent` at 18% alpha, scale 1.0 → 1.35 × level | spring, 120 ms |
| Understanding / waiting | `ink` | none | alpha 0.55 ↔ 1.0, 1200 ms |
| Speaking | `ink` | `ink` at 10% alpha, scale with playback level when available, else a 1.0 ↔ 1.12 1600 ms breathe | |
| Muted | `surfaceMuted` | none | none; the `mic_off` symbol (40 dp, `textSecondary`) sits centred |

With reduced motion (`LocalCompanionMotion` / system animator scale 0), the halo and pulse are disabled and only the fill colours change.

**Text:**
- Stage label is `voiceStageLabel(state)` (unchanged copy).
- Captions show only the latest user caption and the latest reply. The full transcript is in the chat (the 💬 action).
- The hint line (VoiceDock.kt:144–155) shows only for muted ("Listening resumes when you unmute."), approval ("Open the chat to review the request.") and system speech (the existing copy). Remove the others.

**Controls:** three `CallControl`s.
- Mute: active = muted, shows `mic_off`.
- Speaker: active = loudspeaker on.
- End: danger.
- Labels: "Mute"/"Unmute", "Speaker", "End". Content descriptions keep the current full sentences.
- Remove the `VoiceToggle` tiles and their second-line details ("Tap to mute", "Loudspeaker", "Ends session").

**VoiceDock** (the compact in-chat bar) is unchanged except that "End" becomes a DANGER-kind compact text button, and it adopts the 24 dp orb as its leading glyph.

### 3.6 Device tab

- **Backend Hermes connection (`BackendUnavailableSurface`, SampleWorkspaceSurfaces.kt:147):** replace the paragraph, outlined button and footnote with `EmptyState("pan_tool", "Phone control is set up in Hermes", "Open the full Hermes controls to pair Hands and choose what your agents can do on this phone.", "Open Hermes controls")`, plus a `meta` line below: "You can stop control at any time from Hands."
- **Classic `DeviceScreen`:**
  - Group rows with `GroupedSection`.
  - Values ("Phone", "coder") use `secondary`, not `meta`.
  - The "Open Hands / Disconnect" pair: Open Hands is SECONDARY, Disconnect is DANGER.
  - "Checking…" connection type shows a 12 dp spinner and the word "Checking".
  - Method labels: see the copy table. Never show "Uses Hybrid".
- **Confirmation dialogs** (Forward notifications / transcripts): use `AlertDialog` with the `scrim` token and `surface` container, so they never paint over page content without a scrim. Confirm is PRIMARY, Cancel is TERTIARY.

### 3.7 More sheet (`NavigationMoreSheet`, AppNavigation.kt:253)

Three titled groups (section labels in `meta` `textSecondary`, sentence case, 20 dp inset, 16 dp above each group):

| Group | Rows (label · one-line description) |
| --- | --- |
| Tools | Schedules · Scheduled jobs and reminders · Coding sessions · Terminals and coding agents · Code review · Changes, files and commits |
| Connections | Hermes hosts · Paired computers and alerts · Other agent apps · Connect OpenClaw or Codync |
| App | Appearance · System, light or dark → value · Settings · Preferences, speech and lock |

- **"Agent profiles" leaves More.** Profiles are the Bots tab plus the header agent chip. Before deleting the row, the WP-C2 coder must confirm `MainTab.PROFILES` has no function missing from Bots (edit, default model). If something is missing, keep the row as "Profiles · Manage Hermes profiles" in Tools.
- Dividers: remove the stray `HorizontalDivider` (its 4 dp outer padding misaligned it). Group spacing replaces it.
- Icons: all `StudioSymbol` outlined, 24 dp, `textSecondary`: `schedule`, `terminal`, `difference`, `computer`, `hub`, `palette`, `settings`.
- Row: 56 dp min; title `button` role; description `meta`.

### 3.8 Connect (`backend/ConnectionSetup.kt`)

```
│ (▣) Companion                             │
│                                          │
│ Connect to your Hermes                    │  display 30/36
│ Chat with your agents from this phone.    │  secondary
│ [ Hermes | OpenClaw | Codync ]            │  SegmentedControl
│ ┌ Name (optional) ─────────────────────┐ │  HairlineField label inside
│ │ Hermes                               │ │
│ └──────────────────────────────────────┘ │
│ ┌ Hermes address ──────────────────────┐ │
│ │ https://hermes.local:9119            │ │
│ └──────────────────────────────────────┘ │
│ Find it on the computer that runs Hermes. │  meta helper, one line
│ Sign in with a password                   │  TERTIARY
│ Saved connections                         │  GroupedSection rows
│ [            Connect            ]         │  PRIMARY, pinned bottom
│        Try the sample workspace           │  TERTIARY
```

- `RuntimePicker` / `RuntimeSegment` (ConnectionSetup.kt:127–156) → `SegmentedControl`. Remove `RadioButton`.
- `SetupField` (ConnectionSetup.kt:115) passes `label = label` into `HairlineField` instead of rendering a `Text` above it. The field keeps a 56 dp minimum.
- Helper copy: "Find this address on the computer that runs Hermes, for example https://hermes.local:9119."
- While connecting, the PRIMARY Connect button stays filled with a spinner and the label "Connecting…". It never turns into an outlined box.

## 4. Hands (`hands-app`)

WP-H0 (in progress) has already moved `HandsTheme` onto `CompanionTheme`/`CompanionColor`/`CompanionType`, replaced the icon and fixed the render harness. WP-H builds on that. The target: no `Glass*` component, no `HandsType`, no `HandsShapes`, and no `HandsColors` remain in screen code. Hands' own `PageToolbar`, `ActionButton`, `GroupSurface`, `SheetHeading`, `SectionHeader` and `KeyValueRow` in HandsComponents.kt are deleted in favour of the core-design versions.

### 4.1 Header and tabs (`HandsScreen`, MainActivity.kt:386)

```
│ Hands                         [● Ready]   │  title 22/28 + one StatusChip
│ [ Control | Clients | Access | Alerts ]   │  SegmentedControl, opaque, sticky
├──────────────────────────────────────────┤  TopScrollEdge when content scrolled
```

- Delete the `PageToolbar("Hands", "AGENT · ONLINE")` subtitle (MainActivity.kt:434).
- **`StatusChip(text, tone)`** (core-design; pill, `surfaceMuted`, an 8 dp dot, `caption` text):

  | State | Chip text | Dot |
  | --- | --- | --- |
  | Service off | Off | hollow `textTertiary` |
  | Serving, no controller | Ready | `ink` |
  | Controller armed | Agent in control | `accent`, with an `accentContainer` chip fill |
  | Private entry | Private entry | `warning` |

- The Session section no longer repeats the status pill.
- **Tabs:** `SegmentedControl` on a `background`-coloured sticky band. Content scrolls **under** the band and is clipped by it, which fixes text bleeding under the tabs.

### 4.2 Control tab

Flat `GroupedSection`s with no cards (`HandsSection` at MainActivity.kt:862 becomes `GroupedSection`):

- **Session**
  - Status row, always present: `PreferenceRow("Status", value)`. Values: "Off", "Ready for an agent", "Research agent is in control", "Private entry is on".
  - Buttons by state:
    - Off: PRIMARY "Start service".
    - Ready: SECONDARY "Stop service".
    - Armed: DANGER "Stop control" + SECONDARY "Stop service".
    - Private entry: PRIMARY "Finish private entry".
  - `PreferenceToggle("Always on", "Start automatically after a restart or update.")`.
  - Battery restriction: `StatusStrip(tone = warning)` "Battery saver may stop Hands in the background." with the action "Allow".
- **Agent screen** (was "Work screen"): three radio rows (leading 24 dp radio, title `rowTitle`, description `secondary`):
  - "Automatic" — "A separate screen while locked, your screen while unlocked."
  - "Separate screen" — "Agents work on a hidden screen while you use your phone. Needs Shizuku and Android 14."
  - "This screen" — "Agents use the screen you see."
  - Footer row: `meta` state ("No agent screen open" / "Agent screen 2 is open") + SECONDARY "Open agent screen" / DANGER "Close agent screen".
- **Control method** (was "Control engine"):
  - "Automatic" (was Hybrid) — "Uses Accessibility on your screen and Shizuku for the separate screen."
  - "Shizuku" — "Uses Shizuku for every action."
  - "Accessibility" — "Uses Android Accessibility on your screen."
  - Setup buttons become chevron rows: "Shizuku · Connected / Not allowed / Not installed", "Floating preview · Allowed / Allow", "Notifications · Allowed / Allow".
- **Protected apps:** one `secondary` line, "Hands never opens, reads or controls these apps.", the existing field with its label inside ("Package names, one per line"), and SECONDARY "Save". Add a `meta` note: "Saving ends the current session."

### 4.3 Clients tab

- **Connect an agent:**
  - One line: "Let an agent on another computer use this phone. You approve every new agent."
  - PRIMARY "Pair an agent" (only enabled with remote access on).
  - Drop the HTTP/MCP paragraph. Put it behind a TERTIARY "How agents connect" that opens a sheet with the existing text.
- **Remote access:** `PreferenceToggle("Remote access", "Accept paired agents over Wi-Fi or Tailscale. Encrypted.")`. When on, add rows:
  - "Addresses": each address in `mono`, with a trailing copy icon button.
  - "Phone fingerprint": mono, groups of 4, wrapping, with a copy icon.
  - "Turn remote access off" becomes the toggle itself (no extra red button).
- **Local connection:** row "Local address · 127.0.0.1:8765" + SECONDARY "Create local token", with `meta` "For a computer connected by USB or SSH."
- **Approved agents** (was "Approved clients · 0"): no count in the title.
  - Each row: `IdentityAvatar(client.id, client.label)` + label + `meta` "Last used 2 min ago", with a trailing DANGER-text "Remove".
  - Empty → a `secondary` line "No agents yet."
  - Footer: DANGER "Remove all" (opens a DANGER_CONFIRM dialog), shown only when there is at least one client.

### 4.4 Access tab

```
│ Choose what agents can use. Each one still │  secondary, 2 lines max
│ needs you to start control.                │
│ ┌──────────────────────────────────────┐   │  ONE GroupSurface
│ │ ✉  Read SMS              [ Allow ]   │   │  row 64dp; SECONDARY Allow 40dp
│ │    Message history while in control  │   │
│ │ ──────────────────────────────────── │   │
│ │ 👤 Contacts                Allowed ✓ │   │  meta textSecondary + check
│ │    Names and phone numbers           │   │
│ └──────────────────────────────────────┘   │
│ Android app settings                       │  TERTIARY
```

- Replace every per-permission `GlassCard` + `ProtocolStatus` + `ActionButton` block (MainActivity.kt:~635–672) with `PermissionRow(symbol, title, description, granted, onAllow, onManage)`.
  - Leading 24 dp `StudioSymbol`; title `rowTitle`; description `secondary`, 1–2 lines.
  - Trailing: SECONDARY "Allow" (40 dp visual, 48 dp target) when not granted; otherwise "Allowed" + `check` (tapping it calls `onManage`).
  - Hairline between rows, inset 52 dp.
- The secure-settings "Run this once from a connected computer…" helper becomes an expandable row under its permission: TERTIARY "Show command", which reveals the mono command and a copy icon.
- The intro copy is in the copy table. The installer-restriction paragraph becomes a `meta` footer.

### 4.5 Alerts tab and Notification settings (`NotificationSettingsActivity`, `HandsNotificationAppPicker`)

- **Alerts:**
  - `PreferenceRow("Notification sharing", value = "Off" | "On · 3 apps · titles" | "Paused")` with a chevron to settings. Remove the duplicated pill and the contradictory "Notification sharing is off" sentence; the value is the single source.
  - Action: SECONDARY "Set up sharing" when off. When on: DANGER "Stop sharing" plus a chevron row "Notification access · Allowed".
- **Settings activity:**
  - Header "Notification sharing" with a `StatusChip` (no "SHARING ENABLED" caption).
  - Radio groups (Recipient, Scope, Allowed content, Retention) use trailing `RadioButton`s instead of "Selected" pills.
  - Footer: PRIMARY "Save" + TERTIARY "Cancel", pinned.
- **Recipient labels:** show the client's display name. If that's missing, use "Agent ending 4F2A" (last 4 of the id). Never `take(n)` an id ("Client workstat").
- **App picker:** core-design `SearchField` (no 🔍 emoji). Rows have a 40 dp app icon, the app name, the package in `meta`, and a trailing checkbox instead of "Selected / Observe" tags. "1 app selected" sits in the toolbar subtitle.

### 4.6 Pairing sheet (`RemotePairingPanel`, MainActivity.kt:705)

```
│ Pair an agent                        ✕    │  SheetHeading
│ Give this code to your agent, then approve │  secondary
│ its request here.                          │
│ ┌──────────────────────────────────────┐  │  surfaceMuted plate, radius 10
│ │            1234 5678                 │  │  codeDisplay, textPrimary
│ │      Expires in 1:57 · single use    │  │  meta
│ └──────────────────────────────────────┘  │
│ [ Share with agent ]  [ Copy ]             │  PRIMARY + SECONDARY
│ Addresses                                  │  meta label
│ https://192.168.1.100:8766            ⧉   │  mono rows, no box
│ Fingerprint                                │
│ ab12 cd34 ab12 cd34 …                  ⧉   │
```

- The code is grouped 4+4 and is not blue. Remove the bordered box around endpoints and fingerprint (no nested boxes).
- **Pending request** (replaces `GlassStatusPill("Agent Connection Request", "PENDING")`):
  - Title "Allow Research workstation to connect?" (`titleSmall`).
  - `meta` "From 100.105.213.54".
  - `secondary` "It gets its own key that you can remove at any time."
  - PRIMARY "Allow" + TERTIARY "Deny" (`danger` content colour).
- "Pairing is closed." becomes `meta` "Pairing closes when this sheet closes."

### 4.7 Other Hands surfaces

`ConnectActivity`, `SecureEntryActivity` and `RecorderSettingsActivity` get the same treatment: core-design theme, `PageToolbar`/`SheetHeading`, grouped rows and the button hierarchy. No layout redesign beyond that.

## 5. Launcher icons (matching pair)

Both icons use the same 108 dp adaptive canvas, the `#161514` ink background, `#FAFAF9` 3 dp round-capped strokes, and one `#F59A52` accent element. Safe zone: a circle of radius 33 centred at (54,54). Companion keeps its current foreground (`app/src/main/res/drawable/ic_launcher_foreground.xml`, robot head). Hands gets a pointing hand with a tap ripple.

`hands-app/src/main/res/mipmap-anydpi-v26/ic_launcher.xml`:

```xml
<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">
    <background android:drawable="@drawable/ic_launcher_background" />
    <foreground android:drawable="@drawable/ic_launcher_foreground" />
    <monochrome android:drawable="@drawable/ic_launcher_monochrome" />
</adaptive-icon>
```

`hands-app/src/main/res/drawable/ic_launcher_background.xml`:

```xml
<shape xmlns:android="http://schemas.android.com/apk/res/android"><solid android:color="#161514" /></shape>
```

`hands-app/src/main/res/drawable/ic_launcher_foreground.xml`:

```xml
<?xml version="1.0" encoding="utf-8"?>
<!-- Hands: pointing hand with a tap ripple, Studio colours. Pairs with Companion's robot. -->
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    android:width="108dp" android:height="108dp" android:viewportWidth="108" android:viewportHeight="108">
    <!-- tap ripple -->
    <path android:pathData="M47,29a7,7 0 0,1 10,0" android:strokeColor="#F59A52" android:strokeWidth="3"
        android:strokeLineCap="round" android:fillColor="#00000000" />
    <path android:pathData="M43,25a13,13 0 0,1 18,0" android:strokeColor="#F59A52" android:strokeWidth="3"
        android:strokeLineCap="round" android:fillColor="#00000000" />
    <!-- hand: index finger, two knuckles, palm and thumb -->
    <path android:pathData="M48,65L48,39a4,4 0 0,1 8,0L56,57 M56,55L56,53a4,4 0 0,1 8,0L64,57 M64,57L64,55a4,4 0 0,1 8,0L72,67c0,9 -7,16 -16,16L54,83c-5,0 -9,-2 -12,-6L33,65a4,4 0 0,1 6,-5L48,67"
        android:strokeColor="#FAFAF9" android:strokeWidth="3" android:strokeLineCap="round"
        android:strokeLineJoin="round" android:fillColor="#00000000" />
</vector>
```

`ic_launcher_monochrome.xml`: the same three paths with `#FFFFFF` strokes.

**Manifest:** `android:icon="@mipmap/ic_launcher"` and `android:roundIcon="@mipmap/ic_launcher"` on the Hands `<application>` (it currently points at `@drawable/ic_hands`). Delete `ic_hands.xml` once nothing references it; any in-app use switches to `StudioSymbol("pan_tool")`. If the ripple reads as clipped in the Pixel launcher circle mask, move both ripple arcs down by 2 (y 29→31, 25→27) rather than shrinking the hand.

## 6. Copy table (old → new)

Fix source strings; never rely on render-time case mapping.

| Where | Old | New |
| --- | --- | --- |
| SampleWorkspaceSurfaces.kt:147 | Use Hermes's existing Device controls for this connection. Studio does not enable phone control. | (EmptyState) Phone control is set up in Hermes / Open the full Hermes controls to pair Hands and choose what your agents can do on this phone. |
| SampleWorkspaceSurfaces.kt:150 | Your phone's ARM switch, permissions and protected-app rules remain in control. | You can stop control at any time from Hands. |
| DeviceScreen.kt:370 | Uses Hybrid (fallback `Uses ${backend}`) | hybrid → "Automatic control"; shizuku → "Uses Shizuku"; accessibility → "Uses Accessibility"; root → "Uses root access"; unknown → null (show nothing) |
| BackendRoster.kt:76 / :36 | All 0 · Unread 0 · Rooms 0 · Bots 4 · Groups 0 | All · Unread 3 (count only when > 0) · Rooms · Archived |
| BackendWorkspaceScreen.kt:86 | Bots 4 / Chats 0 (title suffix) | Bots / Chats |
| BackendRoster.kt:105 | Open a bot to start a conversation, then return here to browse its chats. | (EmptyState) No chats yet / Start a conversation with one of your bots. / New chat |
| BackendRoster.kt:51 | No bots returned by this host. Refresh or create one where supported. | (EmptyState) No bots on this host / Create a bot in Hermes, then refresh. / Refresh |
| Roster preview | Personal · mail.me.nyx@gmail.com · 0 unread None. Side · raju911200… | Personal… (structured-output rule, §3.2) |
| ChatScreen UserRow | You (label) / Sent | (no label) / (nothing when sent) |
| ChatScreen UserRow | Queued · sends when the host reconnects | Waiting to send · host offline |
| ChatScreen UserRow | Failed | Not sent |
| AssistantRow | streaming | writing… |
| RoomBar | Paused · budget / paused · budget of 12 turns reached / Continue +6 | Paused · turn limit reached / Continue |
| Mentions, profiles | @COD @OPS @ASH (`take(3).uppercase()`) | @coder @ops @ash |
| VoiceToggle | Mic on / Tap to mute · Speaker on / Loudspeaker · End voice / Ends session | Mute · Speaker · End |
| VoiceControlsSheet title | Voice · Coder | coder (title) + chat title (subtitle) |
| AppNavigation.kt:246 | Coding agents · Agent terminals and coding sessions | Coding sessions · Terminals and coding agents |
| AppNavigation.kt:249 | Hosts · Connection status, alerts and saved hosts | Hermes hosts · Paired computers and alerts |
| AppNavigation.kt:272 | Agent apps · Hermes, OpenClaw and Codync connections | Other agent apps · Connect OpenClaw or Codync |
| AppNavigation.kt:244 | Agent profiles · Choose your Hermes assistant | (removed, §3.7) |
| ConnectionSetup | Connection name (optional) | Name (optional) |
| ConnectionSetup | The address of your Hermes dashboard, like https://hermes.local:9119. You can find it on the computer that runs Hermes. | Find this address on the computer that runs Hermes, for example https://hermes.local:9119. |
| Hands toolbar | AGENT · ONLINE / PHONE · OFF + OFF / ONLINE pill | (chip) Off / Ready / Agent in control |
| Hands Session | Control · Off / Active controller · Research agent / Ready for a controller | Status · Off / Research agent is in control / Ready for an agent |
| Hands Session | Start the service and choose a screen for control. | (removed; the PRIMARY Start service says it) |
| Hands Session | Always-on host / Auto-start after reboot or updates and recover if closed in the background. | Always on / Start automatically after a restart or update. |
| Hands Session | Battery optimization is restricting background reliability on this phone. / Allow unrestricted battery | Battery saver may stop Hands in the background. / Allow |
| Hands | Work screen / Auto (adaptive) / Separate agent screen / Phone screen | Agent screen / Automatic / Separate screen / This screen |
| Hands | Control engine / Hybrid | Control method / Automatic |
| Hands | Virtual display auto-launches on demand when locked | Opens automatically when the phone is locked |
| Hands | Agent display 2 · floating preview | Agent screen 2 is open |
| Hands Clients | Any authorized agent or app can use Hands… / Use the encrypted HTTP API directly or the optional MCP bridge over LAN or Tailscale… | Let an agent on another computer use this phone. You approve every new agent. (+ TERTIARY "How agents connect") |
| Hands Clients | LAN / Tailscale / Remote access · On · encrypted TLS / Enable LAN / Tailscale | Remote access (toggle) / Accept paired agents over Wi-Fi or Tailscale. Encrypted. |
| Hands Clients | Pair remote agent / Copy fingerprint / Turn remote access off | Pair an agent / (copy icon) / (toggle) |
| Hands Clients | Phone endpoint · 127.0.0.1:8765 / Create a token for a client using an ADB or SSH tunnel… | Local address · 127.0.0.1:8765 / For a computer connected by USB or SSH. |
| Hands Clients | Approved clients · 0 / No clients connected yet. / Revoke all clients | Approved agents / No agents yet. / Remove all |
| Hands Access | Mobile permissions / Grant only the access you want agents to use. SMS, files and other direct data APIs still need an armed session… | (no heading) Choose what agents can use. Each one still needs you to start control. |
| Hands Access | Read message history only during an approved armed session. | Message history while in control |
| Hands Alerts | Sharing · On + Notification sharing is off. | Notification sharing · On · 3 apps · titles |
| Hands Alerts | Choose notification sharing | Set up sharing |
| Notification settings | SHARING ENABLED / Notification approval | (chip only) / (removed duplicate heading) |
| Notification settings | Client workstat / Client companio | Research workstation / Companion on this phone (display name; fallback "Agent ending 4F2A") |
| App picker | 🔍 Search apps / Selected / Observe | Search apps / (checkbox) |
| Pairing | Share these instructions with your agent or enter this code in your agent's pairing setup, then approve its request here. | Give this code to your agent, then approve its request here. |
| Pairing | Expires in 117 seconds · one use | Expires in 1:57 · single use |
| Pairing | Share to agent / Copy instruction | Share with agent / Copy |
| Pairing | Agent Connection Request · PENDING / Approve agent / Deny | (title) Allow Research workstation to connect? / Allow / Deny |
| Pairing | This agent receives its own revocable credential and can request control while the service is running. | It gets its own key that you can remove at any time. |

**Sweep rule for coders:** grep the owned files for `"[A-Z]{3,}"` literals, `uppercase()` on display strings, "Studio" in user copy, "ARM"/"armed" in user copy (use "in control"), "MCP", "TLS", "endpoint", "client" (→ "agent") and "Hybrid". Fix every hit or justify it in the PR.

## 7. AGENTS.md changes (draft wording; WP-DS applies them)

Replace the first UI bullet with:

> - Follow the shipped **Studio** design in both Companion and Hands: warm stone neutrals, ink (`#161514` light / `#EDEDEB` dark) for primary actions, and a single burnt-orange accent (`#B04A0B` / `#F59A52`) reserved for send, active voice, unread, selection and "an agent is in control of this phone". Bot identity tints (`palette.identity`) appear only inside avatars. Rounded corners (6–14 dp; pill for chips, the composer and status chips), flat grouped sections, Geist for text and Geist Mono only for code, addresses, fingerprints and pairing codes, Material Symbols through `StudioSymbol`. Hands has no theme of its own. Do not reintroduce neon, glass, iOS system colours, cut corners, scanlines or machine typography.

Add:

> - Buttons follow `ActionKind`: one PRIMARY (ink) per region, SECONDARY tonal for the rest, TERTIARY text for low-weight actions, DANGER as danger text with a faint outline. Filled danger is only for an irreversible confirm in a dialog and for End call. Button labels are always centred.
> - Never show a zero count, the same status twice on one screen, or an internal name (Studio, Classic, ARM, Hybrid, MCP) in user copy. Every empty list uses `EmptyState` with an action when one exists.
> - Chat: user turns are right-aligned `surfaceMuted` bubbles; assistant turns are unbubbled text with the speaker shown once per run. Message actions are visible only under the latest reply; elsewhere they are long-press only. The composer floats as a rounded `surface` container with a circular send button.
> - Scrolling surfaces draw `TopScrollEdge` when scrolled; headers never carry scroll state.

Change "The inactive chat composer is one line with a 48 dp input target." to "…one line inside the floating composer (56 dp tall, 48 dp input target)."

## 8. Work packages

Phase A (lands first, about half a day): **WP-DS** core-design primitives. Phase B (parallel): **WP-H**, **WP-C1**, **WP-C2**. WP-H0 is already running; WP-H rebases on it.

| WP | Owns (only these files change) | Depends on |
| --- | --- | --- |
| **WP-H0** (running) | `hands-app/.../ui/HandsTheme.kt`, Hands manifest icon attrs, `hands-app/src/main/res/{mipmap-anydpi-v26,drawable}/ic_launcher*`, `ic_hands.xml`, the Hands render-test harness | none |
| **WP-DS** | `core-design/**` (Tokens.kt, Type.kt, Controls.kt incl. `ActionKind`/`ActionButton`, Chrome.kt `IdentityAvatar`, new `EmptyState.kt`, `SegmentedControl.kt`, `FilterChipRow.kt`, `StatusChip`, `TopScrollEdge`, `HeaderContext.kt`), `core-design/src/test/**`, `docs/design/tokens.yaml`, `AGENTS.md`, plus the one-line removal of the private `ConnectionContext`/`ContextChip` from CompanionShell.kt (call-site swap only) | none |
| **WP-C1** | `feature-chat/**` (ChatScreen.kt, MarkdownComposer.kt, ComposerButton.kt, TranscriptRhythm.kt, MessageActions.kt), `app/.../VoiceDock.kt`, `app/src/testDebug/.../StudioVoiceRenderTest.kt`, `feature-chat/src/test/**` | WP-DS |
| **WP-C2** | `app/.../backend/**` (BackendRoster.kt, BackendWorkspaceScreen.kt, ConnectionSetup.kt, SampleWorkspaceSurfaces.kt), `app/.../BotsScreen.kt`, `app/.../AppNavigation.kt`, `app/.../CompanionShell.kt` (header and roster call sites only), `feature-threads/**`, `feature-device/src/main/**`, `feature-connect/**`, core-model/domain `MessagePreview`, and their render tests (`BackendRosterRenderTest`, `BackendStudioFixtureRenderTest`, `ConnectChromeRenderTest`, `StudioGoldenRenderTest`, `StudioLayoutRenderTest`, `StudioThreadActionsRenderTest`, feature-threads and feature-device tests) | WP-DS |
| **WP-H** | `hands-app/src/main/java/**` except `HandsTheme.kt` (MainActivity.kt, ui/HandsComponents.kt, ui/HandsNotificationAppPicker.kt, NotificationSettingsActivity.kt, ConnectActivity.kt, SecureEntryActivity.kt, RecorderSettingsActivity.kt), `hands-app/src/test/**` render tests | WP-H0, WP-DS |

**Overlap notes:**
- `BackendWorkspaceScreen.kt:154–173` passes chat parameters. WP-C1 may add ChatScreen parameters only with defaults, so WP-C2 owns that file without conflict.
- `VoiceDock` is called from BackendWorkspaceScreen; WP-C1 keeps its signature.
- The three `take(3).uppercase()` sites belong to whichever WP owns the file: BackendWorkspaceScreen.kt → C2; any in feature-chat → C1.

## 9. Acceptance checklists

Every WP: render each touched screen in **light, dark and 1.5× text** (and 2.0× for Connect and Hands Control), open each PNG, and attach them to the review. Unit and Robolectric suites for the owned modules must be green. No new `Color(0x…)` literals outside Tokens.kt. No `uppercase()` on display copy.

**WP-DS**
- [ ] The `elements-*` and `appearance-*` goldens show every `ActionKind`, with centred labels, in both themes; disabled is tonal, not outlined.
- [ ] `IdentityAvatar` specimen sheet: all 8 tints in light and dark, with a contrast assertion ≥ 4.5:1 in `CompanionTokensTest`.
- [ ] `identityIndex` unit test: fixed ids → fixed indices (stability).
- [ ] `SegmentedControl` at 1.0× and 1.5× (it stacks at ≥ 1.3×); `FilterChipRow` shows no zero counts.
- [ ] `ComponentStyleBoundaryTest` is still green (no style-name branching); tokens.yaml matches Tokens.kt.

**WP-C1**
- [ ] Chat light and dark: user bubbles right-aligned, ≤ 80% width, no "You", no "Sent".
- [ ] The action row appears under exactly one message, the latest reply.
- [ ] The first visible line is never under the header. The scroll edge appears only when scrolled.
- [ ] Composer floats with background visible around it. Send is a circle in all 4 states (empty, content, streaming stop, steer).
- [ ] Room: one-row bar, avatar stack, full lowercase mentions, a single "Continue".
- [ ] Delivery states (sending, queued, failed, uncertain) are right-aligned under the bubble.
- [ ] Voice: the orb in all 6 stages, three circular controls, at most 2 captions. At 1.5× nothing clips and the controls stay in one row (labels may wrap).
- [ ] Reduced motion: no halo animation.

**WP-C2**
- [ ] Bots and Chats in both shells: the header context row with the status word; no counts anywhere; tinted avatars; inset hairlines; equal row heights for bots without previews ("No messages yet").
- [ ] The ash-style structured preview renders as one clean line.
- [ ] Chats empty and Bots empty show `EmptyState` with a working action. The Device backend surface is an EmptyState.
- [ ] Classic threads: one chip row; the two stacked dropdown buttons are gone.
- [ ] More sheet: three groups, consistent outlined icons, no stray divider, no "Agent profiles" (or the justified fallback).
- [ ] Connect: segmented control without radio dots and no "OpenCla w" wrap; labels inside fields; Connect keeps its filled state while connecting; sample workspace is a text button.
- [ ] Device: no "Uses Hybrid"; dialogs have a scrim.

**WP-H**
- [ ] Hands Control, Clients, Access and Alerts, plus the pairing sheet (code and pending request), Notification settings and the app picker, in light, dark and 1.5×.
- [ ] One status chip only; no ALL CAPS anywhere.
- [ ] Tabs opaque; content never bleeds under them.
- [ ] Access is one grouped list.
- [ ] No filled red buttons (except DANGER_CONFIRM in the Remove all dialog). No blue anywhere. Geist everywhere; mono only for addresses, fingerprints and codes.
- [ ] No emoji; no truncated identifiers.
- [ ] Side by side with Companion's More sheet, a reviewer can't tell the two apps use different systems.
- [ ] Launcher (WP-H0 / WP-H): the Hands and Companion icons read as a pair on a Pixel launcher and the S22. The monochrome themed icon works.

## 10. Follow-ups (out of scope for this release)

- Plugin mention regex (`hermes-plugin/rooms.py:111`): a 32-character host name or a trailing period ("@coder@hub-11.") fails to match, and the turn falls back to all participants. Fix in the plugin and deploy to lab and raj together.
- Hands "Close agent screen" ends all control (`onDisarm`). It predates the revamp; the label should say so, or the action should only close the screen.
- Hands per-address Allow buttons in Access and the battery Allow carry no context in their spoken name.
- **Release gate:** `:app:lintDebug` fails on 6 errors that predate the revamp (VIBRATE in `WakeWordService.kt:127/130`, plus protected-permission and telephony-feature errors in the main manifest), so the preview release job's lint step fails. Fix before release.
- sherpa-onnx versions: `hands-recorder` uses 2.0.3 and the Speech lab pins 2.0.1. Pick one in WP-S3, and consider reusing the recorder's integration for on-device call STT.
- **Wake-word switch wording:** the Device-tab switch "Keep awake during voice" (summary "Only during Companion voice conversations") actually starts `WakeWordService`, an always-on microphone using Android's own recogniser (which may use a network service). The label doesn't say it opens the microphone. Reword, and decide whether it should be on-device only.
- **Global background crash handler:** the on-device speech work added a `CoroutineExceptionHandler` to `appScope` that logs instead of crashing. It is global, so it also hides unrelated background crashes. Keep it narrow if that becomes a problem.
- **Hands flaky test:** `HandsHttpTransferBoundsTest` (192 KiB body over real loopback sockets, 5 s timeout under Robolectric) can fail under a loaded parallel Gradle run; it passed in isolation and on rerun.
- **Speech:** a multilingual model (Hindi mixed with English) is still to come; Parakeet is English-only. Models are pluggable per catalogue entry.
