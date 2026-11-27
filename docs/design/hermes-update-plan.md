# Plan: Hermes update in Companion

Status: PLAN ONLY (2026-11-27). Nothing here is built. Facts below were read from the app code and from lab's Hermes 0.22.5 source (git install, `main`, clean tree); nothing was run against a host.

## 1. What already exists

- Hermes hosts screen (More › Hermes hosts) has an **Updates** row: "Check for an update on this host." plus an apply action (`feature-gateway/GatewayScreen.kt` ~142 and ~218).
- `DashboardClient.checkHermesUpdate` → `GET /api/hermes/update/check` (fields: `install_method`, `current_version`, `behind`, `update_available`, `can_apply`, `update_command`, `message`, `commits[]`).
- `DashboardClient.applyHermesUpdate` → `POST /api/hermes/update` (spawns `hermes update` in the background).
- `HostToolsController.applyUpdate()` fires the POST inside `runCatching`, **ignores the answer**, then re-checks once.

## 2. Gaps (why it doesn't feel like a feature)

1. **Hidden:** two levels deep, no signal anywhere when a host is behind.
2. **Blind apply:** the old row had a bare confirm dialog but no restart warning, no progress and no outcome. The host's refusals come back as HTTP 200 with `ok:false` (commit build, managed externally, docker/apt) and the app drops them.
3. **No restart warning:** an update restarts host services. Chats and calls drop, and the app just shows a reconnect.
4. **No result check:** nothing verifies that Companion still works against the new Hermes version (the session-fence bug shows hosts and app can drift apart).
5. **Plugin blind spot:** the Companion host plugin (`hermes-plugin`) is deployed separately and is enabled per profile; an update could leave it missing or disabled.
6. **Multi-host:** the app saves several hosts; update must be per host and explicit.

## 2b. Host contract we can build on

| Need | Route | Notes |
| --- | --- | --- |
| Is there an update? | `GET /api/hermes/update/check?force=&profile=` | `force=true` busts the 24 h cache. `behind` is 0 up to date, -1 unknown, null could not check. |
| Start update | `POST /api/hermes/update` | Returns `{ok, pid, name, action_id}`; `already_running:true` if one is running; refusals are `{ok:false, error, message, update_command}`. |
| Follow it | `GET /api/actions/hermes-update/status?lines=N` | Log tail, running flag, and a durable **update receipt** that survives the dashboard restarting itself mid-update. |
| Restart only | `POST /api/gateway/restart` | Runs `--interrupt`; not needed for update, never offer it here. |

Install methods: only `git` can apply in place. `docker`, `apt`, `nix`, `managed-runtime` and desktop builds return a message and the command to run by hand; the app shows that text and a Copy action instead of a button.

## 3. Proposed behaviour

**Where:** Hermes hosts › host › **Software** section, plus a small badge on More and on the host row when `update_available`. Check at most once a day per host and on opening the screen ("Check now" uses `force=true`). Never auto-apply.

**States of the row:** Up to date · Update available (N changes, newest: summary) · Can't check (reason) · Update managed elsewhere (message + Copy command) · Updating… · Updated · Update didn't finish.

**Flow**
1. Tap **Update Hermes** (primary). Confirm dialog: "Update Hermes on {host}? Hermes restarts, so chats and calls on this host pause while it does. Companion keeps checking until the update finishes." Buttons: Update / Cancel. (The earlier draft promised "Nothing is lost"; that is not something Companion can guarantee, so the shipped copy leaves it out.) If a turn or a call is active on that host, say so and require a second tap ("Update anyway").
2. POST. If `ok:false`, show the host's `message` and the manual command. If `already_running`, attach to it.
3. Progress screen: indeterminate bar, last log line (plain, filtered), "Reconnecting…" when the host goes away (expected). Poll the status route with backoff; reconnect automatically.
4. Result from the **receipt**, never from liveness: Updated to {version} / Failed: {reason} + the log tail behind "Details".
5. **Post-update check:** run a short contract probe (status, session mutation-snapshot, audio settings, cron list, Companion plugin health). Report "Companion works with this version" or list which features need an app or plugin update.

**Safety rules:** never during a Companion voice call without the explicit second tap; admin-capable credential only (show the host's refusal verbatim in plain words if denied); no background updates; one update per host at a time; no automatic retry of a failed update; the app never edits host config.

## 4. Work packages

| WP | Scope | Est. |
| --- | --- | --- |
| U1 | Client + model: parse refusals, `action_id`, status/receipt route, `ok:false` handling, fake-host tests including restart mid-update | 0.5 d |
| U2 | State machine in `HostToolsController` (check cache/daily, apply, follow, reconnect, receipt) with tests for every state and a dropped connection | 1 d |
| U3 | UI: Software section, confirm dialog, progress and result, badge, copy for managed hosts, renders light/dark/1.5×, TalkBack live region | 1 d |
| U4 | Post-update compatibility probe + plugin health check + docs (`operator.md`, host guide) | 0.5–1 d |
| U5 | Live acceptance on a throwaway host or lab with the user present (see §5) | 0.5 d |

Total about 3.5–4 days of work, 1–2 days elapsed with the agent team. Each WP is reviewed independently before merge.

## 5. Acceptance (live)

Needs the user's go-ahead, because it changes a real host. On lab: check shows the true `behind`; apply with a chat open shows the warning; the app survives the restart and shows the receipt; the post-update probe passes; refusal messages render for a non-git method (simulated with a fake host).

## 6. Risks

- An update restarts services, so live sessions drop. Lab's config has `pre_update_backup: false`; a failed update would have no backup. Recommend turning it on first (a host config change, the user's call).
- Hermes can move ahead of the app (fences, route changes). The post-update probe and a "tested with" version note reduce the surprise; they can't prevent it.
- Companion's plugin may need re-enabling after an update (per-profile enablement).
- Long updates over a flaky Tailscale link: the receipt-based result, not the live connection, decides success.

## 7. Questions for Nyx

1. Which hosts: lab only, or every saved host (including the older one at 100.86.138.6) and raj/hub-11?
2. Hermes core only, or also a "Companion plugin" update and version check?
3. May the app update while a chat is running (second tap), or only when the host is idle?
4. Daily check plus a badge: yes, or manual check only?
5. Should I turn on `pre_update_backup` on lab before the first in-app update?
