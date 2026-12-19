#!/usr/bin/env python3
"""
ConAH MTA Windows 发送端 / 协议联调模拟器（BLE GATT Client + ECDH/AES-CTR + TLS/WSS/HTTPS ZIP Server）。

用途：
  1. 在 Windows 上利用本机蓝牙（bleak）发现附近开启 MTA/ConAH 广播的 Android 设备；
  2. 读取 GATT 00009954 (DeviceInfo) → ECDH (P-256) + AES-256-CTR 加密 P2pInfo → 写入 GATT 00009953；
  3. 启动自签名 TLS 服务端（同端口提供 /websocket 与 /download?taskId=...）：
       >> action:0:versionNegotiation?{"versions":[1],"version":1}
       << ack:0:versionNegotiation?{"version":1,...}
       >> action:1:sendRequest?{"taskId":...,"fileName":...,"fileCount":...,"totalSize":...}
       << ack:1:sendRequest
       << GET /download?taskId=...   → 下发 ZIP 流
       << action:99:status?{"type":1,...}
       >> ack:99:status
  4. 既可作为自动化端到端测试工具，也可作为未来 Windows 端发送客户端的基础原型。

依赖：pip install bleak cryptography

示例：
  # 方式 A：通过同热点/同局域网直连（不断手机热点，自动检测本机 WLAN IP）
  python tools/win_mta_sender.py test.txt --host auto

  # 方式 B：标准 MTA 模式（让手机通过 P2P 或 wlan0 STA 加入指定 SSID/PSK，模拟 HyperOS）
  python tools/win_mta_sender.py test.txt --ssid DIRECT-TestAP --psk 12345678
"""
from __future__ import annotations

import argparse
import asyncio
import base64
import datetime
import hashlib
import io
import json
import os
import random
import socket
import ssl
import struct
import sys
import tempfile
import urllib.parse
import zipfile
from pathlib import Path

from bleak import BleakClient, BleakScanner
from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec, rsa
from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes
from cryptography.x509.oid import NameOID

ADV_SERVICE_UUID = "00003331-0000-1000-8000-008123456789"
SCAN_NAME_UUID = "0000ffff-0000-1000-8000-00805f9b34fb"
CHAR_STATUS_UUID = "00009954-0000-1000-8000-00805f9b34fb"
CHAR_P2P_UUID = "00009953-0000-1000-8000-00805f9b34fb"


def parse_mta_name(adv, dev) -> str:
    sd = {k.lower(): v for k, v in (adv.service_data or {}).items()}
    raw = sd.get(SCAN_NAME_UUID)
    if raw and len(raw) >= 12:
        chunk = bytes(raw[10:min(len(raw), 26)])
        while chunk and chunk[-1] < 0x20:
            chunk = chunk[:-1]
        if chunk:
            try:
                s = chunk.decode("utf-8", errors="ignore").strip()
                if s:
                    return s
            except Exception:
                pass
    return dev.name or adv.local_name or ""
WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
AES_IV_16 = b"0102030405060708"


def detect_local_ipv4() -> str:
    """获取本机优先用于局域网/热点的 IPv4 地址。"""
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.connect(("8.8.8.8", 80))
        return s.getsockname()[0]
    except OSError:
        return "127.0.0.1"
    finally:
        s.close()


def generate_self_signed_ssl_context() -> tuple[ssl.SSLContext, list[Path]]:
    """生成临时自签名 TLS 证书（与 HyperOS / CatShare 发送端一致）。"""
    key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
    subject = issuer = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "ConAH-Win-MTA")])
    now = datetime.datetime.now(datetime.timezone.utc)
    cert = (
        x509.CertificateBuilder()
        .subject_name(subject)
        .issuer_name(issuer)
        .public_key(key.public_key())
        .serial_number(x509.random_serial_number())
        .not_valid_before(now - datetime.timedelta(days=1))
        .not_valid_after(now + datetime.timedelta(days=7))
        .sign(key, hashes.SHA256())
    )
    cert_pem = cert.public_bytes(serialization.Encoding.PEM)
    key_pem = key.private_bytes(
        serialization.Encoding.PEM,
        serialization.PrivateFormat.TraditionalOpenSSL,
        serialization.NoEncryption(),
    )
    td = Path(tempfile.mkdtemp(prefix="conah-tls-"))
    cert_path = td / "cert.pem"
    key_path = td / "key.pem"
    cert_path.write_bytes(cert_pem)
    key_path.write_bytes(key_pem)

    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    ctx.load_cert_chain(str(cert_path), str(key_path))
    return ctx, [cert_path, key_path, td]


def ecdh_encrypt_field(secret: bytes, plaintext: str) -> str:
    cipher = Cipher(algorithms.AES(secret), modes.CTR(AES_IV_16))
    enc = cipher.encryptor()
    ct = enc.update(plaintext.encode("utf-8")) + enc.finalize()
    return base64.b64encode(ct).decode("ascii")


def build_zip_bytes(files: list[Path]) -> tuple[bytes, list[str], int]:
    buf = io.BytesIO()
    names: list[str] = []
    total_raw = 0
    with zipfile.ZipFile(buf, "w", compression=zipfile.ZIP_STORED) as zf:
        for f in files:
            data = f.read_bytes()
            total_raw += len(data)
            zf.writestr(f.name, data)
            names.append(f.name)
    return buf.getvalue(), names, total_raw


# ---------------- 最小 RFC6455 WebSocket 服务端帧编解码 ----------------

async def ws_send_text(writer: asyncio.StreamWriter, text: str) -> None:
    payload = text.encode("utf-8")
    header = bytearray([0x81])  # FIN=1, text
    n = len(payload)
    if n < 126:
        header.append(n)
    elif n <= 0xFFFF:
        header.append(126)
        header.extend(struct.pack("!H", n))
    else:
        header.append(127)
        header.extend(struct.pack("!Q", n))
    writer.write(bytes(header) + payload)
    await writer.drain()


async def ws_read_text(reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> str | None:
    chunks = bytearray()
    while True:
        try:
            hdr = await reader.readexactly(2)
        except (asyncio.IncompleteReadError, ConnectionError):
            return None
        b0, b1 = hdr[0], hdr[1]
        fin = (b0 & 0x80) != 0
        opcode = b0 & 0x0F
        masked = (b1 & 0x80) != 0
        length = b1 & 0x7F
        if length == 126:
            length = struct.unpack("!H", await reader.readexactly(2))[0]
        elif length == 127:
            length = struct.unpack("!Q", await reader.readexactly(8))[0]
        mask = await reader.readexactly(4) if masked else None
        data = bytearray(await reader.readexactly(length))
        if mask is not None:
            for i in range(length):
                data[i] ^= mask[i & 3]

        if opcode == 0x8:  # close
            writer.write(b"\x88\x00")
            await writer.drain()
            return None
        if opcode == 0x9:  # ping -> pong
            writer.write(bytes([0x8A, len(data)]) + bytes(data))
            await writer.drain()
            continue
        if opcode == 0xA:  # pong
            continue
        if opcode in (0x0, 0x1, 0x2):
            chunks.extend(data)
            if fin:
                return chunks.decode("utf-8", errors="replace")


class MtaMockServer:
    def __init__(self, zip_bytes: bytes, file_names: list[str], total_size: int, task_id: str, sender_name: str):
        self.zip_bytes = zip_bytes
        self.file_names = file_names
        self.total_size = total_size
        self.task_id = task_id
        self.sender_name = sender_name
        self.done_event = asyncio.Event()
        self.ws_connected = False
        self.version_acked = False
        self.send_req_acked = False
        self.downloaded = False
        self.status_received: str | None = None

    async def handle_client(self, reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
        peer = writer.get_extra_info("peername")
        try:
            raw_hdr = bytearray()
            while b"\r\n\r\n" not in raw_hdr:
                chunk = await asyncio.wait_for(reader.read(4096), timeout=15.0)
                if not chunk:
                    return
                raw_hdr.extend(chunk)
                if len(raw_hdr) > 65536:
                    return
            head_part = bytes(raw_hdr).split(b"\r\n\r\n", 1)[0].decode("iso-8859-1")
            lines = head_part.split("\r\n")
            req_line = lines[0]
            method, target, *_ = req_line.split(" ", 2)
            headers: dict[str, str] = {}
            for ln in lines[1:]:
                if ":" in ln:
                    k, v = ln.split(":", 1)
                    headers[k.strip().lower()] = v.strip()

            parsed = urllib.parse.urlsplit(target)
            print(f"[SRV] {peer} {method} {target}")

            if parsed.path == "/websocket":
                await self._handle_ws(reader, writer, headers)
            elif parsed.path == "/download":
                await self._handle_download(writer, parsed.query)
            else:
                writer.write(b"HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
                await writer.drain()
        except Exception as e:
            print(f"[SRV] 连接处理异常 ({peer}): {type(e).__name__}: {e}")
        finally:
            writer.close()
            try:
                await writer.wait_closed()
            except Exception:
                pass

    async def _handle_download(self, writer: asyncio.StreamWriter, query: str) -> None:
        qs = urllib.parse.parse_qs(query)
        got_id = (qs.get("taskId") or qs.get("id") or [""])[0]
        print(f"[SRV] /download taskId={got_id!r} (expected={self.task_id!r}), 下发 ZIP {len(self.zip_bytes)}B")
        resp = (
            f"HTTP/1.1 200 OK\r\n"
            f"Content-Type: application/zip\r\n"
            f"Content-Length: {len(self.zip_bytes)}\r\n"
            f"Connection: close\r\n\r\n"
        ).encode("ascii")
        writer.write(resp + self.zip_bytes)
        await writer.drain()
        self.downloaded = True
        print("[SRV] ZIP 流发送完毕")

    async def _handle_ws(self, reader: asyncio.StreamReader, writer: asyncio.StreamWriter, headers: dict[str, str]) -> None:
        key = headers.get("sec-websocket-key", "")
        accept = base64.b64encode(hashlib.sha1((key + WS_GUID).encode("ascii")).digest()).decode("ascii")
        resp = (
            "HTTP/1.1 101 Switching Protocols\r\n"
            "Upgrade: websocket\r\n"
            "Connection: Upgrade\r\n"
            f"Sec-WebSocket-Accept: {accept}\r\n\r\n"
        ).encode("ascii")
        writer.write(resp)
        await writer.drain()
        self.ws_connected = True
        print("[WS] 握手成功")

        # 1) versionNegotiation（与实测 HyperOS 报文完全一致）
        msg_ver = 'action:0:versionNegotiation?{"versions":[1],"version":1}'
        await ws_send_text(writer, msg_ver)
        print(f"[WS >>] {msg_ver}")

        reply1 = await asyncio.wait_for(ws_read_text(reader, writer), timeout=15.0)
        print(f"[WS <<] {reply1}")
        if not reply1 or not reply1.startswith("ack:0:versionNegotiation"):
            print("[WS] versionNegotiation 未收到预期 ack!")
            return
        self.version_acked = True

        # 2) sendRequest（兼容 HyperOS & CatShare 字段）
        req_payload = {
            "taskId": self.task_id,
            "id": self.task_id,
            "senderId": "conahwin",
            "senderName": self.sender_name,
            "fileName": self.file_names[0] if len(self.file_names) == 1 else f"{len(self.file_names)}_files.zip",
            "fileNames": self.file_names,
            "mimeType": "application/zip",
            "fileCount": len(self.file_names),
            "totalSize": self.total_size,
        }
        msg_req = f"action:1:sendRequest?{json.dumps(req_payload, ensure_ascii=False, separators=(',', ':'))}"
        await ws_send_text(writer, msg_req)
        print(f"[WS >>] {msg_req}")

        reply2 = await asyncio.wait_for(ws_read_text(reader, writer), timeout=15.0)
        print(f"[WS <<] {reply2}")
        if not reply2 or not reply2.startswith("ack:1:sendRequest"):
            print("[WS] sendRequest 未收到预期 ack!")
            return
        self.send_req_acked = True

        # 3) 等待接收端完成 /download 并回传 action:99:status
        reply3 = await asyncio.wait_for(ws_read_text(reader, writer), timeout=30.0)
        print(f"[WS <<] {reply3}")
        self.status_received = reply3
        if reply3 and "status" in reply3:
            ack_status = "ack:99:status"
            await ws_send_text(writer, ack_status)
            print(f"[WS >>] {ack_status}")
            self.done_event.set()


async def discover_target(name_filter: str | None, timeout: float) -> tuple[object, str]:
    print(f"[BLE] 扫描附近 MTA 设备 (UUID={ADV_SERVICE_UUID}, timeout={timeout}s)…")
    found_name = ""

    def _match(dev, adv) -> bool:
        nonlocal found_name
        uuids = [u.lower() for u in (adv.service_uuids or [])]
        if ADV_SERVICE_UUID not in uuids:
            return False
        name = parse_mta_name(adv, dev)
        if name_filter and name_filter.lower() not in name.lower():
            return False
        found_name = name
        print(f"[BLE] 发现目标: name={name!r} addr={dev.address} rssi={adv.rssi}")
        return True

    dev = await BleakScanner.find_device_by_filter(_match, timeout=timeout)
    if dev is None:
        raise RuntimeError("未扫描到广播 00003331 的 MTA 设备，请确认接收端已开启蓝牙与服务")
    return dev, found_name


async def run_sender(args: argparse.Namespace) -> int:
    files = [Path(p).resolve() for p in args.files]
    for f in files:
        if not f.is_file():
            print(f"[x] 文件不存在: {f}")
            return 2

    zip_bytes, file_names, total_size = build_zip_bytes(files)
    task_id = str(random.randint(100000000, 999999999))
    ssl_ctx, temp_paths = generate_self_signed_ssl_context()

    mock = MtaMockServer(zip_bytes, file_names, total_size, task_id, args.sender_name)
    server = await asyncio.start_server(mock.handle_client, host="0.0.0.0", port=args.port, ssl=ssl_ctx)
    port = server.sockets[0].getsockname()[1]
    print(f"[SRV] TLS (WSS+HTTPS) 监听 0.0.0.0:{port} (ZIP={len(zip_bytes)}B, files={file_names})")

    try:
        target, target_name = await discover_target(args.target, args.scan_timeout)
        async with BleakClient(target, timeout=15.0, winrt={"use_cached_services": False}) as client:
            raw_dev = await client.read_gatt_char(CHAR_STATUS_UUID)
            dev_info = json.loads(raw_dev.decode("utf-8"))
            print(f"[BLE] 读取 DeviceInfo: state={dev_info.get('state')} mac={dev_info.get('mac')} catShare={dev_info.get('catShare')}")

            peer_pub_der = base64.b64decode(dev_info["key"])
            peer_pub = serialization.load_der_public_key(peer_pub_der)
            priv = ec.generate_private_key(ec.SECP256R1())
            my_pub_b64 = base64.b64encode(
                priv.public_key().public_bytes(
                    serialization.Encoding.DER,
                    serialization.PublicFormat.SubjectPublicKeyInfo,
                )
            ).decode("ascii")
            secret = priv.exchange(ec.ECDH(), peer_pub)

            ssid = args.ssid or f"DIRECT-Win{random.randint(1000, 9999)}"
            psk = args.psk or "ConAHWin12345678"
            my_mac = "bc:09:1b:d5:de:9b"

            p2p_payload: dict[str, object] = {
                "id": task_id[-4:],
                "mac": ecdh_encrypt_field(secret, my_mac),
                "port": port,
                "freq": args.freq,
                "G": 1,
                "M": 1,
                "P": 2,
                "ssid": ecdh_encrypt_field(secret, ssid),
                "psk": ecdh_encrypt_field(secret, psk),
                "key": my_pub_b64,
                "transfer_mode": 0,
            }
            if args.host:
                lan_host = detect_local_ipv4() if args.host == "auto" else args.host
                p2p_payload["host"] = ecdh_encrypt_field(secret, lan_host)
                print(f"[BLE] 直连 LAN 模式: host={lan_host}:{port}")
            else:
                print(f"[BLE] 标准 P2P/STA 模式: ssid={ssid} port={port} freq={args.freq}")

            p2p_bytes = json.dumps(p2p_payload, separators=(",", ":")).encode("utf-8")
            print(f"[BLE] 写入 GATT 00009953 ({len(p2p_bytes)}B) → {target_name}")
            await client.write_gatt_char(CHAR_P2P_UUID, p2p_bytes, response=True)
            print("[BLE] GATT 写入完成，等待接收端连入 WSS 并下载…")

        try:
            await asyncio.wait_for(mock.done_event.wait(), timeout=args.transfer_timeout)
        except asyncio.TimeoutError:
            print("[x] 等待传输完成超时")

        ok = mock.ws_connected and mock.version_acked and mock.send_req_acked and mock.downloaded and bool(mock.status_received)
        print(
            f"\n=== 结果摘要 ===\n"
            f"  WS 连接        : {mock.ws_connected}\n"
            f"  versionNegotiation ACK : {mock.version_acked}\n"
            f"  sendRequest ACK: {mock.send_req_acked}\n"
            f"  HTTPS ZIP 下载 : {mock.downloaded}\n"
            f"  完成 status    : {mock.status_received}\n"
            f"  总体结论       : {'PASS' if ok else 'FAIL'}"
        )
        return 0 if ok else 1
    finally:
        server.close()
        await server.wait_closed()
        for p in temp_paths:
            try:
                if p.is_file():
                    p.unlink()
                elif p.is_dir():
                    p.rmdir()
            except OSError:
                pass


def main() -> int:
    ap = argparse.ArgumentParser(description="ConAH MTA Windows 发送端 / 协议联调模拟器")
    ap.add_argument("files", nargs="+", help="要发送的一个或多个文件")
    ap.add_argument("--target", default="ConAH", help="BLE 设备名过滤关键词（默认 ConAH；留空匹配任意 00003331）")
    ap.add_argument("--host", default=None, help="同网段/同热点直连 IP（填 'auto' 自动检测本机 IPv4；不填则走标准 SSID/PSK）")
    ap.add_argument("--ssid", default=None, help="发送端 AP/P2P SSID（标准模式）")
    ap.add_argument("--psk", default=None, help="发送端 AP/P2P 密码（标准模式）")
    ap.add_argument("--freq", type=int, default=5745, help="P2P 频点 MHz（默认 5745）")
    ap.add_argument("--port", type=int, default=0, help="本地 TLS 监听端口（0 为随机）")
    ap.add_argument("--sender-name", default="ConAH-Win", help="sendRequest 中声明的发送端名称")
    ap.add_argument("--scan-timeout", type=float, default=6.0, help="BLE 扫描超时秒")
    ap.add_argument("--transfer-timeout", type=float, default=35.0, help="传输超时秒")
    args = ap.parse_args()
    if args.target == "":
        args.target = None
    return asyncio.run(run_sender(args))


if __name__ == "__main__":
    raise SystemExit(main())
