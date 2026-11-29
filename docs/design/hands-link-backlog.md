# Hands link: backlog and open decisions

Where the Companion ↔ Hands link stands after HL1 (typed link errors, unknown control state, protocol and
capability negotiation, the events stream) and what remains. The audit behind it is in the PM analysis for packages
HL0–HL5; the independent review of HL1 found no blockers and a clean safety verdict.

## HL2 — the new "Phone control" screen (Companion UI)

HL1 deliberately left the layout alone. The link model already exposes everything the screen needs
(`DeviceNodeState.externalHandsControl`, `externalHandsLastKnownControl`, `externalHandsLastStatusAtMs`,
`externalHandsCompat`, `externalHandsEventsLive`, and `HandsClientState.details`).

- One "Phone control" screen instead of the Hands block inside the Device screen: connection (installed,
  connected, reachable), control (on, off, unknown with last seen), update needs ("Update Hands" / "Update
  Companion" with the reason), and notification forwarding.
- Show `details` plainly: always-on, unattended re-arm, battery exemption, lease time left, which permissions Hands
  has, Shizuku. Offer the actions Hands owns as "Open Hands" jumps, not as Companion controls.
- Say once, in one place, what each state means and what to do (AGENTS.md: never show the same status twice).
- Stale-age display refreshes on its own while the screen is open.
- "Get Hands" install source is undecided (see decisions).

## HL3 — Hands-side hardening (Hands app)

Companion cannot fix these; they are in the Hands app and its HTTP server.

1. **Emit `arm_state`.** Hands accepts the type but never emits it. Until it does, Companion must keep polling
   `/v1/status` for control state (3 s in the foreground, 60 s while a lane is open). With it, the poll can relax.
2. **Disconnect does not revoke.** Disconnecting in Companion clears its stored token but Hands keeps the
   credential valid, and a re-connect creates another client rather than replacing it (no de-duplication).
3. **Webhooks.** `device.webhooks.set` accepts any `http` host (an exfiltration path for event payloads) and stores
   the secret in plaintext. Restrict to https plus an allowlist or an explicit local approval; encrypt the secret.
4. **`/v1/events` needs only a token.** Anything with the Bearer token can read the whole event stream, including
   notification events. Consider a per-client event scope and the same consent gating the notification commands have.
5. **Port squatting.** While Hands is not running, any app can bind `127.0.0.1:8765` and will receive Companion's
   Bearer token on the next request. Options: a challenge from Hands before sending the token, or a per-install
   secret in the path or a header that is not the credential.
6. **`camera.ocr_snapshot` for direct-only holders.** `device.ocr_snapshot` reads the screen but is not in
   `SCREEN_ACTIONS`, so a holder approved for direct APIs only can reach it. It should be treated as a screen action.
7. **`open_uri` and `intent.launch`** check protected packages only when an explicit `package` argument is given; an
   implicit intent can still open a protected app.
8. **Plugin `L0_PASSIVE` over-claims.** The host plugin says 13 read actions may run while disarmed
   (`bluetooth.status`, `calls.state`, `events.list|poll`, `packages.inspect`, `recorder.status`,
   `recorder.transcripts.list|search|ack`, `scheduler.list`, `sensors.list`, `webhooks.list`, `wifi.status`), but Hands
   refuses them without a lease. Companion's own `L0_PASSIVE` is stricter on purpose (a parity test pins the exact
   difference). Fix by trimming the plugin list or by making Hands serve them read-only; then drop the test's
   `PLUGIN_PASSIVE_ONLY` set.
9. **Protocol fields.** Report `app_version` and `min_companion` in `/v1/status` so Companion can say "Update
   Hands" before the protocol itself breaks.

## HL4 — transcripts

Transcript forwarding is switched off at every start (`transcriptStreamEnabled` is reset) and the relay is
otherwise unchanged. Either revive it with the same consent and plain-error treatment as notifications, or remove
the relay and its UI. Needs Nyx's decision (below).

## HL5 — docs and the stale repo

- Keep `docs/protocol/hands-http-api.md` and `mobile-control.md` in step with the code; the unattended re-arm line was
  wrong until HL1's follow-up.
- The separate older `hands` repository (`/Users/nyx/Projects/hands`) is stale next to the in-tree Hands app.

## Decisions for Nyx

| Decision | Today | Note |
| --- | --- | --- |
| Transcript forwarding: revive or remove | Off, code kept | HL4 |
| Unattended re-arm default | **On** (`allow_unattended_rearm`) | An approved credential can start a session without a tap. PM recommends off by default. |
| Webhooks policy | Any `http` host allowed | HL3 item 3: https only plus allowlist, or remove |
| The stale `hands` repository | Untouched | Archive, delete or fold in |
| "Get Hands" install source | Undecided | Needed for the install prompt in HL2 |

## Deploy notes

- The host plugin gained a hint for `hands_version_mismatch` (`hermes-plugin/tools.py`). It must be deployed to
  the lab host to take effect; nothing breaks without it (the code is just returned without the hint).
- Companion sends two additive fields on the lane (`control_state`, `status_age_s`); the current plugin ignores them.
