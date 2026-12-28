"""零第三方依赖的本地异步 Web 服务（HTTP/1.1 + RFC6455 WebSocket 实时视频与状态推送）。"""

from __future__ import annotations

import asyncio
import base64
import hashlib
import json
import mimetypes
import struct
from pathlib import Path
from typing import Dict, Optional, Set, Tuple

from core.state_machine import ClusterStateMachine, VideoFramePacket

WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
STATIC_DIR = Path(__file__).resolve().parent / "static"
LOCAL_SKINS_DIR = Path(__file__).resolve().parent.parent / "local_skins"


def _ws_encode_frame(opcode: int, payload: bytes) -> bytes:
    header = bytearray([0x80 | (opcode & 0x0F)])
    n = len(payload)
    if n < 126:
        header.append(n)
    elif n <= 0xFFFF:
        header.append(126)
        header.extend(struct.pack("!H", n))
    else:
        header.append(127)
        header.extend(struct.pack("!Q", n))
    return bytes(header) + payload


async def _ws_read_frame(reader: asyncio.StreamReader) -> Optional[Tuple[int, bytes]]:
    try:
        hdr = await reader.readexactly(2)
    except (asyncio.IncompleteReadError, ConnectionError, OSError):
        return None
    b1, b2 = hdr[0], hdr[1]
    opcode = b1 & 0x0F
    masked = (b2 & 0x80) != 0
    length = b2 & 0x7F
    if length == 126:
        length = struct.unpack("!H", await reader.readexactly(2))[0]
    elif length == 127:
        length = struct.unpack("!Q", await reader.readexactly(8))[0]
    if length > 2 * 1024 * 1024:
        return None
    mask_key = await reader.readexactly(4) if masked else b""
    data = await reader.readexactly(length) if length > 0 else b""
    if masked and data:
        unmasked = bytearray(length)
        for i in range(length):
            unmasked[i] = data[i] ^ mask_key[i & 3]
        data = bytes(unmasked)
    return opcode, data


def _find_local_skin(name: str) -> Optional[Path]:
    if name not in ("dark", "light") or not LOCAL_SKINS_DIR.is_dir():
        return None
    for ext in (".png", ".jpg", ".jpeg", ".webp"):
        p = LOCAL_SKINS_DIR / f"{name}{ext}"
        if p.is_file():
            return p
    return None


def _available_local_skins() -> Dict[str, bool]:
    return {
        "dark": _find_local_skin("dark") is not None,
        "light": _find_local_skin("light") is not None,
    }


class _WsClient:
    def __init__(self, writer: asyncio.StreamWriter) -> None:
        self.writer = writer
        self.text_q: asyncio.Queue[str] = asyncio.Queue(maxsize=64)
        self.frame_q: asyncio.Queue[bytes] = asyncio.Queue(maxsize=2)
        self.closed = False

    def push_text(self, text: str) -> None:
        if self.closed:
            return
        if self.text_q.full():
            try:
                self.text_q.get_nowait()
            except asyncio.QueueEmpty:
                pass
        try:
            self.text_q.put_nowait(text)
        except asyncio.QueueFull:
            pass

    def push_frame(self, payload: bytes) -> None:
        if self.closed:
            return
        while self.frame_q.full():
            try:
                self.frame_q.get_nowait()
            except asyncio.QueueEmpty:
                break
        try:
            self.frame_q.put_nowait(payload)
        except asyncio.QueueFull:
            pass


class SimulatorWebServer:
    """本地 HTTP + WebSocket 服务器，驱动 1280×480 Canvas 仪表仿真页面。"""

    def __init__(self, sm: ClusterStateMachine, host: str = "127.0.0.1", port: int = 18080) -> None:
        self.sm = sm
        self.host = host
        self.port = port
        self._clients: Set[_WsClient] = set()
        self._server: Optional[asyncio.AbstractServer] = None
        self.sm.register_ui_listener(self._on_ui_event)
        self.sm.register_frame_listener(self._on_video_frame)

    async def _on_ui_event(self, payload: dict) -> None:
        if not self._clients:
            return
        text = json.dumps(payload, ensure_ascii=False)
        for cli in list(self._clients):
            cli.push_text(text)

    async def _on_video_frame(self, frame: VideoFramePacket) -> None:
        if not self._clients:
            return
        meta = json.dumps(
            {
                "seq": frame.seq,
                "x": frame.x,
                "y": frame.y,
                "w": frame.w,
                "h": frame.h,
                "keep_layer1": frame.keep_layer1,
                "l1_alpha": frame.l1_alpha,
                "l0_alpha": frame.l0_alpha,
                "subsampling": frame.subsampling,
                "size": len(frame.jpeg),
            },
            separators=(",", ":"),
        ).encode("utf-8")
        packet = struct.pack("!I", len(meta)) + meta + frame.jpeg
        for cli in list(self._clients):
            cli.push_frame(packet)

    async def start(self) -> None:
        self._server = await asyncio.start_server(self._handle_conn, self.host, self.port)

    async def stop(self) -> None:
        for cli in list(self._clients):
            cli.closed = True
            try:
                cli.writer.close()
            except Exception:
                pass
        self._clients.clear()
        if self._server:
            self._server.close()
            if hasattr(self._server, "close_clients"):
                self._server.close_clients()
            try:
                await asyncio.wait_for(self._server.wait_closed(), timeout=0.5)
            except Exception:
                pass

    async def _dispatch_action(self, body: dict) -> dict:
        action = str(body.get("action", "")).strip()
        if action == "power_on":
            boot_sec = body.get("boot_anim_sec")
            await self.sm.power_on(boot_anim_sec=float(boot_sec) if boot_sec is not None else None)
        elif action == "power_off":
            await self.sm.power_off()
        elif action == "set_target":
            await self.sm.set_target(
                str(body.get("host", self.sm.target_host)),
                int(body.get("port_10010", self.sm.port_10010)),
                int(body.get("port_10011", self.sm.port_10011)),
            )
        elif action == "net_glitch":
            await self.sm.simulate_network_glitch()
        elif action == "page_next":
            self.sm.press_page(1)
        elif action == "page_prev":
            self.sm.press_page(-1)
        elif action == "gesture_burst":
            asyncio.create_task(self.sm.trigger_gesture_burst())
        elif action == "update_vehicle":
            try:
                self.sm.update_vehicle_fields(body.get("fields", body))
            except (TypeError, ValueError) as exc:
                return {"ok": False, "error": str(exc)}
        elif action == "preset":
            self.sm.apply_preset(str(body.get("preset", "")))
        else:
            return {"ok": False, "error": f"Unknown action: {action}"}
        return {"ok": True, "state": self.sm.snapshot_dict()}

    async def _send_http(
        self,
        writer: asyncio.StreamWriter,
        status: int,
        reason: str,
        content_type: str,
        body: bytes,
    ) -> None:
        head = (
            f"HTTP/1.1 {status} {reason}\r\n"
            f"Content-Type: {content_type}\r\n"
            f"Content-Length: {len(body)}\r\n"
            f"Cache-Control: no-store\r\n"
            f"Connection: close\r\n\r\n"
        ).encode("ascii")
        writer.write(head + body)
        await writer.drain()

    async def _handle_conn(self, reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
        try:
            raw = await asyncio.wait_for(reader.readuntil(b"\r\n\r\n"), timeout=5.0)
        except Exception:
            writer.close()
            return

        lines = raw.decode("iso-8859-1", errors="replace").split("\r\n")
        if not lines or len(lines[0].split(" ")) < 2:
            writer.close()
            return

        req_parts = lines[0].split(" ")
        method = req_parts[0].upper()
        path = req_parts[1].split("?", 1)[0]

        headers: Dict[str, str] = {}
        for line in lines[1:]:
            if ":" in line:
                k, v = line.split(":", 1)
                headers[k.strip().lower()] = v.strip()

        # WebSocket Upgrade on /ws
        if path == "/ws" and headers.get("upgrade", "").lower() == "websocket":
            await self._handle_websocket(reader, writer, headers)
            return

        try:
            if method == "GET" and path == "/api/state":
                data = {
                    "state": self.sm.snapshot_dict(),
                    "lamps": self.sm.vehicle.lamp_catalog(),
                    "body_parts": self.sm.vehicle.body_catalog(),
                    "logs": self.sm.recent_logs(),
                    "local_skins": _available_local_skins(),
                }
                await self._send_http(
                    writer,
                    200,
                    "OK",
                    "application/json; charset=utf-8",
                    json.dumps(data, ensure_ascii=False).encode("utf-8"),
                )
            elif method == "POST" and path == "/api/action":
                clen = int(headers.get("content-length", "0"))
                if clen > 256 * 1024:
                    await self._send_http(writer, 413, "Payload Too Large", "text/plain", b"too large")
                else:
                    body_bytes = await reader.readexactly(clen) if clen > 0 else b"{}"
                    body = json.loads(body_bytes.decode("utf-8"))
                    result = await self._dispatch_action(body)
                    await self._send_http(
                        writer,
                        200 if result.get("ok") else 400,
                        "OK" if result.get("ok") else "Bad Request",
                        "application/json; charset=utf-8",
                        json.dumps(result, ensure_ascii=False).encode("utf-8"),
                    )
            elif method == "GET" and path in ("/api/skin/dark", "/api/skin/light"):
                name = path.rsplit("/", 1)[-1]
                skin = _find_local_skin(name)
                if skin is None:
                    await self._send_http(writer, 404, "Not Found", "text/plain", b"No local skin")
                else:
                    ctype = mimetypes.guess_type(str(skin))[0] or "application/octet-stream"
                    await self._send_http(writer, 200, "OK", ctype, skin.read_bytes())
            elif method == "GET":
                rel = "index.html" if path == "/" else path.lstrip("/")
                target = (STATIC_DIR / rel).resolve()
                if not str(target).startswith(str(STATIC_DIR.resolve())) or not target.is_file():
                    await self._send_http(writer, 404, "Not Found", "text/plain", b"Not Found")
                else:
                    ctype = mimetypes.guess_type(str(target))[0] or "application/octet-stream"
                    if ctype.startswith("text/") or ctype == "application/javascript":
                        ctype += "; charset=utf-8"
                    await self._send_http(writer, 200, "OK", ctype, target.read_bytes())
            else:
                await self._send_http(writer, 405, "Method Not Allowed", "text/plain", b"Method Not Allowed")
        except Exception as exc:
            try:
                await self._send_http(
                    writer,
                    500,
                    "Internal Server Error",
                    "application/json",
                    json.dumps({"ok": False, "error": str(exc)}).encode("utf-8"),
                )
            except Exception:
                pass
        finally:
            try:
                writer.close()
                await asyncio.wait_for(writer.wait_closed(), timeout=0.3)
            except Exception:
                pass

    async def _handle_websocket(
        self, reader: asyncio.StreamReader, writer: asyncio.StreamWriter, headers: Dict[str, str]
    ) -> None:
        ws_key = headers.get("sec-websocket-key", "")
        if not ws_key:
            writer.close()
            return
        accept = base64.b64encode(hashlib.sha1((ws_key + WS_GUID).encode("ascii")).digest()).decode("ascii")
        resp = (
            "HTTP/1.1 101 Switching Protocols\r\n"
            "Upgrade: websocket\r\n"
            "Connection: Upgrade\r\n"
            f"Sec-WebSocket-Accept: {accept}\r\n\r\n"
        ).encode("ascii")
        writer.write(resp)
        await writer.drain()

        client = _WsClient(writer)
        self._clients.add(client)

        init_msg = json.dumps(
            {
                "type": "init",
                "state": self.sm.snapshot_dict(),
                "lamps": self.sm.vehicle.lamp_catalog(),
                "body_parts": self.sm.vehicle.body_catalog(),
                "logs": self.sm.recent_logs(),
                "local_skins": _available_local_skins(),
            },
            ensure_ascii=False,
        )
        client.push_text(init_msg)

        async def write_loop() -> None:
            while not client.closed:
                t_task = asyncio.create_task(client.text_q.get())
                f_task = asyncio.create_task(client.frame_q.get())
                done, pending = await asyncio.wait(
                    {t_task, f_task}, return_when=asyncio.FIRST_COMPLETED
                )
                for p in pending:
                    p.cancel()
                for d in done:
                    item = d.result()
                    if isinstance(item, str):
                        writer.write(_ws_encode_frame(0x1, item.encode("utf-8")))
                    else:
                        writer.write(_ws_encode_frame(0x2, item))
                await writer.drain()

        async def read_loop() -> None:
            while not client.closed:
                res = await _ws_read_frame(reader)
                if res is None:
                    break
                opcode, data = res
                if opcode == 0x8:  # close
                    break
                if opcode == 0x9:  # ping -> pong
                    writer.write(_ws_encode_frame(0xA, data))
                    await writer.drain()
                elif opcode == 0x1:  # text JSON command
                    try:
                        body = json.loads(data.decode("utf-8"))
                        await self._dispatch_action(body)
                    except Exception:
                        pass

        w_task = asyncio.create_task(write_loop())
        r_task = asyncio.create_task(read_loop())
        try:
            done, pending = await asyncio.wait({w_task, r_task}, return_when=asyncio.FIRST_COMPLETED)
            for p in pending:
                p.cancel()
            for d in done:
                _ = d.exception()
        except Exception:
            pass
        finally:
            client.closed = True
            self._clients.discard(client)
            for task in (w_task, r_task):
                if not task.done():
                    task.cancel()
            try:
                writer.close()
                await asyncio.wait_for(writer.wait_closed(), timeout=0.3)
            except Exception:
                pass
