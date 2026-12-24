"""XG10 双端口异步 TCP Client（10010 控制/视频流 + 10011 车身状态主动推送）。"""

from __future__ import annotations

import asyncio
import time
from typing import Optional

from core.protocol_xg10 import (
    HDR_SIZE,
    MAX_JPEG_BYTES,
    MSG_ACK,
    MSG_CAPTURE_DATA,
    MSG_CAPTURE_REQ,
    MSG_HELLO_TELEMETRY,
    MSG_VEHICLE_STATE,
    XG10_MAGIC,
    XG10_VERSION,
    pack_frame,
    unpack_header,
)
from core.state_machine import ClusterStateMachine


class DualPortClient:
    """模拟液晶仪表端双 TCP Client：上电主动连接车机 10010/10011，下电主动断开。"""

    def __init__(self, sm: ClusterStateMachine) -> None:
        self.sm = sm
        self._seq_10010 = 1
        self._seq_10011 = 1
        self._writer_10010: Optional[asyncio.StreamWriter] = None
        self._writer_10011: Optional[asyncio.StreamWriter] = None
        self._drop_event = asyncio.Event()
        self._power_on_event = asyncio.Event()
        if self.sm.powered_on:
            self._power_on_event.set()
        self.sm.register_power_callback(self._on_power_change)

    def _next_seq_10010(self) -> int:
        s = self._seq_10010
        self._seq_10010 = (self._seq_10010 + 1) & 0xFFFFFFFF
        return s

    def _next_seq_10011(self) -> int:
        s = self._seq_10011
        self._seq_10011 = (self._seq_10011 + 1) & 0xFFFFFFFF
        return s

    async def _on_power_change(self, powered_on: bool) -> None:
        if powered_on:
            self._drop_event.clear()
            self._power_on_event.set()
        else:
            self._power_on_event.clear()
            self._drop_event.set()
            await self._close_all()

    async def _close_writer(self, writer: Optional[asyncio.StreamWriter]) -> None:
        if writer is None:
            return
        try:
            writer.close()
            await asyncio.wait_for(writer.wait_closed(), timeout=0.3)
        except Exception:
            pass

    async def _close_all(self) -> None:
        w0, w1 = self._writer_10010, self._writer_10011
        self._writer_10010 = None
        self._writer_10011 = None
        await asyncio.gather(self._close_writer(w0), self._close_writer(w1))

    async def run(self, stop_event: asyncio.Event) -> None:
        await asyncio.gather(
            self._loop_10010(stop_event),
            self._loop_10011(stop_event),
            self._watch_drop_request(stop_event),
        )

    async def _watch_drop_request(self, stop_event: asyncio.Event) -> None:
        while not stop_event.is_set():
            if self.sm.net_drop_requested:
                self.sm.net_drop_requested = False
                self._drop_event.set()
                await self._close_all()
                await asyncio.sleep(0.05)
                if self.sm.powered_on:
                    self._drop_event.clear()
            await asyncio.sleep(0.05)

    # ==================== 端口 10010：控制与 MJPEG 视频 ====================

    async def _loop_10010(self, stop_event: asyncio.Event) -> None:
        while not stop_event.is_set():
            if not self.sm.powered_on:
                self.sm.conn_10010 = False
                try:
                    await asyncio.wait_for(self._power_on_event.wait(), timeout=0.25)
                except asyncio.TimeoutError:
                    pass
                continue

            host = self.sm.target_host
            port = self.sm.port_10010
            try:
                reader, writer = await asyncio.wait_for(
                    asyncio.open_connection(host, port), timeout=2.0
                )
            except Exception:
                self.sm.conn_10010 = False
                await asyncio.sleep(0.8)
                continue

            self._writer_10010 = writer
            self.sm.conn_10010 = True
            self.sm.reconnects += 1
            self.sm.add_log("ok", f"10010 已连接车机 {host}:{port} (reconnects={self.sm.reconnects})")
            self.sm.notify_state_changed(push_10010=False, push_10011=False)

            write_lock = asyncio.Lock()
            conn_closed = asyncio.Event()

            async def send_10010(msg_type: int, payload: bytes, seq: Optional[int] = None) -> None:
                pkt = pack_frame(
                    msg_type,
                    self._next_seq_10010() if seq is None else seq,
                    payload,
                )
                async with write_lock:
                    writer.write(pkt)
                    await writer.drain()

            async def telem_sender() -> None:
                await send_10010(MSG_HELLO_TELEMETRY, self.sm.build_telemetry_payload())
                last_sent = time.monotonic()
                while (
                    not stop_event.is_set()
                    and not conn_closed.is_set()
                    and self.sm.powered_on
                    and not self._drop_event.is_set()
                ):
                    try:
                        await asyncio.wait_for(self.sm._state_dirty_10010.wait(), timeout=0.08)
                        self.sm._state_dirty_10010.clear()
                        if not self.sm.powered_on or self._drop_event.is_set():
                            break
                        await send_10010(MSG_HELLO_TELEMETRY, self.sm.build_telemetry_payload())
                        last_sent = time.monotonic()
                    except asyncio.TimeoutError:
                        if not self.sm.powered_on or self._drop_event.is_set():
                            break
                        if (time.monotonic() - last_sent) >= 2.0:
                            await send_10010(MSG_HELLO_TELEMETRY, self.sm.build_telemetry_payload())
                            last_sent = time.monotonic()

            async def cmd_reader() -> None:
                while not stop_event.is_set() and self.sm.powered_on and not self._drop_event.is_set():
                    raw_hdr = await reader.readexactly(HDR_SIZE)
                    hdr = unpack_header(raw_hdr)
                    if hdr.magic != XG10_MAGIC or hdr.version != XG10_VERSION:
                        self.sm.add_log(
                            "error",
                            f"10010 收到非法帧头 magic=0x{hdr.magic:08X} ver={hdr.version}，主动重连",
                        )
                        break
                    if hdr.payload_len > MAX_JPEG_BYTES + 4096:
                        self.sm.add_log("error", f"10010 载荷超限 ({hdr.payload_len} B)，主动重连")
                        break
                    payload = await reader.readexactly(hdr.payload_len) if hdr.payload_len > 0 else b""
                    if hdr.msg_type == MSG_CAPTURE_REQ:
                        out_frames = self.sm.build_capture_frames(hdr.seq, payload)
                        for idx, (out_type, out_payload) in enumerate(out_frames):
                            if not self.sm.powered_on or self._drop_event.is_set():
                                break
                            await send_10010(out_type, out_payload, seq=hdr.seq)
                            if out_type == MSG_CAPTURE_DATA and ((idx + 1) % 4) == 0:
                                await asyncio.sleep(0)
                    else:
                        ack_payload = await self.sm.handle_10010_message(
                            hdr.msg_type, hdr.flags, hdr.seq, payload
                        )
                        if ack_payload is not None and self.sm.powered_on and not self._drop_event.is_set():
                            await send_10010(MSG_ACK, ack_payload, seq=hdr.seq)

            sender_task = asyncio.create_task(telem_sender())
            reader_task = asyncio.create_task(cmd_reader())
            try:
                done, pending = await asyncio.wait(
                    {sender_task, reader_task}, return_when=asyncio.FIRST_COMPLETED
                )
                for p in pending:
                    p.cancel()
                await asyncio.gather(*pending, return_exceptions=True)
                for d in done:
                    exc = d.exception()
                    if exc and not isinstance(
                        exc,
                        (asyncio.IncompleteReadError, ConnectionError, OSError, asyncio.CancelledError),
                    ):
                        self.sm.add_log("error", f"10010 连接异常: {exc}")
            finally:
                conn_closed.set()
                for task in (sender_task, reader_task):
                    if not task.done():
                        task.cancel()
                await self._close_writer(writer)
                if self._writer_10010 is writer:
                    self._writer_10010 = None
                self.sm.conn_10010 = False
                if self.sm.powered_on:
                    self.sm._stop_video_internal("10010 断开连接，自动恢复原厂仪表")
                    self.sm.add_log("warn", "10010 已断开，即将自动重连...")
                self.sm.notify_state_changed(push_10010=False, push_10011=True)

            if self.sm.powered_on:
                await asyncio.sleep(0.5)

    # ==================== 端口 10011：车身与显示状态只读推送 ====================

    async def _loop_10011(self, stop_event: asyncio.Event) -> None:
        while not stop_event.is_set():
            if not self.sm.powered_on:
                self.sm.conn_10011 = False
                try:
                    await asyncio.wait_for(self._power_on_event.wait(), timeout=0.25)
                except asyncio.TimeoutError:
                    pass
                continue

            host = self.sm.target_host
            port = self.sm.port_10011
            try:
                reader, writer = await asyncio.wait_for(
                    asyncio.open_connection(host, port), timeout=2.0
                )
            except Exception:
                self.sm.conn_10011 = False
                await asyncio.sleep(0.8)
                continue

            self._writer_10011 = writer
            self.sm.conn_10011 = True
            self.sm.add_log("ok", f"10011 车身通道已连接 {host}:{port}")
            self.sm.notify_state_changed(push_10010=False, push_10011=False)

            write_lock = asyncio.Lock()
            poll_event = asyncio.Event()
            conn_closed = asyncio.Event()

            async def send_veh(flags: int, bump: bool) -> None:
                payload = self.sm.build_vehicle_payload(flags=flags, bump_changes=bump)
                pkt = pack_frame(MSG_VEHICLE_STATE, self._next_seq_10011(), payload)
                async with write_lock:
                    writer.write(pkt)
                    await writer.drain()

            async def poll_reader() -> None:
                while not stop_event.is_set() and self.sm.powered_on and not self._drop_event.is_set():
                    data = await reader.read(256)
                    if not data:
                        break
                    poll_event.set()

            async def veh_pusher() -> None:
                last_pkt10 = self.sm.vehicle.build_pkt10()
                last_pkt11 = self.sm.vehicle.build_pkt11()
                last_state = (self.sm.allow_disp, self.sm.vehicle.cur_page, self.sm.disp_mode)
                await send_veh(flags=0x0F, bump=True)
                last_push = time.monotonic()

                while (
                    not stop_event.is_set()
                    and not conn_closed.is_set()
                    and self.sm.powered_on
                    and not self._drop_event.is_set()
                ):
                    await asyncio.sleep(0.04)  # <= 50 ms 响应变化
                    if not self.sm.powered_on or self._drop_event.is_set():
                        break
                    now = time.monotonic()
                    cur_pkt10 = self.sm.vehicle.build_pkt10()
                    cur_pkt11 = self.sm.vehicle.build_pkt11()
                    cur_state = (self.sm.allow_disp, self.sm.vehicle.cur_page, self.sm.disp_mode)

                    flags = 0
                    if cur_pkt10 != last_pkt10:
                        flags |= 0x01
                    if cur_pkt11 != last_pkt11:
                        flags |= 0x02
                    if cur_state != last_state:
                        flags |= 0x08

                    polled = poll_event.is_set()
                    if polled:
                        poll_event.clear()
                        flags |= 0x04

                    if flags != 0:
                        await send_veh(flags=flags, bump=(flags & 0x0B) != 0)
                        last_pkt10 = cur_pkt10
                        last_pkt11 = cur_pkt11
                        last_state = cur_state
                        last_push = now
                    elif (now - last_push) >= 1.0:
                        await send_veh(flags=0x04, bump=False)
                        last_push = now

            reader_task = asyncio.create_task(poll_reader())
            pusher_task = asyncio.create_task(veh_pusher())
            try:
                done, pending = await asyncio.wait(
                    {reader_task, pusher_task}, return_when=asyncio.FIRST_COMPLETED
                )
                for p in pending:
                    p.cancel()
                await asyncio.gather(*pending, return_exceptions=True)
                for d in done:
                    _ = d.exception()
            except Exception:
                pass
            finally:
                conn_closed.set()
                for task in (reader_task, pusher_task):
                    if not task.done():
                        task.cancel()
                await self._close_writer(writer)
                if self._writer_10011 is writer:
                    self._writer_10011 = None
                self.sm.conn_10011 = False
                if self.sm.powered_on:
                    self.sm.add_log("warn", "10011 已断开，即将自动重连...")
                self.sm.notify_state_changed(push_10010=False, push_10011=False)

            if self.sm.powered_on:
                await asyncio.sleep(0.5)
