import json
import sys
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
if str(ROOT) not in sys.path:
    sys.path.insert(0, str(ROOT))

from broker import Broker, BrokerError, MockDevice
from pairing import PairingStore
from relay import SERVER_FEATURES, RelayState
from tools import bind_stores, make_handlers


class PassiveTranscriptStreamTest(unittest.TestCase):
    def setUp(self):
        self.state = RelayState(pairing=PairingStore(path=ROOT / "tests" / ".tmp_pairings_tr.json"))
        self.did = "phone-tr-1"
        self.delivery_id = "11111111-1111-4111-8111-111111111111"
        self.event = {
            "type": "mobile.controller.event",
            "event": "transcript",
            "device_id": self.did,
            "profile": "assistant",
            "ts_ms": 1_700_000_000_123,
            "transcript": {
                "delivery_id": self.delivery_id,
                "recording_id": "rec-42",
                "day_key": "2026-11-26",
                "source": "call",
                "started_at_ms": 1_700_000_000_000,
                "ended_at_ms": 1_700_000_045_000,
                "duration_ms": 45_000,
                "speakers": ["You", "Caller"],
                "languages": ["en"],
                "segment_count": 2,
                "detail_level": "full_transcript",
                "passive": True,
                "text": "You: Let us sync tomorrow [en: Let us sync tomorrow]",
                "segments": [
                    {
                        "segment_id": "seg-1",
                        "start_offset_ms": 0,
                        "end_offset_ms": 3000,
                        "speaker": "You",
                        "language": "en",
                        "text": "Let us sync tomorrow",
                        "translated_text": "",
                    }
                ],
                "call_meta": {
                    "call_type": "incoming",
                    "contact_name": "Alice",
                    "phone_number": "+15550100",
                    "matched_confidence": 0.95,
                },
            },
        }

    def tearDown(self):
        p = ROOT / "tests" / ".tmp_pairings_tr.json"
        if p.exists():
            p.unlink()

    def test_hello_features_advertise_passive_transcript_stream(self):
        self.assertIn("passive_transcript_stream_v1", SERVER_FEATURES)
        self.assertIn("transcript_delivery_ack_v1", SERVER_FEATURES)

    def test_passive_transcript_ingest_dedupe_metadata_strip_and_privacy_gate(self):
        ack1 = self.state.on_frame(json.dumps(self.event), device_id=self.did)
        self.assertTrue(ack1["accepted"])
        self.assertEqual(ack1["delivery_id"], self.delivery_id)

        # Duplicate retry is ACKed without duplicating ring entry.
        ack2 = self.state.on_frame(json.dumps(self.event), device_id=self.did)
        self.assertTrue(ack2["accepted"])
        rows = self.state.list_transcripts(self.did)
        self.assertEqual(len(rows), 1)
        self.assertEqual(rows[0]["content_trust"], "untrusted")

        # Conflicting payload under same UUID rejects.
        bad = json.loads(json.dumps(self.event))
        bad["transcript"]["recording_id"] = "rec-tampered"
        ack_conflict = self.state.on_frame(json.dumps(bad), device_id=self.did)
        self.assertFalse(ack_conflict["accepted"])
        self.assertEqual(ack_conflict["code"], "delivery_id_conflict")

        # metadata_only strips text & segments.
        meta_ev = json.loads(json.dumps(self.event))
        meta_ev["transcript"]["delivery_id"] = "22222222-2222-4222-8222-222222222222"
        meta_ev["transcript"]["detail_level"] = "metadata_only"
        ack_meta = self.state.on_frame(json.dumps(meta_ev), device_id=self.did)
        self.assertTrue(ack_meta["accepted"])
        rows = self.state.list_transcripts(self.did)
        self.assertEqual(len(rows), 2)
        self.assertEqual(rows[1]["transcript"]["text"], "")
        self.assertEqual(rows[1]["transcript"]["segments"], [])

        # Search finds the matching full transcript.
        matches = self.state.search_transcripts("tomorrow", device_id=self.did)
        self.assertEqual(len(matches), 1)
        self.assertEqual(matches[0]["transcript"]["recording_id"], "rec-42")

        # Privacy active shields reads and rejects incoming events.
        self.state.live_meta[self.did] = {"privacy_active": True}
        self.assertEqual(self.state.list_transcripts(self.did), [])
        ev3 = json.loads(json.dumps(self.event))
        ev3["transcript"]["delivery_id"] = "33333333-3333-4333-8333-333333333333"
        ack_priv = self.state.on_frame(json.dumps(ev3), device_id=self.did)
        self.assertFalse(ack_priv["accepted"])
        self.assertEqual(ack_priv["code"], "privacy_active")

    def test_broker_and_handlers_enforce_passive_vs_armed(self):
        dev = MockDevice(armed=False)
        broker = Broker(device=dev)
        handlers = make_handlers(broker)
        bind_stores(self.state.pairing, self.state)

        self.state.on_frame(json.dumps(self.event), device_id=self.did)

        # Disarmed: passive status, list, search, ack allowed.
        self.assertTrue(json.loads(handlers["mobile_recorder_status"]({}))["ok"])
        listed = json.loads(handlers["mobile_transcripts_list"]({}))
        self.assertTrue(listed["ok"])
        self.assertEqual(listed["count"], 1)
        self.assertTrue(json.loads(handlers["mobile_transcripts_search"]({"query": "sync"}))["ok"])
        self.assertTrue(json.loads(handlers["mobile_transcripts_ack"]({"delivery_ids": [self.delivery_id]}))["ok"])

        # Disarmed: control, call_sync, audio_pull must fail closed.
        for tool, args in (
            ("mobile_recorder_control", {"action": "start"}),
            ("mobile_recorder_call_sync", {}),
            ("mobile_recorder_audio_pull", {"recording_id": "rec-42"}),
        ):
            res = json.loads(handlers[tool](args))
            self.assertFalse(res["ok"])
            self.assertEqual(res["error"]["code"], "disarmed")

        # Armed: control, call_sync, audio_pull succeed.
        dev.armed = True
        self.assertTrue(json.loads(handlers["mobile_recorder_control"]({"action": "start"}))["ok"])
        self.assertTrue(json.loads(handlers["mobile_recorder_call_sync"]({}))["ok"])
        self.assertTrue(json.loads(handlers["mobile_recorder_audio_pull"]({"recording_id": "rec-42"}))["ok"])


if __name__ == "__main__":
    unittest.main()
