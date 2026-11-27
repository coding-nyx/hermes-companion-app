# Operator protocol

The companion’s chat/sync lane. Hermes is source of truth. This is the subset we call — not a dump of every dashboard route.

Confirm paths against the running Hermes version during A0.5. Ticket mint in particular has moved across releases.

## Transports

| Role | URL | Auth |
|---|---|---|
| Probe | `GET {origin}/api/status` | none (public) |
| REST | `{origin}/api/*` | session cookie after login, or loopback token |
| Live | `GET {wsOrigin}/api/ws` | gated: `?ticket=` (single-use, ~30s). loopback: `?token=`. Always add `&profile={name}` when a named profile is active |

`origin` is the dashboard (`hermes dashboard`), typically `:9119`. Do **not** require the API server on `:8642`.

## Connect sequence

1. `GET /api/status` → `auth_required`, `auth_providers`, version, gateway block.
2. If `auth_required`:
   - password / `basic` → `POST /auth/password-login` `{provider, username, password}`; session cookies, never a loopback token.
   - `nous` / OIDC → not v1; show “use Tailscale + basic, or wait”.
3. Mint a WebSocket ticket: `POST /api/auth/ws-ticket` (cookie session). Use `?ticket=` once (~30s). Never reuse. Never send `?token=` in gated mode. Loopback only: `?token=` from the SPA when `auth_required` is false.
4. Open `/api/ws?ticket=…&profile=…`.
5. Wait for `gateway.ready`. Record `change_events`, `heartbeat`, and any process/instance id.
6. `session.list`. `GET /api/status` for HUD. Load profiles.

On close codes: `4401` ticket rejected; `4403` host/peer guard. Re-login and mint a fresh ticket. Never reuse a gated ticket.

Optional Companion integration is discovered independently through `/companion/health`.
Only a valid `relay: "ok"` report enables room/peer fetching. Missing routes and an HTML SPA
response with HTTP 200 mean unavailable; transport, authentication, and malformed JSON failures
remain unknown and can be retried. Discovery cannot block native chat connection. Host telemetry
uses `/api/system/stats` first; only an explicitly unsupported native route plus a verified
Companion extension allows the legacy metrics fallback.

## JSON-RPC shape

Newline-delimited JSON-RPC 2.0, same dialect as the Ink TUI.

Request:

```json
{"jsonrpc":"2.0","id":"w1","method":"session.list","params":{}}
```

Event (server → client):

```json
{"jsonrpc":"2.0","method":"event","params":{"type":"message.delta","payload":{}}}
```

Heartbeat: `gateway.ping` → `{ "ok": true }`. Send on an interval only if `gateway.ready.payload.heartbeat` is true.

## Methods we call (v1)

| Method | When |
|---|---|
| `session.list` | Thread rail, catch-up |
| `session.create` | NEW or first-send draft promotion. Reuse an `idempotency_key` for a retry; retry without it only after explicit validation refusal on an older host. |
| `session.resume` | Bind stored/runtime ids; request `omit_messages`, `defer_history`, and `inline_images=false` where supported. Restore running/inflight state and pending approval. |
| `session.history` | Native params are only session id and profile. Clip/page this full transcript locally; do not send unsupported `limit` or `before`. |
| `session.interrupt` | Stop in-flight turn |
| `session.steer` | Composer guidance during an active turn |
| `session.branch_stored` | Non-destructive whole-conversation branch with an idempotency key |
| `image.attach_bytes` / `file.attach` | Stage native attachments before sending; files return a reference to append to the prompt |
| `prompt.submit` | Native send carries session id, profile, and text. Do not add unsupported `model`, `client_id`, or `parts`. Destructive rewind adds `truncate_before_row_id` + `confirm_truncate`. |
| `approval.respond` | Approval strip |
| `clarify.respond` | Clarify strip |
| `sudo.respond` / `secret.respond` | Same strip family |
| `gateway.ping` | Liveness |

Do **not** call from the phone in v1: `cli.exec`, `config.set`, `reload.env`, anything that writes `.env` or `config.yaml`.

## Events we render

| Event | UI |
|---|---|
| `gateway.ready` | HUD live; reset replay cursor if instance id changed |
| `message.delta` / `message.complete` | Deltas plus authoritative final text, status, and error; final-only replies are valid |
| `message.interim` | Seal an intermediate response while the agent keeps working |
| `reasoning.delta` | Separate collapsible reasoning row; never spoken as the final answer |
| `tool.start` / `tool.progress` / `tool.complete` | Tool rows |
| `approval.request` / `clarify.request` / `sudo.request` / `secret.request` | Strip. Expiry events clear only the matching `request_id` |
| `sessions.changed` | Reconcile thread list. Expected payload fields: `id`, `profile`, `op` (`upsert`/`delete`), `updated_at`, optional `started_at`/`title`. Without `id` or `profile` → full refetch (H4). Patches are **merged** into the known row (`SessionLists.merge`): a missing title or timestamp never erases what the rail already knows. |

## REST we call (v1)

| Call | Why |
|---|---|
| `GET /api/status` | HUD, auth mode, memory/disk pressure |
| `GET /api/auth/status` | Session still valid |
| `POST /api/auth/login` | Basic auth |
| `GET /api/sessions` | Catch-up / search pagination |
| `GET /api/sessions/{id}/messages` | History page (`limit` ≤ 500, optional `before`) |
| `GET /api/profiles` | Machine roster for the switcher. **No** `?profile=` — that would hide the other agents. |
| `GET /api/sessions?profile=&limit=100&offset=[&archived=include]` | Catch-up (`archived=include` only while the ARCHIVED chip is on). Required. Client also filters by `profileId`. Dashboard: default 20 rows, `limit ≤ 100` (422 above), returns `total`; the client pages `offset` until `total` / short page / 500 rows. The standalone relay mirrors the shape. The rail is the **union** of this and `session.list` keyed by id — the gateway hides `subagent` rows, REST has them; neither alone is exhaustive. |
| `GET /api/sessions/{id}/messages?profile=` | History. 403 if the session is not in that profile. |
| `POST /api/sessions/{id}/chat/stream?profile=` | Legacy SSE compatibility only; native chat uses `prompt.submit` over RPC. |
| `POST /api/sessions?profile=` | Legacy compatibility only. Native NEW uses `session.create` over RPC. |
| `GET /api/sessions/{id}/approval?profile=` | Pending approval/clarify. 404 if none. 403 if wrong profile. |
| `POST /api/sessions/{id}/approval?profile=` | `{request_id, decision}` (`once`/`deny`). JSON-RPC `approval.respond` is the live Hermes equivalent. |
| `GET /api/ws?profile=` | JSON-RPC. First event `gateway.ready` (`change_events`, `heartbeat`, `instance_id`). Gated mode: mint `POST /api/auth/ws-ticket` and pass `?ticket=`. |

### Hermes update (per host, REST only)

Read by `HermesUpdateController`; nothing here uses the JSON-RPC socket, so it keeps working while Hermes restarts. Shapes are the host's own (its actions router and update receipt), not guesses.

| Call | Why |
|---|---|
| `GET /api/hermes/update/check[?force=true]` | `install_method`, `current_version`, `behind` (`n`, `-1` update available with the count unknown, `null` could not check or not applicable), `update_available`, `can_apply`, `update_command`, `message`, `commits[]` (`sha` 7 chars, `summary`, `author`, `at` epoch **seconds**), and optionally `rollback_to` (updating moves Hermes **back** to that release), `held`, `channel`, `branch`, `source_version`. No `latest_version`. docker, apt, commit-build, managed-runtime and desktop-app installs answer `behind: null, can_apply: false` with a `message`; `update_command` is `""` for a commit build or managed runtime and words ("Manage updates from within the desktop app", "update via <steward>") for a steward, so it is only a command to copy when it looks like one. |
| `POST /api/hermes/update` | Spawns `hermes update`. `{ok:true,pid,name,action_id}`, or `already_running:true` (attach, never start a second). A refusal is **HTTP 200** `{ok:false,pid:null,name,error,message,update_command}` with `error` one of `commit-build`, `dashboard_update_managed_externally`, `docker_update_unsupported`, `apt_update_required`, `nix_update_unsupported`, `update_not_in_place`. |
| `GET /api/actions/hermes-update/status?lines=N` | `{name, running, exit_code, pid, lines[], action_id?, receipt?}`. 404/405 means no progress route: Companion waits and re-checks. |

`receipt` = `{outcome, started_at, finished_at, action_id, pre_sha, post_sha, post_version, fleet_states[], followups[{step,reason}], user_action{step,reason}|null}` with `outcome` one of `running | success | partial | failed | refused | interrupted`. There is no `message`, `error`, `reason` or `version` field on the receipt: the words come from `followups[].reason` (a `step` of the literal `"None"` or blank is absent) and `user_action`, the version from `post_version`. `user_action` is ONE object `{step, reason}` (reason at most 500 characters, whitespace-collapsed), never a string or list, and `null` when there is nothing to do. After an autostash it carries the notice "stashed N local modification(s) and did NOT restore them. Stash ref … Review with: git stash show --stat <sha> Re-apply with: git stash show -p <sha> | git apply --3way"; Companion shows the sentence and lifts each `git stash show …` command after "Review with:" and "Re-apply with:" onto its own selectable line with a Copy button. A `user_action` with no readable reason becomes "Hermes needs one more step. Check the host."

Traps the host sets, and what Companion does about each:

- **The receipt is only ours when `receipt.action_id` equals the `action_id` from the start answer.** When this action has no receipt of its own the host falls back to the LATEST receipt of ANY run, so `action_id` can be another run's or `null` (CLI and desktop runs, refusals). A null or foreign id is "not ours", never a verdict, in either direction.
- **`action_id` on the status itself is present only when the durable completion marker matched this action.** The marker `=== hermes-update completed <32 hex> ===` is printed for ANY completion, failures included, so it is never a verdict. Companion prefers the marker whose id is ours; a marker with no receipt of ours after a few polls ends as "unconfirmed".
- **After the dashboard restarts itself mid-update** its registries are gone: it answers `running:false, exit_code:null` with `receipt.outcome:"running"` until the CLI finalizes. `running` outcome means keep waiting, whatever `running` says. The old dashboard also reports the OLD version until it restarts (the version string is cached per process), so a changed or unchanged version is never a verdict on a host that has a status route.
- `exit_code` is non-null only for success and partial, and **a partial run exits with 1 by design** (like the CLI). A success or partial receipt of ours therefore decides whatever the exit code says; the code never demotes it to failed. It only matters when there is no usable outcome of ours: a run that is certainly over (`running:false`, non-zero code) for 3 polls in a row ends early as "The update stopped, but Hermes didn't say how it ended" (unconfirmed, never failed).

Outcome rules:

- `success` and `partial` → "Hermes updated" (to `post_version`; just "Hermes updated" when unknown, never the old version). `partial`, or any receipt with `followups` or a `user_action`, shows a "One more step" card with the host's words, copyable; it is never plain success.
- `failed` → "The update didn't finish" with the host's followup or `user_action` wording and the log tail; `refused` → the host's wording; `interrupted` → "The update was interrupted."
- A dropped connection is "reconnecting", never failure. Backoff 2, 3, 5, 8, 10 s. Following gives up after 20 minutes (monotonic clock) as **"Couldn't confirm the update"**, not as failure; the pending update is kept so the next connect or "Check now" looks again. A pending update older than a day is dropped.
- Only a host with no status route (404/405) falls back to the version: a changed `current_version` with nothing left to update reads as success; it never reads as failure, and is checked on the first poll and then every third.
- One update per host at a time; no automatic retry; the pending update is stored so a restarted app resumes following it.
- After success Companion runs read-only compatibility checks (status, chat mutation snapshot, voice settings, schedules, add-on health). A check that cannot run is reported as skipped, and the update is still reported as done.
- The daily background check is throttled to once per 24 h per host; a badge is only shown for a check made within 7 days.

The mock (`mock-dashboard/server.py`) serves all three routes with these shapes and traps. Pick its behaviour with `MOCK_UPDATE_MODE` (`available`, `current`, `docker`, `apt`, `commit_build`, `steward`, `nix`, `refuse`, `rollback`, `held`, `check_fail`, `partial`, `apply_fail`, `refused_receipt`, `interrupted`, `drop`, `cached_version`, `silent`, `no_status`) and `MOCK_UPDATE_STEP_SECONDS`, or switch live with `POST /__mock/update {"mode":"drop","prior":"refused","step_seconds":2}` (`prior` is the earlier run's receipt the status falls back to: `success`, `refused`, `failed`, `none`).

Gateway start/stop is **not** M1.

## Session timestamps

Hosts disagree on units: Hermes `state.db` is `REAL` seconds (`1756750000.5`), the standalone relay sends int ms, the mock sends int seconds, some payloads are ISO-8601. The client accepts all four (`ProfileJson.epochMs`). `started_at`/`created_at` is the creation instant, `updated_at`/`last_activity_at`/`last_active_at` the activity instant; each falls back to the other. Rail order is decided once in the domain (`SessionLists.comparator`): chosen key desc → other timestamp desc → id desc. Room uses the same `ORDER BY` so cache and remote never disagree.

## Profile rule

`GET /api/profiles` and `GET /api/status` are machine-level.

Every session/chat/WS call includes `profile`. Omitting it is a data-leak class bug: the dashboard defaults to its boot profile.

A thread is keyed `(host, profile, session_id)`. The UI never mixes two profiles in one list. Switching profiles updates the header glyph, refetches `/api/sessions?profile=…`, and fail-closed-filters the payload. The last profile id is sticky.

## Offline

Room is a cache. On reconnect, subscribe to live events, reconcile the catalog and open history, then drain eligible unsent inputs. Uncertain attempts are reconciled before any retry. The host transcript is authoritative; drafts never upload until send.

The outbox removes an input on host acknowledgment, not on successful generation. Before
submission it persists the baseline durable user-row ids. A lost acknowledgment is reconciled
against a new matching row, not an identical historical message. An uncertain attempt is held
for Check; it is never blindly replayed. Exhausted or rejected sends remain available for
explicit Retry. Cache migration 6→7 preserves outbox rows.

Native REST history uses `limit`, `order=latest`, and `offset`; its pagination envelope
marks an already-paged response. The preceding page need not contain the newer-page anchor.
Legacy REST history that supports `before` remains a compatibility path.

Session mutations use profile-scoped `PATCH /api/sessions/{id}` with title, pinned, or
archived (the body also names the `profile`) and `DELETE /api/sessions/{id}`. Current Hermes
hosts fence these writes: one that carries no `request_id`, `expected_revision` or
`expected_generation` is refused with `409 client_upgrade_required`, and one that carries only
some of them with `409 mutation_identity_required`. The app therefore first reads
`GET /api/sessions/{id}/mutation-snapshot?profile=…`
(`{exists, runtime_revision, runtime_generation}`) and sends `request_id` (a fresh UUID per
operation), `expected_revision` and, when the host reports one, `expected_generation`: as query
parameters on DELETE, as body fields on PATCH.

- `exists: false` means the session is already gone: a delete is complete without a write, a
  rename reports that the chat no longer exists. A `404` on a fenced DELETE or PATCH is only
  "gone" when a fresh snapshot says `exists: false`; otherwise (a row the host cannot restore, an
  unknown profile) it is an error and the row, its cache and its queued messages stay. Only a host
  with no fencing at all answers `404` for a session it lacks, and there a `404` still counts as deleted.
- Only the host's own stale reasons (`revision_conflict`, `stale_generation`, `stale_epoch`, all `409`)
  mean the fence went stale: the app re-reads the snapshot and retries once under a new request id.
  A second conflict stops with "This chat changed on the host. Pull down to refresh, then try again."
  `session_busy`, `unknown_execution`, `runtime_coordination_required` and `admission_conflict` are
  never retried and have their own plain wording.
- An uncertain outcome (dropped connection, cancellation, `5xx`) is remembered per session and
  replayed with the same request id only while the session's live revision and generation still equal
  the ones it was sent under, and for at most ten minutes from the first failure. Any successful write
  to the session forgets every remembered request for it, so a later change always gets its own id and
  is never answered from an old receipt.
- Only the host's own `404 {"detail":"Not Found"}` (or `405`) on the snapshot route means an older
  Hermes, and then the write is sent unfenced as before. A proxy page, a snapshot without a numeric
  `runtime_revision` or an unknown profile is a failure ("Couldn't reach Hermes. Try again."), never an
  unfenced write.
- Fence values are sent as plain integers, identically in the query and the body.
- The host's own `400` sentence (for example "Title too long (80 chars, max 64)") is shown, with control
  characters removed and its length capped; other refusals read as plain words (different versions, busy,
  still working, changed, no permission, gone, host unavailable). Error messages never contain the query
  string, request id or fence; the raw detail stays on `DashboardException.rawDetail` for diagnostics.

Deleting the chat that is open and streaming first asks the host to stop the turn, waits briefly, and
retries a `session_busy` refusal once after a second (deletes only).

The chat list removes a deleted row first and reloads it from the host only if the write fails, so
a retried delete does not flash the row back. A row whose own delete is still in flight is never
restored by another delete's failure, and a row the fresh list no longer contains (another client
deleted it, or the reply to our committed delete was lost) is cleaned up like a success. A new native RPC session can be lazy until its first prompt; the app retains it on
the rail while waiting for the host catalog to include it.

## Rewind

Only when the user asks. Send `truncate_before_row_id` (preferred) + `confirm_truncate`. After success, rebind cached row ids from `survivor_user_row_ids`. Never keep truncate params on the next ordinary send.
