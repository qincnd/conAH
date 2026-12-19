#!/usr/bin/env python3
"""
ConAH Windows 配对与双向共享剪贴板客户端（零第三方依赖，纯 Python 标准库 + Win32 ctypes）。

新增能力（v0.3.0）：
  - UDP 49317 局域网/热点自动发现 & 已配对设备 IP 自动刷新（换 Wi-Fi/热点免重填 IP）
  - 文本 + 图片（PNG / Win32 CF_DIB 双向无损编解码）全自动剪贴板同步
  - `--discover` 查看同网段设备，`--pair auto --code 123456` 免手输 IP 自动配对
  - `--send-image <png>` 一键测试推送图片到手机剪贴板

用法：
  1. 扫描同网段 ConAH 设备：
       python tools/win_clipboard_sync.py --discover
  2. 免输 IP 自动配对（手机 WebUI 查看 6 位配对码）：
       python tools/win_clipboard_sync.py --pair auto --code 123456
  3. 持续双向同步（文本 + 图片 + 自动追踪 IP 变化）：
       python tools/win_clipboard_sync.py
"""
from __future__ import annotations

import argparse
import base64
import ctypes
import hashlib
import json
import platform
import random
import secrets
import socket
import struct
import threading
import time
import urllib.error
import urllib.request
import zlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

STATE_FILE = Path(__file__).resolve().parent / ".conah_win_state.json"
DEFAULT_PORT = 49316
UDP_DISCOVERY_PORT = 49317
DISCOVERY_PROTO = "conah-clip-v1"
MAX_TEXT_BYTES = 256 * 1024
MAX_IMAGE_BYTES = 8 * 1024 * 1024

# ---------------- 纯标准库 PNG ↔ Win32 CF_DIB 编解码 ----------------


def _png_chunk(tag: bytes, data: bytes) -> bytes:
    crc = zlib.crc32(tag + data) & 0xFFFFFFFF
    return struct.pack(">I", len(data)) + tag + data + struct.pack(">I", crc)


def _paeth(a: int, b: int, c: int) -> int:
    p = a + b - c
    pa = abs(p - a)
    pb = abs(p - b)
    pc = abs(p - c)
    if pa <= pb and pa <= pc:
        return a
    return b if pb <= pc else c


def dib_to_png(dib: bytes) -> bytes | None:
    if len(dib) < 40:
        return None
    bi_size, width, height, planes, bpp, comp, _img_sz, _xppm, _yppm, clr_used, _clr_imp = struct.unpack_from(
        "<IiiHHIIiiII", dib, 0
    )
    if bi_size < 40 or width <= 0 or height == 0 or planes != 1:
        return None
    if bpp not in (24, 32) or comp not in (0, 3):
        return None
    top_down = height < 0
    h = abs(height)
    if width > 8192 or h > 8192:
        return None

    offset = bi_size
    if comp == 3 and bi_size == 40:
        offset += 12
    if clr_used > 0:
        offset += clr_used * 4

    bpp_bytes = bpp // 8
    stride = ((width * bpp + 31) // 32) * 4
    if offset + stride * h > len(dib):
        return None

    # 判断 32-bit DIB 是否全零 alpha（Windows GDI 截屏常见，需修正为不透明 255）
    force_opaque = True
    if bpp == 32:
        sample_step = max(1, h // 16)
        for y in range(0, h, sample_step):
            row_off = offset + y * stride
            if any(dib[row_off + x * 4 + 3] != 0 for x in range(0, width, max(1, width // 32))):
                force_opaque = False
                break

    raw_rows = bytearray()
    for out_y in range(h):
        src_y = out_y if top_down else (h - 1 - out_y)
        row_off = offset + src_y * stride
        raw_rows.append(0)  # PNG filter type 0
        if bpp == 32:
            if force_opaque:
                for x in range(width):
                    i = row_off + x * 4
                    raw_rows.extend((dib[i + 2], dib[i + 1], dib[i], 255))
            else:
                for x in range(width):
                    i = row_off + x * 4
                    raw_rows.extend((dib[i + 2], dib[i + 1], dib[i], dib[i + 3]))
        else:
            for x in range(width):
                i = row_off + x * 3
                raw_rows.extend((dib[i + 2], dib[i + 1], dib[i], 255))

    ihdr = struct.pack(">IIBBBBB", width, h, 8, 6, 0, 0, 0)
    idat = zlib.compress(bytes(raw_rows), 6)
    return b"\x89PNG\r\n\x1a\n" + _png_chunk(b"IHDR", ihdr) + _png_chunk(b"IDAT", idat) + _png_chunk(b"IEND", b"")


def png_to_dib(png: bytes) -> bytes | None:
    if len(png) < 33 or not png.startswith(b"\x89PNG\r\n\x1a\n"):
        return None
    pos = 8
    width = height = bit_depth = color_type = interlace = 0
    idat_parts: list[bytes] = []
    palette: bytes = b""
    trns: bytes = b""

    while pos + 8 <= len(png):
        length, ctype = struct.unpack_from(">I4s", png, pos)
        pos += 8
        if pos + length + 4 > len(png):
            return None
        chunk = png[pos : pos + length]
        pos += length + 4
        if ctype == b"IHDR":
            width, height, bit_depth, color_type, comp, filt, interlace = struct.unpack(">IIBBBBB", chunk)
            if bit_depth != 8 or comp != 0 or filt != 0 or interlace != 0:
                return None
            if width <= 0 or height <= 0 or width > 8192 or height > 8192:
                return None
        elif ctype == b"PLTE":
            palette = chunk
        elif ctype == b"tRNS":
            trns = chunk
        elif ctype == b"IDAT":
            idat_parts.append(chunk)
        elif ctype == b"IEND":
            break

    ch_map = {0: 1, 2: 3, 3: 1, 4: 2, 6: 4}
    bpp = ch_map.get(color_type)
    if not bpp or not idat_parts:
        return None

    try:
        raw = zlib.decompress(b"".join(idat_parts))
    except Exception:
        return None

    row_len = width * bpp
    if len(raw) < (row_len + 1) * height:
        return None

    rows: list[bytearray] = []
    prev = bytearray(row_len)
    idx = 0
    for _ in range(height):
        ftype = raw[idx]
        idx += 1
        cur = bytearray(raw[idx : idx + row_len])
        idx += row_len
        if ftype == 1:
            for i in range(bpp, row_len):
                cur[i] = (cur[i] + cur[i - bpp]) & 0xFF
        elif ftype == 2:
            for i in range(row_len):
                cur[i] = (cur[i] + prev[i]) & 0xFF
        elif ftype == 3:
            for i in range(row_len):
                a = cur[i - bpp] if i >= bpp else 0
                cur[i] = (cur[i] + ((a + prev[i]) >> 1)) & 0xFF
        elif ftype == 4:
            for i in range(row_len):
                a = cur[i - bpp] if i >= bpp else 0
                b = prev[i]
                c = prev[i - bpp] if i >= bpp else 0
                cur[i] = (cur[i] + _paeth(a, b, c)) & 0xFF
        elif ftype != 0:
            return None
        rows.append(cur)
        prev = cur

    # 生成 32-bit bottom-up BGRA DIB
    pixels = bytearray(width * height * 4)
    dst = 0
    for y in range(height - 1, -1, -1):
        row = rows[y]
        if color_type == 6:  # RGBA
            for x in range(width):
                s = x * 4
                pixels[dst : dst + 4] = bytes((row[s + 2], row[s + 1], row[s], row[s + 3]))
                dst += 4
        elif color_type == 2:  # RGB
            for x in range(width):
                s = x * 3
                pixels[dst : dst + 4] = bytes((row[s + 2], row[s + 1], row[s], 255))
                dst += 4
        elif color_type == 0:  # Gray
            for x in range(width):
                g = row[x]
                pixels[dst : dst + 4] = bytes((g, g, g, 255))
                dst += 4
        elif color_type == 4:  # Gray + Alpha
            for x in range(width):
                s = x * 2
                g = row[s]
                pixels[dst : dst + 4] = bytes((g, g, g, row[s + 1]))
                dst += 4
        elif color_type == 3:  # Palette
            for x in range(width):
                pi = row[x]
                po = pi * 3
                r, g, b = (palette[po], palette[po + 1], palette[po + 2]) if po + 2 < len(palette) else (0, 0, 0)
                a = trns[pi] if pi < len(trns) else 255
                pixels[dst : dst + 4] = bytes((b, g, r, a))
                dst += 4

    hdr = struct.pack("<IiiHHIIiiII", 40, width, height, 1, 32, 0, len(pixels), 2835, 2835, 0, 0)
    return hdr + bytes(pixels)


# ---------------- Win32 剪贴板读写（文本 + 图片） ----------------

CF_DIB = 8
CF_UNICODETEXT = 13
GMEM_MOVEABLE = 0x0002

user32 = ctypes.windll.user32
kernel32 = ctypes.windll.kernel32
user32.OpenClipboard.argtypes = [ctypes.c_void_p]
user32.GetClipboardData.restype = ctypes.c_void_p
user32.SetClipboardData.argtypes = [ctypes.c_uint, ctypes.c_void_p]
user32.IsClipboardFormatAvailable.argtypes = [ctypes.c_uint]
user32.RegisterClipboardFormatW.argtypes = [ctypes.c_wchar_p]
user32.RegisterClipboardFormatW.restype = ctypes.c_uint
user32.GetClipboardSequenceNumber.restype = ctypes.c_uint
kernel32.GlobalLock.argtypes = [ctypes.c_void_p]
kernel32.GlobalLock.restype = ctypes.c_void_p
kernel32.GlobalUnlock.argtypes = [ctypes.c_void_p]
kernel32.GlobalSize.argtypes = [ctypes.c_void_p]
kernel32.GlobalSize.restype = ctypes.c_size_t
kernel32.GlobalAlloc.argtypes = [ctypes.c_uint, ctypes.c_size_t]
kernel32.GlobalAlloc.restype = ctypes.c_void_p

CF_PNG = user32.RegisterClipboardFormatW("PNG")


def _open_clipboard_retry() -> bool:
    for _ in range(6):
        if user32.OpenClipboard(None):
            return True
        time.sleep(0.04)
    return False


def _read_handle_bytes(h: int) -> bytes | None:
    if not h:
        return None
    sz = kernel32.GlobalSize(h)
    if sz <= 0 or sz > MAX_IMAGE_BYTES * 2:
        return None
    ptr = kernel32.GlobalLock(h)
    if not ptr:
        return None
    try:
        return ctypes.string_at(ptr, sz)
    finally:
        kernel32.GlobalUnlock(h)


def _alloc_and_copy(data: bytes) -> int:
    h = kernel32.GlobalAlloc(GMEM_MOVEABLE, len(data))
    if not h:
        return 0
    ptr = kernel32.GlobalLock(h)
    if not ptr:
        return 0
    ctypes.memmove(ptr, data, len(data))
    kernel32.GlobalUnlock(h)
    return h


def read_win_clipboard() -> tuple[str, bytes | str] | None:
    """返回 ('text', str) 或 ('image', png_bytes) 或 None"""
    if not _open_clipboard_retry():
        return None
    try:
        if user32.IsClipboardFormatAvailable(CF_UNICODETEXT):
            h = user32.GetClipboardData(CF_UNICODETEXT)
            if h:
                ptr = kernel32.GlobalLock(h)
                if ptr:
                    try:
                        txt = ctypes.wstring_at(ptr)
                        if txt:
                            return ("text", txt)
                    finally:
                        kernel32.GlobalUnlock(h)
        if CF_PNG and user32.IsClipboardFormatAvailable(CF_PNG):
            raw = _read_handle_bytes(user32.GetClipboardData(CF_PNG))
            if raw and raw.startswith(b"\x89PNG\r\n\x1a\n") and len(raw) <= MAX_IMAGE_BYTES:
                return ("image", raw)
        if user32.IsClipboardFormatAvailable(CF_DIB):
            dib = _read_handle_bytes(user32.GetClipboardData(CF_DIB))
            if dib:
                png = dib_to_png(dib)
                if png and len(png) <= MAX_IMAGE_BYTES:
                    return ("image", png)
        return None
    finally:
        user32.CloseClipboard()


def set_win_clipboard_text(text: str) -> bool:
    data = (text + "\x00").encode("utf-16-le")
    if not _open_clipboard_retry():
        return False
    try:
        user32.EmptyClipboard()
        h = _alloc_and_copy(data)
        return bool(h and user32.SetClipboardData(CF_UNICODETEXT, h))
    finally:
        user32.CloseClipboard()


def set_win_clipboard_image(png_bytes: bytes) -> bool:
    dib = png_to_dib(png_bytes)
    if not dib:
        return False
    if not _open_clipboard_retry():
        return False
    try:
        user32.EmptyClipboard()
        ok_dib = False
        h_dib = _alloc_and_copy(dib)
        if h_dib:
            ok_dib = bool(user32.SetClipboardData(CF_DIB, h_dib))
        if CF_PNG:
            h_png = _alloc_and_copy(png_bytes)
            if h_png:
                user32.SetClipboardData(CF_PNG, h_png)
        return ok_dib
    finally:
        user32.CloseClipboard()


def sha256_hex(raw: bytes) -> str:
    return hashlib.sha256(raw).hexdigest()


def detect_local_ipv4(peer_hint: str | None = None) -> str:
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.connect((peer_hint or "8.8.8.8", 80))
        return s.getsockname()[0]
    except OSError:
        return "127.0.0.1"
    finally:
        s.close()


def load_state() -> dict:
    if STATE_FILE.exists():
        try:
            return json.loads(STATE_FILE.read_text(encoding="utf-8"))
        except Exception:
            pass
    return {
        "deviceId": "win-" + secrets.token_hex(4),
        "deviceName": platform.node() or "ConAH-Win",
        "port": DEFAULT_PORT,
        "paired": [],
    }


def save_state(state: dict) -> None:
    STATE_FILE.write_text(json.dumps(state, ensure_ascii=False, indent=2), encoding="utf-8")


def http_post_json(url: str, payload: dict, token: str | None = None, timeout: float = 8.0) -> dict:
    data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
    headers = {"Content-Type": "application/json; charset=utf-8"}
    if token:
        headers["X-ConAH-Token"] = token
    req = urllib.request.Request(url, data=data, headers=headers, method="POST")
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            return json.loads(resp.read().decode("utf-8"))
    except urllib.error.HTTPError as e:
        raw = e.read().decode("utf-8", errors="replace")
        try:
            return json.loads(raw)
        except Exception:
            return {"ok": False, "error": f"HTTP {e.code}: {raw}"}


# ---------------- UDP 49317 自动发现 ----------------


class LanDiscovery:
    def __init__(self, rt: "SyncRuntime"):
        self.rt = rt
        self.stop_evt = threading.Event()
        self.sock: socket.socket | None = None
        self.discovered: dict[str, dict] = {}

    def start(self) -> None:
        try:
            s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            s.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
            s.settimeout(1.0)
            s.bind(("0.0.0.0", UDP_DISCOVERY_PORT))
            self.sock = s
            threading.Thread(target=self._listen_loop, daemon=True).start()
            threading.Thread(target=self._beacon_loop, daemon=True).start()
            self.send_broadcast("probe")
        except Exception as e:
            print(f"[LAN] UDP 发现启动失败 (端口 {UDP_DISCOVERY_PORT}): {e}")

    def stop(self) -> None:
        self.stop_evt.set()
        if self.sock:
            try:
                self.sock.close()
            except Exception:
                pass

    def _payload(self, op: str) -> bytes:
        return json.dumps(
            {
                "proto": DISCOVERY_PROTO,
                "op": op,
                "deviceId": self.rt.state["deviceId"],
                "deviceName": self.rt.state["deviceName"],
                "type": "windows",
                "port": self.rt.state["port"],
            },
            ensure_ascii=False,
        ).encode("utf-8")

    def send_broadcast(self, op: str = "hello") -> None:
        if not self.sock:
            return
        data = self._payload(op)
        targets = {"255.255.255.255"}
        try:
            local_ip = detect_local_ipv4()
            parts = local_ip.split(".")
            if len(parts) == 4 and not local_ip.startswith("127."):
                targets.add(f"{parts[0]}.{parts[1]}.{parts[2]}.255")
        except Exception:
            pass
        for t in targets:
            try:
                self.sock.sendto(data, (t, UDP_DISCOVERY_PORT))
            except Exception:
                pass

    def _beacon_loop(self) -> None:
        while not self.stop_evt.wait(15.0):
            self.send_broadcast("hello")

    def _listen_loop(self) -> None:
        assert self.sock is not None
        while not self.stop_evt.is_set():
            try:
                raw, addr = self.sock.recvfrom(2048)
            except socket.timeout:
                continue
            except OSError:
                break
            remote_ip, remote_port = addr
            try:
                msg = json.loads(raw.decode("utf-8", errors="replace"))
            except Exception:
                continue
            if msg.get("proto") != DISCOVERY_PROTO:
                continue
            pid = str(msg.get("deviceId", "")).strip()
            if not pid or pid == self.rt.state["deviceId"]:
                continue
            peer_info = {
                "id": pid,
                "name": msg.get("deviceName") or pid,
                "type": msg.get("type") or "android",
                "host": remote_ip,
                "port": int(msg.get("port", 49315)),
                "lastSeen": time.time(),
            }
            self.discovered[pid] = peer_info
            self.rt.update_paired_endpoint(pid, remote_ip, peer_info["port"], peer_info["name"])
            if msg.get("op") == "probe":
                try:
                    self.sock.sendto(self._payload("hello"), (remote_ip, remote_port))
                except Exception:
                    pass


class SyncRuntime:
    def __init__(self, state: dict):
        self.state = state
        self.lock = threading.Lock()
        self.last_hash = ""
        self.last_text = ""
        self.last_kind = "text"
        self.pairing_code = str(random.randint(100000, 999999))
        self.pairing_expires = time.time() + 300

    def upsert_peer(self, peer: dict) -> None:
        with self.lock:
            self.state["paired"] = [p for p in self.state["paired"] if p.get("id") != peer["id"]]
            self.state["paired"].append(peer)
            save_state(self.state)

    def update_paired_endpoint(self, peer_id: str, host: str, port: int, name: str | None = None) -> None:
        with self.lock:
            changed = False
            for p in self.state.get("paired", []):
                if p.get("id") == peer_id:
                    if p.get("host") != host or p.get("port") != port:
                        old = f"{p.get('host')}:{p.get('port')}"
                        p["host"] = host
                        p["port"] = port
                        if name:
                            p["name"] = name
                        changed = True
                        print(f"[LAN] 自动更新已配对设备地址: {p.get('name')} {old} → {host}:{port}")
            if changed:
                save_state(self.state)

    def push_text_to_all(self, text: str) -> int:
        cnt = 0
        for p in list(self.state.get("paired", [])):
            host, port, tok = p.get("host"), p.get("port", 49315), p.get("token")
            if not host or not tok:
                continue
            try:
                res = http_post_json(
                    f"http://{host}:{port}/api/clip/push",
                    {
                        "kind": "text",
                        "text": text,
                        "sourceId": self.state["deviceId"],
                        "sourceName": self.state["deviceName"],
                        "ts": int(time.time() * 1000),
                    },
                    token=tok,
                )
                if res.get("ok"):
                    cnt += 1
            except Exception as e:
                print(f"[SYNC] 推送文本失败 → {p.get('name')} ({host}:{port}): {e}")
        return cnt

    def push_image_to_all(self, png_bytes: bytes) -> int:
        cnt = 0
        b64 = base64.b64encode(png_bytes).decode("ascii")
        for p in list(self.state.get("paired", [])):
            host, port, tok = p.get("host"), p.get("port", 49315), p.get("token")
            if not host or not tok:
                continue
            try:
                res = http_post_json(
                    f"http://{host}:{port}/api/clip/push",
                    {
                        "kind": "image",
                        "mime": "image/png",
                        "imageBase64": b64,
                        "sourceId": self.state["deviceId"],
                        "sourceName": self.state["deviceName"],
                        "ts": int(time.time() * 1000),
                    },
                    token=tok,
                    timeout=15.0,
                )
                if res.get("ok"):
                    cnt += 1
            except Exception as e:
                print(f"[SYNC] 推送图片失败 → {p.get('name')} ({host}:{port}): {e}")
        return cnt


def make_handler(rt: SyncRuntime):
    class Handler(BaseHTTPRequestHandler):
        def log_message(self, fmt, *args):
            pass

        def _send_json(self, code: int, obj: dict):
            raw = json.dumps(obj, ensure_ascii=False).encode("utf-8")
            self.send_response(code)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(raw)))
            self.end_headers()
            self.wfile.write(raw)

        def do_GET(self):
            if self.path.startswith("/api/info"):
                self._send_json(
                    200,
                    {
                        "ok": True,
                        "deviceId": rt.state["deviceId"],
                        "deviceName": rt.state["deviceName"],
                        "type": "windows",
                        "port": rt.state["port"],
                        "imageSync": True,
                        "pairingActive": time.time() < rt.pairing_expires,
                    },
                )
            elif self.path.startswith("/api/clip/latest"):
                tok = (self.headers.get("X-ConAH-Token") or "").strip()
                if not any(p.get("token") == tok for p in rt.state.get("paired", [])):
                    return self._send_json(401, {"ok": False, "error": "unauthorized"})
                self._send_json(
                    200,
                    {"ok": True, "kind": rt.last_kind, "text": rt.last_text, "hash": rt.last_hash},
                )
            else:
                self._send_json(404, {"ok": False, "error": "not found"})

        def do_POST(self):
            length = int(self.headers.get("Content-Length") or "0")
            if length > MAX_IMAGE_BYTES * 2:
                return self._send_json(413, {"ok": False, "error": "payload too large"})
            body = self.rfile.read(length).decode("utf-8", errors="replace") if length > 0 else "{}"
            try:
                data = json.loads(body)
            except Exception:
                return self._send_json(400, {"ok": False, "error": "invalid json"})

            if self.path.startswith("/api/pair/request"):
                code = str(data.get("code", "")).strip()
                if time.time() >= rt.pairing_expires or code != rt.pairing_code:
                    return self._send_json(403, {"ok": False, "error": "invalid or expired pairing code"})
                tok = secrets.token_hex(16)
                peer = {
                    "id": data.get("deviceId", self.client_address[0]),
                    "name": data.get("deviceName", "Android"),
                    "type": data.get("type", "android"),
                    "host": data.get("host") or self.client_address[0],
                    "port": int(data.get("port", 49315)),
                    "token": tok,
                }
                rt.upsert_peer(peer)
                print(f"[PAIR] 被动配对成功: {peer['name']} ({peer['host']}:{peer['port']})")
                self._send_json(
                    200,
                    {
                        "ok": True,
                        "token": tok,
                        "deviceId": rt.state["deviceId"],
                        "deviceName": rt.state["deviceName"],
                        "type": "windows",
                        "port": rt.state["port"],
                    },
                )
            elif self.path.startswith("/api/clip/push"):
                tok = (self.headers.get("X-ConAH-Token") or "").strip()
                peer = next((p for p in rt.state.get("paired", []) if p.get("token") == tok), None)
                if not peer:
                    return self._send_json(401, {"ok": False, "error": "unauthorized"})
                remote_ip = self.client_address[0]
                if remote_ip and remote_ip != "127.0.0.1" and peer.get("host") != remote_ip:
                    rt.update_paired_endpoint(peer["id"], remote_ip, peer.get("port", 49315))

                kind = str(data.get("kind", "text")).lower()
                if kind == "image":
                    b64 = str(data.get("imageBase64", ""))
                    try:
                        png_bytes = base64.b64decode(b64)
                    except Exception:
                        return self._send_json(400, {"ok": False, "error": "invalid base64"})
                    if not png_bytes or len(png_bytes) > MAX_IMAGE_BYTES:
                        return self._send_json(400, {"ok": False, "error": "empty or too large image"})
                    h = "img:" + sha256_hex(png_bytes)
                    if h == rt.last_hash:
                        return self._send_json(200, {"ok": True, "dedup": True})
                    rt.last_hash = h
                    rt.last_kind = "image"
                    rt.last_text = f"[图片 · {len(png_bytes) // 1024} KB]"
                    ok = set_win_clipboard_image(png_bytes)
                    print(f"[CLIP <<] 收到图片 ← {peer.get('name')} ({len(png_bytes) // 1024} KB, 写入={ok})")
                    return self._send_json(200, {"ok": True, "hash": h, "kind": "image", "written": ok})

                text = str(data.get("text", ""))
                if not text or len(text.encode("utf-8")) > MAX_TEXT_BYTES:
                    return self._send_json(400, {"ok": False, "error": "empty or too large"})
                h = "txt:" + sha256_hex(text.encode("utf-8"))
                if h == rt.last_hash:
                    return self._send_json(200, {"ok": True, "dedup": True})
                rt.last_hash = h
                rt.last_kind = "text"
                rt.last_text = text
                ok = set_win_clipboard_text(text)
                preview = text[:40].replace("\n", " ")
                print(f"[CLIP <<] 来自 {peer.get('name')} ({len(text)}字, 写入={ok}): {preview}")
                self._send_json(200, {"ok": True, "hash": h, "kind": "text", "written": ok})
            else:
                self._send_json(404, {"ok": False, "error": "not found"})

    return Handler


def main() -> int:
    ap = argparse.ArgumentParser(description="ConAH Windows 配对与双向共享剪贴板客户端（文本+图片+自动发现）")
    ap.add_argument("--discover", action="store_true", help="扫描同网段 ConAH 设备并退出")
    ap.add_argument("--pair", help="目标手机 IP，或传 auto 自动局域网发现（配合 --code 使用）")
    ap.add_argument("--peer-port", type=int, default=49315, help="目标手机同步端口（默认 49315）")
    ap.add_argument("--code", help="手机上显示的 6 位配对码")
    ap.add_argument("--port", type=int, default=DEFAULT_PORT, help="本机监听端口（默认 49316）")
    ap.add_argument("--send", help="立即推送一条文本到全部已配对设备并退出")
    ap.add_argument("--send-image", help="立即推送一张 PNG 图片到全部已配对设备并退出")
    ap.add_argument("--duration", type=float, default=0, help="运行指定秒数后退出（0 表示常驻）")
    args = ap.parse_args()

    state = load_state()
    state["port"] = args.port
    save_state(state)
    rt = SyncRuntime(state)
    lan = LanDiscovery(rt)
    lan.start()

    try:
        if args.discover:
            time.sleep(2.5)
            if not lan.discovered:
                print("[LAN] 未发现同网段 ConAH 设备（请确认同在 Wi-Fi 或热点下，且手机服务已开启）")
            else:
                print(f"[LAN] 发现 {len(lan.discovered)} 台设备:")
                for d in lan.discovered.values():
                    print(f"  - {d['name']} ({d['type']})  {d['host']}:{d['port']}  id={d['id']}")
            return 0

        if args.pair:
            if not args.code:
                print("[x] 配对需要 --code <6位配对码>")
                return 2
            target_host = args.pair
            target_port = args.peer_port
            if target_host.lower() == "auto":
                print("[LAN] 正在局域网自动搜索手机…")
                time.sleep(2.5)
                cands = [d for d in lan.discovered.values() if d.get("type") == "android"] or list(lan.discovered.values())
                if not cands:
                    print("[x] 未自动发现手机，请改用 --pair <手机IP> --code <配对码>")
                    return 1
                chosen = cands[0]
                target_host = chosen["host"]
                target_port = chosen["port"]
                print(f"[LAN] 已自动定位: {chosen['name']} ({target_host}:{target_port})")

            my_ip = detect_local_ipv4(target_host)
            res = http_post_json(
                f"http://{target_host}:{target_port}/api/pair/request",
                {
                    "deviceId": state["deviceId"],
                    "deviceName": state["deviceName"],
                    "type": "windows",
                    "host": my_ip,
                    "port": args.port,
                    "code": args.code.strip(),
                },
            )
            if not res.get("ok"):
                print(f"[x] 配对失败: {res}")
                return 1
            peer = {
                "id": res["deviceId"],
                "name": res["deviceName"],
                "type": res.get("type", "android"),
                "host": target_host,
                "port": int(res.get("port", target_port)),
                "token": res["token"],
            }
            rt.upsert_peer(peer)
            print(f"[PAIR] 配对成功: {peer['name']} ({peer['host']}:{peer['port']})，本机上报地址 {my_ip}:{args.port}")
            if not args.send and not args.send_image and args.duration == 0:
                return 0

        if args.send is not None:
            time.sleep(1.5)  # 给 UDP 自动发现刷新 IP 留出窗口
            cnt = rt.push_text_to_all(args.send)
            print(f"[SEND] 已推送文本给 {cnt} 台设备")
            return 0 if cnt > 0 else 1

        if args.send_image is not None:
            p = Path(args.send_image)
            if not p.is_file():
                print(f"[x] 图片不存在: {p}")
                return 2
            time.sleep(1.5)
            cnt = rt.push_image_to_all(p.read_bytes())
            print(f"[SEND] 已推送图片给 {cnt} 台设备")
            return 0 if cnt > 0 else 1

        init_clip = read_win_clipboard()
        if init_clip:
            k, val = init_clip
            rt.last_kind = k
            if k == "text" and isinstance(val, str):
                rt.last_text = val
                rt.last_hash = "txt:" + sha256_hex(val.encode("utf-8"))
            elif k == "image" and isinstance(val, bytes):
                rt.last_text = f"[图片 · {len(val) // 1024} KB]"
                rt.last_hash = "img:" + sha256_hex(val)

        srv = ThreadingHTTPServer(("0.0.0.0", args.port), make_handler(rt))
        threading.Thread(target=srv.serve_forever, daemon=True).start()
        print(
            f"[READY] Windows 剪贴板同步已启动: 0.0.0.0:{args.port} (UDP发现:{UDP_DISCOVERY_PORT}) "
            f"| 设备={state['deviceName']} | 配对码={rt.pairing_code}"
        )
        print(f"        已配对设备数: {len(state['paired'])} | 支持: 文本 + 图片(PNG/DIB) + 自动追踪IP")

        last_seq = user32.GetClipboardSequenceNumber()
        start = time.time()
        try:
            while True:
                time.sleep(0.4)
                seq = user32.GetClipboardSequenceNumber()
                if seq != last_seq:
                    last_seq = seq
                    cur = read_win_clipboard()
                    if cur:
                        k, val = cur
                        if k == "text" and isinstance(val, str) and len(val.encode("utf-8")) <= MAX_TEXT_BYTES:
                            h = "txt:" + sha256_hex(val.encode("utf-8"))
                            if h != rt.last_hash:
                                rt.last_hash = h
                                rt.last_kind = "text"
                                rt.last_text = val
                                cnt = rt.push_text_to_all(val)
                                print(f"[CLIP >>] 文本变化 ({len(val)}字) → 已推送给 {cnt} 台设备")
                        elif k == "image" and isinstance(val, bytes) and len(val) <= MAX_IMAGE_BYTES:
                            h = "img:" + sha256_hex(val)
                            if h != rt.last_hash:
                                rt.last_hash = h
                                rt.last_kind = "image"
                                rt.last_text = f"[图片 · {len(val) // 1024} KB]"
                                cnt = rt.push_image_to_all(val)
                                print(f"[CLIP >>] 图片变化 ({len(val) // 1024} KB) → 已推送给 {cnt} 台设备")
                if args.duration > 0 and time.time() - start >= args.duration:
                    break
        except KeyboardInterrupt:
            pass
        finally:
            srv.shutdown()
    finally:
        lan.stop()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
