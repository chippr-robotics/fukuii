#!/usr/bin/env python3
"""JSON-RPC over HTTP, WebSocket and IPC, standard library only (spec 037 S5, B-953).

The probes call a throwaway local node through these three transports. Each call returns a `Reply`: what came back,
or why nothing did. Nothing here raises for a node that misbehaves: a refused connection, a timeout, a body that is not
JSON or a closed socket is a `Reply` with `error` set, because a probe counts those rather than stops on them.

The WebSocket client is the least RFC 6455 a JSON-RPC exchange needs: the opening handshake, one masked text frame out,
and frames in until a text message is complete (ping answered, close and binary treated as no answer). It is not a
general client and accepts nothing but ws:// on a loopback probe node.
"""

from __future__ import annotations

import base64
import hashlib
import json
import os
import socket
import struct
import urllib.error
import urllib.parse
import urllib.request
from dataclasses import dataclass, field
from typing import Any

WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"  # RFC 6455 section 1.3
MAX_MESSAGE = 64 * 1024 * 1024  # the most a reply may hold before the client gives up on it


@dataclass
class Reply:
    """One exchange. `body` is the decoded JSON reply (an object or, for a batch, a list); `error` says why there is
    none. `status` is the HTTP status where there is one."""

    transport: str
    body: Any = None
    status: int | None = None
    error: str | None = None
    raw: bytes = field(default=b"", repr=False)

    @property
    def answered(self) -> bool:
        """A JSON-RPC answer came back: an object with a result or an error, or a non-empty batch of them."""
        if isinstance(self.body, dict):
            return "result" in self.body or "error" in self.body
        if isinstance(self.body, list):
            return bool(self.body) and all(isinstance(b, dict) for b in self.body)
        return False

    @property
    def error_code(self) -> int | None:
        if isinstance(self.body, dict) and isinstance(self.body.get("error"), dict):
            code = self.body["error"].get("code")
            return code if isinstance(code, int) else None
        return None


def request(method: str, params: Any = None, request_id: int = 1) -> dict[str, Any]:
    body: dict[str, Any] = {"jsonrpc": "2.0", "id": request_id, "method": method}
    if params is not None:
        body["params"] = params
    return body


def _decode(transport: str, raw: bytes, status: int | None = None) -> Reply:
    try:
        return Reply(transport, body=json.loads(raw), status=status, raw=raw)
    except (ValueError, UnicodeDecodeError) as e:
        return Reply(transport, status=status, error=f"not JSON: {e.__class__.__name__}", raw=raw)


def http_post(url: str, payload: bytes, timeout: float, headers: dict[str, str] | None = None) -> Reply:
    """POST `payload` as JSON. An HTTP error status is a reply, not an exception: its body is decoded if it is JSON."""
    hdrs = {"Content-Type": "application/json"}
    hdrs.update(headers or {})
    req = urllib.request.Request(url, data=payload, headers=hdrs, method="POST")
    # no proxy: the probe node is local, and a runner's HTTP(S)_PROXY must not see its traffic
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    try:
        with opener.open(req, timeout=timeout) as resp:
            raw = resp.read(MAX_MESSAGE + 1)
            return _decode("http", raw, resp.status)
    except urllib.error.HTTPError as e:
        raw = e.read(MAX_MESSAGE + 1) if e.fp else b""
        reply = _decode("http", raw, e.code)
        if reply.body is None:
            reply.error = f"HTTP {e.code}"
        return reply
    except (urllib.error.URLError, OSError, TimeoutError) as e:
        return Reply("http", error=_reason(e))


def http_rpc(url: str, method: str, params: Any = None, timeout: float = 5.0,
             headers: dict[str, str] | None = None) -> Reply:
    return http_post(url, json.dumps(request(method, params)).encode(), timeout, headers)


def ipc_rpc(path: str, method: str, params: Any = None, timeout: float = 5.0) -> Reply:
    return ipc_send(path, json.dumps(request(method, params)).encode(), timeout)


def ipc_send(path: str, payload: bytes, timeout: float) -> Reply:
    """Write one JSON document to the Unix socket and read until one complete JSON value has come back."""
    try:
        with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as s:
            s.settimeout(timeout)
            s.connect(path)
            s.sendall(payload + b"\n")
            buf = b""
            decoder = json.JSONDecoder()
            while len(buf) <= MAX_MESSAGE:
                chunk = s.recv(65536)
                if not chunk:
                    break
                buf += chunk
                try:
                    body, _ = decoder.raw_decode(buf.decode("utf-8").lstrip())
                    return Reply("ipc", body=body, raw=buf)
                except (ValueError, UnicodeDecodeError):
                    continue
            reason = "reply too large" if len(buf) > MAX_MESSAGE else "closed before a complete reply"
            return Reply("ipc", error=reason, raw=buf)
    except (OSError, TimeoutError) as e:
        return Reply("ipc", error=_reason(e))


def ws_rpc(url: str, method: str, params: Any = None, timeout: float = 5.0) -> Reply:
    return ws_send(url, json.dumps(request(method, params)).encode(), timeout)


def ws_send(url: str, payload: bytes, timeout: float, headers: dict[str, str] | None = None) -> Reply:
    """Open a WebSocket, send `payload` as one text message, return the first text message back, then close."""
    parts = urllib.parse.urlsplit(url)
    if parts.scheme != "ws":
        return Reply("ws", error=f"unsupported scheme {parts.scheme!r}")
    host, port = parts.hostname or "127.0.0.1", parts.port or 80
    path = parts.path or "/"
    key = base64.b64encode(os.urandom(16)).decode()
    lines = [f"GET {path} HTTP/1.1", f"Host: {host}:{port}", "Upgrade: websocket", "Connection: Upgrade",
             f"Sec-WebSocket-Key: {key}", "Sec-WebSocket-Version: 13"]
    lines += [f"{k}: {v}" for k, v in (headers or {}).items()]
    try:
        with socket.create_connection((host, port), timeout=timeout) as s:
            s.settimeout(timeout)
            s.sendall(("\r\n".join(lines) + "\r\n\r\n").encode())
            head = _read_until(s, b"\r\n\r\n", 65536)
            if head is None:
                return Reply("ws", error="no handshake reply")
            status_line, *header_lines = head.decode("latin-1").split("\r\n")
            status = _status_of(status_line)
            if status != 101:
                return Reply("ws", status=status, error=f"handshake refused: {status_line.strip()}")
            accept = _header(header_lines, "sec-websocket-accept")
            expected = accept_for(key)
            if accept != expected:
                return Reply("ws", status=status, error="bad Sec-WebSocket-Accept")
            s.sendall(_frame(0x1, payload))
            message = _read_message(s)
            try:
                s.sendall(_frame(0x8, struct.pack("!H", 1000)))
            except OSError:
                pass
            if isinstance(message, str):
                return Reply("ws", status=status, error=message)
            return _decode("ws", message, status)
    except (OSError, TimeoutError) as e:
        return Reply("ws", error=_reason(e))


def accept_for(key: str) -> str:
    """The Sec-WebSocket-Accept a server must answer `key` with (RFC 6455 section 4.2.2)."""
    return base64.b64encode(hashlib.sha1((key + WS_GUID).encode()).digest()).decode()


def _frame(opcode: int, data: bytes) -> bytes:
    """A client frame: FIN, the opcode, the mask bit and a random mask (RFC 6455 5.3)."""
    head = bytes([0x80 | opcode])
    n = len(data)
    if n < 126:
        head += bytes([0x80 | n])
    elif n < 1 << 16:
        head += bytes([0x80 | 126]) + struct.pack("!H", n)
    else:
        head += bytes([0x80 | 127]) + struct.pack("!Q", n)
    mask = os.urandom(4)
    return head + mask + _xor(data, mask)


def _xor(data: bytes, mask: bytes) -> bytes:
    """`data` XOR the repeated 4-byte `mask`, as one big-integer operation: a byte loop takes seconds on megabytes."""
    if not data:
        return b""
    n = len(data)
    key = (mask * (n // 4 + 1))[:n]
    return (int.from_bytes(data, "big") ^ int.from_bytes(key, "big")).to_bytes(n, "big")


def _read_message(s: socket.socket) -> bytes | str:
    """The next complete text message, or a reason there is none (a str)."""
    parts: list[bytes] = []
    total = 0
    while True:
        hdr = _read_exact(s, 2)
        if hdr is None:
            return "closed before a reply"
        fin, opcode, masked, n = hdr[0] & 0x80, hdr[0] & 0x0F, hdr[1] & 0x80, hdr[1] & 0x7F
        if n == 126:
            ext = _read_exact(s, 2)
            if ext is None:
                return "closed mid-frame"
            n = struct.unpack("!H", ext)[0]
        elif n == 127:
            ext = _read_exact(s, 8)
            if ext is None:
                return "closed mid-frame"
            n = struct.unpack("!Q", ext)[0]
        if n > MAX_MESSAGE or total + n > MAX_MESSAGE:
            return "reply too large"
        mask = _read_exact(s, 4) if masked else b""
        if masked and mask is None:
            return "closed mid-frame"
        data = _read_exact(s, n) if n else b""
        if data is None:
            return "closed mid-frame"
        if masked:
            data = _xor(data, mask)
        if opcode == 0x9:  # ping
            s.sendall(_frame(0xA, data))
            continue
        if opcode == 0xA:  # pong
            continue
        if opcode == 0x8:
            return "closed by the server"
        if opcode == 0x2:
            return "binary message"
        parts.append(data)
        total += n
        if fin:
            return b"".join(parts)


def _read_exact(s: socket.socket, n: int) -> bytes | None:
    buf = b""
    while len(buf) < n:
        chunk = s.recv(min(65536, n - len(buf)))
        if not chunk:
            return None
        buf += chunk
    return buf


def _read_until(s: socket.socket, marker: bytes, limit: int) -> bytes | None:
    buf = b""
    while marker not in buf:
        if len(buf) > limit:
            return None
        chunk = s.recv(1)
        if not chunk:
            return None
        buf += chunk
    return buf[: buf.index(marker)]


def _status_of(line: str) -> int | None:
    bits = line.split(" ", 2)
    return int(bits[1]) if len(bits) >= 2 and bits[1].isdigit() else None


def _header(lines: list[str], name: str) -> str | None:
    for line in lines:
        k, _, v = line.partition(":")
        if k.strip().lower() == name:
            return v.strip()
    return None


def _reason(e: BaseException) -> str:
    if isinstance(e, urllib.error.URLError) and e.reason is not None:
        e = e.reason if isinstance(e.reason, BaseException) else e
    if isinstance(e, (TimeoutError, socket.timeout)):
        return "timeout"
    if isinstance(e, ConnectionRefusedError):
        return "connection refused"
    if isinstance(e, FileNotFoundError):
        return "no socket"
    return f"{e.__class__.__name__}: {e}"
