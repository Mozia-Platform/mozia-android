#!/usr/bin/env python3
"""A stand-in for Mozia Core 1.0.0 and its Reverb server, for the sample app on an emulator.

It answers the routes the sample's scripted pass uses (auth, records, files, realtime) with
Core's response shapes, and is strict about what the client sends: every request must carry
the app key and accept JSON, writes must carry the app-user session, `where` must decode
(PHP-style: `+` is a space) to the JSON the sample built, uploads must be a multipart `file`
part, the realtime registration must carry the socket's id as `X-Connection-Id`, and the
channel join must carry the signature `/broadcasting/auth` returned. A request that breaks
the contract is answered 400 `MOCK_CONTRACT_VIOLATION` (so the sample's check fails) and is
recorded. Ids are above 2^31, as Core's bigint ids can be.

Standard library only. REST on --port, the Pusher-protocol-7 WebSocket on --ws-port (as
Reverb listens on its own port). `GET /__mock/summary` on the REST port returns what was
seen: request counts per route, realtime milestones and every violation.

Not Core: no database, no ACL beyond "the creator owns the record", one app. It exists so CI
can run the minified app on an old API level without a Core checkout.
"""
import argparse
import base64
import hashlib
import hmac
import itertools
import json
import os
import re
import secrets
import struct
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qsl, unquote, urlsplit

WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"


class State:
    def __init__(self, app_id, app_key, reverb_key, reverb_secret, collections):
        self.lock = threading.RLock()
        self.app_id = app_id
        self.app_key = app_key
        self.reverb_key = reverb_key
        self.reverb_secret = reverb_secret
        # name -> {"id": int, "typed": bool}
        self.collections = collections
        self.ids = itertools.count(3_000_000_001)
        self.users = {}  # email -> user
        self.sessions = {}  # token -> user id
        self.records = {}  # id -> record
        self.files = {}  # id -> (meta, bytes)
        self.sockets = {}  # socket_id -> WsConnection
        self.subscriptions = {}  # subscription_id -> {...}
        self.requests = {}
        self.milestones = {}
        self.violations = []

    def next_id(self):
        with self.lock:
            return next(self.ids)

    def count(self, route):
        with self.lock:
            self.requests[route] = self.requests.get(route, 0) + 1

    def milestone(self, name):
        with self.lock:
            self.milestones[name] = self.milestones.get(name, 0) + 1

    def violation(self, route, message):
        with self.lock:
            self.violations.append({"route": route, "message": message})
        log(f"VIOLATION {route}: {message}")

    def collection_by_id(self, cid):
        for name, c in self.collections.items():
            if c["id"] == cid:
                return name, c
        return None, None


def log(line):
    print(f"{time.strftime('%H:%M:%S')} {line}", flush=True)


def now():
    return time.strftime("%Y-%m-%dT%H:%M:%S.000000Z", time.gmtime())


def record_json(rec, viewer):
    out = {
        "id": rec["id"],
        "app_id": rec["app_id"],
        "collection_id": rec["collection_id"],
        "data": rec["data"],
        "created_at": rec["created_at"],
        "updated_at": rec["updated_at"],
    }
    if viewer is not None:
        out["is_owner"] = rec["created_by"] == viewer
        if rec["created_by"] == viewer:
            out["acl"] = rec["acl"]
            out["created_by"] = rec["created_by"]
    return out


def matches(where, data):
    """Equality on top-level fields: all the sample's queries need."""
    for key, value in (where or {}).items():
        if isinstance(value, dict):
            return False  # operators are not modelled; a query using one returns nothing
        if data.get(key) != value:
            return False
    return True


class Violation(Exception):
    pass


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    server_version = "MoziaMockCore/1.0"
    state: State = None
    websocket_only = False

    def log_message(self, fmt, *args):  # quiet default logging; we log our own line
        pass

    # --- plumbing -------------------------------------------------------------------
    def send_json(self, status, body, headers=None):
        raw = json.dumps(body, ensure_ascii=False).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(raw)))
        for k, v in (headers or {}).items():
            self.send_header(k, v)
        self.end_headers()
        self.wfile.write(raw)
        log(f"{self.command} {self.path_only} -> {status}")

    def error(self, status, code, message, errors=None):
        body = {"success": False, "message": message, "code": code}
        if errors is not None:
            body["errors"] = errors
        self.send_json(status, body)

    def read_body(self):
        length = int(self.headers.get("Content-Length") or 0)
        return self.rfile.read(length) if length else b""

    def json_body(self, raw):
        if not (self.headers.get("Content-Type") or "").startswith("application/json"):
            raise Violation(f"Content-Type {self.headers.get('Content-Type')!r}, expected application/json")
        try:
            return json.loads(raw.decode("utf-8") or "{}")
        except ValueError as e:
            raise Violation(f"body is not JSON: {e}")

    def need_session(self):
        token = self.headers.get("X-Mozia-Session-Token")
        user = self.state.sessions.get(token) if token else None
        if user is None:
            return None
        return user

    # --- dispatch -------------------------------------------------------------------
    def handle_any(self):
        split = urlsplit(self.path)
        self.path_only = split.path
        # PHP's parse_str: '+' is a space, %XX is a byte, UTF-8 text.
        self.query = dict(parse_qsl(split.query, keep_blank_values=True))
        if self.path_only == "/__mock/summary" and not self.websocket_only:
            with self.state.lock:
                body = {
                    "requests": self.state.requests,
                    "milestones": self.state.milestones,
                    "violations": self.state.violations,
                }
            return self.send_json(200, body)
        if self.websocket_only:
            if self.command == "GET" and self.path_only.startswith("/app/"):
                return self.websocket()
            return self.error(404, "NOT_FOUND", "Not found.")
        prefix = f"/api/apps/{self.state.app_id}"
        if not self.path_only.startswith(prefix + "/"):
            self.state.violation(self.path_only, "not under /api/apps/{appId}")
            return self.error(404, "NOT_FOUND", "Not found.")
        route = self.path_only[len(prefix):]
        raw = self.read_body()
        key = f"{self.command} {re.sub(r'/[0-9]+', '/{id}', route)}"
        self.state.count(key)
        try:
            if self.headers.get("X-Mozia-App-Key") != self.state.app_key:
                raise Violation("X-Mozia-App-Key missing or wrong")
            if "X-Mozia-Api-Key" in self.headers:
                raise Violation("a server-key header was sent (D1)")
            accept = self.headers.get("Accept") or ""
            if not accept.startswith("application/json"):
                raise Violation(f"Accept {accept!r} does not put JSON first")
            return self.route(route, raw)
        except Violation as v:
            self.state.violation(key, str(v))
            return self.error(400, "MOCK_CONTRACT_VIOLATION", str(v))

    do_GET = do_POST = do_PUT = do_PATCH = do_DELETE = handle_any

    def route(self, route, raw):
        s = self.state
        m = re.fullmatch(r"/auth/(signup|login|logout|me)", route)
        if m:
            return self.auth(m.group(1), raw)
        m = re.fullmatch(r"/collections/([0-9]+)/records(?:/([0-9]+))?", route)
        if m:
            return self.records(int(m.group(1)), int(m.group(2)) if m.group(2) else None, raw)
        m = re.fullmatch(r"/files(?:/([0-9]+))?", route)
        if m:
            return self.files(int(m.group(1)) if m.group(1) else None, raw)
        m = re.fullmatch(r"/realtime/(subscribe|heartbeat|unsubscribe)|/broadcasting/auth", route)
        if m:
            return self.realtime(route, raw)
        return self.error(404, "NOT_FOUND", "Not found.")

    # --- auth -----------------------------------------------------------------------
    def auth(self, action, raw):
        s = self.state
        if action == "signup":
            if self.command != "POST":
                return self.error(405, "METHOD_NOT_ALLOWED", "Method not allowed.")
            b = self.json_body(raw)
            for field in ("name", "email", "password", "password_confirmation"):
                if not isinstance(b.get(field), str) or not b[field]:
                    return self.error(422, "VALIDATION_ERROR", "Validation failed.", {field: [f"The {field} field is required."]})
            if b["password"] != b["password_confirmation"]:
                return self.error(422, "VALIDATION_ERROR", "Validation failed.", {"password": ["The password field confirmation does not match."]})
            extra = set(b) - {"name", "email", "password", "password_confirmation", "device_info"}
            if extra:
                raise Violation(f"unexpected signup fields {sorted(extra)}")
            with s.lock:
                if b["email"] in s.users:
                    return self.error(422, "VALIDATION_ERROR", "Validation failed.", {"email": ["The email has already been taken."]})
                user = {"id": s.next_id(), "name": b["name"], "email": b["email"], "password": b["password"]}
                s.users[b["email"]] = user
            return self.session_response(201, user, "User registered successfully.")
        if action == "login":
            b = self.json_body(raw)
            user = s.users.get(b.get("email"))
            if user is None or user["password"] != b.get("password"):
                return self.error(422, "VALIDATION_ERROR", "Validation failed.", {"email": ["These credentials do not match our records."]})
            return self.session_response(200, user, "Login successful.")
        uid = self.need_session()
        if uid is None:
            return self.error(401, "UNAUTHENTICATED", "Unauthenticated.")
        user = next(u for u in s.users.values() if u["id"] == uid)
        if action == "me":
            return self.send_json(200, {"success": True, "data": {"user": self.user_json(user)}})
        # logout
        b = self.json_body(raw)
        if not isinstance(b.get("delete_installation"), bool):
            raise Violation("logout without a boolean delete_installation")
        with s.lock:
            s.sessions.pop(self.headers.get("X-Mozia-Session-Token"), None)
        return self.send_json(200, {"success": True, "message": "Logged out successfully."})

    @staticmethod
    def user_json(user):
        return {"id": user["id"], "name": user["name"], "email": user["email"]}

    def session_response(self, status, user, message):
        token = secrets.token_hex(20)
        with self.state.lock:
            self.state.sessions[token] = user["id"]
        return self.send_json(status, {
            "success": True,
            "message": message,
            "data": {
                "user": self.user_json(user),
                "session_token": token,
                "session": {"id": self.state.next_id(), "expires_at": None},
            },
        })

    # --- records --------------------------------------------------------------------
    def records(self, cid, rid, raw):
        s = self.state
        name, coll = s.collection_by_id(cid)
        if coll is None:
            return self.error(404, "NOT_FOUND", "Collection not found.")
        uid = self.need_session()
        if uid is None:
            return self.error(401, "UNAUTHENTICATED", "Unauthenticated.")
        if rid is None and self.command == "GET":
            return self.query_records(cid, uid)
        if rid is None and self.command == "POST":
            b = self.json_body(raw)
            if set(b) - {"data", "acl"} or not isinstance(b.get("data"), dict):
                raise Violation(f"record write body {sorted(b)} is not {{data[, acl]}}")
            if self.invalid(coll, b["data"]):
                return None
            t = now()
            rec = {"id": s.next_id(), "app_id": s.app_id, "collection_id": cid, "data": b["data"],
                   "acl": b.get("acl") or {"owner": uid}, "created_by": uid, "created_at": t, "updated_at": t}
            with s.lock:
                s.records[rec["id"]] = rec
            self.send_json(201, {"success": True, "data": record_json(rec, uid)})
            self.broadcast("record.created", name, rec)
            return None
        rec = s.records.get(rid)
        if rec is None or rec["collection_id"] != cid or rec["created_by"] != uid:
            return self.error(404, "NOT_FOUND", "Record not found.")
        if self.command == "GET":
            return self.send_json(200, {"success": True, "data": record_json(rec, uid)})
        if self.command in ("PUT", "PATCH"):
            b = self.json_body(raw)
            if not isinstance(b.get("data"), dict):
                raise Violation("record update without a data object")
            merged = dict(rec["data"], **b["data"]) if self.command == "PATCH" else b["data"]
            if self.invalid(coll, merged):
                return None
            with s.lock:
                rec["data"] = merged
                rec["updated_at"] = now()
            self.send_json(200, {"success": True, "data": record_json(rec, uid)})
            self.broadcast("record.updated", name, rec)
            return None
        if self.command == "DELETE":
            if raw:
                raise Violation("DELETE with a body")
            with s.lock:
                del s.records[rid]
            self.send_json(200, {"success": True, "message": "Record deleted successfully."})
            self.broadcast("record.deleted", name, rec)
            return None
        return self.error(405, "METHOD_NOT_ALLOWED", "Method not allowed.")

    def invalid(self, coll, data):
        """Answers 422 and returns True when [data] breaks the typed collection's schema."""
        n = data.get("n")
        if coll.get("typed") and n is not None and (isinstance(n, bool) or not isinstance(n, (int, float))):
            self.error(422, "VALIDATION_ERROR", "Validation failed.", {"data.n": ["The n field must be a number."]})
            return True
        return False

    def query_records(self, cid, uid):
        q = self.query
        known = {"where", "order", "limit", "skip", "cursor", "cursorDirection", "includeTotal"}
        if set(q) - known:
            raise Violation(f"unknown query parameters {sorted(set(q) - known)}")
        where = None
        if "where" in q:
            try:
                where = json.loads(q["where"])
            except ValueError as e:
                raise Violation(f"where is not JSON after PHP-style decoding: {q['where']!r} ({e})")
        rows = [r for r in self.state.records.values()
                if r["collection_id"] == cid and r["created_by"] == uid and matches(where, r["data"])]
        order = q.get("order", "created_at")
        field = order.lstrip("-")
        rows.sort(key=lambda r: (r.get(field) or r["data"].get(field) or "", r["id"]), reverse=order.startswith("-"))
        limit = int(q.get("limit", 20))
        skip = int(q.get("skip", 0))
        meta = {"limit": limit, "skip": skip, "next_cursor": None, "prev_cursor": None}
        if q.get("includeTotal") != "false":
            meta["total"] = len(rows)
        self.state.milestone(f"query where={json.dumps(where, ensure_ascii=False)}")
        return self.send_json(200, {"success": True, "data": [record_json(r, uid) for r in rows[skip:skip + limit]], "meta": meta})

    # --- files ----------------------------------------------------------------------
    def files(self, fid, raw):
        s = self.state
        uid = self.need_session()
        if uid is None:
            return self.error(401, "UNAUTHENTICATED", "Unauthenticated.")
        if fid is None and self.command == "POST":
            name, mime, content = self.multipart_file(raw)
            t = now()
            meta = {"id": s.next_id(), "app_id": s.app_id, "app_user_id": uid, "filename": name,
                    "mime_type": mime, "size": len(content), "created_at": t, "updated_at": t}
            with s.lock:
                s.files[meta["id"]] = (meta, content)
            return self.send_json(201, {"success": True, "data": meta})
        if fid is None and self.command == "GET":
            mine = [m for m, _ in s.files.values() if m["app_user_id"] == uid]
            limit, skip = int(self.query.get("limit", 20)), int(self.query.get("skip", 0))
            return self.send_json(200, {"success": True, "data": mine[skip:skip + limit],
                                        "meta": {"total": len(mine), "limit": limit, "skip": skip}})
        entry = s.files.get(fid)
        if entry is None or entry[0]["app_user_id"] != uid:
            return self.error(404, "NOT_FOUND", "File not found.")
        if self.command == "GET":
            meta, content = entry
            self.send_response(200)
            self.send_header("Content-Type", meta["mime_type"])
            self.send_header("Content-Length", str(len(content)))
            self.end_headers()
            self.wfile.write(content)
            log(f"GET {self.path_only} -> 200 ({len(content)} bytes)")
            return None
        if self.command == "DELETE":
            with s.lock:
                del s.files[fid]
            return self.send_json(200, {"success": True, "message": "File deleted successfully."})
        return self.error(405, "METHOD_NOT_ALLOWED", "Method not allowed.")

    def multipart_file(self, raw):
        ctype = self.headers.get("Content-Type") or ""
        m = re.match(r"multipart/form-data;\s*boundary=(\S+)", ctype)
        if not m:
            raise Violation(f"upload Content-Type {ctype!r} is not multipart/form-data")
        boundary = m.group(1).strip('"').encode()
        for part in raw.split(b"--" + boundary)[1:]:
            if part.startswith(b"--"):
                break
            head, _, body = part.lstrip(b"\r\n").partition(b"\r\n\r\n")
            headers = {}
            for line in head.decode("utf-8").split("\r\n"):
                k, _, v = line.partition(":")
                headers[k.strip().lower()] = v.strip()
            disp = headers.get("content-disposition", "")
            if 'name="file"' in disp:
                fn = re.search(r'filename="([^"]*)"', disp)
                if not fn:
                    raise Violation("the file part has no filename")
                return fn.group(1), headers.get("content-type", "application/octet-stream"), body[:-2] if body.endswith(b"\r\n") else body
        raise Violation("no multipart part named file")

    # --- realtime (REST side) ---------------------------------------------------------
    def realtime(self, route, raw):
        s = self.state
        uid = self.need_session()
        if uid is None:
            return self.error(401, "UNAUTHENTICATED", "Unauthenticated.")
        conn_id = self.headers.get("X-Connection-Id")
        b = self.json_body(raw)
        if route == "/realtime/subscribe":
            conn = s.sockets.get(conn_id)
            if conn is None:
                raise Violation(f"X-Connection-Id {conn_id!r} is not an open socket's socket_id")
            coll = s.collections.get(b.get("collection"))
            if coll is None:
                return self.error(404, "NOT_FOUND", "Collection not found.")
            sub_id = secrets.token_hex(8)
            channel = f"private-realtime.{secrets.token_hex(12)}"
            with s.lock:
                s.subscriptions[sub_id] = {"collection": b["collection"], "where": b.get("where"), "channel": channel,
                                           "socket_id": conn_id, "user": uid}
            s.milestone("subscribe")
            return self.send_json(201, {"success": True, "data": {"subscription_id": sub_id, "channel": channel, "collection": b["collection"]}})
        if route == "/broadcasting/auth":
            if b.get("socket_id") != conn_id:
                raise Violation("broadcasting/auth socket_id differs from X-Connection-Id")
            sub = next((x for x in s.subscriptions.values() if x["channel"] == b.get("channel_name")), None)
            if sub is None or sub["socket_id"] != conn_id or sub["user"] != uid:
                return self.error(403, "FORBIDDEN", "This action is unauthorized.")
            s.milestone("channel_auth")
            return self.send_json(200, {"auth": f"{s.reverb_key}:{channel_signature(s, conn_id, sub['channel'])}"})
        if route == "/realtime/heartbeat":
            return self.send_json(200, {"success": True, "data": {"message": "Heartbeat received.", "active": True}})
        # unsubscribe
        with s.lock:
            sub = s.subscriptions.pop(b.get("subscription_id"), None)
        if sub is None or sub["collection"] != b.get("collection"):
            raise Violation(f"unsubscribe of an unknown subscription {b}")
        s.milestone("unsubscribe")
        return self.send_json(200, {"success": True, "data": {"message": "Unsubscribed successfully."}})

    def broadcast(self, event, collection, rec):
        s = self.state
        with s.lock:
            subs = [x for x in s.subscriptions.values() if x["collection"] == collection and x.get("joined")]
        for sub in subs:
            if not matches(sub["where"], rec["data"]):
                continue
            conn = s.sockets.get(sub["socket_id"])
            if conn is None:
                continue
            payload = {"subscription_id": next(k for k, v in s.subscriptions.items() if v is sub),
                       "type": event, "collection_id": rec["collection_id"],
                       "record": {"id": rec["id"], "data": rec["data"], "created_at": rec["created_at"], "updated_at": rec["updated_at"]},
                       "timestamp": now()}
            # Reverb sends `data` as a JSON string.
            conn.send_text(json.dumps({"event": event, "channel": sub["channel"], "data": json.dumps(payload, ensure_ascii=False)}, ensure_ascii=False))
            s.milestone(f"event {event}")

    # --- realtime (WebSocket side) ----------------------------------------------------
    def websocket(self):
        s = self.state
        key = self.path_only[len("/app/"):]
        if unquote(key) != s.reverb_key:
            self.state.violation("ws", f"wrong app key {key!r}")
            return self.error(404, "NOT_FOUND", "Unknown app.")
        if self.query.get("protocol") != "7":
            self.state.violation("ws", f"protocol {self.query.get('protocol')!r}, expected 7")
        ws_key = self.headers.get("Sec-WebSocket-Key")
        if (self.headers.get("Upgrade") or "").lower() != "websocket" or not ws_key:
            return self.error(400, "BAD_REQUEST", "Expected a WebSocket upgrade.")
        accept = base64.b64encode(hashlib.sha1((ws_key + WS_GUID).encode()).digest()).decode()
        self.send_response(101, "Switching Protocols")
        self.send_header("Upgrade", "websocket")
        self.send_header("Connection", "Upgrade")
        self.send_header("Sec-WebSocket-Accept", accept)
        self.end_headers()
        self.wfile.flush()
        conn = WsConnection(self.connection, self.rfile)
        socket_id = f"{secrets.randbelow(10**9)}.{secrets.randbelow(10**9)}"
        with s.lock:
            s.sockets[socket_id] = conn
        s.milestone("ws_open")
        log(f"WS open {socket_id}")
        conn.send_text(json.dumps({"event": "pusher:connection_established",
                                   "data": json.dumps({"socket_id": socket_id, "activity_timeout": 30})}))
        try:
            for text in conn.messages():
                try:
                    msg = json.loads(text)
                except ValueError:
                    s.violation("ws", f"non-JSON frame {text[:80]!r}")
                    continue
                event, data = msg.get("event"), msg.get("data") or {}
                if event == "pusher:ping":
                    conn.send_text(json.dumps({"event": "pusher:pong", "data": "{}"}))
                elif event == "pusher:subscribe":
                    ch = data.get("channel")
                    sub = next((x for x in s.subscriptions.values() if x["channel"] == ch), None)
                    want = f"{s.reverb_key}:{channel_signature(s, socket_id, ch)}" if sub else None
                    if sub is None or sub["socket_id"] != socket_id or data.get("auth") != want:
                        s.violation("ws", f"pusher:subscribe to {ch!r} with a wrong or foreign signature")
                        conn.send_text(json.dumps({"event": "pusher:subscription_error", "channel": ch,
                                                   "data": json.dumps({"type": "AuthError", "status": 403})}))
                        continue
                    sub["joined"] = True
                    s.milestone("joined")
                    conn.send_text(json.dumps({"event": "pusher_internal:subscription_succeeded", "channel": ch, "data": "{}"}))
                elif event == "pusher:unsubscribe":
                    s.milestone("pusher_unsubscribe")
                else:
                    s.violation("ws", f"unexpected event {event!r}")
        finally:
            with s.lock:
                s.sockets.pop(socket_id, None)
            if conn.closed_cleanly:
                s.milestone("ws_closed_1000")
            log(f"WS closed {socket_id} code={conn.close_code}")
            self.close_connection = True


def channel_signature(state, socket_id, channel):
    return hmac.new(state.reverb_secret, f"{socket_id}:{channel}".encode(), hashlib.sha256).hexdigest()


class WsConnection:
    """RFC 6455 server side: masked client frames in, unmasked frames out."""

    def __init__(self, sock, rfile):
        self.sock = sock
        self.rfile = rfile
        self.lock = threading.Lock()
        self.close_code = None
        self.closed_cleanly = False

    def _send(self, opcode, payload):
        header = bytes([0x80 | opcode])
        n = len(payload)
        if n < 126:
            header += bytes([n])
        elif n < 65536:
            header += bytes([126]) + struct.pack("!H", n)
        else:
            header += bytes([127]) + struct.pack("!Q", n)
        with self.lock:
            try:
                self.sock.sendall(header + payload)
            except OSError:
                pass

    def send_text(self, text):
        self._send(0x1, text.encode("utf-8"))

    def _read(self, n):
        data = self.rfile.read(n)
        if len(data) < n:
            raise EOFError
        return data

    def messages(self):
        buf = b""
        while True:
            try:
                b1, b2 = self._read(2)
            except (EOFError, OSError, ValueError):
                return
            fin, opcode, masked, n = b1 & 0x80, b1 & 0x0F, b2 & 0x80, b2 & 0x7F
            if n == 126:
                n = struct.unpack("!H", self._read(2))[0]
            elif n == 127:
                n = struct.unpack("!Q", self._read(8))[0]
            mask = self._read(4) if masked else None
            payload = self._read(n)
            if mask:
                payload = bytes(c ^ mask[i % 4] for i, c in enumerate(payload))
            if opcode == 0x8:
                self.close_code = struct.unpack("!H", payload[:2])[0] if len(payload) >= 2 else None
                self.closed_cleanly = self.close_code == 1000
                self._send(0x8, payload[:2])
                return
            if opcode == 0x9:
                self._send(0xA, payload)
                continue
            if opcode in (0x1, 0x0):
                buf += payload
                if fin:
                    yield buf.decode("utf-8")
                    buf = b""


def main():
    p = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    p.add_argument("--host", default="127.0.0.1")
    p.add_argument("--port", type=int, default=18144)
    p.add_argument("--ws-port", type=int, default=18194)
    p.add_argument("--app-id", type=int, default=3_000_000_000)
    p.add_argument("--app-key", default="mock-client-key")
    p.add_argument("--reverb-key", default="mock-reverb-key")
    args = p.parse_args()
    collections = {
        "notes": {"id": 3_000_000_010, "typed": False},
        "typed": {"id": 3_000_000_011, "typed": True},
    }
    state = State(args.app_id, args.app_key, args.reverb_key, os.urandom(32), collections)
    rest = type("RestHandler", (Handler,), {"state": state, "websocket_only": False})
    ws = type("WsHandler", (Handler,), {"state": state, "websocket_only": True})
    servers = [ThreadingHTTPServer((args.host, args.port), rest), ThreadingHTTPServer((args.host, args.ws_port), ws)]
    for srv in servers:
        srv.daemon_threads = True
        threading.Thread(target=srv.serve_forever, daemon=True).start()
    log(f"mock Core on http://{args.host}:{args.port} (app {args.app_id}, collections {collections}), "
        f"Reverb on ws://{args.host}:{args.ws_port}")
    try:
        threading.Event().wait()
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    sys.exit(main())
