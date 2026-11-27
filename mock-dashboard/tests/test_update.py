"""The mock dashboard's Hermes update stand-in: every mode Companion's update feature has to handle."""

from __future__ import annotations

import http.client
import json
import sys
import threading
import time
import unittest
from http.server import ThreadingHTTPServer
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import server  # noqa: E402

STEP = 0.15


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

    def mode(self, mode):
        status, _ = self.call("POST", "/__mock/update", {"mode": mode, "step_seconds": STEP})
        self.assertEqual(200, status)

    def wait_done(self, timeout=5):
        end = time.time() + timeout
        while time.time() < end:
            try:
                _, st = self.call("GET", "/api/actions/hermes-update/status?lines=50")
                if st and not st["running"] and st.get("update_receipt"):
                    return st
            except (http.client.HTTPException, OSError):
                pass
            time.sleep(0.03)
        self.fail("the update never finished")

    def test_available_reports_commits_and_a_started_update_succeeds_with_a_marker_and_receipt(self):
        self.mode("available")
        _, check = self.call("GET", "/api/hermes/update/check?force=true")
        self.assertTrue(check["update_available"] and check["can_apply"])
        self.assertEqual((3, "0.22.5", "git"), (check["behind"], check["current_version"], check["install_method"]))
        _, started = self.call("POST", "/api/hermes/update")
        self.assertTrue(started["ok"])
        self.assertTrue(started["action_id"])
        done = self.wait_done()
        self.assertEqual("succeeded", done["update_receipt"]["outcome"])
        self.assertEqual(started["action_id"], done["update_receipt"]["action_id"])
        self.assertIn(f"=== hermes-update completed {started['action_id']} ===", done["lines"])
        _, after = self.call("GET", "/api/hermes/update/check")
        self.assertEqual(("0.23.0", False, 0), (after["current_version"], after["update_available"], after["behind"]))

    def test_a_second_start_while_running_attaches_to_the_same_action(self):
        self.mode("available")
        _, first = self.call("POST", "/api/hermes/update")
        _, second = self.call("POST", "/api/hermes/update")
        self.assertTrue(second["already_running"])
        self.assertEqual(first["action_id"], second["action_id"])
        self.wait_done()

    def test_the_log_tail_honours_the_requested_line_count(self):
        self.mode("available")
        self.call("POST", "/api/hermes/update")
        self.wait_done()
        _, st = self.call("GET", "/api/actions/hermes-update/status?lines=1")
        self.assertEqual(1, len(st["lines"]))

    def test_current_has_nothing_to_update(self):
        self.mode("current")
        _, check = self.call("GET", "/api/hermes/update/check")
        self.assertFalse(check["update_available"])
        self.assertEqual([], check["commits"])

    def test_managed_install_cannot_apply_and_refuses_with_the_manual_command_at_http_200(self):
        self.mode("managed")
        _, check = self.call("GET", "/api/hermes/update/check")
        self.assertEqual(("docker", False, True), (check["install_method"], check["can_apply"], check["update_available"]))
        status, refused = self.call("POST", "/api/hermes/update")
        self.assertEqual(200, status)
        self.assertFalse(refused["ok"])
        self.assertEqual("docker compose pull", refused["update_command"])

    def test_refuse_mode_answers_ok_false_and_never_starts_anything(self):
        self.mode("refuse")
        status, refused = self.call("POST", "/api/hermes/update")
        self.assertEqual(200, status)
        self.assertFalse(refused["ok"])
        self.assertTrue(refused["message"])
        _, st = self.call("GET", "/api/actions/hermes-update/status")
        self.assertFalse(st["running"])
        self.assertNotIn("update_receipt", st)

    def test_check_fail_reports_behind_null(self):
        self.mode("check_fail")
        _, check = self.call("GET", "/api/hermes/update/check")
        self.assertIsNone(check["behind"])
        self.assertTrue(check["message"])

    def test_apply_fail_ends_with_a_failed_receipt_and_no_completion_marker(self):
        self.mode("apply_fail")
        self.call("POST", "/api/hermes/update")
        done = self.wait_done()
        self.assertEqual("failed", done["update_receipt"]["outcome"])
        self.assertEqual("Merge conflict in cron/jobs.py", done["update_receipt"]["message"])
        self.assertFalse(any(line.startswith("=== hermes-update completed") for line in done["lines"]))
        _, after = self.call("GET", "/api/hermes/update/check")
        self.assertEqual("0.22.5", after["current_version"])

    def test_drop_mode_closes_connections_while_restarting_then_recovers(self):
        self.mode("drop")
        self.call("POST", "/api/hermes/update")
        time.sleep(2 * STEP + 0.04)  # inside the restart window
        with self.assertRaises((http.client.HTTPException, OSError)):
            self.call("GET", "/api/actions/hermes-update/status")
        done = self.wait_done()
        self.assertEqual("succeeded", done["update_receipt"]["outcome"])

    def test_drop_mode_leaves_the_rest_of_the_api_alone(self):
        self.mode("drop")
        self.call("POST", "/api/hermes/update")
        time.sleep(2 * STEP + 0.04)
        status, _ = self.call("GET", "/api/profiles")
        self.assertEqual(200, status)
        self.wait_done()

    def test_silent_mode_shows_no_log_until_it_finishes(self):
        self.mode("silent")
        self.call("POST", "/api/hermes/update")
        _, st = self.call("GET", "/api/actions/hermes-update/status")
        self.assertTrue(st["running"])
        self.assertNotIn("lines", st)
        self.assertEqual("succeeded", self.wait_done()["update_receipt"]["outcome"])

    def test_no_status_mode_has_no_progress_route(self):
        self.mode("no_status")
        status, _ = self.call("GET", "/api/actions/hermes-update/status")
        self.assertEqual(404, status)
        self.assertTrue(self.call("POST", "/api/hermes/update")[1]["ok"])

    def test_an_unknown_mode_is_rejected_and_the_old_one_kept(self):
        self.mode("current")
        status, body = self.call("POST", "/__mock/update", {"mode": "nonsense"})
        self.assertEqual(400, status)
        self.assertEqual("bad_mode", body["error"])
        self.assertFalse(self.call("GET", "/api/hermes/update/check")[1]["update_available"])


if __name__ == "__main__":
    unittest.main()
