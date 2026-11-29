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

Companion cannot fix these; they are in the Hands app and its HTTP server. Status after `fix/hands-hardening`
(branch from `builder/release-revamp`); the S22 has not been used for any of it.

1. **Emit `arm_state`.** Open. Hands accepts the type but never emits it. Until it does, Companion must keep polling
   `/v1/status` for control state (3 s in the foreground, 60 s while a lane is open). With it, the poll can relax.
2. **Disconnect does not revoke.** Done. Hands now issues one client per calling package (a re-approval replaces the
   old credential in the same commit and drops what it held). A new `device.client.revoke_self` command lets a client
   end its own credential; Companion's Disconnect calls it once control is confirmed off. If Hands answers 401 the
   credential was already gone (success, with a note); if Hands cannot be reached or is too old to know the command,
   Disconnect still forgets Companion's copy and tells the person to remove Companion under Approved agents in Hands;
   if control is still on, nothing changes. A re-approval keeps the old credential until the new one is confirmed, and
   revoking removes the token before stopping what it held. Credentials from older Hands builds carry no package, so they are not replaced
   automatically (one Remove, or Remove all, clears them). Network pairing has no calling package, so each pairing still
   adds a client (cap 32).
3. **Webhooks.** Done. https-only for public hosts; plain `http` only to loopback, RFC 1918, `fc00::/7`, Tailscale
   (`100.64.0.0/10`, `*.ts.net`); credentials in the URL, ambiguous numeric hosts and link-local/multicast refused.
   Each new scheme/host/port waits for the owner to allow it on the Alerts tab ("Event destinations"), and the approval
   ends with the destination's last webhook. Redirects are not followed, the name is resolved once with a 4 s deadline
   and the connection goes to the vetted addresses, secrets live in encrypted preferences (the plain copy is migrated
   and wiped), at most 16 webhooks, and a stored webhook that now breaks the rules is listed so the owner can remove it
   and its secret. Webhook bodies carry notification and scheduler events in the redacted form only.
4. **`/v1/events` needs only a token.** Decided and done: token-only is intended (no lease), revocation ends an
   open stream within about two seconds, and notification package/title/text reach only the client the owner chose
   for notification sharing; everyone else, in the stream and in `device.events.poll`, gets a redacted marker.
   Scheduled-run arguments are keyed differently: the schedule records its creating client and only that client sees the
   arguments (in the stream, in polling and in `device.scheduler.list`); webhooks and everyone else get the redacted form.
5. **Port squatting.** Partly. While Hands is not running, any app can bind `127.0.0.1:8765` and receives Companion's
   Bearer token on the next request. Hands already reports a failed bind in plain words ("Another app may be using
   its local port"), but that does not help while Hands is off. A real fix needs Hands to prove who it is before
   Companion sends the credential, for example Companion sends a nonce and a hash of the token's hash without the
   Authorization header and Hands answers with an HMAC keyed by that hash. It must be mandatory on both sides at once
   (a squatter would simply answer 404 to downgrade an optional check), so it is a protocol change that older Hands
   and Companion builds cannot take half way. Not done here: it needs both apps and a device pass. Today's mitigation
   is that nothing else listens on the port in normal use and the token is only useful with an armed Hands.
6. **`camera.ocr_snapshot` for direct-only holders.** Open. `device.ocr_snapshot` reads the screen but is not in
   `SCREEN_ACTIONS`, so a holder approved for direct APIs only can reach it. It should be treated as a screen action.
7. **`open_uri` and `intent.launch`.** Done for launching, installing and uninstalling; two actions are knowingly not
   covered. `open_uri`, `intent.launch`, `packages.manage`, `open_app`, `apps.uninstall` and `apps.install` refuse the
   owner's protected apps, Hands, Settings, the package installers and the permission screens with `protected_package`.
   The intent actions check the package/component, the action (settings, device admin, roles and default apps,
   permission grant and review, install/uninstall), the data (`package:`, APK mime in any case, `content:`/`file:`
   `.apk`-style addresses), the selector of `intent:` links, and Android's resolution (the guarded packages are in the
   manifest `<queries>`; resolution cannot see owner-protected apps, only named ones). Installs check the package
   name inside the APK on a private copy (installer screen) or on the Shizuku service's own copy (including `url` and
   paths Hands cannot read); the service fails closed without the deny list and Hands refuses a service that does not
   report the guard. **Not covered:** `device.shell.exec`
   (any shell command as the shell user cannot be checked for what it touches; it needs Shizuku and an armed holder) and
   `device.settings.open` (a fixed list of ordinary pages; the access-related ones are answered by Hands, not Settings).
   This is a deliberate exception to "the built-in protected list is empty": that list is about what agents may observe
   and control on screen, this one is about what a link, intent, install or uninstall may reach.
8. **Plugin `L0_PASSIVE` over-claims.** Open. The host plugin says 13 read actions may run while disarmed
   (`bluetooth.status`, `calls.state`, `events.list|poll`, `packages.inspect`, `recorder.status`,
   `recorder.transcripts.list|search|ack`, `scheduler.list`, `sensors.list`, `webhooks.list`, `wifi.status`), but Hands
   refuses them without a lease. Companion's own `L0_PASSIVE` is stricter on purpose (a parity test pins the exact
   difference). Fix by trimming the plugin list or by making Hands serve them read-only; then drop the test's
   `PLUGIN_PASSIVE_ONLY` set.
9. **Protocol fields.** Done. `/v1/status` reports `protocol_version` (1), `min_companion` (1, so no Companion is turned
   away yet) and `app_version`.
10. **Signature-verified caller badge.** Done, small version. The approval screen checks the calling package and that it
    is signed with the same key as Hands; the real Companion gets a "Verified" line. Anything else that uses the Hermes
    name or the Companion's package gets the red warning, including a genuine Companion signed with another key (a debug
    build beside a release build): that case cannot be told from an impostor without a known debug signature, so it is
    deliberately not softened. It does not pin a fixed certificate; pinning the release certificate hash would be the
    stronger form and needs the release key's fingerprint.

## HL4 — transcripts

Transcript forwarding is switched off at every start (`transcriptStreamEnabled` is reset) and the relay is
otherwise unchanged. Either revive it with the same consent and plain-error treatment as notifications, or remove
the relay and its UI. Needs Nyx's decision (below).

## HL5 — docs and the stale repo

- Keep `docs/protocol/hands-http-api.md` and `mobile-control.md` in step with the code; the unattended re-arm line was
  wrong until HL1's follow-up.
- Docs done on `fix/hands-hardening`: `hands-http-api.md` (event stream, webhooks, launch guard, status fields,
  `revoke_self`, protocol_version), `hermes-hands.md`, `mobile-control.md`, the READMEs and the plugin text now say
  "Automatic (`hybrid`)" and "Pair this phone". The wire value `hybrid` stays; only user-facing copy changed.
- Not done: aligning sherpa-onnx (recorder module 2.0.3, Companion 2.0.1). Companion's AAR is fetched from a GitHub
  release and pinned by SHA-256, so a bump needs the new AAR, its checksum and a speech pass on the phone. The
  recorder module is detached from the build anyway.
- **The stale `hands` repository** (`/Users/nyx/Projects/hands`, GitHub `coding-nyx/hands`). Not edited by this work.
  Observed: seven commits, all on 2026-11-18 (last `8b1ed19`, "94 MCP tools, app install, clock actions"), and the
  tree has its own copies of `hands-app`, `hands-client`, `hands-engine`, `hands-mcp`. The in-tree Hands in this
  repository already has those features and everything since (events, webhooks, always-on, unattended re-arm, the
  hardening above), so nothing found there is missing here. Open question for Nyx: archive it on GitHub with a README
  pointing here (recommended), or keep it as a mirror. Until then fixes must go only to this repository, and anything
  deployed from the old checkout does not have the hardening above.

## Decisions for Nyx

| Decision | Today | Note |
| --- | --- | --- |
| Transcript forwarding: revive or remove | Off, code kept | HL4 |
| Unattended re-arm default | **On, decided to stay** (`allow_unattended_rearm`) | An approved credential can start a session without a tap. Companion should show it (HL2). |
| Webhooks policy | **Decided and done**: https for public hosts, plain http only on loopback/LAN/Tailscale, owner approves each new destination | HL3 item 3 |
| The stale `hands` repository | Untouched | Archive, delete or fold in |
| "Get Hands" install source | Undecided | Needed for the install prompt in HL2 |

## Deploy notes

- Hands changes (revoke on disconnect, webhooks, events, launch guard, status fields, approval badge) and Companion's
  Disconnect change must ship together: a new Companion against an old Hands cannot revoke (it says so), and an old
  Companion works unchanged against the new Hands. Existing plain-text webhooks are migrated on first use and any that
  break the new rules show as blocked.
- The plugin text changes in this work ("Automatic (`hybrid`)", "Pair this phone") are wording only; deploy with the
  next plugin release to lab and raj as usual.

- The host plugin gained a hint for `hands_version_mismatch` (`hermes-plugin/tools.py`). It must be deployed to
  the lab host to take effect; nothing breaks without it (the code is just returned without the hint).
- Companion sends two additive fields on the lane (`control_state`, `status_age_s`); the current plugin ignores them.
