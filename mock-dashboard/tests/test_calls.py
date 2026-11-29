"""The mock dashboard mirrors the relay's incoming-calls routes (docs/protocol/calls.md) on the real CallService."""

from __future__ import annotations

import http.client
import json
import sys
import threading
import unittest
from http.server import ThreadingHTTPServer
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import server  # noqa: E402


class FakeWfile:
    def __init__(self):
        self.frames = []

    def write(self, data):
        length, offset = data[1] & 0x7F, 2
        if length == 126:
            length, offset = int.from_bytes(data[2:4], "big"), 4
        self.frames.append(json.loads(data[offset:offset + length].decode()))

    def flush(self):
        pass


POLICY = {"enabled": True, "agents": {"coder": {"enabled": True}},
          "quiet_hours": {"enabled": False, "start": "22:00", "end": "08:00", "utc_offset_minutes": 0}}


class CallsMockTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.httpd = ThreadingHTTPServer(("127.0.0.1", 0), server.Handler)
        cls.port = cls.httpd.server_address[1]
        threading.Thread(target=cls.httpd.serve_forever, daemon=True).start()

    @classmethod
    def tearDownClass(cls):
        cls.httpd.shutdown()
        cls.httpd.server_close()

    def setUp(self):
        server.CALLS = server.CallService(None, None)
        server.PAIR_DEVICES.clear()
        server.LANES.clear()
        self.device = {"device_id": "dev_mock1", "profile": "coder", "credential": "secret"}
        server.PAIR_DEVICES["dev_mock1"] = self.device
        self.wfile = FakeWfile()
        server.LANES["dev_mock1"] = (self.wfile, threading.Lock())

    def call(self, method, path, body=None, auth=False):
        conn = http.client.HTTPConnection("127.0.0.1", self.port, timeout=5)
        headers = {"Content-Type": "application/json"}
        if auth:
            headers["Authorization"] = "Companion dev_mock1:secret"
        try:
            conn.request(method, path, json.dumps(body) if body is not None else None, headers)
            resp = conn.getresponse()
            return resp.status, json.loads(resp.read() or b"{}")
        finally:
            conn.close()

    def invite(self, **extra):
        body = {"profile": "coder", "session_id": "sess-cod-1", "reason": "Deploy is blocked", "trigger": "chat"}
        body.update(extra)
        return self.call("POST", "/companion/calls/invite", body)

    def test_consent_is_off_until_the_phone_syncs_a_policy(self):
        status, out = self.invite()
        self.assertEqual((status, out["error"]), (403, "consent_off"))
        self.assertEqual(self.call("POST", "/companion/calls/policy", POLICY, auth=True)[0], 200)
        status, out = self.invite()
        self.assertEqual(status, 201)
        self.assertEqual(self.wfile.frames[-1]["invitation_id"], out["invitation"]["id"])

    def test_phone_fetches_and_reports_state(self):
        self.call("POST", "/companion/calls/policy", POLICY, auth=True)
        inv = self.invite()[1]["invitation"]
        status, got = self.call("GET", f"/companion/calls/{inv['id']}", auth=True)
        self.assertEqual((status, got["invitation"]["reason"]), (200, "Deploy is blocked"))
        status, out = self.call("POST", f"/companion/calls/{inv['id']}/state", {"state": "ringing"}, auth=True)
        self.assertEqual((status, out["state"]), (200, "ringing"))
        self.assertEqual(self.call("GET", f"/companion/calls/status/{inv['id']}")[1]["state"], "ringing")

    def test_authz_mirrors_the_relay(self):
        self.assertEqual(self.call("POST", "/companion/calls/policy", POLICY)[1]["error"], "device_only")
        self.call("POST", "/companion/calls/policy", POLICY, auth=True)
        self.assertEqual(self.call("POST", "/companion/calls/invite", {"reason": "x"}, auth=True)[1]["error"], "host_only")
        server.CALLS.set_enabled(True)

    def test_push_registration_and_delivery_carry_only_an_id(self):
        posts = []
        server.PUSH_POST = lambda endpoint, body: posts.append((endpoint, body)) or 200
        self.addCleanup(setattr, server, "PUSH_POST", server.default_push_post)
        server.LANES.clear()  # the app is closed
        self.call("POST", "/companion/calls/policy", POLICY, auth=True)
        self.assertEqual(self.invite()[1]["error"], "device_unreachable")
        bad = self.call("POST", "/companion/calls/push", {"kind": "unifiedpush", "endpoint": "http://127.0.0.1/x"}, auth=True)
        self.assertEqual((bad[0], bad[1]["error"]), (400, "invalid_args"))
        self.assertEqual(self.call("POST", "/companion/calls/push", {"kind": "unifiedpush", "endpoint": "https://ntfy.example.net/upX"}, auth=True)[0], 200)
        status, out = self.invite()
        self.assertEqual(status, 201)
        import time
        for _ in range(100):
            if posts:
                break
            time.sleep(0.01)
        self.assertEqual(json.loads(posts[0][1]), {"type": "call.invite", "id": out["invitation"]["id"]})

    def test_test_call_and_kill_switch(self):
        self.call("POST", "/companion/calls/policy", dict(POLICY, agents={}), auth=True)
        self.assertEqual(self.call("POST", "/companion/calls/test", {}, auth=True)[0], 201)
        self.assertEqual(self.call("POST", "/companion/calls/kill", {"enabled": False})[1]["enabled"], False)
        self.assertEqual(self.wfile.frames[-1]["type"], "companion.call.cancel")
        self.assertEqual(self.invite()[1]["error"], "calls_disabled")


if __name__ == "__main__":
    unittest.main()
