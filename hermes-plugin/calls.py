"""Incoming calls ("Hermes calls you"): invitation store, state machine and every guard.

Protocol: docs/protocol/calls.md. The phone owns consent and limits; this module is the host's
authoritative record of an invitation and an early filter. Nothing here (and no route, tool or
CLI that uses it) can change the phone's consent: `set_policy` is reachable only from the
device-authenticated policy route, keyed by the authenticated device.
"""

from __future__ import annotations

import json
import math
import os
import re
import secrets
import threading
import time
from pathlib import Path
from typing import Any, Callable

FEATURE = "incoming_calls_v1"

# Owner decisions (docs/design/calls-and-audio-routing.md section 7). The phone enforces the same numbers.
RING_SECONDS = 45
MIN_RING_SECONDS = 15
MAX_CALL_SECONDS = 20 * 60
CAP_PER_HOUR = 3
CAP_PER_DAY = 10
COOLDOWN_SECONDS = 10 * 60
PAUSE_AFTER_MISSES = 2
PAUSE_SECONDS = 24 * 3600
TEST_MIN_INTERVAL_SECONDS = 30
IDEMPOTENCY_TTL_SECONDS = 10 * 60
KEEP_SECONDS = 7 * 24 * 3600
KEEP_INVITATIONS = 500
KEEP_BLOCKED = 50
KEEP_KNOWN = 64
AUDIT_MAX_BYTES = 1_000_000

REASON_MAX = 140
CONTEXT_MAX = 1000
NAME_MAX = 40
SESSION_ID_MAX = 128

STATES = ("pending", "ringing", "answered", "declined", "missed", "expired", "cancelled")
TERMINAL = ("answered", "declined", "missed", "expired", "cancelled")
REPORTABLE = ("ringing", "answered", "declined", "missed", "cancelled")
URGENCIES = ("normal", "urgent")
INVITE_TRIGGERS = ("chat", "schedule")
# Phone-side refusals reported as `cancelled` + reason; the agent only ever sees a coarse reason.
PHONE_REFUSALS = ("consent_off", "agent_not_allowed", "agent_paused", "quiet_hours", "dnd", "local_cap",
                  "cooldown", "busy", "expired", "invalid", "unavailable", "notifications_off")

RESERVED_IDS = ("invite", "status", "history", "policy", "test", "push", "kill", "audit")

_CONTROL = re.compile(r"[\u0000-\u001f\u007f-\u009f​-‏‪-‮⁦-⁩﻿]")
_SPACES = re.compile(r"\s+")
_HHMM = re.compile(r"^([01]\d|2[0-3]):([0-5]\d)$")
_NAME_OK = re.compile(r"^[A-Za-z0-9_.@:+\- ]{1,64}$")


class CallError(Exception):
    def __init__(self, code: str, message: str = "", status: int = 400, retry_after_s: int | None = None):
        super().__init__(code)
        self.code = code
        self.message = message or code
        self.status = status
        self.retry_after_s = retry_after_s

    def payload(self) -> dict:
        out: dict[str, Any] = {"ok": False, "error": self.code, "message": self.message}
        if self.retry_after_s is not None:
            out["retry_after_s"] = int(self.retry_after_s)
        return out


def default_store_path() -> Path:
    home = Path(os.environ.get("HERMES_HOME") or (Path.home() / ".hermes"))
    return home / "companion-calls.json"


def default_audit_path() -> Path:
    home = Path(os.environ.get("HERMES_HOME") or (Path.home() / ".hermes"))
    return home / "companion-calls-audit.jsonl"


def env_disabled() -> bool:
    return (os.environ.get("HERMES_COMPANION_CALLS") or "").strip().lower() in {"0", "false", "no", "off"}


def clean_text(value: Any, limit: int) -> str:
    """Untrusted display text: no control or bidi characters, single spaces, capped."""
    if not isinstance(value, str):
        return ""
    text = _SPACES.sub(" ", _CONTROL.sub(" ", value)).strip()
    return text[:limit].rstrip()


_CRON_ID = re.compile(r"^cron[_:-](?P<job>.+?)[_-]\d{8}[_-]\d{4,6}$", re.I)
_UNTRUSTED_PREFIXES = ("room", "webhook", "hook", "notif", "wake", "event", "companion-wake", "companion_wake")


def classify_trigger(session_id: Any, session_key: Any = "", turn_kind: Any = "") -> tuple[str, str]:
    """What started this agent turn? Returns (trigger, schedule_id). Fails closed.

    chat      a turn answering the user in one of the user's own conversations
    schedule  a scheduled (cron) run; the id is the job id
    room      an agent room turn, webhook, notification wake or similar: never allowed to call
    unknown   no session identity at all: never allowed to call

    Hermes session ids for scheduled runs look like `cron_<job>_<YYYYmmdd>_<HHMMSS>`; that format and
    the absence of a session id in unusual runtimes are assumptions the host acceptance run confirms.
    """
    sid = str(session_id or "").strip()
    key = str(session_key or "").strip().lower()
    kind = str(turn_kind or "").strip().lower()
    # A subprocess the host started for untrusted input (a notification wake) says so in its environment, whatever its session id looks like.
    if kind and kind != "chat":
        return "untrusted", ""
    if not sid:
        return "unknown", ""
    low = sid.lower()
    if low.startswith(_UNTRUSTED_PREFIXES) or key.startswith(("room", "webhook", "wake")) or ":room:" in key:
        return "room" if low.startswith("room") or key.startswith("room") or ":room:" in key else "untrusted", ""
    if low.startswith("cron") or key.startswith("cron") or ":cron:" in key:
        match = _CRON_ID.match(sid)
        job = match.group("job") if match else sid
        if job.lower().startswith(("companion-wake", "companion_wake")):
            return "untrusted", ""
        return "schedule", job
    return "chat", ""


def _ms(seconds: float) -> int:
    return int(seconds * 1000)


def quiet_now(quiet: dict | None, now_s: float) -> bool:
    """True when `now` falls inside the phone's quiet hours (window may wrap midnight)."""
    if not isinstance(quiet, dict) or not quiet.get("enabled"):
        return False
    start = _HHMM.match(str(quiet.get("start") or ""))
    end = _HHMM.match(str(quiet.get("end") or ""))
    if not start or not end:
        return False
    a = int(start.group(1)) * 60 + int(start.group(2))
    b = int(end.group(1)) * 60 + int(end.group(2))
    if a == b:
        return False
    try:
        offset = int(quiet.get("utc_offset_minutes") or 0)
    except (TypeError, ValueError):
        offset = 0
    minute = (int(now_s // 60) + offset) % 1440
    return a <= minute < b if a < b else (minute >= a or minute < b)


def sanitize_policy(raw: Any) -> dict:
    """Validate a phone policy body. Unknown keys are dropped; anything malformed is rejected."""
    if not isinstance(raw, dict):
        raise CallError("invalid_args", "policy must be an object")
    agents_in = raw.get("agents") if isinstance(raw.get("agents"), dict) else {}
    schedules_in = raw.get("schedules") if isinstance(raw.get("schedules"), dict) else {}
    if len(agents_in) > KEEP_KNOWN or len(schedules_in) > KEEP_KNOWN:
        raise CallError("invalid_args", "too many agents or schedules")
    agents: dict[str, dict] = {}
    for name, row in agents_in.items():
        if not isinstance(name, str) or not _NAME_OK.match(name) or not isinstance(row, dict):
            raise CallError("invalid_args", "bad agent entry")
        entry = {"enabled": row.get("enabled") is True}
        cleared = row.get("pause_cleared_at_ms")
        if isinstance(cleared, int) and not isinstance(cleared, bool) and cleared >= 0:
            entry["pause_cleared_at_ms"] = cleared
        agents[name] = entry
    schedules: dict[str, dict] = {}
    for name, row in schedules_in.items():
        if not isinstance(name, str) or not name or len(name) > 128 or not isinstance(row, dict):
            raise CallError("invalid_args", "bad schedule entry")
        schedules[name] = {"enabled": row.get("enabled") is True}
    quiet_in = raw.get("quiet_hours") if isinstance(raw.get("quiet_hours"), dict) else {}
    quiet = {
        "enabled": quiet_in.get("enabled", True) is True,
        "start": str(quiet_in.get("start") or "22:00"),
        "end": str(quiet_in.get("end") or "08:00"),
        "utc_offset_minutes": 0,
    }
    if not _HHMM.match(quiet["start"]) or not _HHMM.match(quiet["end"]):
        raise CallError("invalid_args", "quiet hours must be HH:MM")
    offset = quiet_in.get("utc_offset_minutes", 0)
    if not isinstance(offset, int) or isinstance(offset, bool) or not -14 * 60 <= offset <= 14 * 60:
        raise CallError("invalid_args", "utc_offset_minutes out of range")
    quiet["utc_offset_minutes"] = offset
    return {
        "version": 1,
        "enabled": raw.get("enabled") is True,
        "agents": agents,
        "schedules": schedules,
        "quiet_hours": quiet,
        "dnd_active": raw.get("dnd_active") is True,
    }


class CallService:
    """Thread-safe invitation store + guards. One per relay."""

    def __init__(
        self,
        path: Path | str | None = None,
        audit_path: Path | str | None = None,
        now: Callable[[], float] = time.time,
    ):
        self.path = Path(path) if path else None
        self.audit_path = Path(audit_path) if audit_path else None
        self.now = now
        self.lock = threading.RLock()
        self.data: dict[str, Any] = {"enabled": True, "devices": {}, "invitations": {}, "idempotency": {}}
        if self.path is not None:
            self._load()

    # ------------------------------------------------------------------ persistence / audit

    def _load(self) -> None:
        try:
            raw = json.loads(self.path.read_text(encoding="utf-8"))
        except (OSError, ValueError):
            return
        if isinstance(raw, dict):
            self.data["enabled"] = raw.get("enabled", True) is not False
            for key in ("devices", "invitations", "idempotency"):
                if isinstance(raw.get(key), dict):
                    self.data[key] = raw[key]

    def _save(self) -> None:
        if self.path is None:
            return
        self._prune()
        tmp = self.path.with_suffix(self.path.suffix + ".tmp")
        try:
            self.path.parent.mkdir(parents=True, exist_ok=True)
            fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
            with os.fdopen(fd, "w", encoding="utf-8") as handle:
                json.dump(self.data, handle)
            os.replace(tmp, self.path)
        except OSError:
            pass

    def _prune(self) -> None:
        cutoff = _ms(self.now() - KEEP_SECONDS)
        invs = self.data["invitations"]
        for key in [k for k, v in invs.items() if v.get("state") in TERMINAL and int(v.get("created_at") or 0) < cutoff]:
            invs.pop(key, None)
        if len(invs) > KEEP_INVITATIONS:
            for key in sorted(invs, key=lambda k: int(invs[k].get("created_at") or 0))[: len(invs) - KEEP_INVITATIONS]:
                invs.pop(key, None)
        idem_cutoff = _ms(self.now() - IDEMPOTENCY_TTL_SECONDS)
        idem = self.data["idempotency"]
        for key in [k for k, v in idem.items() if int(v.get("at") or 0) < idem_cutoff]:
            idem.pop(key, None)

    def audit(self, event: str, **fields: Any) -> None:
        row = {"ts": _ms(self.now()), "event": event}
        row.update({k: v for k, v in fields.items() if v not in (None, "")})
        if self.audit_path is None:
            return
        try:
            self.audit_path.parent.mkdir(parents=True, exist_ok=True)
            if self.audit_path.exists() and self.audit_path.stat().st_size > AUDIT_MAX_BYTES:
                os.replace(self.audit_path, self.audit_path.with_suffix(self.audit_path.suffix + ".1"))
            fd = os.open(self.audit_path, os.O_WRONLY | os.O_CREAT | os.O_APPEND, 0o600)
            with os.fdopen(fd, "a", encoding="utf-8") as handle:
                handle.write(json.dumps(row) + "\n")
        except OSError:
            pass

    def audit_tail(self, limit: int = 50) -> list[dict]:
        if self.audit_path is None or not self.audit_path.exists():
            return []
        try:
            lines = self.audit_path.read_text(encoding="utf-8").splitlines()[-max(1, min(500, limit)):]
        except OSError:
            return []
        rows = []
        for line in lines:
            try:
                rows.append(json.loads(line))
            except ValueError:
                continue
        return rows

    # ------------------------------------------------------------------ kill switch

    @property
    def enabled(self) -> bool:
        return self.data.get("enabled", True) is not False and not env_disabled()

    def set_enabled(self, enabled: bool) -> list[dict]:
        """Host global flag. Turning it off cancels live invitations; returns those so the relay can tell the phone."""
        cancelled: list[dict] = []
        with self.lock:
            self.data["enabled"] = bool(enabled)
            if not enabled:
                for inv in self.data["invitations"].values():
                    if inv["state"] in ("pending", "ringing"):
                        self._finish(inv, "cancelled", reason="host_disabled")
                        cancelled.append(dict(inv))
            self.audit("kill_switch", outcome="on" if enabled else "off")
            self._save()
        return cancelled

    def forget_device(self, device_id: str) -> None:
        """A revoked phone keeps no consent, push endpoint or live invitations on the host."""
        with self.lock:
            for inv in self.data["invitations"].values():
                if inv["device_id"] == device_id and inv["state"] in ("pending", "ringing"):
                    self._finish(inv, "cancelled", reason="device_revoked")
            self.data["devices"].pop(device_id, None)
            self.audit("device_forgotten", device_id=device_id)
            self._save()

    # ------------------------------------------------------------------ per-device records

    def _device(self, device_id: str) -> dict:
        devices = self.data["devices"]
        if device_id not in devices:
            devices[device_id] = {
                "policy": None, "policy_at": 0, "push": None,
                "known_agents": {}, "known_schedules": {}, "paused": {}, "misses": {},
                "last_unanswered_ms": 0, "last_test_ms": 0, "blocked": [],
            }
        return devices[device_id]

    def has_push(self, device_id: str) -> bool:
        with self.lock:
            return bool((self.data["devices"].get(device_id) or {}).get("push"))

    def push_endpoint(self, device_id: str) -> str:
        with self.lock:
            push = (self.data["devices"].get(device_id) or {}).get("push") or {}
            return str(push.get("endpoint") or "")

    def set_push(self, device_id: str, push: dict | None) -> None:
        with self.lock:
            self._device(device_id)["push"] = push
            self.audit("push_registered" if push else "push_cleared", device_id=device_id)
            self._save()

    def get_policy(self, device_id: str) -> dict:
        with self.lock:
            self.tick()
            dev = self._device(device_id)
            now_ms = _ms(self.now())
            paused = [
                {"profile": p, "until_ms": v["until_ms"]}
                for p, v in sorted(dev["paused"].items()) if v["until_ms"] > now_ms
            ]
            return {
                "ok": True,
                "policy": dev["policy"],
                "known_agents": [dict(profile=p, **v) for p, v in sorted(dev["known_agents"].items())],
                "known_schedules": [dict(id=p, **v) for p, v in sorted(dev["known_schedules"].items())],
                "paused": paused,
                "host_enabled": self.enabled,
                "limits": {
                    "per_hour": CAP_PER_HOUR, "per_day": CAP_PER_DAY, "cooldown_s": COOLDOWN_SECONDS,
                    "pause_after_misses": PAUSE_AFTER_MISSES, "pause_s": PAUSE_SECONDS,
                    "ring_s": RING_SECONDS, "max_call_s": MAX_CALL_SECONDS,
                },
            }

    def set_policy(self, device_id: str, raw: Any) -> dict:
        """Only the device-authenticated policy route calls this. The host, tools and CLI never do."""
        policy = sanitize_policy(raw)
        with self.lock:
            dev = self._device(device_id)
            dev["policy"] = policy
            dev["policy_at"] = _ms(self.now())
            for profile, entry in policy["agents"].items():
                cleared = entry.get("pause_cleared_at_ms")
                pause = dev["paused"].get(profile)
                if pause and cleared is not None and cleared > int(pause.get("since_ms") or 0):
                    dev["paused"].pop(profile, None)
                    dev["misses"][profile] = 0
            self.audit("policy", device_id=device_id, outcome="on" if policy["enabled"] else "off")
            self._save()
        return self.get_policy(device_id)

    # ------------------------------------------------------------------ state machine

    def _finish(self, inv: dict, state: str, reason: str = "", ended_ms: int | None = None) -> None:
        """Move to a terminal state and do the per-agent / per-device accounting."""
        now_ms = ended_ms if ended_ms is not None else _ms(self.now())
        prior = inv["state"]
        inv["state"] = state
        if reason:
            inv["outcome_reason"] = reason
        inv["finished_at"] = now_ms
        if state == "answered":
            inv.setdefault("answered_at", now_ms)
        if inv.get("trigger") == "test":
            return
        dev = self._device(inv["device_id"])
        profile = inv["profile"]
        if state == "answered":
            dev["misses"][profile] = 0
            return
        if state in ("declined", "missed", "expired"):
            dev["last_unanswered_ms"] = now_ms
        # An expiry that never rang is a delivery failure, not a miss by the user.
        if state == "missed" or (state == "expired" and prior == "ringing"):
            misses = int(dev["misses"].get(profile) or 0) + 1
            dev["misses"][profile] = misses
            if misses >= PAUSE_AFTER_MISSES:
                dev["paused"][profile] = {"since_ms": now_ms, "until_ms": now_ms + PAUSE_SECONDS * 1000}
                self.audit("agent_paused", device_id=inv["device_id"], profile=profile, outcome="24h")

    def tick(self) -> list[dict]:
        """Expire due invitations. Called under every read and write."""
        changed: list[dict] = []
        with self.lock:
            now_ms = _ms(self.now())
            for inv in self.data["invitations"].values():
                if inv["state"] in ("pending", "ringing") and int(inv["expires_at"]) <= now_ms:
                    new = "missed" if inv["state"] == "ringing" else "expired"
                    self._finish(inv, new, ended_ms=int(inv["expires_at"]))
                    self.audit("transition", invitation_id=inv["id"], device_id=inv["device_id"],
                               profile=inv["profile"], outcome=new, reason="deadline")
                    changed.append(inv)
            if changed:
                self._save()
        return changed

    def report_state(self, inv_id: str, device_id: str, body: Any) -> dict:
        if not isinstance(body, dict):
            raise CallError("invalid_args", "body must be an object")
        state = body.get("state")
        if state not in REPORTABLE:
            raise CallError("invalid_args", "state must be one of " + ", ".join(REPORTABLE))
        with self.lock:
            self.tick()
            inv = self.data["invitations"].get(inv_id)
            if inv is None or inv["device_id"] != device_id:
                raise CallError("not_found", "no such invitation", 404)
            current = inv["state"]
            reason = clean_text(body.get("reason"), 40)
            if current == state:
                if state == "answered":
                    self._note_end(inv, body)
                    self._save()
                return {"ok": True, "state": current, "duplicate": True}
            if current in TERMINAL:
                raise CallError("state_conflict", f"invitation is already {current}", 409)
            if state == "ringing":
                inv["state"] = "ringing"
                inv["ringing_at"] = _ms(self.now())
            elif state == "answered":
                if int(inv["expires_at"]) <= _ms(self.now()):
                    raise CallError("state_conflict", "invitation expired", 409)
                inv["state"] = "answered"
                inv["answered_at"] = _ms(self.now())
                self._finish(inv, "answered")
                self._note_end(inv, body)
            else:
                if state == "cancelled":
                    reason = reason if reason in PHONE_REFUSALS else "unavailable"
                self._finish(inv, state, reason=reason)
            self.audit("transition", invitation_id=inv_id, device_id=device_id, profile=inv["profile"],
                       trigger=inv.get("trigger"), outcome=state, reason=reason)
            self._save()
            return {"ok": True, "state": inv["state"]}

    def _note_end(self, inv: dict, body: dict) -> None:
        ended = body.get("ended_at_ms")
        if isinstance(ended, int) and not isinstance(ended, bool) and ended > 0 and "ended_at" not in inv:
            inv["ended_at"] = ended
            reason = clean_text(body.get("reason"), 40)
            if reason:
                inv["outcome_reason"] = reason
            duration = body.get("duration_s")
            if isinstance(duration, int) and not isinstance(duration, bool) and 0 <= duration <= 24 * 3600:
                inv["duration_s"] = duration
            self.audit("call_ended", invitation_id=inv["id"], device_id=inv["device_id"], profile=inv["profile"])

    # ------------------------------------------------------------------ reads

    def get_for_device(self, inv_id: str, device_id: str) -> dict:
        with self.lock:
            self.tick()
            inv = self.data["invitations"].get(inv_id)
            if inv is None or inv["device_id"] != device_id:
                raise CallError("not_found", "no such invitation", 404)
            return self._public(inv)

    def agent_view(self, inv_id: str) -> dict:
        with self.lock:
            self.tick()
            inv = self.data["invitations"].get(inv_id)
            if inv is None:
                raise CallError("not_found", "no such invitation", 404)
            out = {
                "ok": True, "id": inv["id"], "state": inv["state"],
                "created_at": inv["created_at"], "expires_at": inv["expires_at"],
            }
            reason = inv.get("outcome_reason") or ""
            if reason:
                out["outcome_reason"] = reason if reason in ("host_disabled", "deadline") else "phone_unavailable"
            return out

    def history(self, device_id: str) -> dict:
        with self.lock:
            self.tick()
            rows = [self._public(v) for v in self.data["invitations"].values() if v["device_id"] == device_id]
            rows.sort(key=lambda r: r["created_at"], reverse=True)
            blocked = list(reversed((self._device(device_id)["blocked"])))[:20]
            return {"ok": True, "invitations": rows[:50], "blocked": blocked}

    @staticmethod
    def _public(inv: dict) -> dict:
        keep = ("id", "device_id", "profile", "agent", "session_id", "reason", "context", "urgency", "trigger",
                "schedule_id", "state", "created_at", "expires_at", "ring_seconds", "max_call_seconds",
                "answered_at", "ended_at", "duration_s", "outcome_reason", "delivery")
        return {k: inv[k] for k in keep if k in inv}

    def set_delivery(self, inv_id: str, **fields: Any) -> None:
        with self.lock:
            inv = self.data["invitations"].get(inv_id)
            if inv is not None:
                inv.setdefault("delivery", {}).update(fields)
                self._save()

    # ------------------------------------------------------------------ create + guards

    def _block(self, code: str, message: str, *, device_id: str = "", profile: str = "", agent: str = "",
               trigger: str = "", reason: str = "", status: int = 403, retry_after_s: int | None = None,
               schedule_id: str = "") -> CallError:
        row = {
            "ts": _ms(self.now()), "guard": code, "profile": profile, "agent": agent,
            "trigger": trigger, "reason": clean_text(reason, 60),
        }
        if device_id:
            blocked = self._device(device_id)["blocked"]
            blocked.append({k: v for k, v in row.items() if v not in ("", None)})
            del blocked[:-KEEP_BLOCKED]
            self._save()
        self.audit("blocked", device_id=device_id, profile=profile, trigger=trigger, guard=code,
                   schedule_id=schedule_id, reason=clean_text(reason, 80))
        return CallError(code, message, status, retry_after_s)

    def create(self, body: Any, device_id: str, *, reachable: bool = True, allow_test: bool = False) -> tuple[dict, bool]:
        """Run every guard and create an invitation. Returns (invitation, duplicate).

        trigger "test" skips agent consent, schedule consent, pause, cooldown, caps and quiet hours, so it is honoured only
        when the caller is the phone's own test route (`allow_test`); anywhere else it is an untrusted trigger."""
        if not isinstance(body, dict):
            raise CallError("invalid_args", "body must be an object")
        with self.lock:
            self.tick()
            now_s = self.now()
            now_ms = _ms(now_s)
            trigger = str(body.get("trigger") or "")
            profile = clean_text(body.get("profile"), 64)
            agent = clean_text(body.get("agent"), NAME_MAX) or profile
            schedule_id = clean_text(body.get("schedule_id"), 128)
            reason = clean_text(body.get("reason"), REASON_MAX)
            ctx = dict(device_id=device_id, profile=profile, agent=agent, trigger=trigger,
                       reason=reason, schedule_id=schedule_id)
            test = trigger == "test" and allow_test
            if trigger == "test" and not allow_test:
                trigger = "untrusted"

            if not self.enabled:  # the kill switch beats everything, including a replay of an earlier invitation
                raise self._block("calls_disabled", "calls are switched off on this host", **ctx)

            key = clean_text(body.get("idempotency_key"), 128)
            if key:
                prior = self.data["idempotency"].get(f"{device_id}:{key}")
                if prior and now_ms - int(prior.get("at") or 0) <= IDEMPOTENCY_TTL_SECONDS * 1000:
                    inv = self.data["invitations"].get(prior["id"])
                    if inv is not None:
                        return self._public(inv), True

            if not self.enabled:
                raise self._block("calls_disabled", "calls are switched off on this host", **ctx)
            if trigger not in INVITE_TRIGGERS and not test:
                raise self._block("untrusted_trigger",
                                  "calls can only be started from your own chat or a schedule you marked", **ctx)
            if not reason:
                raise CallError("invalid_args", "reason is required", 400)
            if not profile and not test:
                raise CallError("invalid_args", "profile is required", 400)
            urgency = body.get("urgency", "normal")
            if urgency not in URGENCIES:
                raise CallError("invalid_args", "urgency must be normal or urgent", 400)
            expires_in = body.get("expires_in")
            if expires_in is None:
                ring = RING_SECONDS
            else:
                # A finite number of seconds up to an hour; the ring itself is then clamped to the owner's 15-45 s.
                if isinstance(expires_in, bool) or not isinstance(expires_in, (int, float)) \
                        or (isinstance(expires_in, float) and not math.isfinite(expires_in)) or not 0 < expires_in <= 3600:
                    raise CallError("invalid_args", "expires_in must be a number of seconds, more than 0 and at most 3600", 400)
                ring = int(expires_in)
            ring = max(MIN_RING_SECONDS, min(RING_SECONDS, ring))
            if trigger == "schedule" and not schedule_id:
                raise self._block("untrusted_trigger", "schedule runs must identify their schedule", **ctx)
            if not device_id:
                raise self._block("no_device", "no paired phone", status=404, **{k: v for k, v in ctx.items() if k != "device_id"})
            if not reachable:
                raise self._block("device_unreachable", "the phone is not connected and has no push registered",
                                  status=503, **ctx)

            dev = self._device(device_id)
            if not test:
                known = dev["known_agents"].setdefault(profile, {"agent": agent, "attempts": 0})
                known.update(agent=agent, last_attempt_ms=now_ms)
                known["attempts"] = int(known.get("attempts") or 0) + 1
                if trigger == "schedule":
                    sched = dev["known_schedules"].setdefault(schedule_id, {"profile": profile, "attempts": 0})
                    sched.update(profile=profile, last_attempt_ms=now_ms)
                    # The name is fixed at first sight: it is display text from the host, and the user's consent is to the job id, so
                    # a later attempt can never relabel a schedule the user already switched on. Only the job id is its identity.
                    name = clean_text(body.get("schedule_name"), 60)
                    if name and "name" not in sched:
                        sched["name"] = name
                    sched["attempts"] = int(sched.get("attempts") or 0) + 1
                self._cap_known(dev)

            policy = dev["policy"]
            if not policy or not policy.get("enabled"):
                raise self._block("consent_off", "the user has not turned on incoming calls", **ctx)
            if not test:
                if (policy["agents"].get(profile) or {}).get("enabled") is not True:
                    raise self._block("agent_not_allowed", "the user has not allowed calls from this agent", **ctx)
                if trigger == "schedule" and (policy["schedules"].get(schedule_id) or {}).get("enabled") is not True:
                    raise self._block("schedule_not_allowed", "the user has not allowed this schedule to call",
                                      **ctx)
                pause = dev["paused"].get(profile)
                if pause and int(pause["until_ms"]) > now_ms:
                    raise self._block("agent_paused", "this agent is paused after missed calls", status=429,
                                      retry_after_s=(int(pause["until_ms"]) - now_ms) // 1000, **ctx)

            for other in self.data["invitations"].values():
                if other["device_id"] != device_id:
                    continue
                live_ring = other["state"] in ("pending", "ringing") and int(other["expires_at"]) > now_ms
                live_call = (other["state"] == "answered" and "ended_at" not in other
                             and int(other.get("answered_at") or 0) + MAX_CALL_SECONDS * 1000 > now_ms)
                if live_ring or live_call:
                    raise self._block("busy", "the phone is ringing or in a call", status=409, **ctx)

            if test:
                if now_ms - int(dev.get("last_test_ms") or 0) < TEST_MIN_INTERVAL_SECONDS * 1000:
                    raise self._block("rate_limited", "wait a moment before another test call", status=429,
                                      retry_after_s=TEST_MIN_INTERVAL_SECONDS, **ctx)
            else:
                last = int(dev.get("last_unanswered_ms") or 0)
                if last and now_ms < last + COOLDOWN_SECONDS * 1000:
                    raise self._block("cooldown", "wait before calling again", status=429,
                                      retry_after_s=(last + COOLDOWN_SECONDS * 1000 - now_ms) // 1000, **ctx)
                real = [v for v in self.data["invitations"].values()
                        if v["device_id"] == device_id and v.get("trigger") != "test"]
                hour = sorted(int(v["created_at"]) for v in real if int(v["created_at"]) > now_ms - 3600_000)
                day = sorted(int(v["created_at"]) for v in real if int(v["created_at"]) > now_ms - 86400_000)
                if len(hour) >= CAP_PER_HOUR:
                    raise self._block("rate_limited", "hourly call limit reached", status=429,
                                      retry_after_s=max(1, (hour[0] + 3600_000 - now_ms) // 1000), **ctx)
                if len(day) >= CAP_PER_DAY:
                    raise self._block("rate_limited", "daily call limit reached", status=429,
                                      retry_after_s=max(1, (day[0] + 86400_000 - now_ms) // 1000), **ctx)

            if not test and quiet_now(policy.get("quiet_hours"), now_s):
                raise self._block("quiet_hours", "the user's quiet hours are on", **ctx)
            if policy.get("dnd_active"):
                raise self._block("dnd", "the phone is in Do Not Disturb", **ctx)

            inv_id = "inv_" + secrets.token_hex(12)
            inv = {
                "id": inv_id, "device_id": device_id, "profile": profile or "", "agent": agent or "Companion",
                "session_id": clean_text(body.get("session_id"), SESSION_ID_MAX),
                "reason": reason, "context": clean_text(body.get("context"), CONTEXT_MAX),
                "urgency": urgency, "trigger": trigger, "state": "pending",
                "created_at": now_ms, "expires_at": now_ms + ring * 1000,
                "ring_seconds": ring, "max_call_seconds": MAX_CALL_SECONDS,
            }
            if schedule_id:
                inv["schedule_id"] = schedule_id
            self.data["invitations"][inv_id] = inv
            if test:
                dev["last_test_ms"] = now_ms
            if key:
                self.data["idempotency"][f"{device_id}:{key}"] = {"id": inv_id, "at": now_ms}
            self.audit("created", invitation_id=inv_id, device_id=device_id, profile=profile, trigger=trigger,
                       schedule_id=schedule_id, reason=reason)
            self._save()
            return self._public(inv), False

    @staticmethod
    def _cap_known(dev: dict) -> None:
        for key in ("known_agents", "known_schedules"):
            rows = dev[key]
            if len(rows) > KEEP_KNOWN:
                for name in sorted(rows, key=lambda n: int(rows[n].get("last_attempt_ms") or 0))[: len(rows) - KEEP_KNOWN]:
                    rows.pop(name, None)


PUSH_BODY_MAX = 4096
PUSH_TIMEOUT_S = 6.0


def push_body(inv: dict) -> bytes:
    """What a push provider sees: the invitation id and a type, nothing else. The phone fetches the rest over authenticated HTTP."""
    return json.dumps({"type": "call.invite", "id": inv["id"]}, separators=(",", ":")).encode()


def _address_blocked(ip: Any) -> bool:
    """Loopback, link-local (cloud metadata), unspecified and multicast addresses, including IPv4-mapped IPv6 forms of them."""
    mapped = getattr(ip, "ipv4_mapped", None)
    if mapped is not None:
        ip = mapped
    return bool(ip.is_loopback or ip.is_link_local or ip.is_unspecified or ip.is_multicast or ip.is_reserved)


def validate_push_endpoint(raw: Any) -> str:
    """A UnifiedPush endpoint the phone registered. Plain http(s) to a host the owner could run (a Tailscale or LAN ntfy);
    never credentials in the URL, never loopback or link-local (cloud metadata) addresses in any spelling, and, when
    HERMES_COMPANION_PUSH_HOSTS lists hosts, only those. Raises CallError(invalid_args) otherwise. The address is checked
    again when the host actually connects (`default_push_post`)."""
    import ipaddress
    from urllib.parse import urlparse

    if not isinstance(raw, str) or not raw or len(raw) > 512:
        raise CallError("invalid_args", "endpoint must be a URL of at most 512 characters")
    url = urlparse(raw.strip())
    if url.scheme not in ("http", "https") or not url.hostname or url.username or url.password:
        raise CallError("invalid_args", "endpoint must be an http(s) URL without credentials")
    host = url.hostname.lower().rstrip(".")
    if not host:
        raise CallError("invalid_args", "endpoint host is not allowed")
    try:
        ip = ipaddress.ip_address(host)  # canonical dotted-quad or IPv6 literal only
        blocked = _address_blocked(ip)
    except ValueError:
        # Not a canonical address. Numeric-looking names (127.1, 2130706433, 0x7f.1, 0177.0.0.1, 1.2.3) are other spellings of one: refuse.
        # Only true numeric spellings: every dot-separated part is decimal/octal digits or 0x-hex. A name such as dead.beef is a hostname.
        numeric = all(re.fullmatch(r"[0-9]+|0x[0-9a-f]+", part) for part in host.split("."))
        blocked = numeric or host == "localhost" or host.endswith(".localhost")
    if blocked:
        raise CallError("invalid_args", "endpoint host is not allowed")
    allowed = [h.strip().lower() for h in (os.environ.get("HERMES_COMPANION_PUSH_HOSTS") or "").split(",") if h.strip()]
    if allowed and host not in allowed:
        raise CallError("invalid_args", "endpoint host is not on this host's push allowlist")
    return url.geturl()


def _connect_checked(host: str, port: int, timeout: float):
    """Resolve [host], refuse if ANY answer is a blocked address (a rebinding name can't slip one in), and connect to a checked address."""
    import ipaddress
    import socket

    infos = socket.getaddrinfo(host, port, type=socket.SOCK_STREAM)
    if not infos:
        raise OSError("push host did not resolve")
    for _family, _type, _proto, _canon, sockaddr in infos:
        if _address_blocked(ipaddress.ip_address(sockaddr[0].split("%")[0])):
            raise OSError("push host resolves to a blocked address")
    last: OSError | None = None
    for family, type_, proto, _canon, sockaddr in infos:
        sock = socket.socket(family, type_, proto)
        sock.settimeout(timeout)
        try:
            sock.connect(sockaddr)
            return sock
        except OSError as exc:
            sock.close()
            last = exc
    raise last or OSError("push host unreachable")


def default_push_post(endpoint: str, body: bytes) -> int:
    """POST an invitation id to a UnifiedPush endpoint with urgent priority. Returns the HTTP status (a redirect is returned,
    never followed), or raises OSError. The destination address is checked when connecting, not only when registered."""
    import http.client
    import ssl
    from urllib.parse import urlparse

    url = urlparse(endpoint)
    host = url.hostname or ""
    port = url.port or (443 if url.scheme == "https" else 80)
    sock = _connect_checked(host, port, PUSH_TIMEOUT_S)
    try:
        if url.scheme == "https":
            sock = ssl.create_default_context().wrap_socket(sock, server_hostname=host)
        conn = http.client.HTTPConnection(host, port, timeout=PUSH_TIMEOUT_S)
        conn.sock = sock
        target = (url.path or "/") + (f"?{url.query}" if url.query else "")
        conn.request("POST", target, body=body, headers={"Content-Type": "application/json", "Priority": "5",
                                                         "Cache-Control": "no-store", "Content-Length": str(len(body))})
        resp = conn.getresponse()
        resp.read(256)
        return resp.status
    finally:
        try:
            sock.close()
        except OSError:
            pass


def lane_invite_frame(inv: dict) -> dict:
    """Device-lane notice. Carries only the id; the phone fetches the invitation over authenticated HTTP."""
    return {
        "type": "companion.call.invite",
        "invitation_id": inv["id"],
        "device_id": inv["device_id"],
        "expires_at": inv["expires_at"],
    }


def lane_cancel_frame(inv: dict) -> dict:
    return {"type": "companion.call.cancel", "invitation_id": inv["id"], "device_id": inv["device_id"]}
