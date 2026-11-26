# Release revamp, round 2: classic shell, icons and launcher

Status: build-ready, 2026-11-26. Branch `revamp/r2-design` (from `builder/release-revamp` at `ba81ae6`).
Trigger: on the S22 the user found Companion's "icons and layout still wrong". The S22 runs the **classic shell** (native host, `CompanionShell.kt`, `BotsScreen.kt`, `feature-threads`). Round 1 mostly rendered the backend workspace, so the classic shell kept round-0 patterns.

Evidence lives in the session scratchpad (`…/scratchpad/`):

| File | Shows |
| --- | --- |
| `s22/now.png` | Live S22 Bots |
| `r2/light-main.png`, `r2/dark-main.png` | Bots, Chats, chat, room |
| `r2/light-tabs.png`, `r2/dark-rest.png` | Device, Hermes hosts, Agent profiles, Schedules |
| `r2/light-more.png` | Coding sessions, Code review, More, Settings |
| `r2/light-sheets.png` | Profile sheet, voice sheet, voice dock, Appearance |
| `r2/large-main.png`, `r2/large-rest.png` | 1.5× text |
| `r2/symbols.png` vs `r2/nonzero-check.png` | Icon font bug |
| `r2/launcher-icons.png`, `r2/launcher-compare.png` | Current vs proposed launcher icons, masks, themed, beside stock icons |

Rerun the captures with `./gradlew :app:testDebugUnitTest --tests '*ClassicShellReviewRenderTest' --tests '*LauncherIconLayersRenderTest'` and `:hands-app:testDebugUnitTest --tests '*HandsLauncherIconLayersRenderTest'`. They write to `build/reports/classic-review/` and `build/reports/launcher-icon/`.

## 1. Findings

### 1.1 Icons: the symbol font fills outlined glyphs (root cause of the "heavy robot")

`core-design` draws every symbol from `res/font/material_symbols_outlined.ttf`, built by `core-design/tools/build_symbols.py` from the stored SVGs in `tools/material-symbols-source.json`.

- **The SVGs are correct.** They match upstream `materialsymbolsoutlined/<name>_wght300_24px.svg` byte for byte (checked for `smart_toy`, `groups`, `settings`).
- **A nonzero rasterisation of the same contours draws the intended outlines.** `smart_toy` comes out as a hollow head with filled eyes (`r2/nonzero-check.png`).
- **The packaged font draws several glyphs solid.** Through the TrueType path, `smart_toy`, `groups`, `settings`, `palette`, `description`, `volume_up`, `volume_off`, `terminal`, `bar_chart`, `pan_tool` and `shield`-like shapes render as filled silhouettes (`r2/symbols.png`). The Bots nav item (`AppNavigation.kt:175`), the header agent chip (`HeaderContext.kt:60`) and the chat agent switch (`ProfileSwitchAction.kt:20`) therefore show a heavy filled robot next to thin outlines.
- **No call site asks for fill.** The only `filled =` use is `Cyberpunk.kt:156`, for the danger tone. The `_filled` variants (`mic_filled`, `error_filled`, `check_circle_filled`) are deliberate.
- **The weight is also too light for Geist.** It is fixed at 300 (`MaterialSymbol.kt:19, :44`), so strokes are about 1.4 dp at 24 dp, against 15 sp Medium labels.

### 1.2 Launcher icons (`r2/launcher-icons.png`, `r2/launcher-compare.png`)

**Companion** (`app/src/main/res/drawable/ic_launcher_foreground.xml`):
- **Too thin.** Its 3-unit strokes on a 108 canvas read as a wireframe beside WhatsApp, Phone, Kindle and Chrome.
- **Clipped.** The antenna tip (y 19) sits outside the 33-unit safe radius and is clipped by the circle and squircle masks.
- **Odd mouth.** The two-tooth mouth reads as a plug.
- **Lost on dark wallpaper.** The ink tile becomes a dark hole on the S22's dark wallpaper.

**Hands** (`ic_hands_foreground.xml`) has the same thin-stroke look, a tap arc at the edge of the safe zone, and a hand body (`#232220`) that is invisible on ink. They pair with each other, but not with a phone's home screen.

### 1.3 Classic Bots (`s22/now.png`, `r2/light-main.png`)

| # | Problem | Source |
| --- | --- | --- |
| B1 | "Bots 4" title count | `BotsScreen.kt:83` `titleSuffix` |
| B2 | Header ⋯ "Bot options" with Refresh, Show hidden bots, Routines, Connections and Manage hosts, which duplicates More | `BotsScreen.kt:96–103` |
| B3 | A ⋯ on every row (only "Edit bot"), so the time floats left of it, not at the trailing edge | `BotsScreen.kt:168–177` (RosterRow `trailing`) |
| B4 | "Groups" chip shown when there are no groups, because `canCreate` alone shows the row | `BotsScreen.kt:128` |
| B5 | Heavy robot in the nav and agent chip | §1.1 |

### 1.4 Classic Chats (`r2/light-main.png`)

| # | Problem | Source |
| --- | --- | --- |
| C1 | A permanent bordered search field. Bots uses a header search icon, so the two tabs are inconsistent and the field costs 56 dp | `ThreadsScreen.kt:176` |
| C2 | Four heading styles stacked: "Rooms" at Title 22 sp, then "Conversations" label, then "Pinned", then a "2025" year heading | `ThreadsScreen.kt:554–555, 634, 324` |
| C3 | ISO dates ("2025-11-26") and a year group "2025". Bots shows "Nov 24" | `ThreadTime.relative` / `dayGroup` (`domain/ThreadTime.kt:31, :47–48`) |
| C4 | A ⋯ on every row truncates titles to about 12 characters ("Plan the weeke…") | `ThreadsScreen.kt:523` |
| C5 | The room row repeats "coder, ops, ash" as both subtitle and trailing meta | `ThreadsScreen.kt:~624` |
| C6 | The unread pill sits beside the title on rooms but under the time on chats | `ThreadsScreen.kt` room row vs chat row |

### 1.5 Global header

Every main page (Bots, Chats, Device, Hermes hosts, Agent profiles, Schedules, Coding sessions, Code review) carries a "Page options" ⋯ (`CompanionShell.kt:1076–1085`). It holds Connections and New chat, which already live in More and the "+" button. This is the "extra ⋯" the user sees.

### 1.6 Other screens (`r2/light-tabs.png`, `r2/light-more.png`, `r2/light-sheets.png`)

| # | Screen | Problem |
| --- | --- | --- |
| O1 | Device | "Connection to Hermes · Reconnecting…" repeats the header status. "Hermes profile · Default" disagrees with the header agent chip (ash). "Connection type" also appears on Hermes hosts. The "Samsung Galaxy S22" value wraps to two lines. |
| O2 | Agent profiles (tab and sheet) | Bordered cards (`feature-profiles/ProfileChoice.kt:33`) instead of the flat roster rows used everywhere else. "Available agents 4" is a count heading (`ProfilesScreen.kt:63`). The help line uses jargon ("Coding agent terminals are separate in More", `:92`). The tab title is still "Agent profiles" although More dropped that entry. |
| O3 | Coding sessions | Two-letter text glyphs "CO" / "CL" (`console/AgentConsoleScreen.kt:335, 350`). An unstyled "Sessions  Shell  2  ⟳" row (`:156–157`). A PRIMARY "New session" button floats top-left instead of the header "+". |
| O4 | Code review | Section titles at Title 22 sp (`review/CodeReviewScreen.kt:220, 241, 262`) are larger than the page title's neighbours. "Refresh" is a tonal button in the content. |
| O5 | Schedules | A "1 active · 2 total" summary plus a Refresh button. Its sections already carry the counts. |
| O6 | Room bar | The idle status shows the raw room mode, "Converse" (`feature-chat/ChatScreen.kt:1392`), which is an internal value. |
| O7 | Appearance | The preview still shows the round-0 chat: a full-width "You" band and "Coder Hermes · Lab" (`settings/AppearanceScreen.kt`). |
| O8 | Settings vs More | "Appearance & readability" (Settings) and "Appearance" (More) are two names for one place. |
| O9 | Large text | The header context row wraps to two lines and the nav splits into two rows, as AGENTS.md intends. No clipping was found. Not a defect. |

The voice sheet, voice dock, chat and room transcript match the round-1 spec, apart from the glyph weight (§1.1).

## 2. Decisions (PM-ready)

**User approvals (2026-11-26, PM session):** the user approved the proposed cream launcher pair (decision 2) and pull-to-refresh in place of the page ⋯ menu and visible Refresh items (decision 3).

1. **Symbols move off the font.** `MaterialSymbol` draws an `ImageVector` built from the stored SVG path data (`PathParser`, `PathFillType.NonZero`, viewport 960, `0 -960`). It is cached per name in a `remember`ed map, and `material_symbols_outlined.ttf` is deleted.
   - **Weight:** re-source all 64 names at **outlined, weight 400, optical size 24, FILL 0** (`materialsymbolsoutlined/<name>_24px.svg`), and keep the three explicit `_filled` names. One rule: outlined 400 everywhere; filled only for `mic_filled` (recording), `error_filled` and `check_circle_filled` (status).
   - **Nav:** the selected nav item stays outlined. Selection is the accent-wash pill plus a heavier label, as now.
   - **Robot:** `smart_toy` stays as the bot glyph; drawn correctly it is an outlined head.
   - **Build:** `build_symbols.py` becomes a generator for a Kotlin `SymbolPaths.kt` map (name → path string) and keeps the blob SHAs.
2. **Launcher pair: adopt the R2 proposal**, pending the user's look at `r2/launcher-compare.png`. Both icons use a warm cream tile (`#F4EFE8`) and a bold ink glyph with one accent detail, centred in the safe zone.
   - **Companion:** a filled chat bubble with two orange eyes (Material Symbols Rounded `chat_bubble` FILL 1, Apache-2.0).
   - **Hands:** a filled tapping hand with an accent tap ripple (Rounded `touch_app` FILL 1).
   - **Themed icons:** each has a monochrome layer.
   - **Vector XML:** ready under `app/src/debug/res/drawable/r2_proposal_companion_*.xml` and `hands-app/src/debug/res/drawable/r2_proposal_hands_*.xml`.
   - **Tweak:** lift the Hands group 2 units (`translateY` 86.2 → 84.2) so the hand sits optically centred.
3. **No page-level ⋯ on main pages.** Remove `header.options` from main pages (`CompanionShell.kt:1076`); it stays only inside a chat.
   - **Refresh:** becomes pull-to-refresh (`PullToRefreshBox`) on Bots, Chats, Schedules, Coding sessions and Code review.
   - **Unique items find new homes:** "Show hidden bots" becomes a "Hidden" filter chip, shown only when hidden bots exist. "Chat details" stays in the chat menu. "Routines", "Connections" and "Manage hosts" are already in More.
4. **No per-row ⋯ in rosters.** Bot rows open the bot. Long-press opens the existing actions (Edit bot; for chats rename, pin, archive, delete), with `onLongClickLabel` set so TalkBack announces them. The time sits at the trailing edge, top-aligned with the title.
5. **One heading style.** Every roster section label ("Rooms", "Pinned", "Today", "Yesterday", "This week", "Earlier") uses the `GroupedSection` label (`meta`, `textSecondary`). Drop the "Conversations" label. Code review sections use the same label plus a count chip.
6. **One time format** (`ThreadTime.relative`):
   - Today: `HH:mm` (locale 12/24 h).
   - Under 7 days: weekday ("Mon").
   - This year: "Nov 24".
   - Older: "Nov 24, 2025".
   - Never ISO. `dayGroup` returns Today / Yesterday / This week / Earlier.
7. **Search:** Chats uses the Bots pattern, a header search icon that reveals the shared `SearchField` in place.
8. **Groups chip** shows only when groups exist (`BotsScreen.kt:128`). "New group chat" stays in the "+" menu.
9. **Copy:**
   - Room idle status "Converse" → nothing when idle; the bar shows the avatar stack and "3 bots".
   - Profiles help line → "Each agent keeps its own chats."
   - Tab title "Agent profiles" → "Profiles".
   - Settings row "Appearance & readability" → "Appearance".
10. **Device:**
    - Drop the "Connection to Hermes" row (the header status covers it).
    - Drop the "Hermes profile" row (the header agent chip covers it).
    - "Connection type" lives only on Hermes hosts.
    - Values are one line with ellipsis.

## 3. Work packages

| WP | Owns | Scope |
| --- | --- | --- |
| **R2-ICON** | `core-design/.../MaterialSymbol.kt`, new `SymbolPaths.kt`, `core-design/tools/*`, remove `res/font/material_symbols_outlined.ttf`, `app/src/main/res/drawable/ic_launcher_*`, `hands-app/src/main/res/drawable/ic_hands_*` (keep the notification glyph `ic_hands.xml`), `app` + `hands-app` `src/debug/res/drawable/r2_proposal_*` (move into main, then delete), `docs/design/tokens.yaml` (icon source/weight) | Decisions 1–2. The launcher swap waits for the user's OK on decision 2; the symbol change does not. |
| **R2-SHELL** | `app/.../CompanionShell.kt` (header actions only), `BotsScreen.kt`, `feature-threads/**`, `domain/.../ThreadTime.kt`, `feature-profiles/**`, `console/AgentConsoleScreen.kt`, `review/CodeReviewScreen.kt`, the reminders/schedules screen, `feature-device/src/main/**`, `settings/AppearanceScreen.kt` (preview only), `settings/SettingsBottomSheet.kt` (label), `feature-chat/.../ChatScreen.kt:1392` (one line) | Decisions 3–10 |

The two WPs share no files and can run in parallel. R2-ICON must not touch screen code; R2-SHELL must not touch `MaterialSymbol.kt`.

## 4. Acceptance checklist

Run `ClassicShellReviewRenderTest` (and the launcher layer tests) and inspect every PNG in light, dark and 1.5×. Unit suites must be green, and goldens may be re-recorded only after inspection.

**R2-ICON**
- [ ] `r2/symbols.png` regenerated from the new path: every glyph outlined; `smart_toy`, `groups`, `settings`, `palette`, `description`, `volume_*`, `terminal`, `bar_chart` show hollow interiors.
- [ ] Nav, header chips and the chat agent switch show strokes of equal weight (spot-check `bots-*-1.0x.png` at 2× zoom).
- [ ] A unit test asserts that every name in the symbol list has a path and that no font resource remains.
- [ ] TalkBack: symbols still have no semantics (`clearAndSetSemantics`).
- [ ] Launcher: both icons inside the 33-unit safe radius at every mask; the monochrome layer cuts out Companion's eyes; checked on the S22 launcher, including Samsung themed icons.

**R2-SHELL**
- [ ] Classic Bots: no title count, no header ⋯, no row ⋯, times at the trailing edge, Groups chip only with groups, pull-to-refresh works, long-press shows Edit bot.
- [ ] Classic Chats: header search icon (no permanent field); one label style; no "Conversations" label; no ISO dates or year headings; titles use the full row width; the room row has no duplicated members; unread pills in one position.
- [ ] No main page has a ⋯ in its header; every former menu item is reachable (list where each one went in the PR).
- [ ] Device has no duplicated status, profile or connection-type rows; values stay on one line.
- [ ] Profiles (tab and sheet) use flat rows with `IdentityAvatar` and a trailing check; no count heading.
- [ ] Coding sessions: avatar or terminal glyph instead of "CO"/"CL", the Sessions/Shell switch is a `SegmentedControl` without a count, New is the header "+".
- [ ] Code review and Schedules: section labels at `meta`; no content Refresh buttons.
- [ ] The room bar never shows "Converse".
- [ ] The Appearance preview shows round-1 bubbles.
- [ ] Every renamed test tag or label updated in Robolectric and androidTest (`NavigationDeviceTest`).

## 5. Needs a user decision

1. **Launcher pair (decision 2).** Look at `r2/launcher-compare.png`: current (top rows) vs proposed (bottom rows) on light and dark wallpapers, in squircle, circle and themed. Alternative: keep the robot face but redraw it bold and filled on the same cream tile.
2. **Pull-to-refresh replaces the Refresh menu items and buttons.** Say so if you rely on a visible Refresh button.
