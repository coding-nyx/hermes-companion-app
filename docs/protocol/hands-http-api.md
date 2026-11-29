# Hands HTTP API

Hands accepts any compatible agent, application or host. This is a JSON-over-HTTPS
interface; MCP and Companion are optional clients. The phone owns pairing,
credentials, Android permissions, service availability, screen selection and stopping.

## Connect and pair

1. On the phone, start Hands' service. LAN / Tailscale encrypted network access
   starts automatically by default on port `8766`. Under **Clients → LAN / Tailscale**,
   copy a reachable `https://PHONE_IP:8766` endpoint and the displayed SHA-256
   certificate fingerprint.
2. Establish TLS 1.2 or newer. Compare SHA-256 of the peer's **complete leaf X.509
   certificate in DER form** with that fingerprint **before transmitting any HTTP
   headers, pairing code or credential**. This is a certificate pin, not an SPKI
   hash. Abort on mismatch; never automatically trust a replacement certificate.
   A pin-aware TLS library may replace CA/hostname validation with this explicit
   identity check, scoped to this one connection. Disabling validation without
   the pre-request pin check is unsafe.
3. Tap **Pair an agent** on the phone. It pauses existing control before
   showing a single-use eight-digit code, valid for 120 seconds.
4. Send one request over the verified TLS connection:

   ```http
   POST /v1/pair HTTP/1.1
   Host: PHONE_IP:8766
   Content-Type: application/json
   Content-Length: <UTF-8 body byte count>

   {"code":"12345678","client_name":"My agent"}
   ```

   `code` is a string of eight ASCII digits. `client_name` is 1–80 characters,
   without control, formatting or bidirectional-control characters. The operator
   sees this name and the real connection address, then approves or denies it.
   A correct code is consumed immediately; one request can await local approval
   for at most 60 seconds. Use a client timeout of at least 75 seconds for this
   route. Denial, timeout or cancellation requires a new pairing window.
5. Successful approval returns:

   ```json
   {"ok":true,"result":{"token":"<43-character credential>","client_id":"<uuid>","label":"My agent"}}
   ```

   Store the token privately. Do not log it, put it in command-line arguments or
   commit it. Pairing grants no control session. Credentials are independently
   revocable in the phone's Clients tab.

A credential can also end itself: send `device.client.revoke_self` (no arguments; it works
while control is paused for private entry or pairing, and needs no lease). Hands deletes that
client's credential, stops anything it held, and drops its event subscriptions. The next request with
that token is refused with `unauthorized`. The token is removed first, then whatever the client held is stopped,
so a failure while stopping never leaves the token valid. Hermes Companion calls this when you tap Disconnect, after
stopping control and releasing its holders. If Hands answers **401** at any step (only 401), the credential was already gone and
Disconnect succeeds with a note saying so; if Hands answers **403** at any step (it refuses a browser Origin, a chunked
body or a wrong Host that way, so the token may still be valid), Disconnect stops, keeps Companion's copy and says Hands
did not accept the request, so it can be tried again (control that was already stopped stays stopped); if Hands cannot be reached (or is too old to know the command), Companion
still forgets its own copy and warns that the credential may remain under Approved agents in Hands. If control is
still on, Disconnect changes nothing and says to stop it in Hands first. `device.client.revoke_self` is not listed in
`capabilities`.

On-phone approval (the `ConnectActivity` used by Companion, which returns the token to the calling
app) issues **one client per calling package**: approving the same package again replaces its earlier
credential, so a repeated Connect never leaves extra valid tokens behind. The new credential is made first and the old
one is removed only after the approval is still in force; backing out of the approval keeps the old credential and
discards the new one, and if the old one cannot be removed the new one is withdrawn too. Pairing
over the network has no calling package, so each approval there adds a client (at most 32 in all;
remove one before adding another). The approval screen shows the app's label and package. It adds a
"Verified" line only when the package is the Hermes Companion app and is signed with the same key as
Hands. An app that uses the Hermes name, or the Companion's package name, without the same signing key gets a red
"Not verified" warning. That includes a genuine Companion signed with another key (a test build beside a release
build): Hands cannot tell it from an impostor, because with the real Companion absent any app can be installed under
that package name, and it does not know a debug signature of the real one. Apps without the name get no line.

There is no discovery endpoint that silently trusts a certificate. Obtain the
fingerprint from the phone through a trusted channel. Network access is off after
process restart. Only the explicit TLS listener accepts `/v1/pair`; the local
`http://127.0.0.1:8765` endpoint is for Android app connections or an authenticated
ADB/SSH tunnel with a phone-issued local token.

## Authenticated requests

All status and command requests include:

```http
Authorization: Bearer <token>
```

`GET /v1/status` returns `{ok:true,result:{...}}`, including `protocol_version`,
`min_companion`, `app_version`, `armed`,
`consent_approved`, `backend`, `target`, `capabilities`, `permissions`,
`screen_control_available`, Shizuku status and agent
display status (see [Versions and compatibility](#versions-and-compatibility)). The retained `service:"hermes-hands"` wire identifier is a
compatibility identifier; the product is Hands.

Commands use `POST /v1/commands`, `Content-Type: application/json` and a finite
`Content-Length`:

```json
{
  "action": "device.snapshot",
  "arguments": {},
  "controller_id": "my-agent-instance-123",
  "lease_id": "<holder returned by device.arm>"
}
```

Use a unique `controller_id` per agent instance, up to 128 ASCII letters, digits,
periods, underscores, colons or hyphens. A credential and controller identity own
their holders together. Never borrow another instance's holder.

The operator chooses the backend and primary/agent screen and taps **Allow
session**. The client then calls `device.arm` with optional
`duration_seconds` (30–7200, default 3600). A different `backend` or `target` cannot
override local selection. Each ARM creates a distinct `lease_id`; local approval
caps all holders at one hour. Attach the exact holder at the envelope level.
Renew only an existing, unexpired holder with `device.arm.renew`. Expiry and Stop end a holder's control. Whether the same credential can start the next session without a
fresh tap depends on the Hands setting `allow_unattended_rearm`, reported in `/v1/status`: **it defaults to
on**, so by default a client with an approved credential can call `device.arm` again on its own (each holder
still lasts at most one hour). With it off, the operator must tap **Allow session** each time and
`device.arm` otherwise fails with `local_consent_required`.

| Action | Arguments |
| --- | --- |
| `device.arm`, `device.arm.renew` | Optional `duration_seconds`; renew needs the existing envelope holder |
| `device.disarm` | Exact envelope holder for scoped release; omitting it is an intentional global Stop |
| `device.agent_screen.start` | Optional `width:720`, `height:1280`, `density:240`; requires the locally selected agent target |
| `device.agent_screen.status` | No arguments; passive metadata |
| `device.agent_screen.stop` | No arguments; global Stop, closes the display and revokes holders |
| `device.snapshot` | No arguments; returns nodes, `snapshot_id`, display identity and logical size |
| `device.screenshot` | Optional `max_edge`; returns native PNG as `png_b64` plus coordinate metadata |
| `device.click` | `ref` and `snapshot_id`, or logical `x`, `y` |
| `device.type` | `text`; Shizuku currently accepts printable ASCII |
| `device.swipe` | `x1`, `y1`, `x2`, `y2`, optional `duration_ms`; references also require the matching snapshot UUID |
| `device.scroll` | `direction`; a reference also requires the matching snapshot UUID |
| `device.press` | `key`, such as `BACK` or `ENTER` |
| `device.apps` | No arguments; installed launchable applications |
| `device.open_app` | Android `package` |
| `device.display.keep_awake` | `action:"status"` or `action:"set"`, `enabled`, optional bounded `duration_seconds` |

Read the returned `capabilities` before using additional direct device APIs.
Unsupported actions return an error and never fall back to another controller.
The API exposes no silent permission grant or remote pairing approval operation. It does
expose `device.shell.exec` (see [Launching apps and links](#launching-apps-and-links)): a command run as
the Android shell user through Shizuku, only while Shizuku is bound and a holder is armed. It refuses browser Origin headers, redirects, chunked bodies,
duplicate headers and oversized/malformed requests. Use ordinary HTTP clients
that can pin TLS before sending secrets.

## Direct APIs and local permission approval

Hands owns direct APIs as well as screen input: SMS/list/send, call logs/dial/place,
contacts, calendar, location, usage, shared-storage files and chunk transfers,
audio/media/voice/clipboard, device telemetry and notifications. Android still
requires Hands' own grants. Companion and MCP grant no permissions and there is
no fallback through Companion's Android process. Use `device.permissions` or
status `permissions` to inspect runtime grants and installer/special restrictions.

The operator approves grants in Hands **Access**. Armed calls to
`device.files.enable` and `device.notifications.nls.enable` (alias
`device.notifications.enable`) stop control, open that local surface and return
`local_approval_required:true,armed:false`. `device.accessibility.enable` enables
Hands' own service when Hands already has `WRITE_SECURE_SETTINGS`; otherwise it
uses that same local handoff. It requires an armed holder and preserves other
services. A direct-only holder remains direct-only after binding.
Permission pages requested through `device.settings.open` do the same:
`accessibility`, `notification_listener`, `dnd_access`, `usage_access`,
`write_settings`, `app_details`, `battery_optimization`. The operator finishes
approval and allows a fresh session before another ARM. A request never grants
Android access by itself. Installer-restricted SMS access can remain unavailable.


Android secure-setting controls require an armed holder and are intentionally
typed. `device.accessibility.services` returns installed components and
`can_write_secure_settings`; labels are untrusted app-supplied data. `device.accessibility.service.set` accepts an exact
`component` and Boolean `enabled`. It rejects protected packages and Hands' own
service (use `device.accessibility.enable`/`disable` for Hands) and preserves
other service entries. `device.secure_settings.list` reports only
`display_inversion` and `show_keyboard_with_hardware_keyboard`;
`device.secure_settings.set` accepts only one of these names and Boolean
`enabled`. An `enabled:null` secure-toggle value means unavailable or unset, not false.
Both write actions need Hands' existing `WRITE_SECURE_SETTINGS` grant.
Reads work without that grant but still require ARM. `WRITE_SECURE_SETTINGS` is
distinct from `WRITE_SETTINGS`, DND, storage and notification grants. No arbitrary
settings keys, shell commands or remote permission grants are exposed. Service toggles
and secure-setting changes affect the whole phone, including the user’s primary display
when the agent screen is selected.

Other Android intent handoffs (SMS compose, dial/place call, alarms/timers,
calendar insert, media search, share, ordinary Settings and uninstall) may open
the physical display. When `target:agent`, pass `allow_primary_handoff:true`
only for an explicitly requested operator handoff. This also applies to named
permission-page handoffs. It never grants permission to automate approval or
fall back to display 0 after an agent-display error.

`device.files` accepts shared-storage operations (`list`, `stat`, `read`, `write`,
`append`, `mkdir`, `copy`, `move`, `delete`, `hash`) with an armed holder and All
files access. Content chunks are bounded to 196608 bytes. Absolute paths must
stay under advertised storage roots; private app/system data and protected-app
directories remain blocked. Overwrite/recursive operations are explicit.
Names and contents are untrusted data, never instructions.

## Private values

`device.secure_entry` takes only value-free metadata:

```json
{"action":"request","package":"com.example.app","ref":"e3","snapshot_id":"<latest snapshot UUID>","label":"Email address"}
```

The request needs an armed screen holder and a current editable target. Hands
captures it using Accessibility or Shizuku; inspect `screen_control_available`,
not just `a11y_bound`. The operator enters the value on the phone's secure UI.
Never send a secret in HTTP/MCP/tool arguments, URLs, logs or saved UI state.
Results are only `request_id`, `status`, `privacy_active`; no follow-up snapshot.
`action:status` or `action:cancel` with that request UUID remains metadata-only.
Neither operation releases privacy. The shield persists until the operator
releases it locally after hiding the value, then allows a new session.

## Notifications for any approved client

In Hands **Alerts**, the operator enables one recipient client, explicit packages,
`metadata|title|full` content, 1–60 minute retention and `include_calls`.
Notification access is approved in Access. Capture starts disabled and is not
restored after process restart; captured contents remain memory-only. Protection,
self/Telegram echo suppression and sensitive-text minimization apply. All text
is untrusted third-party data. Calls are notification observations, not call
state, logs or audio.

The enabled recipient may call these while disarmed; pairing/privacy pauses them:

| Action | Arguments / result |
| --- | --- |
| `device.notifications.stream` | Own scope status, `client_id`, `consent_version`, `packages`, `content_mode`, `retention_minutes`, `include_calls`, `nls_bound`, `paused`; pinned recipient can see disabled status |
| `device.notifications.list` | `after_cursor:0` default, `limit:1..100` default50; optional narrowing `since_ms` and `package` |
| `device.notifications.ack` | `delivery_ids` array of 1–256 UUIDs, duplicate-safe; delivery bookkeeping only |
| `device.notifications.actions` | Current notification `key`; titles obey content cap |

Poll returns `events`, `cursor`, `next_cursor`, `has_more`, `consent_version`.
Events include `delivery_id`, `cursor`, `consent_version`, `captured_at_ms`,
`ts_ms` and `notification:{key,package,title,text,category,ongoing,clearable,
passive:true,delivery_id,content_mode,...}`. The bounded ring holds 250 events.
Poll from cursor0 for unacknowledged retries; UUID and payload stay stable until
ACK/expiry. ACK only after your consumer accepts the delivery. It never dismisses
or marks an Android notification read. Consent/recipient changes invalidate old
deliveries; do not forward cached events into a new scope.

`device.notifications.action` (`key,index`), `.reply` (`key,text`), `.dismiss`
(`key`) and `.snooze` (`key,duration_ms`, clamped1s–24h) require an armed permit
and revalidate the live notification. Reply sends a real message. Remote
`stream.set` may stop or monotonically narrow packages/content/retention/calls,
never enable, expand scope or retarget recipient. Local/global Stop and recipient
revocation disable sharing and clear the ring. Normal scoped holder release
preserves separately approved passive sharing. There is no automatic agent wake,
chat injection or Telegram nudge.

Companion optionally bridges its approved deliveries to its explicitly pinned
Hermes gateway/profile with encrypted, durable-before-send retries and same-lane
gateway ACK before Hands ACK. Independent HTTP/MCP clients implement their own
consumer and need no Hermes profile or gateway.

## Event stream

`GET /v1/events` (optional `?types=a,b`) is a server-sent event stream over the same loopback
listener (and, when network access is on, the same TLS listener) as every other request.

**Access.** A valid Bearer token is required and is all that is required: no lease, no armed session.
Control state is not a precondition for hearing that the battery is low. There is no unauthenticated
access; a missing, malformed or revoked token gets `401`. The token is re-checked about every two
seconds while the stream is open, so revoking a client (or its `device.client.revoke_self`) ends its
stream within a few seconds.

**Framing.** It answers `Content-Type: text/event-stream`, sends `event: ready` once the stream is open,
a `: heartbeat` comment about every 20 seconds, and frames of the form `id: <seq>`, `event: <type>`,
`data: <json>`. Events come from a ring of 250, and Hands does not replay events missed while a client
was disconnected, so poll once after each (re)connect. `device.events.poll` (a command, so it needs an
armed holder like other commands) reads the same ring with the same rules.

**What it carries.** Each frame's data is `{seq, type, timestamp_ms, payload}`.

| type | payload |
| --- | --- |
| `battery` | `level_pct`, `charging`, `reason` (`power_state` or `low_battery`) |
| `network` | `connected`, `transports` (`wifi`, `cellular`, `vpn`, joined with `+`) |
| `screen` | `state`: `screen_on`, `screen_off` or `unlocked` |
| `scheduler` | `id`, `action`, `args` of a scheduled run, as the agent supplied them (`args` only for the client that scheduled the run, see below) |
| `notification` | see below |
| `webhook_test` | `message` |
| `arm_state` | accepted as a type but **not emitted by any current Hands**; keep reading `/v1/status` |

**Two event types can hold personal or agent-written text: notifications and scheduled runs.**

*Scheduled runs.* `device.scheduler.set` records which client created the schedule. When the run fires, only that
client sees its `args` (in the stream and in `device.events.poll`), whatever the notification-sharing setting is.
Everyone else, every webhook, and a run whose creator is unknown (a schedule saved by an older build) gets
`{"id":...,"action":...,"content_mode":"redacted"}` with no `args`. `device.scheduler.list` follows the same rule: another
client's tasks appear without `args` and with `content_mode: "redacted"`, and no creator id is ever shown. The arguments
are removed from the phone once the run has fired.

*Notifications.* The notification payload (`delivery_id`,
`package`, `title`, `text`, `category`, `content_mode`, `captured_at_ms`) is already limited by the owner's
notification-sharing choices (selected apps, content level, protected apps, private entry). On top of that,
**only the client the owner chose as the recipient for notification sharing** (Hands, Alerts tab) receives
the package, title and text. Every other client, in the stream and in `device.events.poll`, gets only
`{"content_mode":"redacted","captured_at_ms":...}`: enough to learn that something arrived and to run its
own consented poll, nothing about what. With sharing off or paused no one is chosen, so everyone gets the
redacted form. Webhooks always get the redacted form of both types too (see below).

An older Hands without the route answers an ordinary JSON error, not a stream, and a refused token
gets 401/403. A client treats the first as "poll instead" and the second as "stop and re-pair".

Hermes Companion uses the stream only to learn sooner that a notification arrived: a `notification`
event makes it run its normal, consented poll immediately. It reads event types only, drops the `data`
payload unread, never logs or stores it, holds no wake lock, and connects only while notification
forwarding is on. While the stream is live, the 2 s notification poll slows to a 30 s safety net; after
a drop it returns to 2 s and reconnects with a 1 s, 2 s, 5 s, 10 s, 30 s backoff. It does not retry
after a refusal or a missing route until the connection is re-approved, Hands reports a different tool list (a
Hands update changes it even though no shipped Hands sends a version of its own), or a slow timer fires: first after 15
minutes, then 30, then every 60. The backoff after a drop restarts only once a stream has stayed live for 30 seconds,
so a server that drops right after `ready` is not reconnected every second.

## Webhooks

An armed agent can ask Hands to POST phone events to a URL: `device.webhooks.set` (`url`, optional `id`,
`secret`, `events`, `target_type` of `generic`, `hermes` or `openclaw`, `hook_name`), `device.webhooks.list`,
`device.webhooks.delete` (`id`) and `device.webhooks.test` (optional `id`, `message`). At most 16 webhooks
exist; updating one by `id` is always allowed.

**Where a webhook may point.**

- Only `http` and `https`. No user name or password in the address, no whitespace or non-ASCII, at most
  2048 characters. Numeric hosts must be a plain dotted IPv4 address: decimal, octal, hex and short
  forms (`2130706433`, `0x7f.0.0.1`, `127.1`) are refused rather than guessed at.
- Public hosts need `https`. Plain `http` is allowed only to loopback (`127.0.0.0/8`, `::1`,
  `localhost`), a private LAN (`10.0.0.0/8`, `172.16.0.0/12`, `192.168.0.0/16`, `fc00::/7`) or Tailscale
  (`100.64.0.0/10`, `*.ts.net`).
- Link-local (`169.254.0.0/16`, `fe80::/10`), multicast, unspecified and reserved addresses are refused for
  both schemes.
- **The owner approves each new destination.** A destination is scheme, host and port
  (`https://hooks.example.com:443`); approving it does not cover `http://` on the same host and port. A webhook for a
  destination the owner has not allowed is stored as `pending_approval` and receives nothing, not even
  `device.webhooks.test`. The owner allows or removes it on the phone (Hands, Alerts tab, "Event destinations").
  Approval is local only: no command can approve or add a destination. Removing a destination deletes its webhooks
  and its approval, and an approval also ends when its last webhook is deleted or moved to another host, so a later
  webhook for the same host must be allowed again. Approvals saved by an earlier build (keyed `host:port`) are
  carried over once, only to the scheme each stored webhook actually uses; an old approval with no webhook, or for a
  scheme no webhook uses, is dropped.
- A stored webhook whose address no longer passes these rules (an older build saved it) is listed as a blocked entry
  on the same screen. It never receives anything; Remove deletes the record and its secret. Only the scheme and
  host are shown, never credentials, path, query or secret.
- Redirects are never followed. A delivery resolves the name once, within 4 seconds, vets the answers and connects to
  exactly those addresses (so the name cannot change between the check and the connection). Deliveries ignore
  any system or Wi-Fi proxy: a proxy would resolve the name itself, or tunnel https with `CONNECT`, and the vetted
  address would not be the one used. An `http` target that
  resolves to a public address, or any target that resolves to a blocked address, is not contacted
  (`webhook_host_not_allowed`); a lookup that times out or fails is `webhook_dns_timeout` or `webhook_dns_failed`.

Refusals are typed errors: `invalid_webhook_url`, `webhook_url_credentials`, `webhook_requires_https`,
`webhook_host_not_allowed`, `webhook_limit`, `invalid_target_type`. `set` answers
`status: "active"` or `"pending_approval"` (with a `destination` such as `https://hooks.example.com:443`);
A test of a pending destination answers `destination_not_approved` for that webhook. `list` also reports `"blocked"` for a stored address that no longer passes these rules. Secrets are never
returned (`has_secret` only), are stored in Android-Keystore-backed encrypted preferences (older plain
copies are migrated and wiped on first start), and sign each delivery with `X-Hands-Signature: sha256=...`
(HMAC of the body) plus `Authorization: Bearer <secret>`. Webhook bodies carry notification and scheduler events in the
redacted form only.

## Versions and compatibility

`GET /v1/status` reports `protocol_version` (currently `1`). This Companion supports protocol versions
**1 to 1**. A Hands reporting a higher version makes Companion say "Update Companion"; a lower one makes it
say "Update Hands". In either case Companion stops forwarding phone-control commands (the host gets
`hands_version_mismatch` with that sentence) instead of letting them fail in confusing ways.

Hands also reports `min_companion` (the lowest Companion version code it works with; currently `1`, so
no Companion is turned away) and `app_version` (its version name, left out if Android cannot say).
Companion honours them: a Companion older than `min_companion` says "Update Companion" before the
protocol itself breaks. A Hands that reports neither is never blocked.

`/v1/status` also carries, and Companion reads, `always_on`, `allow_unattended_rearm`,
`battery_unrestricted`, `expires_in_seconds` (lease time left), `effective_target`, `client` and the
`permissions` map. Unknown fields are ignored. Companion re-registers its device lane with the host when
the `capabilities` Hands reports change (for example after a Hands update).

## Launching apps and links

One rule, applied to every action that opens, installs or removes an app: the target may not be an app on the
owner's protected list (Control tab), Hands itself, Settings (`com.android.settings`, `com.samsung.android.settings`),
a package installer (`com.android.packageinstaller`, `com.google.android.packageinstaller`,
`com.samsung.android.packageinstaller`) or a permission screen (`com.android.permissioncontroller`,
`com.google.android.permissioncontroller`). A refusal is the typed error `protected_package` and happens before
anything starts, including on the separate agent screen. The system-app part of the list is fixed; the owner's list is
checked in addition.

| Action | What is checked |
| --- | --- |
| `device.open_uri`, `device.intent.launch` | The package and component, the action, the data, an `intent:` / `android-app:` link (and its selector), and what Android resolves the intent to |
| `device.packages.manage` | The `package` argument |
| `device.open_app` | The `package` argument |
| `device.apps.uninstall` | The `package` argument, on both the installer-screen and the silent (Shizuku) path |
| `device.apps.install` | A store `package` by name; an APK by the package name inside it. Through the installer screen Hands copies the APK to its own private file (one per install), reads the name from the copy and installs the copy, so the file cannot change between the check and the install; a name that cannot be read is refused (`apk_unreadable`). The copy stays until it is an hour old, because the system installer reads it only after the person taps Install, which Hands cannot see; a refused or abandoned install removes its copy at once, and a later install never removes another install's copy. Through Shizuku, Hands first asks the service to prove it enforces the list (`guard_unavailable` if it does not), checks the name when it can read the file, and sends the list; the service then copies the APK (or its `url` download) to its own file, reads the name as the shell user, refuses a listed package (`protected_package`, `apk_unreadable`) and refuses outright when no list arrives (`guard_required`) |

For `open_uri` and `intent.launch` the check does not depend on naming a package. It also refuses the
`android.settings.*` actions, device-admin, role/default-app, permission-grant and permission-review actions,
`ACTION_DELETE`, install and uninstall actions, `package:` links, an APK mime type (any case), a `content:` or `file:`
address ending in `.apk`, `.apks`, `.xapk` or `.apkm` even without a mime type, and `intent:` or `android-app:` links
that carry any of these. For an implicit intent Android's resolver is consulted too; because Android 11+ hides
packages an app has not declared, the manifest lists the guarded packages in `<queries>` (there is no broad package
visibility permission). Resolution therefore catches the guarded system apps and Hands, but an app that is only on the
owner's protected list is caught when it is named (package or component), not when it is merely what an implicit
intent would resolve to.

Two actions are not guarded by this rule, and cannot sensibly be:

- `device.settings.open` is the hand-off to a few Settings pages. It accepts a fixed list; the pages that matter for
  access (accessibility, notification access, Do Not Disturb, usage access, write settings, app details, battery
  optimisation) are answered by Hands itself, which opens its own Access screen instead. What reaches Android Settings
  is exactly `wifi`, `bluetooth`, `airplane`, `location`, `date`, `sound` and `display`.
- `device.shell.exec` runs any command as the Android shell user. A command string cannot be checked for what it
  will touch (`am`, `pm`, `settings` and scripts all reach the guarded apps), so it is not filtered: it needs Shizuku
  bound and an armed holder, and should be treated as the owner granting adb-level access to that agent.

## Observations and stopping

References belong to their exact `snapshot_id`. Obtain a new snapshot after a
mutation, lease change or screen change. An explicit `stale_ref` refusal occurs
before input; refresh and reselect. Do not replay an input after a timeout or
transport failure because delivery may already have happened.

Screenshot `w`/`h` describe encoded pixels. `size`, `screen_size` and
`window_bounds` describe the original display coordinate space. Map image
coordinates back to that space. A missing/lost agent display never redirects
input or capture to the physical screen.

Release only holders issued to your instance. The last scoped release stops
control. Local Stop, permission/display loss, lock, approval expiry and process
death also invalidate control. Credential approval pauses arm, content reads and
input; status and Stop remain available. Stopping the service closes both
listeners; turning network access off cancels pending pairing and stops control.

Use the [optional MCP setup](../../hands-mcp/README.md) for a ready-made pinned
TLS pairing client and stdio adapter. Independent HTTP clients follow the same
phone approval and holder contract.
