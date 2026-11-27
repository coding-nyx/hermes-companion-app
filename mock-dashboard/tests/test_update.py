"""The mock dashboard's Hermes update stand-in: every shape and trap the real host has, and the modes Companion has to handle."""

from __future__ import annotations

import http.client
import json
import re
import sys
import threading
import time
import unittest
from http.server import ThreadingHTTPServer
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import server  # noqa: E402

STEP = 0.15
MARKER = re.compile(r"^=== hermes-update completed ([0-9a-f]{32}) ===$")


class UpdateMockTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.httpd = ThreadingHTTPServer(("127.0.0.1", 0), server.Handler)
        cls.port = cls.httpd.server_address[1]
        threading.Thread(target=cls.httpd.serve_forever, daemon=True).start()

    @classmethod
    def tearDownClass(cls):
        cls.httpd.shutdown()
        cls.httpd.server_close()

    def call(self, method, path, body=None):
        conn = http.client.HTTPConnection("127.0.0.1", self.port, timeout=5)
        try:
            conn.request(method, path, json.dumps(body) if body is not None else None, {"Content-Type": "application/json"})
            resp = conn.getresponse()
            raw = resp.read()
            return resp.status, (json.loads(raw) if raw else None)
        finally:
            conn.close()

    def mode(self, mode, prior=None):
        body = {"mode": mode, "step_seconds": STEP}
        if prior:
            body["prior"] = prior
        status, _ = self.call("POST", "/__mock/update", body)
        self.assertEqual(200, status)

    def status(self):
        return self.call("GET", "/api/actions/hermes-update/status?lines=50")[1]

    def wait_finished(self, timeout=5):
        """Poll as Companion does, riding out the hung-up connections of a restart. Returns the first answer carrying our action_id."""
        end = time.time() + timeout
        while time.time() < end:
            try:
                st = self.status()
                if st.get("action_id"):
                    return st
            except (http.client.HTTPException, OSError):
                pass
            time.sleep(0.03)
        self.fail("the update never finished")

    def start(self):
        status, started = self.call("POST", "/api/hermes/update")
        self.assertEqual(200, status)
        return started

    # ---- check ----

    def test_a_behind_git_host_reports_commits_with_epoch_seconds_and_short_shas(self):
        self.mode("available")
        _, check = self.call("GET", "/api/hermes/update/check?force=true")
        self.assertTrue(check["update_available"] and check["can_apply"])
        self.assertEqual((3, "0.22.5", "git", "hermes update"), (check["behind"], check["current_version"], check["install_method"], check["update_command"]))
        for commit in check["commits"]:
            self.assertEqual(7, len(commit["sha"]))
            self.assertIsInstance(commit["at"], int)
        self.assertNotIn("latest_version", check)

    def test_current_has_nothing_to_update(self):
        self.mode("current")
        _, check = self.call("GET", "/api/hermes/update/check")
        self.assertEqual((0, False, []), (check["behind"], check["update_available"], check["commits"]))

    def test_installs_that_cannot_update_in_place_are_behind_null_and_cannot_apply(self):
        expected = {
            "docker": ("docker", "docker compose pull"),
            "apt": ("apt", "sudo apt install --only-upgrade hermes-agent"),
            "commit_build": ("commit-build", ""),
            "steward": ("desktop-app", "Manage updates from within the desktop app"),
            "nix": ("nix", "nix profile upgrade hermes-agent"),
        }
        for mode, (method, command) in expected.items():
            self.mode(mode)
            _, check = self.call("GET", "/api/hermes/update/check")
            self.assertIsNone(check["behind"], mode)
            self.assertFalse(check["can_apply"], mode)
            self.assertEqual(method, check["install_method"], mode)
            self.assertEqual(command, check["update_command"], mode)
            self.assertTrue(check["message"], mode)

    def test_a_commit_build_has_a_blank_command_and_a_steward_has_words(self):
        self.mode("commit_build")
        self.assertEqual("", self.call("GET", "/api/hermes/update/check")[1]["update_command"])
        self.mode("steward")
        self.assertNotIn(" ", "".join(self.call("GET", "/api/hermes/update/check")[1]["update_command"].split()))

    def test_rollback_and_held_carry_their_fields(self):
        self.mode("rollback")
        _, check = self.call("GET", "/api/hermes/update/check")
        self.assertEqual(("0.22.9", -1, True), (check["rollback_to"], check["behind"], check["update_available"]))
        self.mode("held")
        _, check = self.call("GET", "/api/hermes/update/check")
        self.assertTrue(check["held"])
        self.assertTrue(check["message"])

    def test_check_fail_is_behind_null_on_a_git_install(self):
        self.mode("check_fail")
        _, check = self.call("GET", "/api/hermes/update/check")
        self.assertIsNone(check["behind"])
        self.assertEqual("git", check["install_method"])
        self.assertTrue(check["message"])

    # ---- start ----

    def test_a_start_returns_a_32_hex_action_id_and_a_second_start_attaches(self):
        self.mode("available")
        first = self.start()
        self.assertTrue(first["ok"])
        self.assertRegex(first["action_id"], r"^[0-9a-f]{32}$")
        second = self.start()
        self.assertTrue(second["already_running"])
        self.assertEqual(first["action_id"], second["action_id"])
        self.wait_finished()

    def test_every_refusal_is_http_200_ok_false_with_a_real_error_code(self):
        expected = {
            "docker": "docker_update_unsupported", "apt": "apt_update_required", "commit_build": "commit-build",
            "steward": "dashboard_update_managed_externally", "nix": "nix_update_unsupported", "refuse": "update_not_in_place",
        }
        for mode, code in expected.items():
            self.mode(mode)
            status, refused = self.call("POST", "/api/hermes/update")
            self.assertEqual(200, status, mode)
            self.assertFalse(refused["ok"], mode)
            self.assertEqual(code, refused["error"], mode)
            self.assertIsNone(refused["pid"], mode)
            self.assertTrue(refused["message"], mode)
            self.assertIn("update_command", refused)
            self.assertFalse(self.status()["running"], mode)

    # ---- status: the traps ----

    def test_before_any_update_the_status_falls_back_to_the_latest_receipt_with_no_id_of_its_own(self):
        self.mode("available")
        st = self.status()
        self.assertFalse(st["running"])
        self.assertNotIn("action_id", st)
        self.assertEqual("success", st["receipt"]["outcome"])
        self.assertIsNone(st["receipt"]["action_id"])  # another run's receipt: nothing for Companion to credit to its own update

    def test_while_running_the_stale_receipt_is_still_what_the_status_shows(self):
        for prior, outcome in (("success", "success"), ("refused", "refused"), ("failed", "failed")):
            self.mode("available", prior=prior)
            started = self.start()
            st = self.status()
            self.assertTrue(st["running"])
            self.assertIsNone(st["exit_code"])
            self.assertNotIn("action_id", st)
            self.assertEqual(outcome, st["receipt"]["outcome"])
            self.assertNotEqual(started["action_id"], st["receipt"]["action_id"])
            self.wait_finished()

    def test_with_no_prior_run_there_is_no_receipt_until_the_update_ends(self):
        self.mode("available", prior="none")
        self.start()
        self.assertIsNone(self.status()["receipt"])
        done = self.wait_finished()
        self.assertEqual("success", done["receipt"]["outcome"])

    def test_a_successful_update_ends_with_the_marker_our_action_id_post_version_and_exit_code_0(self):
        self.mode("available")
        started = self.start()
        done = self.wait_finished()
        self.assertEqual(started["action_id"], done["action_id"])
        r = done["receipt"]
        self.assertEqual(("success", started["action_id"], "0.23.0"), (r["outcome"], r["action_id"], r["post_version"]))
        self.assertEqual(0, done["exit_code"])
        self.assertFalse(done["running"])
        self.assertEqual([], r["followups"])
        self.assertIsNone(r["user_action"])
        for key in ("started_at", "finished_at", "pre_sha", "post_sha", "fleet_states"):
            self.assertIn(key, r)
        for key in ("message", "error", "reason", "version"):
            self.assertNotIn(key, r)  # the real receipt has no such fields
        marker = MARKER.match(done["lines"][-1])
        self.assertIsNotNone(marker)
        self.assertEqual(started["action_id"], marker.group(1))
        _, after = self.call("GET", "/api/hermes/update/check")
        self.assertEqual(("0.23.0", False, 0), (after["current_version"], after["update_available"], after["behind"]))

    def test_the_log_tail_honours_the_requested_line_count(self):
        self.mode("available")
        self.start()
        self.wait_finished()
        _, st = self.call("GET", "/api/actions/hermes-update/status?lines=1")
        self.assertEqual(1, len(st["lines"]))

    def test_a_partial_update_exits_with_1_and_carries_followups_and_the_autostash_notice_as_one_user_action_object(self):
        self.mode("partial")
        self.start()
        done = self.wait_finished()
        r = done["receipt"]
        self.assertEqual("partial", r["outcome"])
        self.assertEqual(1, done["exit_code"])  # a partial run exits with 1, like the CLI
        self.assertEqual(["restart-gateway", "plugins"], [f["step"] for f in r["followups"]])
        for f in r["followups"]:
            self.assertEqual({"step", "reason"}, set(f))
            self.assertTrue(f["reason"])
        ua = r["user_action"]
        self.assertIsInstance(ua, dict)
        self.assertEqual({"step", "reason"}, set(ua))
        self.assertEqual("local_changes", ua["step"])
        self.assertLessEqual(len(ua["reason"]), 500)
        self.assertEqual(ua["reason"], " ".join(ua["reason"].split()))  # whitespace-collapsed
        self.assertIn("did NOT restore them", ua["reason"])
        self.assertRegex(ua["reason"], r"Review with: git stash show --stat [0-9a-f]{40} Re-apply with: git stash show -p [0-9a-f]{40} \| git apply --3way$")

    def test_user_action_is_null_when_nothing_is_owed(self):
        for mode in ("available", "apply_fail", "interrupted"):
            self.mode(mode)
            self.start()
            self.assertIsNone(self.wait_finished()["receipt"]["user_action"], mode)

    def test_success_exits_with_0_and_failures_carry_no_exit_code(self):
        self.mode("available")
        self.start()
        self.assertEqual(0, self.wait_finished()["exit_code"])
        self.mode("apply_fail")
        self.start()
        self.assertIsNone(self.wait_finished()["exit_code"])

    def test_a_failed_update_has_a_failed_receipt_a_marker_and_no_exit_code(self):
        self.mode("apply_fail")
        self.start()
        done = self.wait_finished()
        self.assertEqual("failed", done["receipt"]["outcome"])
        self.assertIsNone(done["exit_code"])  # only success and partial carry one
        self.assertTrue(MARKER.match(done["lines"][-1]), "a marker is printed for failures too")
        self.assertEqual("Merge conflict in cron/jobs.py", done["receipt"]["followups"][0]["reason"])
        self.assertEqual("0.22.5", self.call("GET", "/api/hermes/update/check")[1]["current_version"])

    def test_refused_and_interrupted_receipts(self):
        self.mode("refused_receipt")
        self.start()
        r = self.wait_finished()["receipt"]
        self.assertEqual("refused", r["outcome"])
        self.assertEqual({"step", "reason"}, set(r["user_action"]))
        self.assertTrue(r["user_action"]["reason"])
        self.mode("interrupted")
        self.start()
        self.assertEqual("interrupted", self.wait_finished()["receipt"]["outcome"])

    def test_a_dashboard_that_did_not_restart_keeps_reporting_the_old_version_and_an_update(self):
        self.mode("cached_version")
        self.start()
        self.assertEqual("success", self.wait_finished()["receipt"]["outcome"])
        _, check = self.call("GET", "/api/hermes/update/check")
        self.assertEqual(("0.22.5", True), (check["current_version"], check["update_available"]))

    def test_a_dashboard_restart_hangs_up_then_answers_running_false_with_no_run_of_its_own_then_finishes(self):
        self.mode("drop")
        started = self.start()
        time.sleep(2 * STEP + 0.04)  # inside the hung-up window
        with self.assertRaises((http.client.HTTPException, OSError)):
            self.status()
        time.sleep(STEP)  # the dashboard is back, its registries gone, the CLI not yet finished
        st = self.status()
        self.assertEqual((False, None, "running", None), (st["running"], st["exit_code"], st["receipt"]["outcome"], st["receipt"]["action_id"]))
        self.assertEqual([], st["lines"])
        self.assertNotIn("action_id", st)
        done = self.wait_finished()
        self.assertEqual(("success", started["action_id"]), (done["receipt"]["outcome"], done["receipt"]["action_id"]))

    def test_a_restart_leaves_the_rest_of_the_api_alone(self):
        self.mode("drop")
        self.start()
        time.sleep(2 * STEP + 0.04)
        status, _ = self.call("GET", "/api/profiles")
        self.assertEqual(200, status)
        self.wait_finished()

    def test_silent_mode_shows_no_log_until_it_finishes(self):
        self.mode("silent")
        self.start()
        st = self.status()
        self.assertTrue(st["running"])
        self.assertEqual([], st["lines"])
        self.assertTrue(self.wait_finished()["lines"])

    def test_no_status_mode_has_no_progress_route(self):
        self.mode("no_status")
        status, _ = self.call("GET", "/api/actions/hermes-update/status")
        self.assertEqual(404, status)
        self.assertTrue(self.start()["ok"])

    def test_an_unknown_mode_or_prior_is_rejected_and_the_old_one_kept(self):
        self.mode("current")
        status, body = self.call("POST", "/__mock/update", {"mode": "nonsense"})
        self.assertEqual((400, "bad_mode"), (status, body["error"]))
        status, body = self.call("POST", "/__mock/update", {"mode": "available", "prior": "nonsense"})
        self.assertEqual((400, "bad_mode"), (status, body["error"]))
        self.assertFalse(self.call("GET", "/api/hermes/update/check")[1]["update_available"])


if __name__ == "__main__":
    unittest.main()
