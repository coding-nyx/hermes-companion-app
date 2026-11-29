# Incoming calls protocol ("Hermes calls you") — v1

An agent asks Companion to ring the user. The user answers on the phone and the existing voice
session starts, pinned to the invitation's host, profile and session. Design and decisions:
`docs/design/calls-and-audio-routing.md` Part B. Capability flag: `incoming_calls_v1` in
`/companion/health` `server_features` and in the device lane hello.

**Principles.** The phone owns consent and limits; the host owns the truth about an invitation. A ring
grants no authority (answering never approves an action, arms Hands or unlocks the app). The host can
only *refuse more*: no route, tool or CLI changes the phone's consent. Pushes carry only an invitation
id; the phone always fetches the invitation over authenticated HTTP and rings only for one the host
confirms as live and addressed to it.

## Auth

| Caller | Allowed routes |
|---|---|
| Host tool / CLI (loopback, **no** `Authorization`, no `X-Forwarded-For`) | `invite`, `status/{id}`, `kill`, `audit` |
| Paired phone (`Authorization: Companion <device_id>:<credential>`) | `{id}` (own only), `{id}/state` (own only), `history`, `policy`, `test`, `push` |

Loopback alone never reaches a phone route, and a device credential never reaches a host route.
Another device's invitation answers `404 not_found` (no existence leak). Unauthorized → `401`.

## Invitation

```
Invitation { id ("inv_" + 24 hex), device_id, profile, agent (display name), session_id,
             reason (<=140 chars, control characters stripped, plain text), context (<=1000 chars),
             urgency ("normal"|"urgent"), trigger ("chat"|"schedule"|"test"), schedule_id?,
             state, created_at, expires_at (epoch ms), ring_seconds (45), max_call_seconds (1200),
             answered_at?, ended_at?, outcome_reason?, delivery { lane, push } }
```

`reason` and `context` are **untrusted display text**: rendered as plain text with the agent name,
never as an action.

## States

```
pending ──phone reports ringing──▶ ringing ──▶ answered | declined | missed
   │                                  │
   ├─▶ expired (no ring before expires_at)         ringing past expires_at ─▶ missed
   └─▶ cancelled (kill switch, agent, phone refused locally: outcome_reason)
```

Terminal: `answered` (until `ended_at`), `declined`, `missed`, `expired`, `cancelled`. Every transition is
idempotent: reporting the same state twice returns `200 {duplicate:true}`; a conflicting terminal state
returns `409 state_conflict {state}`. `answered` also accepts `ended_at_ms`, `duration_s` and an optional `reason` (call over; `start_failed` when the call was answered but the voice session never started).
`POST {id}/state` body: `{state, ended_at_ms?, duration_s?, reason?}` where state is one of
`ringing|answered|declined|missed|cancelled`. A phone-side refusal (`quiet_hours`, `dnd`, `consent_off`,
`local_cap`, `busy`) is reported as `cancelled` with `reason`.

## Routes

| Call | Body → Result |
|---|---|
| `POST /companion/calls/invite` | `{profile, agent?, session_id, reason, context?, urgency?, expires_in?(a number of seconds above 0 and at most 3600, clamped to 15–45; default 45; anything else is `400 invalid_args`), idempotency_key?, device?, trigger, schedule_id?}` → `201 {ok, invitation}` or `200 {ok, duplicate:true, invitation}` or `4xx {ok:false, error, message, retry_after_s?}` |
| `GET /companion/calls/status/{id}` | agent view `{id, state, outcome_reason?, created_at, expires_at}` (no consent detail) |
| `GET /companion/calls/{id}` | `{ok, invitation, now}` (phone, own only). `now` is the host clock in epoch ms: the phone shifts `created_at`/`expires_at` by `now - its own clock` and never rings longer than `ring_seconds` from receipt, so clock skew cannot stretch a ring |
| `POST /companion/calls/{id}/state` | see States → `{ok, state, duplicate?}` |
| `GET /companion/calls/history` | `{invitations:[…50 newest], blocked:[…20 newest]}` for the calling device |
| `GET /companion/calls/policy` | stored policy + `known_agents`, `known_schedules`, `paused`, `host_enabled`, `limits` |
| `POST /companion/calls/policy` | policy (below) → `{ok, policy, known_agents, paused, …}`. **Device auth only.** Keyed by the authenticated device; a body `device_id` is ignored |
| `POST /companion/calls/test` | `{}` → `201 {ok, invitation}` (trigger `test`; needs master switch on) |
| `POST /companion/calls/push` | `{kind:"unifiedpush", endpoint}` or `{kind:"none"}` → registers/clears the endpoint the host may post invitation ids to. The endpoint must be an `http(s)` URL of at most 512 characters, without credentials, not loopback or link-local, and on `HERMES_COMPANION_PUSH_HOSTS` when that is set. It is never logged or returned |
| `POST /companion/calls/kill` | `{enabled:false\|true}` (loopback). Host global flag; `false` cancels live invitations. Also `HERMES_COMPANION_CALLS=0` |
| `GET /companion/calls/audit?limit=` | newest audit rows (loopback) |

### Policy (phone → host, consent lives only here)

```
{ version:1, enabled:false,                         // master switch, default off
  agents:    { "<profile>":  { enabled, pause_cleared_at_ms? } },
  schedules: { "<job id>":   { enabled } },         // "may call me"
  quiet_hours:{ enabled:true, start:"22:00", end:"08:00", utc_offset_minutes },
  dnd_active:false }
```

A missing policy means consent off. The host learns agent and schedule names from attempts and lists
them as `known_agents` / `known_schedules` so the phone can offer a switch.

## Guards (host, in order; the phone re-checks them all)

Each refusal is audited with its guard. Codes returned to the agent:
`calls_disabled` (kill switch), `invalid_args`, `untrusted_trigger` (room, notification wake, webhook,
unidentified session; the loopback invite route also refuses `trigger:"test"`), `schedule_not_allowed`, `no_device`, `device_unreachable` (no lane and no push),
`consent_off`, `agent_not_allowed`, `agent_paused` (`retry_after_s`; 24 h after 2 consecutive misses of
one agent, cleared by the phone via `pause_cleared_at_ms`), `busy` (a live ring, or an answered call not
ended within 20 minutes), `cooldown` (10 minutes after any unanswered outcome), `rate_limited`
(3 per hour, 10 per rolling day, per device), `quiet_hours`, `dnd`. Quiet hours and DND are never
overridden. `test` bypasses agent consent, caps and cooldown but not the kill switch, master switch,
busy or DND, and is limited to one per 30 s.

Notification wakes: `agent_wake` starts its `hermes chat -Q` subprocesses with `COMPANION_TURN_KIND=wake`, which the tool
treats as untrusted whatever the session id looks like, and the relay refuses invites from a profile that is mid-wake.

## Idempotency

`idempotency_key` (the tool derives one per tool call) returns the original invitation within 10
minutes without consuming caps. State reports are idempotent per (id, state).

## Delivery

On create the host (a) writes `{"type":"companion.call.invite","invitation_id","device_id","expires_at"}`
on the device lane when it is up and (b) POSTs `{"type":"call.invite","id":"inv_…"}` to the device's
registered UnifiedPush endpoint with `Priority: urgent` (body `{"type":"call.invite","id":"inv_…"}`, nothing else). A failed push is recorded in `delivery.push` and in the audit log and never fails the call. The phone only accepts an endpoint on the ntfy server the user configured in Settings, and tries each paired host for an id it received by push. With
neither path the tool fails `device_unreachable` and nothing is counted. The phone de-duplicates by id
and drops anything the fetch does not confirm as live.

## Phone-side limits (authoritative)

Master switch, per-agent switch, quiet hours, DND, 3 per hour / 10 per day, 10-minute cooldown,
2-miss auto-pause, one ring at a time, no ring during a call, 45 s ring, 20 min max call. Counters are
kept on the phone; the host's are an early filter only.

## Audit

`companion-calls-audit.jsonl` under `HERMES_HOME`: one JSON row per attempt, block, transition and
kill-switch change (`ts, event, invitation_id, device_id, profile, trigger, outcome|guard, reason`).
The phone shows its own rows under Settings > Incoming calls > History.

## Known limits

- **Loopback trust.** `kill` and `audit` (and `invite` and `status`) follow the relay's existing loopback trust: an agent with a shell on the
  host can call them, including `kill {enabled:true}` after the owner switched calls off. The host switch can only restrict (it never
  grants consent, which the phone alone holds), but the owner should treat "an agent with a shell" as able to lift it. Use
  `HERMES_COMPANION_CALLS=0` in the service environment for a switch a shell cannot lift through the relay.
- **Do Not Disturb.** The phone resyncs its policy (`dnd_active`) when Do Not Disturb changes while the app process is alive, at launch and
  each time the lane opens. The host's copy can be stale otherwise; the phone checks Do Not Disturb again at ring time and never rings through it.
- **App lock.** An answer on a locked app waits for the unlock before the voice session starts; an answer never unlocked frees the phone
  after 20 s and the host sees the call end.
- **Text in history and audit.** The agent's `reason` (and a schedule's name) is stored in the phone's history, the host's audit log and the
  invitation record. A chat turn that was itself steered by untrusted text it read earlier in the same conversation (a web page, a file) can still
  place that text there. It is cleaned and length-capped, shown as plain text and never acted on; notification wakes are refused outright
  (`COMPANION_TURN_KIND=wake`), but a model's decision cannot be proven untainted by the plugin. The caps, cooldown and pause bound the damage.
