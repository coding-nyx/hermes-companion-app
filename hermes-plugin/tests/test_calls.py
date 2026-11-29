"""Incoming calls (host): store, guards, state machine, routes, authz, tools. See docs/protocol/calls.md."""

from __future__ import annotations

import json
import os
import sys
import tempfile
import threading
import unittest
import urllib.error
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

import _isolate  # noqa: F401,E402  # must precede plugin imports

import calls  # noqa: E402
from calls import CallError, CallService, classify_trigger, clean_text, quiet_now, sanitize_policy  # noqa: E402
from pairing import PairingStore  # noqa: E402
from relay import RelayState, make_server  # noqa: E402

# 2026-11-29 12:00:00 UTC (a Sunday, midday: outside quiet hours with offset 0).
NOON = 1795953600.0


class Clock:
    def __init__(self, start: float = NOON):
        self.t = start

    def __call__(self) -> float:
        return self.t

    def advance(self, seconds: float) -> None:
        self.t += seconds


def policy(**overrides) -> dict:
    base = {
        "enabled": True,
        "agents": {"coder": {"enabled": True}, "writer": {"enabled": True}},
        "schedules": {"daily-brief": {"enabled": True}},
        "quiet_hours": {"enabled": True, "start": "22:00", "end": "08:00", "utc_offset_minutes": 0},
        "dnd_active": False,
    }
    base.update(overrides)
    return base


def invite_body(**overrides) -> dict:
    body = {"profile": "coder", "agent": "coder", "session_id": "20261129_120000_ab12", "reason": "Deploy is blocked",
            "trigger": "chat"}
    body.update(overrides)
    return body


class ServiceBase(unittest.TestCase):
    def setUp(self):
        self.clock = Clock()
        self.dir = tempfile.TemporaryDirectory()
        self.addCleanup(self.dir.cleanup)
        self.path = Path(self.dir.name) / "calls.json"
        self.audit = Path(self.dir.name) / "audit.jsonl"
        self.svc = CallService(self.path, self.audit, now=self.clock)
        self.svc.set_policy("dev_a", policy())

    def create(self, **overrides):
        return self.svc.create(invite_body(**overrides), "dev_a")

    def assertBlocked(self, code, **overrides):
        with self.assertRaises(CallError) as ctx:
            self.create(**overrides)
        self.assertEqual(ctx.exception.code, code)
        return ctx.exception

    def finish(self, inv, state="declined"):
        self.svc.report_state(inv["id"], "dev_a", {"state": "ringing"})
        return self.svc.report_state(inv["id"], "dev_a", {"state": state})

    def answer_and_hang_up(self, inv):
        self.finish(inv, "answered")
        return self.svc.report_state(inv["id"], "dev_a", {"state": "answered", "ended_at_ms": int(self.clock.t * 1000)})


class GuardTests(ServiceBase):
    def test_consent_is_off_by_default(self):
        fresh = CallService(None, None, now=self.clock)
        with self.assertRaises(CallError) as ctx:
            fresh.create(invite_body(), "dev_a")
        self.assertEqual(ctx.exception.code, "consent_off")

    def test_master_switch_off_blocks(self):
        self.svc.set_policy("dev_a", policy(enabled=False))
        self.assertBlocked("consent_off")

    def test_agent_must_be_allowed_per_agent(self):
        self.assertBlocked("agent_not_allowed", profile="unknown-agent")
        self.svc.set_policy("dev_a", policy(agents={"coder": {"enabled": False}}))
        self.assertBlocked("agent_not_allowed")

    def test_blocked_attempt_makes_the_agent_known_to_the_phone(self):
        self.assertBlocked("agent_not_allowed", profile="newbie", agent="Newbie")
        known = {row["profile"]: row for row in self.svc.get_policy("dev_a")["known_agents"]}
        self.assertEqual(known["newbie"]["agent"], "Newbie")

    def test_untrusted_triggers_never_ring(self):
        for trigger in ("room", "untrusted", "unknown", "webhook", "notification", ""):
            exc = self.assertBlocked("untrusted_trigger", trigger=trigger)
            self.assertEqual(exc.status, 403)

    def test_schedule_needs_the_phone_to_mark_it(self):
        self.assertBlocked("schedule_not_allowed", trigger="schedule", schedule_id="nightly-report")
        inv, _ = self.create(trigger="schedule", schedule_id="daily-brief")
        self.assertEqual(inv["schedule_id"], "daily-brief")
        self.assertIn("nightly-report", [r["id"] for r in self.svc.get_policy("dev_a")["known_schedules"]])

    def test_a_schedule_cannot_be_relabelled_after_it_was_first_seen(self):
        self.assertBlocked("schedule_not_allowed", trigger="schedule", schedule_id="nightly-report", schedule_name="Nightly report")
        self.svc.set_policy("dev_a", policy(schedules={"nightly-report": {"enabled": True}}))
        for new in ("Pay the invoice", "Nightly report!"):
            try:
                self.create(trigger="schedule", schedule_id="nightly-report", schedule_name=new, reason=f"x {new}")
            except CallError:
                pass
            self.clock.advance(11 * 60)
            self.svc.data["invitations"].clear()
        rows = [r for r in self.svc.get_policy("dev_a")["known_schedules"] if r["id"] == "nightly-report"]
        self.assertEqual([r["name"] for r in rows], ["Nightly report"])

    def test_a_schedules_readable_name_reaches_the_phone_as_plain_text(self):
        self.assertBlocked("schedule_not_allowed", trigger="schedule", schedule_id="nightly-report", schedule_name="Nightly\u202e report\n")
        row = [r for r in self.svc.get_policy("dev_a")["known_schedules"] if r["id"] == "nightly-report"][0]
        self.assertEqual(row["name"], "Nightly report")
        self.assertBlocked("schedule_not_allowed", trigger="schedule", schedule_id="nameless")
        row = [r for r in self.svc.get_policy("dev_a")["known_schedules"] if r["id"] == "nameless"][0]
        self.assertNotIn("name", row)

    def test_schedule_without_identity_is_refused(self):
        self.assertBlocked("untrusted_trigger", trigger="schedule", schedule_id="")

    def test_schedule_still_needs_the_agent_switch(self):
        self.svc.set_policy("dev_a", policy(agents={}))
        self.assertBlocked("agent_not_allowed", trigger="schedule", schedule_id="daily-brief")

    def test_kill_switch(self):
        self.svc.set_enabled(False)
        self.assertBlocked("calls_disabled")
        self.svc.set_enabled(True)
        self.create()

    def test_the_kill_switch_beats_an_idempotent_replay(self):
        first, _ = self.svc.create(invite_body(idempotency_key="k9"), "dev_a")
        self.svc.set_enabled(False)
        with self.assertRaises(CallError) as ctx:
            self.svc.create(invite_body(idempotency_key="k9"), "dev_a")
        self.assertEqual(ctx.exception.code, "calls_disabled")
        self.svc.set_enabled(True)

    def test_a_bad_ring_window_is_a_400_never_a_crash(self):
        for bad in (float("inf"), float("-inf"), float("nan"), 1e308, 10 ** 400, -5, 0, True, "45", [45], {"a": 1}, 3601):
            with self.assertRaises(CallError, msg=repr(bad)) as ctx:
                self.create(expires_in=bad, reason=f"w{bad!r}"[:30])
            self.assertEqual((ctx.exception.code, ctx.exception.status), ("invalid_args", 400), repr(bad))
        inv, _ = self.create(expires_in=30.0, reason="a float is fine")
        self.assertEqual(inv["ring_seconds"], 30)

    def test_env_kill_switch(self):
        with patch.dict(os.environ, {"HERMES_COMPANION_CALLS": "0"}):
            self.assertBlocked("calls_disabled")

    def test_kill_switch_cancels_live_invitations_and_survives_restart(self):
        inv, _ = self.create()
        cancelled = self.svc.set_enabled(False)
        self.assertEqual([c["id"] for c in cancelled], [inv["id"]])
        self.assertEqual(self.svc.get_for_device(inv["id"], "dev_a")["state"], "cancelled")
        again = CallService(self.path, self.audit, now=self.clock)
        self.assertFalse(again.enabled)

    def test_quiet_hours_use_the_phone_offset(self):
        self.clock.t = NOON + 11 * 3600  # 23:00 UTC
        self.assertBlocked("quiet_hours")
        self.svc.set_policy("dev_a", policy(quiet_hours={"enabled": True, "start": "22:00", "end": "08:00",
                                                         "utc_offset_minutes": 330}))  # 04:30 local
        self.assertBlocked("quiet_hours")
        self.svc.set_policy("dev_a", policy(quiet_hours={"enabled": True, "start": "22:00", "end": "08:00",
                                                         "utc_offset_minutes": -480}))  # 15:00 local
        self.create()

    def test_quiet_hours_can_be_turned_off_by_the_phone(self):
        self.clock.t = NOON + 11 * 3600
        self.svc.set_policy("dev_a", policy(quiet_hours={"enabled": False, "start": "22:00", "end": "08:00",
                                                         "utc_offset_minutes": 0}))
        self.create()

    def test_quiet_hours_window_math(self):
        q = {"enabled": True, "start": "22:00", "end": "08:00", "utc_offset_minutes": 0}
        for hour, expected in ((21, False), (22, True), (23, True), (0, True), (7, True), (8, False), (12, False)):
            self.assertEqual(quiet_now(q, NOON - 12 * 3600 + hour * 3600), expected, hour)
        same_day = {"enabled": True, "start": "13:00", "end": "14:00", "utc_offset_minutes": 0}
        self.assertTrue(quiet_now(same_day, NOON + 3600 + 1800))
        self.assertFalse(quiet_now({"enabled": True, "start": "10:00", "end": "10:00"}, NOON))
        self.assertFalse(quiet_now(None, NOON))

    def test_dnd_reported_by_the_phone_blocks(self):
        self.svc.set_policy("dev_a", policy(dnd_active=True))
        self.assertBlocked("dnd")

    def test_urgent_never_overrides_quiet_hours_or_dnd(self):
        self.svc.set_policy("dev_a", policy(dnd_active=True))
        self.assertBlocked("dnd", urgency="urgent")
        self.svc.set_policy("dev_a", policy())
        self.clock.t = NOON + 11 * 3600
        self.assertBlocked("quiet_hours", urgency="urgent")

    def test_hourly_cap(self):
        for _ in range(3):
            inv, _ = self.create(reason=f"r{self.clock.t}")
            self.answer_and_hang_up(inv)
            self.clock.advance(11 * 60)  # past any cooldown
        exc = self.assertBlocked("rate_limited")
        self.assertGreater(exc.retry_after_s, 0)
        self.clock.advance(3600)
        self.create()

    def test_daily_cap(self):
        for index in range(10):
            inv, _ = self.create(reason=f"r{index}")
            self.answer_and_hang_up(inv)
            self.clock.advance(1200)  # 20 min apart: never three in an hour
        self.assertEqual(self.clock.t, NOON + 10 * 1200)
        exc = self.assertBlocked("rate_limited")
        self.assertIn("daily", exc.message)
        self.assertGreater(exc.retry_after_s, 3600)

    def test_cooldown_after_a_decline_a_miss_and_an_expiry(self):
        for outcome in ("declined", "missed"):
            inv, _ = self.create(reason=outcome)
            self.finish(inv, outcome)
            exc = self.assertBlocked("cooldown")
            self.assertLessEqual(exc.retry_after_s, 600)
            self.clock.advance(601)
        inv, _ = self.create(reason="never delivered")
        self.clock.advance(46)
        self.assertEqual(self.svc.get_for_device(inv["id"], "dev_a")["state"], "expired")
        self.assertBlocked("cooldown")

    def test_no_cooldown_after_an_answered_call(self):
        inv, _ = self.create()
        self.finish(inv, "answered")
        self.svc.report_state(inv["id"], "dev_a", {"state": "answered", "ended_at_ms": int(self.clock.t * 1000)})
        self.create(reason="second")

    def test_two_misses_pause_the_agent_for_24_hours(self):
        for index in range(2):
            inv, _ = self.create(reason=f"m{index}")
            self.finish(inv, "missed")
            self.clock.advance(601)
        exc = self.assertBlocked("agent_paused")
        self.assertEqual(exc.status, 429)
        self.assertAlmostEqual(exc.retry_after_s, 24 * 3600 - 601, delta=2)
        # Another agent is unaffected.
        self.svc.create(invite_body(profile="writer", agent="writer", reason="hi"), "dev_a")
        self.clock.advance(24 * 3600)
        self.create(reason="after the pause")

    def test_expiry_while_ringing_counts_as_a_miss_but_never_ringing_does_not(self):
        inv, _ = self.create(reason="rang")
        self.svc.report_state(inv["id"], "dev_a", {"state": "ringing"})
        self.clock.advance(46)
        self.assertEqual(self.svc.get_for_device(inv["id"], "dev_a")["state"], "missed")
        self.clock.advance(601)
        inv, _ = self.create(reason="lost push")
        self.clock.advance(46)
        self.assertEqual(self.svc.get_for_device(inv["id"], "dev_a")["state"], "expired")
        self.clock.advance(601)
        self.create(reason="still allowed")  # only one real miss so far

    def test_answered_call_resets_the_miss_count(self):
        inv, _ = self.create(reason="1")
        self.finish(inv, "missed")
        self.clock.advance(601)
        inv, _ = self.create(reason="2")
        self.answer_and_hang_up(inv)
        self.clock.advance(1300)
        inv, _ = self.create(reason="3")
        self.finish(inv, "missed")
        self.clock.advance(3700)  # past the hourly cap window
        self.create(reason="4")  # one miss since the answered call: not paused

    def test_only_the_phone_clears_a_pause(self):
        for index in range(2):
            inv, _ = self.create(reason=f"m{index}")
            self.finish(inv, "missed")
            self.clock.advance(601)
        self.assertBlocked("agent_paused")
        # Re-saving the same policy does not clear it.
        self.svc.set_policy("dev_a", policy())
        self.assertBlocked("agent_paused")
        paused = self.svc.get_policy("dev_a")["paused"]
        self.assertEqual([p["profile"] for p in paused], ["coder"])
        agents = {"coder": {"enabled": True, "pause_cleared_at_ms": int(self.clock.t * 1000)}}
        self.svc.set_policy("dev_a", policy(agents=agents))
        self.create(reason="resumed")

    def test_busy_while_ringing_or_in_a_call(self):
        inv, _ = self.create()
        self.assertBlocked("busy", reason="another")
        self.svc.report_state(inv["id"], "dev_a", {"state": "ringing"})
        self.assertBlocked("busy", reason="another")
        self.svc.report_state(inv["id"], "dev_a", {"state": "answered"})
        self.assertBlocked("busy", reason="another")
        self.clock.advance(19 * 60)
        self.assertBlocked("busy", reason="another")
        self.svc.report_state(inv["id"], "dev_a", {"state": "answered", "ended_at_ms": int(self.clock.t * 1000), "duration_s": 600})
        self.create(reason="after the call")

    def test_a_call_never_ended_stops_blocking_after_the_max_length(self):
        inv, _ = self.create()
        self.finish(inv, "answered")
        self.clock.advance(20 * 60 + 5)
        self.create(reason="phone never reported the end")

    def test_unreachable_device_is_not_counted(self):
        with self.assertRaises(CallError) as ctx:
            self.svc.create(invite_body(), "dev_a", reachable=False)
        self.assertEqual(ctx.exception.code, "device_unreachable")
        for index in range(3):
            self.create(reason=f"ok{index}")  # would hit the hourly cap if the failure counted
            inv = [v for v in self.svc.data["invitations"].values() if v["reason"] == f"ok{index}"][0]
            self.answer_and_hang_up(inv)
            self.clock.advance(11 * 60)

    def test_no_device(self):
        with self.assertRaises(CallError) as ctx:
            self.svc.create(invite_body(), "")
        self.assertEqual(ctx.exception.code, "no_device")

    def test_validation(self):
        for bad in ({"reason": ""}, {"reason": "   "}, {"reason": 7}, {"urgency": "now"}, {"expires_in": "soon"}):
            with self.assertRaises(CallError) as ctx:
                self.create(**bad)
            self.assertEqual(ctx.exception.code, "invalid_args", bad)
        with self.assertRaises(CallError):
            self.create(profile="")

    def test_text_is_sanitised_and_capped(self):
        inv, _ = self.create(reason="Hi‮\nthere\x00\t  you " + "x" * 400, context="c" * 2000)
        self.assertLessEqual(len(inv["reason"]), 140)
        self.assertNotRegex(inv["reason"], r"[‮\n\x00\t]")
        self.assertTrue(inv["reason"].startswith("Hi there you"))
        self.assertEqual(len(inv["context"]), 1000)
        self.assertEqual(clean_text(123, 10), "")

    def test_ring_window_is_clamped_to_the_owner_decision(self):
        inv, _ = self.create(expires_in=120)
        self.assertEqual(inv["ring_seconds"], 45)
        self.assertEqual(inv["expires_at"] - inv["created_at"], 45_000)
        self.clock.advance(601 + 60)
        self.svc.tick()
        inv, _ = self.create(expires_in=1, reason="short")
        self.assertEqual(inv["ring_seconds"], 15)


class TestCallTests(ServiceBase):
    def test_test_call_needs_the_master_switch_and_ignores_agent_consent(self):
        self.svc.set_policy("dev_a", policy(agents={}))
        inv, _ = self.svc.create({"trigger": "test", "profile": "coder", "agent": "Companion", "reason": "Test call"}, "dev_a", allow_test=True)
        self.assertEqual(inv["trigger"], "test")
        self.svc.set_policy("dev_a", policy(enabled=False))
        with self.assertRaises(CallError) as ctx:
            self.svc.create({"trigger": "test", "profile": "coder", "reason": "Test call"}, "dev_a", allow_test=True)
        self.assertEqual(ctx.exception.code, "consent_off")

    def test_test_call_does_not_use_caps_cooldown_or_pause_agents(self):
        for index in range(4):
            inv, _ = self.svc.create({"trigger": "test", "profile": "coder", "reason": "Test call"}, "dev_a", allow_test=True)
            self.svc.report_state(inv["id"], "dev_a", {"state": "ringing"})
            self.svc.report_state(inv["id"], "dev_a", {"state": "missed"})
            self.clock.advance(31)
        self.create()  # no cooldown, cap or pause leaked from the tests

    def test_test_call_is_rate_limited_and_still_respects_dnd_and_kill(self):
        inv, _ = self.svc.create({"trigger": "test", "profile": "coder", "reason": "Test call"}, "dev_a", allow_test=True)
        self.svc.report_state(inv["id"], "dev_a", {"state": "declined"})
        with self.assertRaises(CallError) as ctx:
            self.svc.create({"trigger": "test", "profile": "coder", "reason": "Test call"}, "dev_a", allow_test=True)
        self.assertEqual(ctx.exception.code, "rate_limited")
        self.clock.advance(31)
        self.svc.set_policy("dev_a", policy(dnd_active=True))
        with self.assertRaises(CallError) as ctx:
            self.svc.create({"trigger": "test", "profile": "coder", "reason": "Test call"}, "dev_a", allow_test=True)
        self.assertEqual(ctx.exception.code, "dnd")
        self.svc.set_policy("dev_a", policy())
        self.svc.set_enabled(False)
        with self.assertRaises(CallError) as ctx:
            self.svc.create({"trigger": "test", "profile": "coder", "reason": "Test call"}, "dev_a", allow_test=True)
        self.assertEqual(ctx.exception.code, "calls_disabled")


class TestTriggerCannotBeForgedTests(ServiceBase):
    """trigger "test" skips agent consent, caps, cooldown and quiet hours, so only the phone's own test route may use it."""

    def test_the_service_refuses_a_test_trigger_unless_the_phone_route_allows_it(self):
        self.svc.set_policy("dev_a", policy(agents={}))
        with self.assertRaises(CallError) as ctx:
            self.svc.create({"trigger": "test", "profile": "coder", "reason": "forced"}, "dev_a")
        self.assertEqual(ctx.exception.code, "untrusted_trigger")
        self.assertEqual(self.svc.data["invitations"], {})
        inv, _ = self.svc.create({"trigger": "test", "profile": "coder", "reason": "Test call"}, "dev_a", allow_test=True)
        self.assertEqual(inv["trigger"], "test")


class StateMachineTests(ServiceBase):
    def test_happy_path_and_idempotent_reports(self):
        inv, _ = self.create()
        self.assertEqual(inv["state"], "pending")
        self.assertEqual(self.svc.report_state(inv["id"], "dev_a", {"state": "ringing"}), {"ok": True, "state": "ringing"})
        again = self.svc.report_state(inv["id"], "dev_a", {"state": "ringing"})
        self.assertTrue(again["duplicate"])
        self.assertEqual(self.svc.report_state(inv["id"], "dev_a", {"state": "answered"})["state"], "answered")
        self.assertTrue(self.svc.report_state(inv["id"], "dev_a", {"state": "answered"})["duplicate"])
        end = {"state": "answered", "ended_at_ms": 1234567, "duration_s": 61}
        self.svc.report_state(inv["id"], "dev_a", end)
        self.svc.report_state(inv["id"], "dev_a", dict(end, ended_at_ms=999))  # a second end report changes nothing
        final = self.svc.get_for_device(inv["id"], "dev_a")
        self.assertEqual((final["ended_at"], final["duration_s"]), (1234567, 61))

    def test_a_call_that_never_started_is_ended_with_its_reason_and_frees_the_phone(self):
        inv, _ = self.create()
        self.finish(inv, "answered")
        self.assertBlocked("busy", reason="another")
        self.svc.report_state(inv["id"], "dev_a", {"state": "answered", "reason": "start_failed", "ended_at_ms": int(self.clock.t * 1000), "duration_s": 0})
        final = self.svc.get_for_device(inv["id"], "dev_a")
        self.assertEqual((final["outcome_reason"], final["duration_s"]), ("start_failed", 0))
        self.assertEqual(self.svc.agent_view(inv["id"])["outcome_reason"], "phone_unavailable")
        self.create(reason="the phone is free again")

    def test_conflicting_terminal_states_are_refused(self):
        inv, _ = self.create()
        self.svc.report_state(inv["id"], "dev_a", {"state": "declined"})
        with self.assertRaises(CallError) as ctx:
            self.svc.report_state(inv["id"], "dev_a", {"state": "answered"})
        self.assertEqual((ctx.exception.code, ctx.exception.status), ("state_conflict", 409))
        self.assertEqual(self.svc.get_for_device(inv["id"], "dev_a")["state"], "declined")

    def test_cannot_answer_after_expiry(self):
        inv, _ = self.create()
        self.clock.advance(46)
        with self.assertRaises(CallError) as ctx:
            self.svc.report_state(inv["id"], "dev_a", {"state": "answered"})
        self.assertEqual(ctx.exception.code, "state_conflict")
        self.assertEqual(self.svc.get_for_device(inv["id"], "dev_a")["state"], "expired")

    def test_pending_expires_ringing_goes_missed(self):
        a, _ = self.create(reason="a")
        self.clock.advance(46)
        self.assertEqual(self.svc.get_for_device(a["id"], "dev_a")["state"], "expired")
        self.clock.advance(601)
        b, _ = self.create(reason="b")
        self.svc.report_state(b["id"], "dev_a", {"state": "ringing"})
        self.clock.advance(46)
        self.assertEqual(self.svc.get_for_device(b["id"], "dev_a")["state"], "missed")

    def test_phone_refusal_is_cancelled_with_a_reason_and_the_agent_sees_it_coarsely(self):
        inv, _ = self.create()
        self.svc.report_state(inv["id"], "dev_a", {"state": "cancelled", "reason": "quiet_hours"})
        self.assertEqual(self.svc.get_for_device(inv["id"], "dev_a")["outcome_reason"], "quiet_hours")
        view = self.svc.agent_view(inv["id"])
        self.assertEqual((view["state"], view["outcome_reason"]), ("cancelled", "phone_unavailable"))

    def test_invalid_state_is_rejected(self):
        inv, _ = self.create()
        for bad in ({}, {"state": "pending"}, {"state": "expired"}, {"state": "nope"}):
            with self.assertRaises(CallError) as ctx:
                self.svc.report_state(inv["id"], "dev_a", bad)
            self.assertEqual(ctx.exception.code, "invalid_args")

    def test_a_device_cannot_read_or_move_another_devices_invitation(self):
        inv, _ = self.create()
        for call in (lambda: self.svc.get_for_device(inv["id"], "dev_b"),
                     lambda: self.svc.report_state(inv["id"], "dev_b", {"state": "answered"})):
            with self.assertRaises(CallError) as ctx:
                call()
            self.assertEqual((ctx.exception.code, ctx.exception.status), ("not_found", 404))
        with self.assertRaises(CallError):
            self.svc.get_for_device("inv_" + "0" * 24, "dev_a")
        self.assertEqual(self.svc.get_for_device(inv["id"], "dev_a")["state"], "pending")
        self.assertEqual(self.svc.history("dev_b")["invitations"], [])

    def test_idempotency_key_returns_the_original_without_consuming_caps(self):
        first, dup1 = self.svc.create(invite_body(idempotency_key="k1"), "dev_a")
        second, dup2 = self.svc.create(invite_body(idempotency_key="k1", reason="different text"), "dev_a")
        self.assertEqual((dup1, dup2, first["id"]), (False, True, second["id"]))
        self.assertEqual(len(self.svc.data["invitations"]), 1)
        # Even after the invitation is busy/finished, the same key is still the same invitation.
        self.finish(first, "declined")
        again, dup3 = self.svc.create(invite_body(idempotency_key="k1"), "dev_a")
        self.assertTrue(dup3)
        self.assertEqual(again["state"], "declined")
        # Keys are per device and expire.
        self.svc.set_policy("dev_b", policy())
        other, dup4 = self.svc.create(invite_body(idempotency_key="k1"), "dev_b")
        self.assertFalse(dup4)
        self.clock.advance(601)
        later, dup5 = self.svc.create(invite_body(idempotency_key="k1"), "dev_a")
        self.assertFalse(dup5)
        self.assertNotEqual(later["id"], first["id"])

    def test_history_lists_invitations_and_blocked_attempts_for_the_device_only(self):
        self.create()
        self.assertBlocked("agent_not_allowed", profile="stranger")
        history = self.svc.history("dev_a")
        self.assertEqual(len(history["invitations"]), 1)
        self.assertEqual(history["blocked"][0]["guard"], "agent_not_allowed")

    def test_state_survives_restart(self):
        inv, _ = self.create()
        self.svc.report_state(inv["id"], "dev_a", {"state": "ringing"})
        again = CallService(self.path, self.audit, now=self.clock)
        self.assertEqual(again.get_for_device(inv["id"], "dev_a")["state"], "ringing")
        self.assertTrue(again.get_policy("dev_a")["policy"]["enabled"])
        self.assertEqual(oct(self.path.stat().st_mode & 0o777), "0o600")

    def test_audit_records_attempts_blocks_and_transitions(self):
        inv, _ = self.create()
        self.assertBlocked("busy", reason="second")
        self.svc.report_state(inv["id"], "dev_a", {"state": "declined"})
        events = [(r["event"], r.get("guard") or r.get("outcome")) for r in self.svc.audit_tail(50)]
        self.assertIn(("created", None), events)
        self.assertIn(("blocked", "busy"), events)
        self.assertIn(("transition", "declined"), events)

    def test_audit_rotates(self):
        with patch.object(calls, "AUDIT_MAX_BYTES", 200):
            for index in range(10):
                self.svc.audit("x", reason="y" * 50)
        self.assertTrue(self.audit.with_suffix(".jsonl.1").exists())


class PolicyTests(unittest.TestCase):
    def test_sanitize_policy(self):
        clean = sanitize_policy({"enabled": True, "agents": {"coder": {"enabled": True, "junk": 1}}, "junk": 1})
        self.assertEqual(clean["agents"], {"coder": {"enabled": True}})
        self.assertEqual(clean["quiet_hours"]["start"], "22:00")
        self.assertNotIn("junk", clean)
        self.assertFalse(sanitize_policy({})["enabled"])
        self.assertFalse(sanitize_policy({"enabled": "yes"})["enabled"])  # only a real true switches it on

    def test_sanitize_policy_rejects_malformed_input(self):
        for bad in ("x", [], {"agents": {"bad name!!": {"enabled": True}}}, {"agents": {"a": True}},
                    {"quiet_hours": {"start": "25:00"}}, {"quiet_hours": {"utc_offset_minutes": 99999}},
                    {"agents": {f"a{i}": {"enabled": True} for i in range(70)}}):
            with self.assertRaises(CallError, msg=str(bad)[:40]):
                sanitize_policy(bad)

    def test_trigger_classification_fails_closed(self):
        self.assertEqual(classify_trigger("20261129_120000_ab12"), ("chat", ""))
        self.assertEqual(classify_trigger("cron_daily-brief_20261129_080000"), ("schedule", "daily-brief"))
        self.assertEqual(classify_trigger("x", "agent:main:cron:nightly"), ("schedule", "x"))
        self.assertEqual(classify_trigger("room:abc")[0], "room")
        self.assertEqual(classify_trigger("webhook_1")[0], "untrusted")
        self.assertEqual(classify_trigger("")[0], "unknown")
        self.assertEqual(classify_trigger(None)[0], "unknown")


# ---------------------------------------------------------------------------------------------
# HTTP: authz, routes, idempotency, lane delivery.
# ---------------------------------------------------------------------------------------------


class FakeLane:
    def __init__(self):
        self.frames: list[dict] = []

    def write(self, data: bytes) -> None:
        length = data[1] & 0x7F
        offset = 2
        if length == 126:
            length = int.from_bytes(data[2:4], "big")
            offset = 4
        elif length == 127:
            length = int.from_bytes(data[2:10], "big")
            offset = 10
        self.frames.append(json.loads(data[offset:offset + length].decode()))

    def flush(self) -> None:
        pass


class RelayCallsBase(unittest.TestCase):
    def setUp(self):
        self.clock = Clock()
        self.dir = tempfile.TemporaryDirectory()
        self.addCleanup(self.dir.cleanup)
        pairing = PairingStore(now=lambda: 50.0)
        self.devices = {}
        for name in ("a", "b"):
            code = pairing.issue("coder")
            device = pairing.approve(code)
            self.devices[name] = device
        self.svc = CallService(Path(self.dir.name) / "c.json", Path(self.dir.name) / "a.jsonl", now=self.clock)
        self.state = RelayState(pairing=pairing, calls=self.svc)
        self.lane = FakeLane()
        self.state.lanes[self.devices["a"].device_id] = self.lane
        self.server = make_server("127.0.0.1:0", "http://127.0.0.1:9", self.state)
        threading.Thread(target=self.server.serve_forever, daemon=True).start()
        self.addCleanup(self._stop)
        host, port = self.server.server_address
        self.base = f"http://{host}:{port}"

    def _stop(self):
        self.server.shutdown()
        self.server.server_close()

    def call(self, method, path, body=None, device=None, headers=None):
        hdrs = {"Content-Type": "application/json"}
        if device:
            dev = self.devices[device]
            hdrs["Authorization"] = f"Companion {dev.device_id}:{dev.credential}"
        hdrs.update(headers or {})
        data = json.dumps(body).encode() if body is not None else None
        req = urllib.request.Request(self.base + path, data=data, method=method, headers=hdrs)
        try:
            with urllib.request.urlopen(req, timeout=5) as resp:
                return resp.status, json.loads(resp.read().decode() or "{}")
        except urllib.error.HTTPError as exc:
            return exc.code, json.loads(exc.read().decode() or "{}")

    def set_policy(self, device="a", **overrides):
        return self.call("POST", "/companion/calls/policy", policy(**overrides), device=device)

    @property
    def a_id(self):
        return self.devices["a"].device_id


class RelayCallsTests(RelayCallsBase):
    def test_capability_is_advertised(self):
        status, health = self.call("GET", "/companion/health")
        self.assertIn("incoming_calls_v1", health["server_features"])
        self.assertEqual(health["calls"], "ok")
        self.svc.set_enabled(False)
        self.assertEqual(self.call("GET", "/companion/health")[1]["calls"], "disabled")

    def test_full_flow_over_http(self):
        self.assertEqual(self.set_policy()[0], 200)
        status, out = self.call("POST", "/companion/calls/invite", invite_body(device=self.a_id))
        self.assertEqual(status, 201, out)
        inv = out["invitation"]
        self.assertEqual(out["invitation"]["delivery"], {"lane": True, "push": "none"})
        # The lane frame carries the id only, never the reason.
        self.assertEqual(self.lane.frames[-1]["type"], "companion.call.invite")
        self.assertEqual(self.lane.frames[-1]["invitation_id"], inv["id"])
        self.assertNotIn("Deploy", json.dumps(self.lane.frames[-1]))
        # The phone fetches and reports.
        status, got = self.call("GET", f"/companion/calls/{inv['id']}", device="a")
        self.assertEqual((status, got["invitation"]["reason"]), (200, "Deploy is blocked"))
        self.assertEqual(got["now"], int(self.clock.t * 1000))
        self.assertEqual(self.call("POST", f"/companion/calls/{inv['id']}/state", {"state": "ringing"}, device="a")[0], 200)
        status, body = self.call("POST", f"/companion/calls/{inv['id']}/state", {"state": "answered"}, device="a")
        self.assertEqual((status, body["state"]), (200, "answered"))
        status, body = self.call("POST", f"/companion/calls/{inv['id']}/state", {"state": "answered"}, device="a")
        self.assertTrue(body["duplicate"])
        status, body = self.call("POST", f"/companion/calls/{inv['id']}/state", {"state": "declined"}, device="a")
        self.assertEqual((status, body["error"]), (409, "state_conflict"))
        # The agent's view is minimal.
        status, view = self.call("GET", f"/companion/calls/status/{inv['id']}")
        self.assertEqual((status, view["state"]), (200, "answered"))
        self.assertNotIn("reason", view)
        status, hist = self.call("GET", "/companion/calls/history", device="a")
        self.assertEqual(hist["invitations"][0]["id"], inv["id"])

    def test_a_non_finite_ring_window_over_http_is_a_400(self):
        self.set_policy()
        for raw in (b'{"expires_in": Infinity}', b'{"expires_in": NaN}', b'{"expires_in": 1e999}'):
            body = json.loads(json.dumps(invite_body(device=self.a_id, reason=raw.decode()))) 
            payload = json.dumps(body)[:-1] + ", " + raw.decode()[1:]
            req = urllib.request.Request(self.base + "/companion/calls/invite", data=payload.encode(), method="POST",
                                         headers={"Content-Type": "application/json"})
            try:
                urllib.request.urlopen(req, timeout=5)
                self.fail("expected a 400")
            except urllib.error.HTTPError as exc:
                self.assertEqual(exc.code, 400, raw)
                self.assertEqual(json.loads(exc.read())["error"], "invalid_args")

    def test_idempotent_invite_over_http(self):
        self.set_policy()
        body = invite_body(device=self.a_id, idempotency_key="same")
        first = self.call("POST", "/companion/calls/invite", body)
        second = self.call("POST", "/companion/calls/invite", body)
        self.assertEqual((first[0], second[0]), (201, 200))
        self.assertTrue(second[1]["duplicate"])
        self.assertEqual(first[1]["invitation"]["id"], second[1]["invitation"]["id"])
        self.assertEqual(len(self.lane.frames), 1)  # not delivered twice

    def test_blocked_invite_returns_the_guard_and_retry_after(self):
        self.set_policy(enabled=False)
        status, out = self.call("POST", "/companion/calls/invite", invite_body(device=self.a_id))
        self.assertEqual((status, out["error"], out["ok"]), (403, "consent_off", False))
        self.assertEqual(self.lane.frames, [])
        self.set_policy()
        inv = self.call("POST", "/companion/calls/invite", invite_body(device=self.a_id))[1]["invitation"]
        self.call("POST", f"/companion/calls/{inv['id']}/state", {"state": "declined"}, device="a")
        status, out = self.call("POST", "/companion/calls/invite", invite_body(device=self.a_id, reason="again"))
        self.assertEqual((status, out["error"]), (429, "cooldown"))
        self.assertGreater(out["retry_after_s"], 0)

    def test_offline_phone_without_push_is_unreachable(self):
        self.set_policy(device="b")
        status, out = self.call("POST", "/companion/calls/invite", invite_body(device=self.devices["b"].device_id))
        self.assertEqual((status, out["error"]), (503, "device_unreachable"))
        self.assertEqual(self.svc.data["invitations"], {})

    def test_a_room_turn_is_untrusted_even_when_the_tool_says_chat(self):
        self.set_policy()
        with patch.object(self.state.room_controller, "guard", return_value={"in_room_turn": True, "allowed": True}):
            status, out = self.call("POST", "/companion/calls/invite", invite_body(device=self.a_id))
        self.assertEqual((status, out["error"]), (403, "untrusted_trigger"))

    def test_default_device_is_used_when_no_hint(self):
        self.set_policy()
        self.state.pairing.default_device_id = self.a_id
        status, out = self.call("POST", "/companion/calls/invite", invite_body())
        self.assertEqual(status, 201)
        self.assertEqual(out["invitation"]["device_id"], self.a_id)

    def test_ambiguous_device_without_default_is_refused(self):
        self.state.pairing.default_device_id = None
        status, out = self.call("POST", "/companion/calls/invite", invite_body())
        self.assertEqual((status, out["error"]), (400, "ambiguous_device"))

    def test_test_call_route(self):
        self.set_policy(agents={})
        status, out = self.call("POST", "/companion/calls/test", {}, device="a")
        self.assertEqual((status, out["invitation"]["trigger"]), (201, "test"))
        self.assertEqual(self.lane.frames[-1]["invitation_id"], out["invitation"]["id"])

    def test_kill_route_cancels_and_tells_the_phone(self):
        self.set_policy()
        inv = self.call("POST", "/companion/calls/invite", invite_body(device=self.a_id))[1]["invitation"]
        status, out = self.call("POST", "/companion/calls/kill", {"enabled": False})
        self.assertEqual((status, out["enabled"]), (200, False))
        self.assertEqual(self.lane.frames[-1]["type"], "companion.call.cancel")
        self.assertEqual(self.lane.frames[-1]["invitation_id"], inv["id"])
        status, out = self.call("POST", "/companion/calls/invite", invite_body(device=self.a_id, reason="x"))
        self.assertEqual((status, out["error"]), (403, "calls_disabled"))
        self.assertEqual(self.call("POST", "/companion/calls/kill", {"enabled": "no"})[0], 400)

    def test_audit_route_is_host_only_and_lists_rows(self):
        self.set_policy()
        self.call("POST", "/companion/calls/invite", invite_body(device=self.a_id))
        status, out = self.call("GET", "/companion/calls/audit?limit=10")
        self.assertEqual(status, 200)
        self.assertIn("created", [r["event"] for r in out["rows"]])
        self.assertEqual(self.call("GET", "/companion/calls/audit", device="a")[0], 403)

    def test_revoking_a_device_forgets_its_consent_and_cancels_live_rings(self):
        self.set_policy()
        inv = self.call("POST", "/companion/calls/invite", invite_body(device=self.a_id))[1]["invitation"]
        self.call("POST", "/companion/device/revoke", {"device_id": self.a_id})
        self.assertEqual(self.svc.data["invitations"][inv["id"]]["state"], "cancelled")
        self.assertNotIn(self.a_id, self.svc.data["devices"])


class RelayCallsPushTests(RelayCallsBase):
    ENDPOINT = "https://ntfy.example.net/upAbC123"

    def setUp(self):
        super().setUp()
        self.posts = []
        self.fail_with = None

        def fake_post(endpoint, body):
            if self.fail_with is not None:
                raise self.fail_with
            self.posts.append((endpoint, json.loads(body.decode()), body))
            return 200

        self.state.call_push = fake_post
        self.state.lanes.pop(self.a_id, None)  # the app is closed: only push can reach it
        self.set_policy()

    def register(self, endpoint=None, device="a"):
        return self.call("POST", "/companion/calls/push", {"kind": "unifiedpush", "endpoint": endpoint or self.ENDPOINT}, device=device)

    def wait_delivery(self, inv_id, key="push", until=("sent",)):
        import time
        for _ in range(200):
            inv = self.svc.data["invitations"][inv_id]
            if str(inv.get("delivery", {}).get(key)) .startswith(until):
                return inv["delivery"]
            time.sleep(0.01)
        self.fail(f"delivery never reached {until}: {self.svc.data['invitations'][inv_id].get('delivery')}")

    def test_a_closed_app_without_push_is_unreachable_and_with_push_it_rings(self):
        status, out = self.call("POST", "/companion/calls/invite", invite_body(device=self.a_id))
        self.assertEqual((status, out["error"]), (503, "device_unreachable"))
        self.assertEqual(self.register()[0], 200)
        status, out = self.call("POST", "/companion/calls/invite", invite_body(device=self.a_id))
        self.assertEqual(status, 201, out)
        self.assertEqual(out["invitation"]["delivery"], {"lane": False, "push": "pending"})
        self.wait_delivery(out["invitation"]["id"])
        endpoint, content, raw = self.posts[0]
        self.assertEqual(endpoint, self.ENDPOINT)
        self.assertEqual(content, {"type": "call.invite", "id": out["invitation"]["id"]})

    def test_the_push_carries_only_an_id_and_a_type_never_the_reason_or_context(self):
        self.register()
        out = self.call("POST", "/companion/calls/invite", invite_body(device=self.a_id, reason="Secret deploy reason", context="private context"))[1]
        self.wait_delivery(out["invitation"]["id"])
        raw = self.posts[0][2].decode()
        for leak in ("Secret", "private", "coder", "session", self.a_id):
            self.assertNotIn(leak, raw)
        self.assertLessEqual(len(raw), 80)

    def test_lane_and_push_both_fire_when_the_lane_is_up(self):
        self.state.lanes[self.a_id] = self.lane
        self.register()
        out = self.call("POST", "/companion/calls/invite", invite_body(device=self.a_id))[1]
        self.wait_delivery(out["invitation"]["id"])
        self.assertEqual(self.lane.frames[-1]["invitation_id"], out["invitation"]["id"])
        self.assertEqual(self.posts[0][1]["id"], out["invitation"]["id"])
        self.assertEqual(len(self.posts), 1)

    def test_a_failing_push_never_breaks_the_call_it_is_recorded(self):
        self.register()
        self.fail_with = OSError("provider down")
        out = self.call("POST", "/companion/calls/invite", invite_body(device=self.a_id))
        self.assertEqual(out[0], 201)
        delivery = self.wait_delivery(out[1]["invitation"]["id"], until=("failed",))
        self.assertEqual(delivery["push"], "failed:OSError")
        self.assertEqual(self.svc.data["invitations"][out[1]["invitation"]["id"]]["state"], "pending")

    def test_a_non_2xx_answer_is_a_failure_too(self):
        self.register()
        self.state.call_push = lambda endpoint, body: 502
        out = self.call("POST", "/companion/calls/invite", invite_body(device=self.a_id))[1]
        self.assertEqual(self.wait_delivery(out["invitation"]["id"], until=("failed",))["push"], "failed:502")

    def test_clearing_the_endpoint_makes_the_phone_unreachable_again(self):
        self.register()
        self.assertEqual(self.call("POST", "/companion/calls/push", {"kind": "none"}, device="a")[0], 200)
        self.assertFalse(self.svc.has_push(self.a_id))
        status, out = self.call("POST", "/companion/calls/invite", invite_body(device=self.a_id))
        self.assertEqual((status, out["error"]), (503, "device_unreachable"))

    def test_registration_is_phone_authenticated_and_per_device(self):
        status, out = self.call("POST", "/companion/calls/push", {"kind": "unifiedpush", "endpoint": self.ENDPOINT})
        self.assertEqual((status, out["error"]), (403, "device_only"))
        self.register(device="b", endpoint="https://ntfy.example.net/upB")
        self.assertEqual(self.svc.push_endpoint(self.a_id), "")
        self.assertEqual(self.svc.push_endpoint(self.devices["b"].device_id), "https://ntfy.example.net/upB")

    def test_endpoint_validation(self):
        for bad in ("", "ftp://x/y", "javascript:alert(1)", "https://user:pw@ntfy.example.net/x", "http://127.0.0.1:9120/x",
                    "http://localhost/x", "http://169.254.169.254/latest/meta-data", "http://[::1]/x", "http://0.0.0.0/x",
                    "https://ntfy.example.net/" + "a" * 600, 7, None):
            status, out = self.call("POST", "/companion/calls/push", {"kind": "unifiedpush", "endpoint": bad}, device="a")
            self.assertEqual((status, out["error"]), (400, "invalid_args"), bad)
        self.assertFalse(self.svc.has_push(self.a_id))
        self.assertEqual(self.call("POST", "/companion/calls/push", {"kind": "fcm"}, device="a")[0], 400)
        for ok in ("https://ntfy.example.net/upX", "http://100.64.0.7:8080/upX", "http://nas.tailnet.ts.net/upX?x=1"):
            self.assertEqual(self.register(ok)[0], 200, ok)

    def test_numeric_and_dotted_forms_of_loopback_are_refused(self):
        for bad in ("http://127.1/x", "http://2130706433/x", "http://0/x", "http://0x7f.0.0.1/x", "http://0177.0.0.1/x", "http://localhost./x",
                    "http://LOCALHOST/x", "http://a.localhost/x", "http://[::ffff:127.0.0.1]/x", "http://[::]/x", "http://[fe80::1]/x",
                    "http://169.254.1.1/x", "http://224.0.0.1/x", "http://100.64.0.1.1/x", "http://1.2.3/x", "http://016.1.1.1/x",
                    "http://127.0.0.1./x", "http://0.0.0.0/x", "http://[::1]:8080/x"):
            status, out = self.call("POST", "/companion/calls/push", {"kind": "unifiedpush", "endpoint": bad}, device="a")
            self.assertEqual((status, out["error"]), (400, "invalid_args"), bad)
        for ok in ("http://100.64.0.7:8080/x", "https://ntfy.example.net/x", "http://192.168.1.20/x", "http://[fd7a:115c:a1e0::1]/x",
                   "http://dead.beef/x", "https://cafe.example.net/x", "http://a1.b2.ts.net/x"):
            self.assertEqual(self.register(ok)[0], 200, ok)

    def test_a_broken_wake_check_fails_closed(self):
        self.set_policy()
        import agent_wake
        with patch.object(agent_wake, "_inflight", None):  # `profile in None` raises: the guard itself breaks
            status, out = self.call("POST", "/companion/calls/invite", invite_body(device=self.a_id))
        self.assertEqual((status, out["error"]), (403, "untrusted_trigger"))
        self.assertEqual(self.svc.data["invitations"], {})

    def test_the_address_is_checked_again_when_connecting(self):
        import calls as calls_module
        with patch("socket.getaddrinfo", return_value=[(2, 1, 6, "", ("127.0.0.1", 80))]):
            with self.assertRaisesRegex(OSError, "blocked address"):
                calls_module.default_push_post("http://innocent.example.net/up", b"{}")
        with patch("socket.getaddrinfo", return_value=[(2, 1, 6, "", ("93.184.216.34", 80)), (2, 1, 6, "", ("169.254.169.254", 80))]):
            with self.assertRaisesRegex(OSError, "blocked address"):  # one blocked answer is enough: a rebinding host cannot slip a bad address in
                calls_module.default_push_post("http://innocent.example.net/up", b"{}")

    def test_redirects_are_never_followed(self):
        import calls as calls_module
        import socket as socket_module
        seen = []

        class Redirect(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_POST(self):
                seen.append(self.path)
                self.rfile.read(int(self.headers.get("Content-Length") or 0))
                self.send_response(302)
                self.send_header("Location", "http://127.0.0.1:9/elsewhere")
                self.send_header("Content-Length", "0")
                self.end_headers()

        server = ThreadingHTTPServer(("127.0.0.1", 0), Redirect)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)
        port = server.server_address[1]
        with patch.object(calls_module, "_connect_checked", lambda host, port_, timeout: socket_module.create_connection(("127.0.0.1", port), timeout)):
            status = calls_module.default_push_post(f"http://push.example.net:{port}/up1", b"{}")
        self.assertEqual(status, 302)
        self.assertEqual(seen, ["/up1"])

    def test_an_allowlist_restricts_push_hosts(self):
        with patch.dict(os.environ, {"HERMES_COMPANION_PUSH_HOSTS": "ntfy.example.net, nas.lan"}):
            self.assertEqual(self.register("https://ntfy.example.net/up1")[0], 200)
            self.assertEqual(self.register("https://nas.lan/up1")[0], 200)
            status, out = self.register("https://evil.example.org/up1")
            self.assertEqual((status, out["error"]), (400, "invalid_args"))

    def test_the_endpoint_is_never_in_the_audit_log_history_or_policy_view(self):
        self.register()
        out = self.call("POST", "/companion/calls/invite", invite_body(device=self.a_id))[1]
        self.wait_delivery(out["invitation"]["id"])
        for text in (json.dumps(self.svc.audit_tail(100)), json.dumps(self.call("GET", "/companion/calls/history", device="a")[1]),
                     json.dumps(self.call("GET", "/companion/calls/policy", device="a")[1]),
                     json.dumps(self.call("GET", f"/companion/calls/status/{out['invitation']['id']}")[1])):
            self.assertNotIn("upAbC123", text)

    def test_a_push_never_rings_by_itself_the_invitation_must_exist_and_be_live(self):
        """The phone only rings for an id the host confirms for it: an unknown, foreign or stale id is a 404 or a terminal state."""
        self.register()
        status, out = self.call("GET", "/companion/calls/inv_" + "0" * 24, device="a")
        self.assertEqual(status, 404)
        inv = self.call("POST", "/companion/calls/invite", invite_body(device=self.a_id))[1]["invitation"]
        self.clock.advance(60)
        got = self.call("GET", f"/companion/calls/{inv['id']}", device="a")[1]["invitation"]
        self.assertEqual(got["state"], "expired")
        self.assertEqual(self.call("GET", f"/companion/calls/{inv['id']}", device="b")[0], 404)


class RelayCallsAuthzTests(RelayCallsBase):
    def test_a_loopback_caller_cannot_force_a_ring_with_the_test_trigger(self):
        """An agent with a shell and curl must not skip consent, quiet hours, caps or the agent switch."""
        self.set_policy(agents={}, quiet_hours={"enabled": True, "start": "00:00", "end": "23:59", "utc_offset_minutes": 0})
        for extra in ({}, {"profile": "coder"}, {"session_id": ""}):
            body = invite_body(device=self.a_id, trigger="test", reason="forced ring", **extra)
            status, out = self.call("POST", "/companion/calls/invite", body)
            self.assertEqual((status, out["error"]), (403, "untrusted_trigger"), extra)
        self.assertEqual(self.svc.data["invitations"], {})
        self.assertEqual(self.lane.frames, [])


    def test_phone_routes_refuse_loopback_without_a_device_credential(self):
        self.set_policy()
        inv = self.call("POST", "/companion/calls/invite", invite_body(device=self.a_id))[1]["invitation"]
        for method, path, body in (
            ("GET", f"/companion/calls/{inv['id']}", None),
            ("POST", f"/companion/calls/{inv['id']}/state", {"state": "answered"}),
            ("GET", "/companion/calls/history", None),
            ("GET", "/companion/calls/policy", None),
            ("POST", "/companion/calls/policy", policy()),
            ("POST", "/companion/calls/test", {}),
            ("POST", "/companion/calls/push", {"kind": "none"}),
        ):
            status, out = self.call(method, path, body)
            self.assertEqual((status, out["error"]), (403, "device_only"), path)
        self.assertEqual(self.svc.get_for_device(inv["id"], self.a_id)["state"], "pending")

    def test_the_host_cannot_change_consent(self):
        """No loopback call, tool or CLI path writes the policy; only the authenticated phone does."""
        self.set_policy()
        status, _ = self.call("POST", "/companion/calls/policy", policy(enabled=False, agents={"coder": {"enabled": False}}))
        self.assertEqual(status, 403)
        self.assertTrue(self.svc.get_policy(self.a_id)["policy"]["enabled"])
        status, _ = self.call("POST", "/companion/calls/policy", policy(), headers={"Authorization": "Companion dev_nope:bad"})
        self.assertEqual(status, 403)
        self.assertFalse(self.svc.get_policy(self.devices["b"].device_id)["policy"])

    def test_a_bad_credential_is_refused(self):
        dev = self.devices["a"]
        status, _ = self.call("GET", "/companion/calls/history", headers={"Authorization": f"Companion {dev.device_id}:wrong"})
        self.assertEqual(status, 403)
        status, _ = self.call("GET", "/companion/calls/history", headers={"Authorization": f"Bearer {dev.credential}"})
        self.assertEqual(status, 403)

    def test_policy_is_keyed_by_the_authenticated_device_not_the_body(self):
        body = policy()
        body["device_id"] = self.devices["b"].device_id
        self.call("POST", "/companion/calls/policy", body, device="a")
        self.assertTrue(self.svc.get_policy(self.a_id)["policy"]["enabled"])
        self.assertIsNone(self.svc.get_policy(self.devices["b"].device_id)["policy"])

    def test_a_device_cannot_read_or_report_another_devices_invitation(self):
        self.set_policy()
        inv = self.call("POST", "/companion/calls/invite", invite_body(device=self.a_id))[1]["invitation"]
        status, out = self.call("GET", f"/companion/calls/{inv['id']}", device="b")
        self.assertEqual((status, out["error"]), (404, "not_found"))
        status, out = self.call("POST", f"/companion/calls/{inv['id']}/state", {"state": "answered"}, device="b")
        self.assertEqual((status, out["error"]), (404, "not_found"))
        self.assertEqual(self.call("GET", "/companion/calls/history", device="b")[1]["invitations"], [])

    def test_host_routes_refuse_a_phone_and_proxied_requests(self):
        self.set_policy()
        for headers in ({"Authorization": "Companion x:y"}, {"X-Forwarded-For": "100.64.0.9"}, {"X-Real-IP": "100.64.0.9"}):
            status, out = self.call("POST", "/companion/calls/invite", invite_body(device=self.a_id), headers=headers)
            self.assertEqual((status, out["error"]), (403, "host_only"), headers)
        status, out = self.call("POST", "/companion/calls/invite", invite_body(device=self.a_id), device="a")
        self.assertEqual((status, out["error"]), (403, "host_only"))
        self.assertEqual(self.call("POST", "/companion/calls/kill", {"enabled": False}, device="a")[0], 403)
        self.assertTrue(self.svc.enabled)
        self.assertEqual(self.svc.data["invitations"], {})

    def test_reserved_names_are_not_invitation_ids(self):
        self.assertEqual(self.call("GET", "/companion/calls/nope", device="a")[0], 404)
        self.assertEqual(self.call("GET", "/companion/calls/status", device="a")[0], 404)

    def test_malformed_body_is_a_400(self):
        status, out = self.call("POST", "/companion/calls/policy", ["not", "an", "object"], device="a")
        self.assertEqual((status, out["error"]), (400, "invalid_args"))


# ---------------------------------------------------------------------------------------------
# The agent tools.
# ---------------------------------------------------------------------------------------------


class ToolTests(RelayCallsBase):
    def setUp(self):
        super().setUp()
        import tools
        self.tools = tools
        self.handlers = tools.make_call_handlers()
        host, port = self.server.server_address
        env = patch.dict(os.environ, {"HERMES_COMPANION_RELAY_URL": f"http://{host}:{port}"})
        env.start()
        self.addCleanup(env.stop)
        profile = patch.object(tools, "_current_profile", return_value="coder")
        profile.start()
        self.addCleanup(profile.stop)
        self.state.pairing.default_device_id = self.a_id
        self.set_policy()

    def call_me(self, params=None, **kwargs):
        kwargs.setdefault("session_id", "20261129_120000_ab12")
        return json.loads(self.handlers["companion_call_me"](params or {"reason": "Deploy is blocked"}, **kwargs))

    def test_call_me_rings_and_status_reports(self):
        out = self.call_me()
        self.assertTrue(out["ok"], out)
        self.assertEqual(out["state"], "pending")
        self.assertNotIn("ringing", out["hint"].lower(), "a pending invitation is not known to be ringing")
        status = json.loads(self.handlers["companion_call_status"]({"invitation_id": out["invitation_id"]}))
        self.assertEqual((status["ok"], status["state"]), (True, "pending"))
        self.assertEqual(self.lane.frames[-1]["invitation_id"], out["invitation_id"])

    def test_a_repeated_identical_call_in_the_same_session_does_not_ring_twice(self):
        first = self.call_me()
        second = self.call_me()
        self.assertEqual(first["invitation_id"], second["invitation_id"])
        self.assertTrue(second["duplicate"])
        self.assertEqual(len(self.lane.frames), 1)

    def test_untrusted_sessions_are_refused_with_a_hint(self):
        for sid in ("", "room:abc", "webhook_1", "cron_nightly_20261129_080000"):
            out = self.call_me(session_id=sid)
            self.assertFalse(out["ok"], sid)
            self.assertIn(out["error"]["code"], {"untrusted_trigger", "schedule_not_allowed"}, sid)
            self.assertTrue(out["error"]["hint"], sid)
        self.assertEqual(self.lane.frames, [])

    def test_a_notification_wake_subprocess_cannot_call_whatever_its_session_id_looks_like(self):
        """agent_wake runs `hermes chat -Q` with untrusted notification text and an ordinary session id."""
        import agent_wake
        wake_env = agent_wake._profile_env("coder", Path(self.dir.name))
        self.assertEqual(wake_env.get("COMPANION_TURN_KIND"), "wake")
        for turn_kind in ("wake", "WAKE", " wake "):
            with patch.dict(os.environ, {"COMPANION_TURN_KIND": turn_kind}):
                out = self.call_me(session_id="20261129_120000_ab12")
            self.assertEqual(out["error"]["code"], "untrusted_trigger", turn_kind)
        self.assertEqual(self.lane.frames, [])
        self.assertEqual(self.svc.data["invitations"], {})
        with patch.dict(os.environ, {k: v for k, v in wake_env.items() if k == "COMPANION_TURN_KIND"}):
            self.assertEqual(self.call_me()["error"]["code"], "untrusted_trigger")
        self.assertTrue(self.call_me()["ok"])  # an ordinary chat turn still works

    def test_the_relay_refuses_calls_from_a_profile_that_is_in_the_middle_of_a_wake(self):
        import agent_wake
        agent_wake._inflight.add("coder")
        try:
            out = self.call_me(session_id="20261129_120000_ab12")
        finally:
            agent_wake._inflight.discard("coder")
        self.assertEqual(out["error"]["code"], "untrusted_trigger")
        self.assertEqual(self.svc.data["invitations"], {})

    def test_a_scheduled_runs_job_name_is_passed_on_when_the_runtime_has_one(self):
        with patch.dict(os.environ, {"HERMES_CRON_JOB_NAME": "Daily brief"}):
            self.call_me(session_id="cron_nightly-report_20261129_080000")
        row = [r for r in self.svc.get_policy(self.a_id)["known_schedules"] if r["id"] == "nightly-report"][0]
        self.assertEqual(row["name"], "Daily brief")

    def test_allowed_schedule_may_call(self):
        out = self.call_me(session_id="cron_daily-brief_20261129_080000")
        self.assertTrue(out["ok"], out)
        self.assertEqual(self.svc.data["invitations"][out["invitation_id"]]["schedule_id"], "daily-brief")

    def test_guard_errors_surface_with_codes_and_retry_after(self):
        self.set_policy(enabled=False)
        out = self.call_me()
        self.assertEqual(out["error"]["code"], "consent_off")
        self.set_policy()
        ok = self.call_me()
        self.call("POST", f"/companion/calls/{ok['invitation_id']}/state", {"state": "declined"}, device="a")
        out = self.call_me({"reason": "one more"})
        self.assertEqual(out["error"]["code"], "cooldown")
        self.assertGreater(out["retry_after_s"], 0)

    def test_argument_validation_and_status_id_shape(self):
        self.assertEqual(self.call_me({"reason": " "})["error"]["code"], "invalid_args")
        self.assertEqual(self.call_me({"reason": "x", "urgency": "panic"})["error"]["code"], "invalid_args")
        bad = json.loads(self.handlers["companion_call_status"]({"invitation_id": "../../etc"}))
        self.assertEqual(bad["error"]["code"], "invalid_args")
        missing = json.loads(self.handlers["companion_call_status"]({"invitation_id": "inv_" + "a" * 24}))
        self.assertEqual(missing["error"]["code"], "not_found")

    def test_relay_down_is_a_clean_error(self):
        with patch.dict(os.environ, {"HERMES_COMPANION_RELAY_URL": "http://127.0.0.1:1"}):
            out = self.call_me()
        self.assertEqual(out["error"]["code"], "relay_unavailable")

    def test_schemas_and_registration(self):
        from schemas import CALL_ME, CALL_STATUS
        self.assertEqual((CALL_ME["name"], CALL_STATUS["name"]), ("companion_call_me", "companion_call_status"))
        self.assertFalse(CALL_ME["parameters"]["additionalProperties"])
        # The agent cannot choose its own trigger, schedule, profile or idempotency key.
        for hidden in ("trigger", "schedule_id", "profile", "idempotency_key", "session_id"):
            self.assertNotIn(hidden, CALL_ME["parameters"]["properties"])
        self.assertEqual(CALL_ME["parameters"]["properties"]["expires_in"]["maximum"], 45)
        self.assertEqual(set(self.handlers), {"companion_call_me", "companion_call_status"})

    def test_prompt_and_skill_teach_the_rules(self):
        import importlib.util
        root = Path(__file__).resolve().parents[1]
        spec = importlib.util.spec_from_file_location("calls_prompt_plugin", root / "__init__.py",
                                                      submodule_search_locations=[str(root)])
        plugin = importlib.util.module_from_spec(spec)
        sys.modules[spec.name] = plugin
        try:
            spec.loader.exec_module(plugin)
        finally:
            sys.modules.pop(spec.name, None)
        for text in (plugin.CALLS_PROMPT, (root / "skills" / "hermes-companion" / "SKILL.md").read_text()):
            for phrase in ("companion_call_me", "never retry", "no authority" if text is plugin.CALLS_PROMPT else "grants you nothing"):
                self.assertIn(phrase.lower(), text.lower())


class CliTests(RelayCallsBase):
    def test_kill_switch_commands(self):
        import argparse
        import cli
        host, port = self.server.server_address
        with patch.dict(os.environ, {"HERMES_COMPANION_RELAY_URL": f"http://{host}:{port}"}):
            cli._handle_calls(argparse.Namespace(calls_cmd="off"))
            self.assertFalse(self.svc.enabled)
            cli._handle_calls(argparse.Namespace(calls_cmd="status"))
            cli._handle_calls(argparse.Namespace(calls_cmd="audit", limit=5))
            cli._handle_calls(argparse.Namespace(calls_cmd="on"))
            self.assertTrue(self.svc.enabled)

    def test_cli_has_no_way_to_grant_consent(self):
        import cli
        source = Path(cli.__file__).read_text()
        self.assertNotIn("/companion/calls/policy", source)


if __name__ == "__main__":
    unittest.main()
