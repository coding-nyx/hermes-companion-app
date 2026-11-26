from __future__ import annotations

import json
import os
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

import _isolate  # noqa: F401,E402

import __init__ as plugin_init  # noqa: E402
from broker import ALLOWLIST, L0_PASSIVE, Broker, BrokerError, MockDevice  # noqa: E402
from relay import RelayState, make_server  # noqa: E402
from tools import make_handlers  # noqa: E402


class Wave123ToolsTest(unittest.TestCase):
    def test_all_wave_tools_registered_in_plugin_handlers_and_broker(self):
        expected = [
            "mobile_long_press", "mobile_double_tap", "mobile_pinch", "mobile_display_move_task",
            "mobile_ui_wait_for", "mobile_ui_scroll_until", "mobile_ui_batch",
            "mobile_wifi_status", "mobile_wifi_scan", "mobile_wifi_set",
            "mobile_bluetooth_status", "mobile_bluetooth_devices", "mobile_bluetooth_set",
            "mobile_network_control", "mobile_location_current",
            "mobile_sensors_list", "mobile_sensors_read", "mobile_haptics_vibrate", "mobile_audio_route",
            "mobile_calls_state", "mobile_calls_control",
            "mobile_calendar_create", "mobile_calendar_update", "mobile_calendar_delete",
            "mobile_contacts_create", "mobile_contacts_update", "mobile_contacts_delete",
            "mobile_mediastore_recent", "mobile_scheduler_set", "mobile_scheduler_list", "mobile_scheduler_cancel",
            "mobile_open_uri", "mobile_intent_launch", "mobile_packages_inspect", "mobile_packages_manage",
            "mobile_camera_capture", "mobile_camera_scan_qr", "mobile_ocr_snapshot",
            "mobile_events_subscribe", "mobile_events_unsubscribe", "mobile_events_list", "mobile_events_poll",
            "mobile_webhooks_set", "mobile_webhooks_list", "mobile_webhooks_delete", "mobile_webhooks_test",
        ]
        for name in expected:
            self.assertIn(name, plugin_init.HANDLERS)

        for passive in (
            "device.wifi.status", "device.bluetooth.status", "device.sensors.list",
            "device.calls.state", "device.packages.inspect", "device.scheduler.list",
            "device.events.list", "device.events.poll", "device.webhooks.list",
        ):
            self.assertIn(passive, ALLOWLIST)
            self.assertIn(passive, L0_PASSIVE)

    def test_passive_tools_run_disarmed_while_mutations_require_arm(self):
        calls = []

        class RecordingDevice(MockDevice):
            def execute(self, action, arguments, **kwargs):
                calls.append((action, arguments))
                return {"action": action, "ok": True}

        broker = Broker(device=RecordingDevice(armed=False))
        handlers = make_handlers(broker)

        res = json.loads(handlers["mobile_wifi_status"]({}))
        self.assertTrue(res["ok"])
        self.assertEqual(calls[-1][0], "device.wifi.status")

        res_blocked = json.loads(handlers["mobile_calendar_create"]({"title": "Meeting", "start_ms": 123456}))
        self.assertFalse(res_blocked["ok"])
        self.assertEqual(res_blocked["error"]["code"], "disarmed")

    def test_relay_accepts_signed_hands_push_webhook_and_serves_events(self):
        import threading
        import urllib.request

        state = RelayState()
        server = make_server("127.0.0.1:0", state=state)
        port = server.server_port
        t = threading.Thread(target=server.serve_forever, daemon=True)
        t.start()
        try:
            old_secret = os.environ.get("HERMES_HANDS_WEBHOOK_SECRET")
            os.environ["HERMES_HANDS_WEBHOOK_SECRET"] = "test-webhook-secret"
            payload = json.dumps({"seq": 7, "type": "battery", "payload": {"level_pct": 12}}).encode("utf-8")
            req = urllib.request.Request(
                f"http://127.0.0.1:{port}/companion/hands/event",
                data=payload,
                headers={"Content-Type": "application/json", "Authorization": "Bearer test-webhook-secret"},
                method="POST",
            )
            with urllib.request.urlopen(req, timeout=3) as resp:
                body = json.loads(resp.read().decode("utf-8"))
                self.assertTrue(body["ok"])
                self.assertTrue(body["accepted"])

            with urllib.request.urlopen(f"http://127.0.0.1:{port}/companion/hands/events?after_seq=0", timeout=3) as resp:
                listed = json.loads(resp.read().decode("utf-8"))
                self.assertTrue(listed["ok"])
                self.assertEqual(listed["count"], 1)
                self.assertEqual(listed["events"][0]["type"], "battery")
        finally:
            if old_secret is None:
                os.environ.pop("HERMES_HANDS_WEBHOOK_SECRET", None)
            else:
                os.environ["HERMES_HANDS_WEBHOOK_SECRET"] = old_secret
            server.shutdown()
            server.server_close()


if __name__ == "__main__":
    unittest.main()
