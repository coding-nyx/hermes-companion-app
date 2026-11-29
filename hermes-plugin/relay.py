"""Reachable companion bind. Proxies the loopback dashboard. Never SHUT_WR.

Lab Hermes often listens on 127.0.0.1:9119. The phone cannot use a laptop SSH
tunnel. Run this on the Hermes host so the phone dials Tailscale :9120.
"""

from __future__ import annotations

import base64
import hashlib
import hmac
import json
import os
import queue
import socket
import struct
import threading
from contextlib import contextmanager
import traceback
import time
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse

try:
    from .calls import CallError, CallService, FEATURE as CALLS_FEATURE, RESERVED_IDS as CALLS_RESERVED
    from .calls import default_audit_path as calls_audit_path, default_store_path as calls_store_path
    from .calls import default_push_post, lane_cancel_frame, lane_invite_frame, push_body, validate_push_endpoint
    from .connection_mode import ConnectionMode, default_path as connection_mode_path
    from .drift import self_test
    from .rooms import RoomController, RoomError, RoomEvents, RoomStore
    from .rooms import default_store_path as default_rooms_path
    from .peers import PeerStore, RemoteTurnService, default_peers_path
    from .agents import AgentError, AgentSessions, default_store_path as default_agents_path, default_audit_path as default_agents_audit
    from .fs_explorer import list_dir_tree, read_file_content
    from .git_workspace import commit_git, get_git_branches, get_git_diff, get_git_status, stage_git_file
    from .host_metrics import collect_metrics
    from .media import MediaError, MediaStore
    from .standalone import Operator, OperatorError
    from .pairing import PairingError, PairingStore, default_store_path
    from .terminal_pty import PtySession, execute_quick_command
    from .tickets import ALLOWLIST, PROTOCOL, TICKET_PREFIX, TicketError, TicketStore, parse_subprotocols
except ImportError:  # script/tests on sys.path
    from calls import CallError, CallService, FEATURE as CALLS_FEATURE, RESERVED_IDS as CALLS_RESERVED
    from calls import default_audit_path as calls_audit_path, default_store_path as calls_store_path
    from calls import default_push_post, lane_cancel_frame, lane_invite_frame, push_body, validate_push_endpoint
    from connection_mode import ConnectionMode, default_path as connection_mode_path
    from drift import self_test
    from rooms import RoomController, RoomError, RoomEvents, RoomStore
    from rooms import default_store_path as default_rooms_path
    from peers import PeerStore, RemoteTurnService, default_peers_path
    from agents import AgentError, AgentSessions, list_dirs, default_store_path as default_agents_path, default_audit_path as default_agents_audit
    from fs_explorer import list_dir_tree, read_file_content
    from git_workspace import commit_git, get_git_branches, get_git_diff, get_git_status, stage_git_file
    from host_metrics import collect_metrics
    from media import MediaError, MediaStore
    from standalone import Operator, OperatorError
    from pairing import PairingError, PairingStore, default_store_path
    from terminal_pty import PtySession, execute_quick_command
    from tickets import ALLOWLIST, PROTOCOL, TICKET_PREFIX, TicketError, TicketStore, parse_subprotocols

SERVER_FEATURES = [
    "passive_notification_stream_v1",
    "notification_delivery_ack_v1",
    "passive_transcript_stream_v1",
    "transcript_delivery_ack_v1",
    CALLS_FEATURE,
]

WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

DEFAULT_BIND = os.environ.get("HERMES_COMPANION_BIND", "0.0.0.0:9120")
DEFAULT_UPSTREAM = os.environ.get("HERMES_DASHBOARD", "http://127.0.0.1:9119")


def standalone_enabled() -> bool:
    return os.environ.get("HERMES_COMPANION_STANDALONE", "1").strip().lower() not in ("0", "false", "no")


class UpstreamError(OSError):
    pass


def parse_bind(bind: str) -> tuple[str, int]:
    raw = (bind or DEFAULT_BIND).strip()
    if "://" in raw:
        raw = raw.split("://", 1)[1]
    host, _, port = raw.rpartition(":")
    return (host or "0.0.0.0"), int(port or "9120")


def port_in_use(bind: str = DEFAULT_BIND, timeout: float = 0.4) -> bool:
    """True when something (usually launchd/systemd relay) already owns the bind port."""
    host, port = parse_bind(bind)
    probe = "127.0.0.1" if host in ("0.0.0.0", "", "::") else host
    try:
        with socket.create_connection((probe, port), timeout=timeout):
            return True
    except OSError:
        return False


def parse_upstream(url: str) -> tuple[str, int]:
    parsed = urlparse(url if "://" in url else f"http://{url}")
    return parsed.hostname or "127.0.0.1", parsed.port or 80


def workspace_dir() -> str:
    """Cwd can be gone (deleted WorkingDirectory); never throw from the HTTP path."""
    env = (os.environ.get("HERMES_WORKSPACE") or "").strip()
    if env:
        return env
    try:
        return os.getcwd()
    except OSError:
        return os.path.expanduser("~") or "/"


def _ws_accept(key: str) -> str:
    digest = hashlib.sha1((key + WS_GUID).encode()).digest()
    return base64.b64encode(digest).decode()


def _ws_text(msg: str) -> bytes:
    data = msg.encode()
    n = len(data)
    if n < 126:
        return bytes([0x81, n]) + data
    if n < 65536:
        return bytes([0x81, 126]) + struct.pack("!H", n) + data
    return bytes([0x81, 127]) + struct.pack("!Q", n) + data


def _ws_recv(rfile, wfile=None):
    hdr = rfile.read(2)
    if not hdr or len(hdr) < 2:
        return None
    opcode = hdr[0] & 0x0F
    masked = (hdr[1] & 0x80) != 0
    n = hdr[1] & 0x7F
    if n == 126:
        ext = rfile.read(2)
        if len(ext) < 2:
            return None
        n = struct.unpack("!H", ext)[0]
    elif n == 127:
        ext = rfile.read(8)
        if len(ext) < 8:
            return None
        n = struct.unpack("!Q", ext)[0]
    mask = rfile.read(4) if masked else b""
    data = rfile.read(n) if n else b""
    if masked:
        if len(mask) < 4:
            return None
        data = bytes(b ^ mask[i % 4] for i, b in enumerate(data))
    if opcode == 0x8:
        return None
    if opcode == 0x9 and wfile is not None:
        plen = len(data)
        if plen < 126:
            wfile.write(bytes([0x8A, plen]) + data)
        elif plen < 65536:
            wfile.write(bytes([0x8A, 126]) + struct.pack("!H", plen) + data)
        else:
            wfile.write(bytes([0x8A, 127]) + struct.pack("!Q", plen) + data)
        wfile.flush()
        return ""
    if opcode in (0x1, 0x2, 0x0):
        return data.decode("utf-8", errors="replace")
    return ""


def _keepalive(sock: socket.socket) -> None:
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_KEEPALIVE, 1)
    if hasattr(socket, "TCP_KEEPIDLE"):
        sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_KEEPIDLE, 30)
    if hasattr(socket, "TCP_KEEPINTVL"):
        sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_KEEPINTVL, 10)


def _pipe(src: socket.socket, dst: socket.socket) -> None:
    try:
        while True:
            chunk = src.recv(65536)
            if not chunk:
                break
            dst.sendall(chunk)
    except OSError:
        pass
    # Never SHUT_WR — uvicorn drops the request if the client half-closes.


def probe_upstream(host: str, port: int, timeout: float = 1.5) -> str:
    try:
        sock = socket.create_connection((host, port), timeout=timeout)
        sock.close()
        return "reachable"
    except OSError:
        return "refused"


def _shutdown(sock: socket.socket) -> None:
    """Send FIN now. close() alone is not enough while another thread sits in recv(): the fd
    stays referenced, the peer never sees EOF, and (with OkHttp pooling) its next request on the
    "healthy" connection falls into a dead pipe until its read timeout — a 60s stall per call."""
    try:
        sock.shutdown(socket.SHUT_RDWR)
    except OSError:
        pass


def proxy_tcp(client: socket.socket, already: bytes, upstream_host: str, upstream_port: int) -> None:
    _keepalive(client)
    try:
        up = socket.create_connection((upstream_host, upstream_port), timeout=8)
    except OSError as exc:
        raise UpstreamError(str(exc)) from exc
    _keepalive(up)
    up.settimeout(None)
    try:
        if already:
            up.sendall(already)
        t = threading.Thread(target=_pipe, args=(client, up), daemon=True)
        t.start()
        _pipe(up, client)
        # Upstream finished (we send it Connection: close). Tell the client immediately so it does
        # not reuse this connection; that also unblocks the client→upstream pipe thread.
        _shutdown(client)
        _shutdown(up)
        t.join(timeout=1)
    finally:
        try:
            client.close()
        except OSError:
            pass
        try:
            up.close()
        except OSError:
            pass


class RelayState:
    def __init__(
        self,
        pairing: PairingStore | None = None,
        tickets: TicketStore | None = None,
        operator: Operator | None = None,
        media: MediaStore | None = None,
        rooms: RoomStore | None = None,
        peers: PeerStore | None = None,
        agents: AgentSessions | None = None,
        connection: ConnectionMode | None = None,
        calls: CallService | None = None,
    ):
        self.connection = connection or ConnectionMode()
        self.calls = calls or CallService(calls_store_path(), calls_audit_path())
        # Posts an invitation id to a phone's UnifiedPush endpoint. Replaceable so tests never touch the network.
        self.call_push = default_push_post
        self.routing_lock = threading.RLock()
        self.operator_connections = set()
        self.pairing = pairing or PairingStore()
        # Coding-agent sessions (P23): tmux-backed, per-host tool discovery.
        self.agents = agents or AgentSessions()
        self.tickets = tickets or TicketStore()
        self.operator = operator or Operator()
        self.media = media or MediaStore()
        self.lanes: dict[str, object] = {}
        # Per-device armed / foreground hints from phone status frames.
        self.live_meta: dict[str, dict] = {}
        self.hands_events: list[dict] = []
        self.hands_event_cap = 200
        self.lock = threading.Lock()
        self.lane_write_lock = threading.Lock()
        self.notif_deliveries: dict[tuple[str, str, str], tuple[float, str]] = {}
        self.notif_delivery_ttl = 65 * 60.0  # exceeds the phone maximum 60-minute retry retention
        self.notif_delivery_cap = 4096
        self.seq = 0
        self.pending: dict[str, threading.Event] = {}
        self.results: dict[str, dict] = {}
        # Per-device notification ring (A13.2). Newest last; drop oldest beyond cap.
        self.notif_rings: dict[str, list[dict]] = {}
        self.notif_ring_cap = 100
        self.injected_notif_keys: set[str] = set()
        # Per-device passive on-device transcript ring. Never wakes an agent or injects chat.
        self.transcript_deliveries: dict[tuple[str, str, str], tuple[float, str]] = {}
        self.transcript_delivery_ttl = 73 * 3600.0
        self.transcript_delivery_cap = 4096
        self.transcript_rings: dict[str, list[dict]] = {}
        self.transcript_ring_cap = 200
        # Agent rooms (P21). Upstream is bound in make_server; unavailable in standalone mode.
        self.rooms = rooms or RoomStore()
        self.room_events = RoomEvents()
        self.peers = peers or PeerStore()
        self.room_controller = RoomController(
            self.rooms,
            self.room_events,
            available=lambda: not self.is_standalone(),
            token_provider=self._dashboard_token,
            peers=self.peers,
            wake=self._publish_wake,
        )
        # Serving side of cross-host rooms: run one turn for a local profile on behalf of a peer.
        self.remote_turns = RemoteTurnService(
            upstream=self.room_controller.upstream,
            ws_factory=self.room_controller.ws_factory,
            token_provider=self._dashboard_token,
            available=lambda: not self.is_standalone(),
            chatq=self.room_controller.chatq,
        )
        self._dashboard_token_cache: str | None = None

    def is_standalone(self) -> bool:
        return self.connection.mode == "standalone"

    @contextmanager
    def routing_connection(self, sock, websocket: bool):
        with self.routing_lock:
            if websocket:
                self.operator_connections.add(sock)
            standalone = self.is_standalone()
        try:
            yield standalone
        finally:
            if websocket:
                with self.routing_lock:
                    self.operator_connections.discard(sock)

    def set_connection_mode(self, mode: str, expected: str) -> dict:
        if mode not in ("proxy", "standalone") or expected not in ("proxy", "standalone"):
            raise OperatorError("Choose native Hermes or standalone", 400)
        with self.routing_lock:
            if self.connection.mode == mode:
                return {"ok": True, "mode": mode}
            if self.connection.mode != expected:
                raise OperatorError("Connection mode changed on another device. Refresh and try again.", 409)
        if mode == "proxy":
            host, port = self.room_controller.upstream
            self._dashboard_token_cache = None
            ws = self.room_controller.ws_factory(host, port, "default")
            try:
                hello = ws.connect(token=self._dashboard_token())
                if hello.get("instance_id") == "companion-standalone":
                    raise ValueError("Standalone upstream")
                roster = ws.request("profiles.list", {"profile": "default"}, timeout=5)
                if not isinstance(roster.get("profiles"), list):
                    raise ValueError("Missing native roster")
            except Exception:
                raise OperatorError("Native Hermes could not be verified at the host's configured dashboard. Start or connect the native backend, then retry. The previous mode was kept.", 409) from None
            finally:
                ws.close()
        with self.routing_lock:
            if self.connection.mode != expected:
                raise OperatorError("Connection mode changed on another device. Refresh and try again.", 409)
            self.connection.save(mode)
            connections = list(self.operator_connections)
            self.operator_connections.clear()
        # Reconnect operator chats to the new backend. Device control lanes stay live.
        for sock in connections:
            _shutdown(sock)
        return {"ok": True, "mode": mode}

    def _publish_wake(self, room, kind: str, payload: dict) -> None:
        """Room wake (A22.5): POST a small JSON ping to every paired phone's ntfy topic.
        Only called when no phone is watching the room. Never carries transcript text."""
        topics = sorted({d.wake_topic for d in self.pairing.devices.values() if d.wake_topic})
        if not topics:
            return
        first = room.participants[0] if room.participants else ""
        profile = first.split("@", 1)[0]
        body = json.dumps({
            "type": kind, "room_id": room.id, "session_id": room.id, "profile": profile,
            "title": room.title[:80], **{k: v for k, v in payload.items() if isinstance(v, (str, int, float, bool))},
        }).encode()

        def _post(url: str) -> None:
            import urllib.request
            try:
                req = urllib.request.Request(url, data=body, method="POST",
                                             headers={"Content-Type": "application/json", "Title": f"room {room.title[:40]}",
                                                      "Tags": "speech_balloon", "Priority": "3"})
                urllib.request.urlopen(req, timeout=6).read()
            except Exception as exc:
                print(f"companion relay wake publish failed {url}: {exc}", flush=True)

        for t in topics:
            threading.Thread(target=_post, args=(t,), name="room-wake", daemon=True).start()

    def _dashboard_token(self) -> str | None:
        """Loopback dashboards inject an ephemeral token into the SPA; adopt it for upstream ws."""
        if self._dashboard_token_cache:
            return self._dashboard_token_cache
        host, port = self.room_controller.upstream
        try:
            import re
            import urllib.request

            with urllib.request.urlopen(f"http://{host}:{port}/", timeout=3) as resp:
                html = resp.read(200_000).decode("utf-8", errors="replace")
            m = re.search(r'__HERMES_SESSION_TOKEN__\s*=\s*"([^"]+)"', html)
            self._dashboard_token_cache = m.group(1) if m else None
        except Exception:
            self._dashboard_token_cache = None
        return self._dashboard_token_cache

    def send_lane_frame(self, device_id: str, frame: dict) -> bool:
        """Write one host-to-phone frame on the device lane. False when the lane is down."""
        with self.lock:
            wfile = self.lanes.get(device_id)
        if wfile is None:
            return False
        try:
            with self.lane_write_lock:
                wfile.write(_ws_text(json.dumps(frame)))
                wfile.flush()
        except OSError:
            return False
        return True

    def send_command(self, device_id: str, action: str, arguments: dict | None = None) -> str:
        event = threading.Event()
        with self.lock:
            wfile = self.lanes.get(device_id)
            self.seq += 1
            command_id = f"c{self.seq}"
            if wfile is None:
                raise TicketError("lane_down")
            self.pending[command_id] = event
        frame = {
            "type": "mobile.controller.command",
            "command_id": command_id,
            "action": action,
            "arguments": arguments or {},
            "device_id": device_id,
        }
        try:
            with self.lane_write_lock:
                wfile.write(_ws_text(json.dumps(frame)))
                wfile.flush()
        except OSError as exc:
            with self.lock:
                self.pending.pop(command_id, None)
            raise TicketError("lane_down") from exc
        return command_id

    def wait_result(self, command_id: str, timeout: float = 20.0) -> dict:
        with self.lock:
            event = self.pending.get(command_id)
        if event is None:
            raise TicketError("unknown_command")
        if not event.wait(timeout):
            with self.lock:
                self.pending.pop(command_id, None)
            raise TicketError("timeout")
        with self.lock:
            self.pending.pop(command_id, None)
            return self.results.pop(command_id, {"ok": False, "error": {"code": "missing_result"}})

    def _apply_live_meta(self, device_id: str, fields: dict) -> None:
        """Merge phone status / arm-disarm hints into live_meta + pairing last_seen."""
        if not device_id or not isinstance(fields, dict):
            return
        now = None
        try:
            now = float(self.pairing.now())
        except Exception:
            now = None
        with self.lock:
            meta = self.live_meta.setdefault(device_id, {})
            if "armed" in fields:
                meta["armed"] = fields["armed"] is True
                if fields["armed"] is True:
                    meta.pop("local_approval_required", None)
            if fields.get("local_approval_required") is True or fields.get("privacy_active") is True:
                meta["armed"] = False
            if "screen_control_available" in fields:
                meta["screen_control_available"] = fields["screen_control_available"] is True
            elif "a11y_bound" in fields:
                meta.pop("screen_control_available", None)
            if "local_approval_required" in fields:
                meta["local_approval_required"] = fields["local_approval_required"] is True
            if "foreground_app" in fields:
                meta["foreground_app"] = str(fields.get("foreground_app") or "")
            app = fields.get("app")
            if isinstance(app, str) and app and "foreground_app" not in fields:
                meta["foreground_app"] = app
            if "a11y_bound" in fields:
                meta["a11y_bound"] = bool(fields["a11y_bound"])
            if "overlay" in fields:
                meta["overlay"] = bool(fields["overlay"])
            if "privacy_active" in fields:
                meta["privacy_active"] = bool(fields["privacy_active"])
            if "notifications_stream" in fields:
                meta["notifications_stream"] = bool(fields["notifications_stream"])
            if "notifications_listener_bound" in fields:
                meta["notifications_listener_bound"] = bool(fields["notifications_listener_bound"])
            if now is not None:
                meta["last_seen"] = now
        # Pairing store last_seen feeds GET /companion/device/lanes for offline-ish age.
        try:
            self.pairing.note_seen(device_id, persist=False)
        except Exception:
            pass


    def push_notification(self, device_id: str, event: dict) -> str:
        if not device_id or not isinstance(event, dict):
            return "invalid_event"
        with self.lock:
            if self.live_meta.get(device_id, {}).get("privacy_active"):
                return "privacy_active"
        notification = event.get("notification")
        notification = notification if isinstance(notification, dict) else {}
        # An explicitly versioned phone consent contract. Malformed values never fall
        # through to legacy wake behavior (bool is deliberately not truthiness).
        if "passive" in notification and type(notification["passive"]) is not bool:
            return "invalid_event"
        passive = notification.get("passive") is True
        delivery_key = None
        fingerprint = None
        if passive:
            try:
                delivery_id = str(uuid.UUID(notification.get("delivery_id", "")))
            except (ValueError, TypeError, AttributeError):
                return "invalid_event"
            delivery_key = (device_id, str(event.get("profile") or ""), delivery_id)
            mode = notification.get("content_mode", "metadata")
            if mode not in ("metadata", "title", "full"):
                return "invalid_event"
            notification = dict(notification)
            notification["content_mode"] = mode
            if mode != "full":
                notification["text"] = ""
            if mode == "metadata":
                notification["title"] = ""
            notification["delivery_id"] = delivery_id
            event = dict(event, notification=notification, content_trust="untrusted")
            fingerprint = hashlib.sha256(json.dumps(event, sort_keys=True, separators=(",", ":")).encode()).hexdigest()
        # Per-app policy decides both whether this reaches the ring and whether it wakes
        # anyone. `off` drops it here rather than after the fact, so a muted app never
        # shows up in mobile_notifications either.
        mode = None
        try:
            try:
                from . import notif_policy
            except ImportError:
                import notif_policy
            notif = event.get("notification") if isinstance(event.get("notification"), dict) else {}
            package = str(notif.get("package") or event.get("package") or "")
            profile = str(event.get("profile") or "")
            device = self.pairing.devices.get(device_id)
            phone_off = tuple(getattr(device, "extra_protected", ()) or ())
            mode = notif_policy.effective_mode(package, profile=profile, phone_off=phone_off)
            if not notif_policy.should_ring(mode):
                return "policy_blocked"
        except Exception:
            mode = None
        with self.lock:
            # Repeat under the commit lock: a secure-entry status can race decoding
            # or policy evaluation above. Never append or wake while shielded.
            if self.live_meta.get(device_id, {}).get("privacy_active"):
                return "privacy_active"
            if delivery_key is not None:
                now = time.monotonic()
                self.notif_deliveries = {k: v for k, v in self.notif_deliveries.items() if v[0] > now}
                prior = self.notif_deliveries.get(delivery_key)
                if prior is not None:
                    return "duplicate" if prior[1] == fingerprint else "delivery_id_conflict"
                if len(self.notif_deliveries) >= self.notif_delivery_cap:
                    return "dedupe_capacity"
                self.notif_deliveries[delivery_key] = (now + self.notif_delivery_ttl, fingerprint)
            ring = self.notif_rings.setdefault(device_id, [])
            # Retries of an identical passive event do not grow the ring or cause effects.
            # Updates with changed text/category/timestamp remain separate events.
            if passive and event in ring:
                return "duplicate"
            ring.append(event)
            overflow = len(ring) - self.notif_ring_cap
            if overflow > 0:
                del ring[0:overflow]
            meta = self.live_meta.setdefault(device_id, {})
            meta["notifications_stream"] = True
            meta["last_notification_ts"] = event.get("ts_ms") or event.get("ts")
        # Wake the sink profile so the agent sees shade events without a human ping.
        # Never auto-calls mobile_notifications_inject (agent decides).
        try:
            try:
                from .agent_wake import maybe_wake_for_notification
            except ImportError:
                from agent_wake import maybe_wake_for_notification
            # `silent` means ring-only: the agent can read it, but nothing is woken.
            if not passive and (mode is None or mode == "respond"):
                maybe_wake_for_notification(event)
        except Exception:
            pass
        return "accepted"

    def list_notifications(
        self,
        device_id: str | None = None,
        limit: int = 50,
        since_ms: int | None = None,
        profile: str | None = None,
    ) -> list[dict]:
        limit = max(1, min(int(limit or 50), 100))
        profile_filter = (profile or "").strip() or None
        with self.lock:
            if device_id:
                rows = [] if self.live_meta.get(device_id, {}).get("privacy_active") else list(self.notif_rings.get(device_id, []))
            else:
                rows = []
                for did, ring in self.notif_rings.items():
                    if self.live_meta.get(did, {}).get("privacy_active"):
                        continue
                    for row in ring:
                        item = dict(row)
                        item.setdefault("device_id", did)
                        rows.append(item)
                rows.sort(key=lambda r: int(r.get("ts_ms") or 0))
        if profile_filter:
            rows = [r for r in rows if str(r.get("profile") or "") == profile_filter]
        if since_ms is not None:
            try:
                since = int(since_ms)
            except (TypeError, ValueError):
                since = 0
            rows = [r for r in rows if int(r.get("ts_ms") or 0) > since]
        return rows[-limit:]

    def push_transcript(self, device_id: str, event: dict) -> str:
        if not device_id or not isinstance(event, dict):
            return "invalid_event"
        with self.lock:
            if self.live_meta.get(device_id, {}).get("privacy_active"):
                return "privacy_active"
        tr = event.get("transcript")
        tr = tr if isinstance(tr, dict) else {}
        if type(tr.get("passive")) is not bool or tr.get("passive") is not True:
            return "invalid_event"
        try:
            delivery_id = str(uuid.UUID(str(tr.get("delivery_id") or "")))
        except (ValueError, TypeError, AttributeError):
            return "invalid_event"
        detail_level = str(tr.get("detail_level") or "metadata_only")
        if detail_level not in ("metadata_only", "full_transcript"):
            return "invalid_event"
        tr_clean = dict(tr)
        tr_clean["delivery_id"] = delivery_id
        tr_clean["detail_level"] = detail_level
        if detail_level != "full_transcript":
            tr_clean["text"] = ""
            tr_clean["segments"] = []
        clean_event = dict(event, transcript=tr_clean, content_trust="untrusted")
        delivery_key = (device_id, str(event.get("profile") or ""), delivery_id)
        fingerprint = hashlib.sha256(
            json.dumps(clean_event, sort_keys=True, separators=(",", ":")).encode()
        ).hexdigest()
        with self.lock:
            if self.live_meta.get(device_id, {}).get("privacy_active"):
                return "privacy_active"
            now = time.monotonic()
            self.transcript_deliveries = {k: v for k, v in self.transcript_deliveries.items() if v[0] > now}
            prior = self.transcript_deliveries.get(delivery_key)
            if prior is not None:
                return "duplicate" if prior[1] == fingerprint else "delivery_id_conflict"
            if len(self.transcript_deliveries) >= self.transcript_delivery_cap:
                return "dedupe_capacity"
            self.transcript_deliveries[delivery_key] = (now + self.transcript_delivery_ttl, fingerprint)
            ring = self.transcript_rings.setdefault(device_id, [])
            if clean_event in ring:
                return "duplicate"
            ring.append(clean_event)
            overflow = len(ring) - self.transcript_ring_cap
            if overflow > 0:
                del ring[0:overflow]
            meta = self.live_meta.setdefault(device_id, {})
            meta["transcripts_stream"] = True
            meta["last_transcript_ts"] = clean_event.get("ts_ms") or clean_event.get("ts")
        return "accepted"

    def list_transcripts(
        self,
        device_id: str | None = None,
        limit: int = 50,
        since_ms: int | None = None,
        profile: str | None = None,
        source: str | None = None,
    ) -> list[dict]:
        limit = max(1, min(int(limit or 50), 200))
        profile_filter = (profile or "").strip() or None
        source_filter = (source or "").strip() or None
        with self.lock:
            if device_id:
                rows = [] if self.live_meta.get(device_id, {}).get("privacy_active") else list(self.transcript_rings.get(device_id, []))
            else:
                rows = []
                for did, ring in self.transcript_rings.items():
                    if self.live_meta.get(did, {}).get("privacy_active"):
                        continue
                    for row in ring:
                        item = dict(row)
                        item.setdefault("device_id", did)
                        rows.append(item)
                rows.sort(key=lambda r: int(r.get("ts_ms") or 0))
        if profile_filter:
            rows = [r for r in rows if str(r.get("profile") or "") == profile_filter]
        if source_filter:
            rows = [r for r in rows if str((r.get("transcript") or {}).get("source") or "") == source_filter]
        if since_ms is not None:
            try:
                since = int(since_ms)
            except (TypeError, ValueError):
                since = 0
            rows = [r for r in rows if int(r.get("ts_ms") or 0) > since]
        return rows[-limit:]

    def search_transcripts(
        self,
        query: str,
        device_id: str | None = None,
        limit: int = 20,
        since_ms: int | None = None,
        profile: str | None = None,
        source: str | None = None,
    ) -> list[dict]:
        q = (query or "").strip().lower()
        if not q:
            return []
        rows = self.list_transcripts(device_id=device_id, limit=200, since_ms=since_ms, profile=profile, source=source)
        matches = []
        for row in reversed(rows):
            tr = row.get("transcript") or {}
            hay_parts = [str(tr.get("text") or "")]
            call_meta = tr.get("call_meta") or {}
            if isinstance(call_meta, dict):
                hay_parts.append(str(call_meta.get("contact_name") or ""))
            for seg in tr.get("segments") or []:
                if isinstance(seg, dict):
                    hay_parts.extend([str(seg.get("text") or ""), str(seg.get("translated_text") or ""), str(seg.get("speaker") or "")])
            if q in " ".join(hay_parts).lower():
                matches.append(row)
                if len(matches) >= max(1, min(int(limit or 20), 50)):
                    break
        return matches

    def mark_injected(self, key: str) -> bool:
        if not key:
            return False
        with self.lock:
            if key in self.injected_notif_keys:
                return False
            self.injected_notif_keys.add(key)
            if len(self.injected_notif_keys) > 500:
                # Drop arbitrary old keys — set has no order; rebuild from recent rings.
                recent = set()
                for ring in self.notif_rings.values():
                    for row in ring[-50:]:
                        k = (row.get("notification") or {}).get("key") if isinstance(row.get("notification"), dict) else row.get("key")
                        if k:
                            recent.add(str(k))
                self.injected_notif_keys = recent | {key}
            return True

    def on_frame(self, raw: str, device_id: str | None = None) -> dict | None:
        if not raw:
            return
        try:
            payload = json.loads(raw)
        except json.JSONDecodeError:
            return
        if not isinstance(payload, dict):
            return
        kind = payload.get("type")
        lane_id = str(device_id or payload.get("device_id") or "")
        if kind == "mobile.controller.status":
            if lane_id:
                self._apply_live_meta(lane_id, payload)
            return
        if kind == "mobile.controller.event":
            if lane_id and str(payload.get("event") or "") == "notification":
                notif = payload.get("notification") if isinstance(payload.get("notification"), dict) else {}
                try:
                    ts_ms = int(payload.get("ts_ms") or 0)
                except (ValueError, TypeError, OverflowError):
                    return
                row = {
                    "device_id": lane_id,
                    "profile": str(payload.get("profile") or ""),
                    "ts_ms": ts_ms,
                    "event": "notification",
                    "notification": {
                        "key": str(notif.get("key") or "")[:128],
                        "package": str(notif.get("package") or "")[:256],
                        "title": str(notif.get("title") or "")[:240],
                        "text": str(notif.get("text") or "")[:480],
                        "category": str(notif.get("category") or "")[:64],
                        "ongoing": bool(notif.get("ongoing")),
                        "clearable": bool(notif.get("clearable", True)),
                    },
                }
                if "passive" in notif:
                    row["notification"]["passive"] = notif["passive"]
                    row["notification"]["content_mode"] = notif.get("content_mode", "metadata")
                    row["notification"]["delivery_id"] = notif.get("delivery_id", "")
                result = self.push_notification(lane_id, row)
                if notif.get("passive") is True:
                    try:
                        delivery_id = str(uuid.UUID(notif.get("delivery_id", "")))
                    except (ValueError, TypeError, AttributeError):
                        return
                    ack = {"type": "mobile.controller.event.ack", "delivery_id": delivery_id,
                           "accepted": result in ("accepted", "duplicate")}
                    if not ack["accepted"]:
                        ack["code"] = result
                    return ack
            elif lane_id and str(payload.get("event") or "") == "transcript":
                tr = payload.get("transcript") if isinstance(payload.get("transcript"), dict) else {}
                try:
                    ts_ms = int(payload.get("ts_ms") or 0)
                except (ValueError, TypeError, OverflowError):
                    return
                row = {
                    "device_id": lane_id,
                    "profile": str(payload.get("profile") or ""),
                    "ts_ms": ts_ms,
                    "event": "transcript",
                    "transcript": dict(tr),
                }
                result = self.push_transcript(lane_id, row)
                if tr.get("passive") is True:
                    try:
                        delivery_id = str(uuid.UUID(str(tr.get("delivery_id") or "")))
                    except (ValueError, TypeError, AttributeError):
                        return
                    ack = {
                        "type": "mobile.controller.event.ack",
                        "delivery_id": delivery_id,
                        "accepted": result in ("accepted", "duplicate"),
                    }
                    if not ack["accepted"]:
                        ack["code"] = result
                    return ack
            return
        if kind != "mobile.controller.result":
            return
        command_id = str(payload.get("command_id") or "")
        if not command_id:
            return
        # Arm/disarm (and status-bearing) results must refresh lanes JSON immediately.
        result = payload.get("result") if isinstance(payload.get("result"), dict) else {}
        if lane_id and isinstance(result, dict) and (
            "armed" in result or "foreground_app" in result or "app" in result
            or "a11y_bound" in result or "overlay" in result or "privacy_active" in result
            or "screen_control_available" in result or "local_approval_required" in result
        ):
            self._apply_live_meta(lane_id, result)
        with self.lock:
            self.results[command_id] = payload
            event = self.pending.get(command_id)
        if event is not None:
            event.set()


class CompanionHandler(BaseHTTPRequestHandler):
    server_version = "hermes-companion-relay/0.1"
    state: RelayState
    upstream: tuple[str, int]

    def log_message(self, format, *args):
        del format, args

    def do_GET(self):
        self._dispatch()

    def do_POST(self):
        self._dispatch()

    def do_PUT(self):
        self._dispatch()

    def do_DELETE(self):
        self._dispatch()

    def do_PATCH(self):
        self._dispatch()

    def do_OPTIONS(self):
        self._dispatch()

    DEBUG = os.environ.get("HERMES_COMPANION_DEBUG", "") not in ("", "0")

    def _dispatch(self):
        parsed = urlparse(self.path)
        path = parsed.path
        if self.DEBUG:
            import time as _t
            _started = _t.monotonic()
            print(f"relay> {self.command} {self.path} {self.request_version} from {self.client_address[0]} "
                  f"conn={self.headers.get('Connection')} upgrade={self.headers.get('Upgrade')}", flush=True)
            try:
                return self._dispatch_inner(path, parsed)
            finally:
                print(f"relay< {self.command} {self.path} {_t.monotonic() - _started:.2f}s", flush=True)
        return self._dispatch_inner(path, parsed)

    def _dispatch_inner(self, path: str, parsed):
        if path.startswith("/companion/"):
            self._companion(path)
            return
        websocket = (self.headers.get("Upgrade") or "").lower() == "websocket"
        with self.state.routing_connection(self.connection, websocket) as standalone:
            if standalone:
                if not self._standalone(parsed):
                    self._json({"error": "not_found", "path": parsed.path}, 404)
                return
            self._proxy()

    def _json(self, payload: dict, status: int = 200):
        body = json.dumps(payload).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def _relay_failed(self, path: str):
        print(f"companion relay_failed {self.command} {path} from {self.client_address[0]}", flush=True)
        traceback.print_exc()
        try:
            return self._json({"error": "relay_failed"}, 500)
        except Exception:
            return None

    def _read_json(self) -> dict:
        length = int(self.headers.get("Content-Length") or 0)
        raw = self.rfile.read(length) if length else b"{}"
        if not raw:
            return {}
        return json.loads(raw.decode() or "{}")

    def _read_body(self) -> bytes:
        length = int(self.headers.get("Content-Length") or 0)
        return self.rfile.read(length) if length else b""

    def _health(self):
        host, port = self.upstream
        upstream = "unused" if self.state.is_standalone() else probe_upstream(host, port)
        if self.state.is_standalone():
            payload = self.state.operator.health()
            payload["upstream"] = probe_upstream(host, port)
            payload["mode"] = "standalone"
        else:
            drift = self_test()
            payload = {
                "relay": "ok",
                "mode": "proxy",
                "upstream": upstream,
                "hermes_version": drift.get("hermes_version") or "",
                "profiles_dir": drift.get("profiles_dir") or "",
                "drift": "proxy",
                "warnings": [],
            }
        payload["connection_settings"] = True
        payload["mode_source"] = self.state.connection.source
        payload["server_features"] = list(SERVER_FEATURES)
        payload["upstream_url"] = f"http://{host}:{port}"
        ctl_mode = self.state.room_controller.mode()
        if self.state.is_standalone():
            payload["rooms"] = "ok_text_only" if ctl_mode == "ok_text_only" else "unavailable_standalone"
        else:
            payload["rooms"] = "ok" if upstream == "reachable" else ("ok_text_only" if self.state.room_controller.chatq.available() else "upstream_down")
        payload["calls"] = "ok" if self.state.calls.enabled else "disabled"
        payload["peers"] = [pr["name"] for pr in self.state.peers.public()["peers"]]
        try:
            payload["agents"] = self.state.agents.health()
        except Exception:
            payload["agents"] = {"tmux": False, "tools": [], "live": 0}
        return self._json(payload)

    def _media_put(self):
        body = self._read_json()
        raw = body.get("data") or body.get("content") or ""
        try:
            blob = base64.b64decode(raw) if isinstance(raw, str) else b""
        except Exception as exc:
            raise MediaError("bad_base64") from exc
        rec = self.state.media.put(blob, str(body.get("filename") or "file"), str(body.get("mime") or body.get("content_type") or ""))
        return self._json(rec, 201)

    def _media_get(self, media_id: str):
        found = self.state.media.get(media_id)
        if found is None:
            return self._json({"error": "not_found"}, 404)
        data, meta = found
        self.send_response(200)
        self.send_header("Content-Type", str(meta.get("mime") or "application/octet-stream"))
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Cache-Control", "private, max-age=86400")
        self.end_headers()
        self.wfile.write(data)

    def _standalone(self, parsed) -> bool:
        path = parsed.path
        query = parse_qs(parsed.query)
        if path.startswith("/api/ws") and (self.headers.get("Upgrade") or "").lower() == "websocket":
            self._operator_ws(query)
            return True
        if path.startswith("/api/sessions/") and path.endswith("/chat/stream") and self.command == "POST":
            self._operator_stream(path, query)
            return True
        if path == "/api/chat/image-upload" and self.command == "POST":
            try:
                self._media_put()
            except MediaError as extra:
                self._json({"error": extra.code}, extra.status)
            return True
        raw = self._read_body()
        try:
            body = json.loads(raw.decode() or "{}") if raw else {}
        except json.JSONDecodeError:
            body = {}
        headers = {k: self.headers.get(k) for k in ("Authorization", "Cookie", "X-Hermes-Session-Token") if self.headers.get(k)}
        try:
            handled = self.state.operator.handle_rest(self.command, path, query, headers, body if isinstance(body, dict) else {})
        except OperatorError as extra:
            self._json({"error": extra.error}, extra.status)
            return True
        if handled is None:
            return False
        status, ctype, payload = handled
        extra_headers = {}
        if path == "/auth/password-login" and status == 200:
            extra_headers["Set-Cookie"] = "hermes_session=standalone; Path=/"
        self.send_response(status)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(payload)))
        for key, value in extra_headers.items():
            self.send_header(key, value)
        self.end_headers()
        self.wfile.write(payload)
        return True

    def _operator_stream(self, path: str, query: dict):
        sid = path.split("/")[3]
        profile = (query.get("profile") or [None])[0] or ""
        body = self._read_json()
        text = str(body.get("input") or body.get("text") or "")
        parts = body.get("parts") if isinstance(body.get("parts"), list) else None
        try:
            submitted = self.state.operator.submit(sid, profile, text, str(body.get("model") or ""), parts)
        except OperatorError as extra:
            return self._json({"error": extra.error}, extra.status)
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.send_header("Cache-Control", "no-cache")
        self.end_headers()

        def ev(event, data):
            frame = f"event: {event}\ndata: {json.dumps(data)}\n\n".encode()
            self.wfile.write(frame)
            self.wfile.flush()

        reply = submitted.get("reply") or ""
        for i in range(0, max(len(reply), 1), 48):
            ev("assistant.delta", {"text": reply[i : i + 48]})
        ev("run.completed", {"ok": True})
        return None

    def _operator_ws(self, query: dict):
        if self.state.operator.auth_required():
            ticket = (query.get("ticket") or [None])[0]
            if (query.get("token") or [None])[0]:
                return self._json({"error": "gated_no_token"}, 401)
            if not self.state.operator.consume_ticket(ticket or ""):
                return self._json({"error": "bad_ticket"}, 401)
        key = self.headers.get("Sec-WebSocket-Key", "")
        if not key:
            return self._json({"error": "missing_ws_key"}, 400)
        profile = (query.get("profile") or [None])[0]
        self.send_response(101, "Switching Protocols")
        self.send_header("Upgrade", "websocket")
        self.send_header("Connection", "Upgrade")
        self.send_header("Sec-WebSocket-Accept", _ws_accept(key))
        self.end_headers()
        ready = {
            "jsonrpc": "2.0",
            "method": "event",
            "params": {
                "type": "gateway.ready",
                "payload": {
                    "change_events": True,
                    "heartbeat": True,
                    "instance_id": "companion-standalone",
                    "profile": profile or "default",
                },
            },
        }
        self.wfile.write(_ws_text(json.dumps(ready)))
        self.wfile.flush()
        while True:
            raw = _ws_recv(self.rfile, self.wfile)
            if raw is None:
                break
            for line in raw.splitlines():
                line = line.strip()
                if not line:
                    continue
                try:
                    req = json.loads(line)
                except json.JSONDecodeError:
                    continue
                rid = req.get("id")
                method = req.get("method") or ""
                params = req.get("params") if isinstance(req.get("params"), dict) else {}
                try:
                    result, events = self.state.operator.rpc(method, params, profile)
                except OperatorError as extra:
                    if rid is None:
                        continue
                    err = {"jsonrpc": "2.0", "id": rid, "error": {"code": extra.status, "message": extra.error}}
                    self.wfile.write(_ws_text(json.dumps(err)))
                    self.wfile.flush()
                    continue
                for event in events:
                    self.wfile.write(_ws_text(json.dumps(event)))
                    self.wfile.flush()
                if rid is None:
                    continue
                self.wfile.write(_ws_text(json.dumps({"jsonrpc": "2.0", "id": rid, "result": result})))
                self.wfile.flush()
        self.close_connection = True
        return None

    # Paths a not-yet-paired phone (or anyone) may hit: preflight, pairing handshake, register
    # (validates the credential in its body), ticket-gated device ws, media fetch for transcripts.
    OPEN_COMPANION_PATHS = ("/companion/health", "/companion/device/pair", "/companion/device/register",
                            "/companion/device/ws", "/companion/media/")

    def _is_loopback(self) -> bool:
        host = (self.client_address[0] if self.client_address else "") or ""
        return host in ("127.0.0.1", "::1", "::ffff:127.0.0.1")

    def _operator_ok(self) -> bool:
        """Standalone with no basic-auth (typical Tailscale) or a valid operator session."""
        if not self.state.is_standalone():
            return False
        op = getattr(self.state, "operator", None)
        if op is None:
            return False
        headers = {}
        for key in ("Authorization", "Cookie", "X-Hermes-Session-Token"):
            value = self.headers.get(key)
            if value:
                headers[key] = value
        query = parse_qs(urlparse(self.path).query)
        try:
            return bool(op.check_token(headers, query))
        except Exception:
            return False

    def _companion_authorized(self, path: str) -> bool:
        """Loopback (CLI, in-process agent) or a paired device presenting its credential."""
        if path.startswith(self.OPEN_COMPANION_PATHS) and not path.endswith("/approve"):
            return True
        if self._is_loopback():
            return True
        if path in ("/companion/host/metrics", "/companion/host/status") and self._operator_ok():
            return True
        header = self.headers.get("Authorization") or ""
        if path == "/companion/hands/event":
            secret = (os.environ.get("HERMES_HANDS_WEBHOOK_SECRET") or "").strip()
            if secret and header == f"Bearer {secret}":
                return True
        if path.startswith("/companion/peers/turn"):
            # Relay-to-relay: only a granted peer credential may ask this host for a turn.
            return self.state.peers.authorized(header) is not None
        scheme, _, value = header.partition(" ")
        if scheme.lower() != "companion" or ":" not in value:
            return False
        device_id, _, credential = value.strip().partition(":")
        device = self.state.pairing.devices.get(device_id)
        return device is not None and bool(credential) and device.credential == credential

    def _companion(self, path: str):
        if not self._companion_authorized(path):
            scheme = (self.headers.get("Authorization") or "").split(" ", 1)[0] or "none"
            print(f"companion relay 401 {self.command} {path} from {self.client_address[0]} auth={scheme}", flush=True)
            return self._json({"error": "unauthorized", "hint": "pair this phone or call from the host"}, 401)
        if path == "/companion/connection/mode" and self.command == "POST":
            try:
                body = self._read_json()
                return self._json(self.state.set_connection_mode(body.get("mode"), body.get("expected_mode")))
            except OperatorError as extra:
                return self._json({"error": "connection_mode", "message": extra.error}, extra.status)
            except (ValueError, TypeError):
                return self._json({"error": "invalid_connection_mode"}, 400)
            except Exception:
                return self._relay_failed(path)
        if path.startswith("/companion/rooms"):
            try:
                return self._rooms(path)
            except RoomError as extra:
                return self._json({"error": extra.code, "message": extra.message}, extra.status)
            except Exception:
                return self._relay_failed(path)
        if path.startswith("/companion/peers"):
            try:
                return self._peers(path)
            except RoomError as extra:
                return self._json({"error": extra.code, "message": extra.message}, extra.status)
            except Exception:
                return self._relay_failed(path)
        if path.startswith("/companion/calls"):
            try:
                return self._calls(path)
            except CallError as extra:
                return self._json(extra.payload(), extra.status)
            except (ValueError, TypeError):
                return self._json({"ok": False, "error": "invalid_args", "message": "bad request body"}, 400)
            except Exception:
                return self._relay_failed(path)
        if path.startswith("/companion/agents"):
            try:
                return self._agents(path)
            except AgentError as extra:
                return self._json({"error": extra.code, "message": extra.message}, extra.status)
            except Exception:
                return self._relay_failed(path)
        try:
            if path == "/companion/device/pair" and self.command == "POST":
                body = self._read_json()
                code_req = str(body.get("code") or "").strip()
                profile = str(body.get("profile") or "default")
                if code_req:
                    code = self.state.pairing.offer(code_req, profile)
                else:
                    code = self.state.pairing.issue(profile)
                return self._json({"code": code, "status": "pending"})
            if path.startswith("/companion/device/pair/") and path.endswith("/approve") and self.command == "POST":
                code = path.rstrip("/").rsplit("/", 2)[-2]
                device = self.state.pairing.approve(code)
                return self._json({"device_id": device.device_id, "status": "approved", "profile": device.profile})
            if path.startswith("/companion/device/pair/") and self.command == "GET":
                code = path.rsplit("/", 1)[-1]
                return self._json(self.state.pairing.status(code))
            if path == "/companion/device/register" and self.command == "POST":
                body = self._read_json()
                device_id = str(body.get("device_id") or "")
                credential = str(body.get("credential") or "")
                profile = str(body.get("profile") or "")
                device = self.state.pairing.devices.get(device_id)
                if device is None or device.credential != credential:
                    return self._json({"error": "unauthorized"}, 401)
                extras = body.get("protected_packages")
                if not isinstance(extras, list):
                    extras = body.get("extra_protected")
                if not isinstance(extras, list):
                    extras = None
                try:
                    self.state.pairing.touch(
                        device_id,
                        name=body.get("device_name") or body.get("name"),
                        model=body.get("model"),
                        manufacturer=body.get("manufacturer"),
                        os_version=body.get("os_version"),
                        extra_protected=extras,
                        wake_topic=body.get("wake_topic") if isinstance(body.get("wake_topic"), str) else None,
                    )
                except PairingError:
                    pass
                caps = [c for c in (body.get("capabilities") or []) if c in ALLOWLIST]
                issued = self.state.tickets.mint(device_id, profile or device.profile, caps)
                return self._json({"ticket": issued.ticket, "device_id": device_id, "ttl_ms": 30_000})
            if path == "/companion/device/revoke" and self.command == "POST":
                body = self._read_json()
                self.state.pairing.revoke(str(body.get("device_id") or ""))
                self.state.calls.forget_device(str(body.get("device_id") or ""))
                # A revoked phone must not leave coding-agent sessions running (A23.5).
                try:
                    self.state.agents.kill_all("device revoked")
                except Exception:
                    pass
                return self._json({"ok": True})
            if path == "/companion/device/default" and self.command == "POST":
                body = self._read_json()
                hint = str(body.get("device_id") or body.get("device") or "")
                device = self.state.pairing.set_default(hint)
                return self._json({"ok": True, "device_id": device.device_id, "name": self.state.pairing.display_name(device)})
            if path == "/companion/device/rename" and self.command == "POST":
                body = self._read_json()
                device = self.state.pairing.rename(
                    str(body.get("device_id") or ""),
                    str(body.get("name") or body.get("device_name") or ""),
                )
                return self._json({"ok": True, "device_id": device.device_id, "name": device.name})
            if path == "/companion/device/list" and self.command == "GET":
                return self._json({"devices": self.state.pairing.public_list()})
            if path == "/companion/device/notifications" and self.command == "GET":
                qs = parse_qs(urlparse(self.path).query)
                device_id = (qs.get("device_id") or [""])[0].strip() or None
                profile = (qs.get("profile") or [""])[0].strip() or None
                try:
                    limit = int((qs.get("limit") or ["50"])[0])
                except ValueError:
                    limit = 50
                since_raw = (qs.get("since") or qs.get("since_ms") or [None])[0]
                since_ms = int(since_raw) if since_raw not in (None, "") else None
                rows = self.state.list_notifications(
                    device_id=device_id, limit=limit, since_ms=since_ms, profile=profile
                )
                return self._json(
                    {"ok": True, "notifications": rows, "count": len(rows), "profile": profile}
                )
            if path == "/companion/device/transcripts" and self.command == "GET":
                qs = parse_qs(urlparse(self.path).query)
                device_id = (qs.get("device_id") or [""])[0].strip() or None
                profile = (qs.get("profile") or [""])[0].strip() or None
                source = (qs.get("source") or [""])[0].strip() or None
                query = (qs.get("query") or [""])[0].strip() or None
                try:
                    limit = int((qs.get("limit") or ["50"])[0])
                except ValueError:
                    limit = 50
                since_raw = (qs.get("since") or qs.get("since_ms") or [None])[0]
                since_ms = int(since_raw) if since_raw not in (None, "") else None
                if query:
                    rows = self.state.search_transcripts(
                        query, device_id=device_id, limit=limit, since_ms=since_ms, profile=profile, source=source
                    )
                else:
                    rows = self.state.list_transcripts(
                        device_id=device_id, limit=limit, since_ms=since_ms, profile=profile, source=source
                    )
                return self._json(
                    {"ok": True, "transcripts": rows, "count": len(rows), "profile": profile}
                )
            if path == "/companion/device/lanes" and self.command == "GET":
                with self.state.lock:
                    ids = list(self.state.lanes)
                    meta = {k: dict(v) for k, v in self.state.live_meta.items()}
                return self._json({"devices": self.state.pairing.lane_descriptors(ids, meta)})
            if path == "/companion/device/command" and self.command == "POST":
                # Operator HTTP control path (same resolution as mobile_* / attach_http).
                # Intentionally accepts either an operator bearer/basic session OR an
                # unauthenticated local call on the companion bind — tickets gate the
                # device WS only; this endpoint is for the host/agent/CLI.
                body = self._read_json()
                try:
                    from .live import resolve_device_id
                    from .broker import BrokerError as _BrokerError
                except ImportError:
                    from live import resolve_device_id
                    from broker import BrokerError as _BrokerError
                hint = body.get("device_id") or body.get("device") or ""
                try:
                    device_id = resolve_device_id(self.state, str(hint) if hint else None)
                except _BrokerError as exc:
                    status = 503 if exc.code in ("lane_down", "no_device") else 400
                    return self._json({"error": exc.code, "message": exc.message}, status)
                command_id = self.state.send_command(
                    device_id,
                    str(body.get("action") or "device.noop"),
                    body.get("arguments") if isinstance(body.get("arguments"), dict) else {},
                )
                if body.get("wait") is False:
                    return self._json({"command_id": command_id, "device_id": device_id})
                result = self.state.wait_result(command_id, timeout=120 if body.get("action") == "device.files" else 20)
                result["command_id"] = command_id
                result["device_id"] = device_id
                # Mirror arm/disarm into live_meta even if the phone omitted device_id on the frame.
                res = result.get("result") if isinstance(result.get("result"), dict) else {}
                if isinstance(res, dict) and "armed" in res:
                    self.state._apply_live_meta(device_id, res)
                return self._json(result)
            if path == "/companion/hands/event" and self.command == "POST":
                body = self._read_json()
                ev = {
                    "seq": body.get("seq"),
                    "type": str(body.get("type") or "unknown"),
                    "timestamp_ms": body.get("timestamp_ms") or int(time.time() * 1000),
                    "payload": body.get("payload") if isinstance(body.get("payload"), dict) else {},
                    "received_at": time.time(),
                }
                with self.state.lock:
                    self.state.hands_events.append(ev)
                    if len(self.state.hands_events) > self.state.hands_event_cap:
                        del self.state.hands_events[: len(self.state.hands_events) - self.state.hands_event_cap]
                    buffered = len(self.state.hands_events)
                return self._json({"ok": True, "accepted": True, "buffered": buffered})
            if path == "/companion/hands/events" and self.command == "GET":
                query = parse_qs(urlparse(self.path).query)
                after = int((query.get("after_seq") or ["0"])[0] or 0)
                limit = min(200, max(1, int((query.get("limit") or ["50"])[0] or 50)))
                with self.state.lock:
                    events = [e for e in self.state.hands_events if int(e.get("seq") or 0) > after][-limit:]
                return self._json({"ok": True, "events": events, "count": len(events)})
            if path in ("/companion/host/metrics", "/companion/host/status") and self.command == "GET":
                try:
                    return self._json(collect_metrics(workspace_dir()))
                except Exception as extra:
                    print(f"companion host metrics failed: {extra}", flush=True)
                    traceback.print_exc()
                    return self._json({"ok": False, "error": "metrics_failed", "metrics": {}})
            if path == "/companion/git/status" and self.command == "GET":
                return self._json(get_git_status(workspace_dir()))
            if path == "/companion/git/diff" and self.command == "GET":
                query = parse_qs(urlparse(self.path).query)
                file_arg = query.get("file", [None])[0]
                staged_arg = query.get("staged", ["false"])[0].lower() in ("true", "1")
                return self._json(get_git_diff(workspace_dir(), file_path=file_arg, staged=staged_arg))
            if path == "/companion/git/branches" and self.command == "GET":
                return self._json(get_git_branches(workspace_dir()))
            if path == "/companion/git/stage" and self.command == "POST":
                body = self._read_json()
                return self._json(stage_git_file(workspace_dir(), str(body.get("path") or ""), bool(body.get("stage", True))))
            if path == "/companion/git/commit" and self.command == "POST":
                body = self._read_json()
                return self._json(commit_git(workspace_dir(), str(body.get("message") or "")))
            if path == "/companion/terminal/exec" and self.command == "POST":
                body = self._read_json()
                return self._json(execute_quick_command(str(body.get("cmd") or ""), cwd=workspace_dir()))
            if path == "/companion/terminal/ws":
                return self._terminal_ws()
            if path == "/companion/fs/tree" and self.command == "GET":
                query = parse_qs(urlparse(self.path).query)
                subpath = query.get("path", [""])[0]
                return self._json(list_dir_tree(workspace_dir(), subpath))
            if path == "/companion/fs/read" and self.command == "GET":
                query = parse_qs(urlparse(self.path).query)
                filepath = query.get("path", [""])[0]
                return self._json(read_file_content(workspace_dir(), filepath))
            if path == "/companion/health" and self.command == "GET":
                return self._health()
            if path == "/companion/media" and self.command == "POST":
                return self._media_put()
            if path.startswith("/companion/media/") and self.command == "GET":
                return self._media_get(path.rsplit("/", 1)[-1])
            if path == "/companion/device/ws":
                return self._device_ws()
            return self._json({"error": "not_found"}, 404)
        except MediaError as extra:
            return self._json({"error": extra.code}, extra.status)
        except PairingError as extra:
            return self._json({"error": str(extra)}, 400)
        except TicketError as extra:
            status = 401
            if extra.code == "timeout":
                status = 504
            elif extra.code in ("lane_down", "unknown_command"):
                status = 503
            return self._json({"error": extra.code}, status)
        except Exception:
            return self._relay_failed(path)

    # ------------------------------------------------------------------ incoming calls (docs/protocol/calls.md)

    def _calls_host_only(self) -> bool:
        """The host tool / CLI: loopback with no credential and no proxy hint. Never a phone."""
        if not self._is_loopback():
            return False
        for name in ("Authorization", "X-Forwarded-For", "Forwarded", "X-Real-IP"):
            if self.headers.get(name):
                return False
        return True

    def _calls_device(self) -> str | None:
        """The authenticated phone, or None. Loopback does not count: consent lives on the phone."""
        header = self.headers.get("Authorization") or ""
        scheme, _, value = header.partition(" ")
        if scheme.lower() != "companion" or ":" not in value:
            return None
        device_id, _, credential = value.strip().partition(":")
        device = self.state.pairing.devices.get(device_id)
        if device is None or not credential or not hmac.compare_digest(str(device.credential), credential):
            return None
        return device_id

    @staticmethod
    def _calls_wake_inflight(profile: str) -> bool:
        try:
            try:
                from . import agent_wake
            except ImportError:
                import agent_wake
            return bool(profile) and profile in agent_wake._inflight
        except Exception:
            # Defense in depth must fail CLOSED: if the check itself breaks, a wake might be running, so refuse the call.
            return True

    def _calls_pick_device(self, hint: str) -> str:
        pairing = self.state.pairing
        if hint:
            device = pairing.resolve(hint)
            if device is None:
                raise CallError("no_device", f"no paired phone matching {hint!r}", 404)
            return device.device_id
        if len(pairing.devices) == 1:
            return next(iter(pairing.devices))
        if pairing.default_device_id and pairing.default_device_id in pairing.devices:
            return pairing.default_device_id
        if not pairing.devices:
            return ""
        raise CallError("ambiguous_device", "several phones are paired; pass device or set a default", 400)

    def _calls_deliver(self, inv: dict) -> dict:
        """Tell the phone an invitation exists: on the device lane when it is up, and by push for a closed app. Ids only."""
        calls = self.state.calls
        lane = self.state.send_lane_frame(inv["device_id"], lane_invite_frame(inv))
        endpoint = calls.push_endpoint(inv["device_id"])
        delivery = {"lane": lane, "push": "pending" if endpoint else "none"}
        calls.set_delivery(inv["id"], **delivery)
        if endpoint:
            body, inv_id, post = push_body(inv), inv["id"], self.state.call_push

            def _send() -> None:
                try:
                    status = post(endpoint, body)
                    outcome = "sent" if 200 <= int(status) < 300 else f"failed:{int(status)}"
                except Exception as exc:  # noqa: BLE001 - a push failure must never break the tool call
                    outcome = f"failed:{type(exc).__name__}"
                calls.set_delivery(inv_id, push=outcome)
                calls.audit("push", invitation_id=inv_id, device_id=inv["device_id"], outcome=outcome)

            threading.Thread(target=_send, name="calls-push", daemon=True).start()
        return delivery

    def _calls(self, path: str):
        calls = self.state.calls
        parts = [p for p in path[len("/companion/calls"):].split("/") if p]
        method = self.command
        head = parts[0] if parts else ""
        host_routes = {("invite", "POST"), ("kill", "POST"), ("audit", "GET")}
        if (head, method) in host_routes or (head == "status" and method == "GET" and len(parts) == 2):
            if not self._calls_host_only():
                return self._json({"ok": False, "error": "host_only", "message": "this route is for the host tool"}, 403)
            if head == "invite":
                body = self._read_json()
                body = dict(body)
                if body.get("trigger") in ("chat", "schedule") and body.get("profile") and \
                        self.state.room_controller.guard(str(body["profile"])).get("in_room_turn"):
                    body["trigger"] = "room"  # the relay knows a room turn is running; the tool cannot lie its way out
                if body.get("trigger") in ("chat", "schedule") and self._calls_wake_inflight(str(body.get("profile") or "")):
                    body["trigger"] = "untrusted"  # a notification wake is running for this profile: untrusted text drives it
                device_id = self._calls_pick_device(str(body.get("device") or "").strip())
                reachable = bool(device_id) and (device_id in self.state.lanes or calls.has_push(device_id))
                inv, duplicate = calls.create(body, device_id, reachable=reachable)
                if not duplicate:
                    inv["delivery"] = self._calls_deliver(inv)
                return self._json({"ok": True, "duplicate": duplicate, "invitation": inv}, 200 if duplicate else 201)
            if head == "kill":
                body = self._read_json()
                if not isinstance(body.get("enabled"), bool):
                    raise CallError("invalid_args", "enabled must be true or false")
                for inv in calls.set_enabled(body["enabled"]):
                    self.state.send_lane_frame(inv["device_id"], lane_cancel_frame(inv))
                return self._json({"ok": True, "enabled": calls.enabled})
            if head == "audit":
                query = parse_qs(urlparse(self.path).query)
                try:
                    limit = int((query.get("limit") or ["50"])[0])
                except ValueError:
                    limit = 50
                return self._json({"ok": True, "enabled": calls.enabled, "rows": calls.audit_tail(limit)})
            return self._json(calls.agent_view(parts[1]))
        device_id = self._calls_device()
        if device_id is None:
            return self._json({"ok": False, "error": "device_only",
                               "message": "incoming-call consent and invitations are phone-authenticated"}, 403)
        if head == "history" and method == "GET":
            return self._json(calls.history(device_id))
        if head == "policy" and method == "GET":
            return self._json(calls.get_policy(device_id))
        if head == "policy" and method == "POST":
            return self._json(calls.set_policy(device_id, self._read_json()))
        if head == "test" and method == "POST":
            self._read_json()
            profile = self.state.pairing.devices[device_id].profile or ""
            inv, duplicate = calls.create(
                {"trigger": "test", "profile": profile, "agent": "Companion", "reason": "Test call", "session_id": ""},
                device_id, reachable=True, allow_test=True,
            )
            inv["delivery"] = self._calls_deliver(inv)
            return self._json({"ok": True, "invitation": inv}, 201)
        if head == "push" and method == "POST":
            return self._json(self._calls_push(device_id, self._read_json()))
        if head.startswith("inv_") and head not in CALLS_RESERVED:
            if len(parts) == 1 and method == "GET":
                inv = calls.get_for_device(head, device_id)
                # `now` lets the phone translate the host's deadlines into its own clock: the ring must not depend on clock skew.
                return self._json({"ok": True, "invitation": inv, "now": int(calls.now() * 1000)})
            if len(parts) == 2 and parts[1] == "state" and method == "POST":
                result = calls.report_state(head, device_id, self._read_json())
                return self._json(result)
        return self._json({"ok": False, "error": "not_found"}, 404)

    def _calls_push(self, device_id: str, body: dict) -> dict:
        """The phone registers (or clears) the UnifiedPush endpoint this host may post invitation ids to."""
        if not isinstance(body, dict):
            raise CallError("invalid_args", "body must be an object")
        kind = body.get("kind")
        if kind == "none":
            self.state.calls.set_push(device_id, None)
            return {"ok": True, "push": "none"}
        if kind != "unifiedpush":
            raise CallError("invalid_args", "kind must be unifiedpush or none")
        endpoint = validate_push_endpoint(body.get("endpoint"))
        self.state.calls.set_push(device_id, {"kind": "unifiedpush", "endpoint": endpoint, "registered_at": int(time.time() * 1000)})
        return {"ok": True, "push": "unifiedpush"}

    def _rooms(self, path: str):
        ctl = self.state.room_controller
        store = self.state.rooms
        parts = [p for p in path.split("/") if p]  # companion, rooms, <id>, <action>
        if path == "/companion/rooms/events":
            return self._rooms_events_ws()
        if path == "/companion/rooms/guard" and self.command == "GET":
            qs = parse_qs(urlparse(self.path).query)
            return self._json(ctl.guard((qs.get("profile") or [""])[0]))
        if len(parts) == 2:
            if self.command == "GET":
                return self._json({"rooms": [ctl.public_room(r) for r in store.list()]})
            if self.command == "POST":
                if ctl.mode() == "unavailable":
                    raise RoomError("rooms_unavailable", "rooms need the dashboard upstream or the hermes CLI", 503)
                body = self._read_json()
                for pid in body.get("participants") or []:
                    if "@" in str(pid):
                        host = str(pid).split("@", 1)[1]
                        if host not in self.state.peers.peers:
                            raise RoomError("peer_unknown", f"no peer link for {host}; link the hosts first", 409)
                room = store.create(
                    str(body.get("title") or ""),
                    [str(p) for p in (body.get("participants") or []) if p],
                    body.get("policy") if isinstance(body.get("policy"), dict) else None,
                )
                self.state.room_events.emit({"type": "room.created", "room_id": room.id, "room": ctl.public_room(room)})
                return self._json({"room": ctl.public_room(room)}, 201)
            return self._json({"error": "method_not_allowed"}, 405)
        room = store.get(parts[2])
        action = parts[3] if len(parts) > 3 else ""
        if not action:
            if self.command == "GET":
                return self._json({"room": ctl.public_room(room)})
            if self.command == "PATCH":
                body = self._read_json()
                room = store.update(room.id, title=body.get("title"), policy=body.get("policy") if isinstance(body.get("policy"), dict) else None)
                self.state.room_events.emit({"type": "room.updated", "room_id": room.id, "room": ctl.public_room(room)})
                return self._json({"room": ctl.public_room(room)})
            if self.command == "DELETE":
                ctl.interrupt(room.id)
                store.delete(room.id)
                self.state.room_events.emit({"type": "room.deleted", "room_id": room.id})
                return self._json({"ok": True})
            return self._json({"error": "method_not_allowed"}, 405)
        if action == "history" and self.command == "GET":
            qs = parse_qs(urlparse(self.path).query)
            after = int((qs.get("after") or ["0"])[0] or 0)
            limit = int((qs.get("limit") or ["200"])[0] or 200)
            rows = store.history(room, after=after, limit=limit)
            return self._json({"room": ctl.public_room(room), "messages": [m.public() for m in rows], "seq": room.seq})
        if action == "post" and self.command == "POST":
            body = self._read_json()
            msg = ctl.post(room.id, str(body.get("text") or ""))
            return self._json({"ok": True, "seq": msg.seq, "message": msg.public()}, 202)
        if action == "interrupt" and self.command == "POST":
            return self._json({"ok": True, "interrupted": ctl.interrupt(room.id)})
        if action == "pause" and self.command == "POST":
            return self._json({"ok": True, "pausing": ctl.pause(room.id), "room": ctl.public_room(room)})
        if action == "continue" and self.command == "POST":
            body = self._read_json()
            try:
                extra = int(body.get("turns") or 6)
            except (TypeError, ValueError):
                extra = 6
            return self._json({"ok": True, "room": ctl.resume(room.id, extra)}, 202)
        if action == "summarize" and self.command == "POST":
            body = self._read_json()
            return self._json({"ok": True, "room": ctl.summarize(room.id, str(body.get("by") or "") or None)}, 202)
        if action == "approval" and self.command == "POST":
            body = self._read_json()
            ok = ctl.respond_approval(room.id, str(body.get("request_id") or ""), str(body.get("decision") or body.get("choice") or ""))
            if not ok:
                raise RoomError("no_pending_approval", "nothing to approve in this room", 409)
            return self._json({"ok": True})
        if action == "participants" and self.command == "POST":
            body = self._read_json()
            for pid in body.get("add") or []:
                if "@" in str(pid) and str(pid).split("@", 1)[1] not in self.state.peers.peers:
                    raise RoomError("peer_unknown", f"no peer link for {str(pid).split('@', 1)[1]}", 409)
            room = store.set_participants(
                room.id,
                [str(p) for p in (body.get("add") or [])],
                [str(p) for p in (body.get("remove") or [])],
            )
            self.state.room_events.emit({"type": "room.updated", "room_id": room.id, "room": ctl.public_room(room)})
            return self._json({"room": ctl.public_room(room)})
        return self._json({"error": "not_found"}, 404)

    def _peers(self, path: str):
        """Peer links (A22.11): grant / add / list / remove, plus the remote-turn service."""
        peers = self.state.peers
        parts = [p for p in path.split("/") if p]  # companion, peers, ...
        if len(parts) == 2:
            if self.command == "GET":
                return self._json(peers.public())
            if self.command == "POST":
                body = self._read_json()
                peer = peers.add(str(body.get("name") or ""), str(body.get("origin") or ""),
                                 str(body.get("host_id") or ""), str(body.get("secret") or ""))
                return self._json({"peer": peer.public()}, 201)
            return self._json({"error": "method_not_allowed"}, 405)
        if parts[2] == "grant" and self.command == "POST":
            body = self._read_json()
            g = peers.grant(str(body.get("name") or "peer"))
            # The secret is returned exactly once; the phone carries it to the other relay.
            return self._json({"grant": {**g.public(), "secret": g.secret}}, 201)
        if parts[2] == "grants" and len(parts) == 4 and self.command == "DELETE":
            peers.revoke_grant(parts[3])
            return self._json({"ok": True})
        if parts[2] == "turn":
            if len(parts) == 3 and self.command == "POST":
                return self._peer_turn_stream()
            if len(parts) == 5 and self.command == "POST":
                turn_id, action = parts[3], parts[4]
                body = self._read_json()
                if action == "approval":
                    ok = self.state.remote_turns.approve(turn_id, str(body.get("request_id") or ""), str(body.get("decision") or ""))
                    return self._json({"ok": ok}, 200 if ok else 409)
                if action == "interrupt":
                    return self._json({"ok": self.state.remote_turns.interrupt(turn_id)})
            return self._json({"error": "not_found"}, 404)
        if len(parts) == 3 and self.command == "DELETE":
            peers.remove(parts[2])
            return self._json({"ok": True})
        if len(parts) == 3 and self.command == "GET":
            peer = peers.get(parts[2])
            try:
                from .peers import PeerClient
            except ImportError:
                from peers import PeerClient
            try:
                health = PeerClient(peer).health()
                return self._json({"peer": peer.public(), "reachable": True, "health": health})
            except Exception as exc:
                return self._json({"peer": peer.public(), "reachable": False, "error": str(exc)[:120]})
        return self._json({"error": "not_found"}, 404)

    def _agents(self, path: str):
        """Coding-agent sessions (P23): tools, sessions, pane snapshots, keys, kill, live stream."""
        ag = self.state.agents
        parts = [p for p in path.split("/") if p]  # companion, agents, ...
        qs = parse_qs(urlparse(self.path).query)
        if len(parts) == 3 and parts[2] == "tools" and self.command == "GET":
            refresh = (qs.get("refresh") or ["0"])[0] not in ("", "0", "false")
            return self._json({"tools": ag.discovery.probe(refresh=refresh), "tmux": bool(ag.discovery.tmux()),
                               "default_cwd": workspace_dir()})
        if len(parts) == 3 and parts[2] == "dirs" and self.command == "GET":
            hidden = (qs.get("hidden") or ["0"])[0] not in ("", "0", "false")
            listing = list_dirs((qs.get("path") or [""])[0] or None, hidden=hidden)
            listing["recent"] = ag.recent_cwds()
            return self._json(listing)
        if len(parts) == 3 and parts[2] == "events":
            return self._agents_events_ws()
        if len(parts) == 3 and parts[2] == "sessions":
            if self.command == "GET":
                return self._json({"sessions": [s.public() for s in ag.list()]})
            if self.command == "POST":
                body = self._read_json()
                s = ag.start(
                    str(body.get("tool") or "shell"), str(body.get("mode") or "pty"), body.get("cwd"),
                    str(body.get("prompt") or ""), [str(a) for a in (body.get("args") or []) if a],
                    str(body.get("title") or ""), int(body.get("cols") or 0) or 100, int(body.get("rows") or 0) or 40,
                )
                return self._json({"session": s.public()}, 201)
            return self._json({"error": "method_not_allowed"}, 405)
        if len(parts) >= 4 and parts[2] == "sessions":
            sid = parts[3]
            action = parts[4] if len(parts) > 4 else ""
            if not action:
                if self.command == "GET":
                    return self._json({"session": ag.get(sid).public()})
                if self.command == "DELETE":
                    forget = (qs.get("forget") or ["0"])[0] not in ("", "0", "false")
                    if forget:
                        ag.forget(sid)
                        return self._json({"ok": True})
                    return self._json({"session": ag.kill(sid).public()})
                return self._json({"error": "method_not_allowed"}, 405)
            if action == "pane" and self.command == "GET":
                cols = int((qs.get("cols") or ["0"])[0] or 0) or None
                rows = int((qs.get("rows") or ["0"])[0] or 0) or None
                return self._json(ag.pane(sid, cols, rows))
            if action == "keys" and self.command == "POST":
                body = self._read_json()
                keys = body.get("keys") if isinstance(body.get("keys"), list) else []
                s = ag.keys(sid, str(body.get("text") or ""), str(body.get("key") or ""), [str(k) for k in keys])
                return self._json({"ok": True, "session": s.public()}, 202)
            if action == "interrupt" and self.command == "POST":
                s = ag.keys(sid, "", "c-c")
                return self._json({"ok": True, "session": s.public()}, 202)
            if action == "kill" and self.command == "POST":
                return self._json({"session": ag.kill(sid).public()})
            if action == "prompt" and self.command == "POST":
                body = self._read_json()
                return self._json({"ok": True, "session": ag.prompt(sid, str(body.get("text") or "")).public()}, 202)
            if action == "approval" and self.command == "POST":
                body = self._read_json()
                ok = ag.approve(sid, str(body.get("request_id") or ""), str(body.get("decision") or body.get("choice") or ""))
                if not ok:
                    raise AgentError("no_pending_approval", "nothing to approve in this session", 409)
                return self._json({"ok": True})
            if action == "transcript" and self.command == "GET":
                after = int((qs.get("after") or ["0"])[0] or 0)
                return self._json({"events": ag.transcript(sid, after), "approval": ag.pending_approval(sid), "session": ag.get(sid).public()})
        return self._json({"error": "not_found"}, 404)

    def _agents_events_ws(self):
        """Server→phone stream for one session: `agent.pane` whenever the screen changes (≤4 Hz),
        `agent.status` on transitions, `agent.heartbeat` every 15 s of silence."""
        if self.headers.get("Upgrade", "").lower() != "websocket":
            return self._json({"error": "upgrade_required"}, 426)
        key = self.headers.get("Sec-WebSocket-Key", "")
        if not key:
            return self._json({"error": "missing_ws_key"}, 400)
        qs = parse_qs(urlparse(self.path).query)
        sid = (qs.get("session_id") or [""])[0]
        try:
            self.state.agents.get(sid)
        except AgentError as exc:
            return self._json({"error": exc.code}, exc.status)
        try:
            cols = int((qs.get("cols") or ["0"])[0] or 0) or None
            rows = int((qs.get("rows") or ["0"])[0] or 0) or None
        except ValueError:
            cols, rows = None, None
        self.send_response(101, "Switching Protocols")
        self.send_header("Upgrade", "websocket")
        self.send_header("Connection", "Upgrade")
        self.send_header("Sec-WebSocket-Accept", _ws_accept(key))
        self.end_headers()
        alive = threading.Event()
        alive.set()

        def _reader():
            try:
                while alive.is_set():
                    if _ws_recv(self.rfile, self.wfile) is None:
                        break
            except OSError:
                pass
            finally:
                alive.clear()

        threading.Thread(target=_reader, name="agent-events-reader", daemon=True).start()
        session = self.state.agents.get(sid)
        if session.mode == "structured":
            return self._agents_structured_ws(sid, alive)
        last_ansi, last_status, quiet_since = None, None, time.monotonic()
        try:
            while alive.is_set():
                try:
                    snap = self.state.agents.pane(sid, cols, rows)
                except AgentError as exc:
                    self.wfile.write(_ws_text(json.dumps({"type": "agent.error", "error": exc.code})))
                    self.wfile.flush()
                    break
                status = snap["session"]["status"]
                sent = False
                if snap["ansi"] != last_ansi:
                    self.wfile.write(_ws_text(json.dumps({"type": "agent.pane", "session_id": sid, "ansi": snap["ansi"],
                                                          "cursor": snap["cursor"], "cols": snap["cols"], "rows": snap["rows"]})))
                    last_ansi, sent = snap["ansi"], True
                if status != last_status:
                    self.wfile.write(_ws_text(json.dumps({"type": "agent.status", "session_id": sid, "session": snap["session"]})))
                    last_status, sent = status, True
                if sent:
                    self.wfile.flush()
                    quiet_since = time.monotonic()
                elif time.monotonic() - quiet_since > 15:
                    self.wfile.write(_ws_text(json.dumps({"type": "agent.heartbeat"})))
                    self.wfile.flush()
                    quiet_since = time.monotonic()
                if status == "exited":
                    break
                time.sleep(0.25)
        except OSError:
            pass
        finally:
            alive.clear()
        self.close_connection = True
        return None

    def _agents_structured_ws(self, sid: str, alive: threading.Event):
        """Structured session stream: replay the transcript so far, then live `agent.*` events."""
        ag = self.state.agents
        sub = ag.subscribe(sid)
        try:
            ready = {"type": "agent.ready.replay", "session_id": sid, "session": ag.get(sid).public(),
                     "events": ag.transcript(sid), "approval": ag.pending_approval(sid)}
            self.wfile.write(_ws_text(json.dumps(ready)))
            self.wfile.flush()
            while alive.is_set():
                try:
                    event = sub.get(timeout=15.0)
                except queue.Empty:
                    event = {"type": "agent.heartbeat"}
                self.wfile.write(_ws_text(json.dumps(event)))
                self.wfile.flush()
                if event.get("type") == "agent.exit":
                    break
        except OSError:
            pass
        finally:
            alive.clear()
            ag.unsubscribe(sid, sub)
        self.close_connection = True
        return None

    def _peer_turn_stream(self):
        """NDJSON stream of one remote turn; the connection closes when the turn ends."""
        body = self._read_json()
        self.send_response(200)
        self.send_header("Content-Type", "application/x-ndjson")
        self.send_header("Cache-Control", "no-cache")
        self.send_header("Connection", "close")
        self.end_headers()
        lock = threading.Lock()

        def write(ev: dict) -> None:
            with lock:
                try:
                    self.wfile.write((json.dumps(ev) + "\n").encode())
                    self.wfile.flush()
                except OSError:
                    pass

        try:
            self.state.remote_turns.run(body, write)
        finally:
            self.close_connection = True
        return None

    def _rooms_events_ws(self):
        """Server→phone stream of room.* events. Optional ?room_id= narrows to one room."""
        if self.headers.get("Upgrade", "").lower() != "websocket":
            return self._json({"error": "upgrade_required"}, 426)
        key = self.headers.get("Sec-WebSocket-Key", "")
        if not key:
            return self._json({"error": "missing_ws_key"}, 400)
        qs = parse_qs(urlparse(self.path).query)
        room_id = (qs.get("room_id") or [None])[0]
        self.send_response(101, "Switching Protocols")
        self.send_header("Upgrade", "websocket")
        self.send_header("Connection", "Upgrade")
        self.send_header("Sec-WebSocket-Accept", _ws_accept(key))
        self.end_headers()
        sub = self.state.room_events.subscribe(room_id)
        alive = threading.Event()
        alive.set()

        def _reader():
            try:
                while alive.is_set():
                    raw = _ws_recv(self.rfile, self.wfile)
                    if raw is None:
                        break
            except OSError:
                pass
            finally:
                alive.clear()

        threading.Thread(target=_reader, name="room-events-reader", daemon=True).start()
        try:
            ready = {"type": "room.ready", "room_id": room_id}
            if room_id:
                try:
                    ready["seq"] = self.state.rooms.get(room_id).seq
                    ready["room"] = self.state.room_controller.public_room(self.state.rooms.get(room_id))
                except RoomError:
                    pass
            self.wfile.write(_ws_text(json.dumps(ready)))
            self.wfile.flush()
            while alive.is_set():
                try:
                    event = sub.get(timeout=15.0)
                except queue.Empty:
                    event = {"type": "room.heartbeat"}
                self.wfile.write(_ws_text(json.dumps(event)))
                self.wfile.flush()
        except OSError:
            pass
        finally:
            alive.clear()
            self.state.room_events.unsubscribe(sub)
        self.close_connection = True
        return None

    def _device_ws(self):
        if self.headers.get("Upgrade", "").lower() != "websocket":
            return self._json({"error": "upgrade_required"}, 426)
        header = self.headers.get("Sec-WebSocket-Protocol") or ""
        has_v1, ticket = parse_subprotocols(header)
        if not has_v1 or not ticket:
            return self._json({"error": "bad_protocol"}, 401)
        issued = self.state.tickets.consume(ticket)
        key = self.headers.get("Sec-WebSocket-Key", "")
        if not key:
            return self._json({"error": "missing_ws_key"}, 400)
        self.send_response(101, "Switching Protocols")
        self.send_header("Upgrade", "websocket")
        self.send_header("Connection", "Upgrade")
        self.send_header("Sec-WebSocket-Accept", _ws_accept(key))
        self.send_header("Sec-WebSocket-Protocol", PROTOCOL)
        self.end_headers()
        hello = {
            "type": "mobile.controller.hello",
            "device_id": issued.device_id,
            "capabilities": issued.capabilities,
            "server_features": list(SERVER_FEATURES),
        }
        self.wfile.write(_ws_text(json.dumps(hello)))
        self.wfile.flush()
        with self.state.lock:
            self.state.lanes[issued.device_id] = self.wfile
        try:
            while True:
                raw = _ws_recv(self.rfile, self.wfile)
                if raw is None:
                    break
                ack = self.state.on_frame(raw, device_id=issued.device_id)
                if isinstance(ack, dict) and ack.get("type") == "mobile.controller.event.ack":
                    with self.state.lane_write_lock:
                        self.wfile.write(_ws_text(json.dumps(ack)))
                        self.wfile.flush()
        finally:
            with self.state.lock:
                if self.state.lanes.get(issued.device_id) is self.wfile:
                    self.state.lanes.pop(issued.device_id, None)
                    self.state.live_meta.pop(issued.device_id, None)
        self.close_connection = True
        return None

    def _terminal_ws(self):
        if self.headers.get("Upgrade", "").lower() != "websocket":
            return self._json({"error": "upgrade_required"}, 426)
        key = self.headers.get("Sec-WebSocket-Key", "")
        if not key:
            return self._json({"error": "missing_ws_key"}, 400)
        self.send_response(101, "Switching Protocols")
        self.send_header("Upgrade", "websocket")
        self.send_header("Connection", "Upgrade")
        self.send_header("Sec-WebSocket-Accept", _ws_accept(key))
        self.end_headers()

        pty_session = PtySession(cwd=workspace_dir())

        def _pump_pty():
            try:
                while pty_session.alive:
                    chunk = pty_session.read(max_bytes=4096, timeout=0.05)
                    if chunk is None:
                        break
                    if chunk:
                        msg = json.dumps({"type": "terminal.data", "data": chunk.decode("utf-8", errors="replace")})
                        self.wfile.write(_ws_text(msg))
                        self.wfile.flush()
            except (OSError, BrokenPipeError):
                pass
            finally:
                pty_session.kill()

        pump_thread = threading.Thread(target=_pump_pty, daemon=True)
        pump_thread.start()

        try:
            while pty_session.alive:
                raw = _ws_recv(self.rfile, self.wfile)
                if raw is None:
                    break
                if not raw:
                    continue
                try:
                    frame = json.loads(raw)
                    ftype = frame.get("type", "")
                    if ftype == "terminal.input":
                        pty_session.write(frame.get("data", ""))
                    elif ftype == "terminal.resize":
                        pty_session.resize(int(frame.get("cols", 80)), int(frame.get("rows", 24)))
                    elif ftype == "terminal.kill":
                        pty_session.kill()
                        break
                except (json.JSONDecodeError, AttributeError):
                    pty_session.write(raw)
        finally:
            pty_session.kill()
            pump_thread.join(timeout=0.5)

        self.close_connection = True
        return None

    def _proxy(self):
        # Rebuild the already-consumed request so uvicorn sees a full HTTP message.
        length = int(self.headers.get("Content-Length") or 0)
        rest = self.rfile.read(length) if length else b""
        upgrade = (self.headers.get("Upgrade") or "").lower() == "websocket"
        # Preserve the legacy phone paths while the implementation ships entirely
        # in the enabled dashboard plugin. Native auth/disable gates still apply.
        path = self.path
        audio_path = urlparse(path).path
        if audio_path in {"/api/audio/settings", "/api/audio/settings/voices", "/api/audio/settings/snapshot",
                          "/api/audio/transcribe", "/api/audio/speak", "/api/audio/speak-stream",
                          "/api/audio/voice-live/status", "/api/audio/voice-live/session"} or audio_path.startswith("/api/audio/settings/snapshot/"):
            path = path.replace("/api/audio/", "/api/plugins/hermes-companion/audio/", 1)
        req = f"{self.command} {path} {self.request_version}\r\n".encode()
        host = f"{self.upstream[0]}:{self.upstream[1]}"
        skip = {"host", "connection"}
        req += f"Host: {host}\r\n".encode()
        req += b"Connection: Upgrade\r\n" if upgrade else b"Connection: close\r\n"
        for key, value in self.headers.items():
            if key.lower() in skip:
                continue
            req += f"{key}: {value}\r\n".encode()
        req += b"\r\n" + rest
        try:
            proxy_tcp(self.connection, req, self.upstream[0], self.upstream[1])
        except UpstreamError as extra:
            host, port = self.upstream
            print(f"companion relay upstream refused {host}:{port}: {extra}", flush=True)
            payload = {
                "error": "dashboard_unreachable",
                "upstream": f"http://{host}:{port}",
                "hint": "start `hermes dashboard --no-open` on this host or set HERMES_DASHBOARD",
            }
            body = json.dumps(payload).encode()
            try:
                self.send_response(502)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)
            except OSError:
                pass
        self.close_connection = True


def make_server(
    bind: str = DEFAULT_BIND,
    upstream: str = DEFAULT_UPSTREAM,
    state: RelayState | None = None,
) -> ThreadingHTTPServer:
    host, port = parse_bind(bind)
    httpd = ThreadingHTTPServer((host, port), CompanionHandler)
    CompanionHandler.state = state or RelayState()
    CompanionHandler.upstream = parse_upstream(upstream)
    CompanionHandler.state.room_controller.upstream = CompanionHandler.upstream
    CompanionHandler.state.remote_turns.upstream = CompanionHandler.upstream
    return httpd


def persistent_state() -> RelayState:
    return RelayState(
        connection=ConnectionMode(connection_mode_path()),
        pairing=PairingStore(path=default_store_path()),
        rooms=RoomStore(path=default_rooms_path()),
        peers=PeerStore(path=default_peers_path()),
        agents=AgentSessions(path=default_agents_path(), audit_path=default_agents_audit()),
    )


def check_upstream(upstream: str = DEFAULT_UPSTREAM) -> dict:
    host, port = parse_upstream(upstream)
    status = probe_upstream(host, port)
    report = {
        "upstream": f"http://{host}:{port}",
        "status": status,
        "mode": ConnectionMode(connection_mode_path()).mode,
        "health": "/companion/health",
    }
    if status != "reachable" and report["mode"] == "proxy":
        report["warning"] = "dashboard closed; phone will see host_dashboard_down. start hermes dashboard or set HERMES_COMPANION_STANDALONE=1"
    return report


def serve_forever(bind: str = DEFAULT_BIND, upstream: str = DEFAULT_UPSTREAM) -> None:
    report = check_upstream(upstream)
    print(
        f"companion relay check upstream={report['upstream']} {report['status']} mode={report['mode']}",
        flush=True,
    )
    if report.get("warning"):
        print(f"companion relay warning: {report['warning']}", flush=True)
    state = persistent_state()
    httpd = make_server(bind, upstream, state)

    def _stop(signum, _frame):  # pragma: no cover - signal path
        raise SystemExit(128 + signum)

    try:
        import signal as _signal
        _signal.signal(_signal.SIGTERM, _stop)
    except (ValueError, OSError):  # not the main thread / unsupported
        pass
    try:
        httpd.serve_forever()
    finally:
        try:
            state.agents.shutdown()
        except Exception:
            pass


def start_background(
    bind: str = DEFAULT_BIND,
    upstream: str = DEFAULT_UPSTREAM,
    state: RelayState | None = None,
) -> ThreadingHTTPServer:
    httpd = make_server(bind, upstream, state)
    thread = threading.Thread(target=httpd.serve_forever, name="companion-relay", daemon=True)
    thread.start()
    return httpd


if __name__ == "__main__":
    import argparse

    parser = argparse.ArgumentParser(description="Hermes companion relay")
    parser.add_argument("--check", action="store_true", help="print upstream reachability and exit")
    args, _ = parser.parse_known_args()
    if args.check:
        report = check_upstream()
        print(json.dumps(report, indent=2))
        raise SystemExit(0 if report["status"] == "reachable" or standalone_enabled() else 2)
    host, port = parse_bind(DEFAULT_BIND)
    print(f"companion relay {host}:{port} -> {DEFAULT_UPSTREAM}", flush=True)
    serve_forever()
