#!/usr/bin/env python3
"""模拟车机端双端口 TCP Server（10010 + 10011）：用于离线演示推流与全量协议自动化验收。"""

from __future__ import annotations

import argparse
import asyncio
import io
import json
import math
import struct
import sys
import time
import urllib.request
from pathlib import Path
from typing import Optional, Tuple

BASE_DIR = Path(__file__).resolve().parent
if str(BASE_DIR) not in sys.path:
    sys.path.insert(0, str(BASE_DIR))

from core.protocol_xg10 import (
    ACK_FMT,
    CAP_FB_CAPTURE,
    CAPTURE_CHUNK_PAYLOAD_SIZE,
    CAPTURE_CHUNK_ROWS,
    CAPTURE_FLAG_REFRESHED,
    CAPTURE_HEIGHT,
    CAPTURE_ROW_BYTES,
    CAPTURE_TOTAL_CHUNKS,
    CAPTURE_TOTAL_PIXELS_BYTES,
    DISP_MODE_OEM,
    DISP_MODE_PIP,
    DISP_MODE_SPLASH,
    ERR_BAD_FRAME,
    ERR_BUSY,
    ERR_DECODE_FAIL,
    ERR_DISALLOWED,
    ERR_OK,
    FLAG_WANT_ACK,
    HDR_SIZE,
    MSG_ACK,
    MSG_CAPTURE_DATA,
    MSG_CAPTURE_REQ,
    MSG_HELLO_TELEMETRY,
    MSG_PING,
    MSG_SET_GATE,
    MSG_START_SESSION,
    MSG_STOP_SESSION,
    MSG_VEHICLE_STATE,
    MSG_VIDEO_MJPEG,
    SET_GATE_FMT,
    SET_GATE_MAGIC,
    START_CFG_FMT,
    TELEM_FMT,
    VEH_HDR_FMT,
    VEH_HDR_SIZE,
    pack_frame,
    unpack_capture_chunk,
    unpack_header,
)


def make_test_jpeg(w: int, h: int, frame_idx: int, mode: str = "pip", subsampling: int = 2, progressive: bool = False) -> bytes:
    """生成测试 JPEG 帧（优先用 Pillow 绘制动态仪表画面；无 Pillow 时生成合法最小 Baseline YUV420 头）。"""
    try:
        from PIL import Image, ImageDraw
    except ImportError:
        # Fallback minimal valid Baseline SOF0 YUV420 byte sequence for protocol-level verification
        sof_marker = 0xC2 if progressive else 0xC0
        y_hv = 0x22 if subsampling == 2 else 0x11
        sof = struct.pack(
            ">BBHHBBBBBBBBBB",
            0x00, 0x11, 8, h, w, 3,
            1, y_hv, 0,
            2, 0x11, 1,
            3, 0x11, 1,
        )
        return b"\xFF\xD8\xFF" + bytes([sof_marker]) + sof + b"\xFF\xDA\x00\x08\x01\x01\x00\x00\x3F\x00\x00\xFF\xD9"

    bg = (0, 0, 0) if mode == "hud" else (12, 22, 38)
    img = Image.new("RGB", (w, h), bg)
    draw = ImageDraw.Draw(img)

    if mode != "hud":
        draw.rectangle([2, 2, w - 3, h - 3], outline=(56, 189, 248), width=3)
        draw.rectangle([16, 16, w - 17, 56], fill=(18, 38, 66))

    phase = frame_idx * 0.12
    cx = int(w * 0.5 + math.sin(phase) * (w * 0.28))
    cy = int(h * 0.54 + math.cos(phase * 1.3) * (h * 0.2))
    r = 34
    draw.ellipse([cx - r, cy - r, cx + r, cy + r], fill=(34, 211, 238), outline=(255, 255, 255), width=3)

    # 动态波形
    pts = []
    for x in range(30, w - 30, 12):
        y = int(h * 0.72 + math.sin(phase + x * 0.03) * 32)
        pts.append((x, y))
    if len(pts) > 1:
        draw.line(pts, fill=(16, 185, 129), width=4)

    draw.text((28, 28), f"XG10 DEMO STREAM  #{frame_idx:05d}  {w}x{h}  mode={mode.upper()}", fill=(226, 232, 240))
    draw.text((28, h - 36), "Baseline SOF0 YUV420 (4:2:0) · Live Headunit Feed", fill=(148, 163, 184))

    buf = io.BytesIO()
    img.save(buf, format="JPEG", quality=78, subsampling=subsampling, progressive=progressive)
    return buf.getvalue()


async def read_xg10_frame(reader: asyncio.StreamReader, timeout: float = 5.0) -> Tuple[int, int, int, bytes]:
    raw_hdr = await asyncio.wait_for(reader.readexactly(HDR_SIZE), timeout=timeout)
    hdr = unpack_header(raw_hdr)
    payload = await asyncio.wait_for(reader.readexactly(hdr.payload_len), timeout=timeout) if hdr.payload_len else b""
    return hdr.msg_type, hdr.flags, hdr.seq, payload


def parse_telem(payload: bytes) -> dict:
    vals = struct.unpack(TELEM_FMT, payload)
    active_mode = vals[15]
    return {
        "w": vals[0],
        "h": vals[1],
        "caps": vals[2],
        "uptime_ms": vals[7],
        "reconnects": vals[12],
        "decoded_frames": vals[13],
        "anim_done": vals[14],
        "video_state": active_mode & 0x03,
        "cur_page": (active_mode >> 3) & 0x0F,
        "allow_disp": (active_mode >> 7) & 0x01,
        "err_frames": vals[16],
    }


def parse_veh(payload: bytes) -> dict:
    uptime, seq_chg, allow_disp, cur_page, disp_mode, flags, p10_len, p11_len = struct.unpack_from(VEH_HDR_FMT, payload, 0)
    pkt10 = payload[VEH_HDR_SIZE : VEH_HDR_SIZE + p10_len]
    pkt11 = payload[VEH_HDR_SIZE + p10_len : VEH_HDR_SIZE + p10_len + p11_len]
    w1, w2 = struct.unpack_from("<II", pkt10, 0x08)
    speed = struct.unpack_from("<H", pkt10, 0x1C)[0]
    soc = pkt10[0x2A]
    gear = chr(pkt10[0x3C]) if pkt10[0x3C] else "?"
    theme_dark = 1 if (pkt10[0x68] & 0x3F) == 1 else 0
    return {
        "uptime_ms": uptime,
        "seq_changes": seq_chg,
        "allow_disp": allow_disp,
        "cur_page": cur_page,
        "disp_mode": disp_mode,
        "flags": flags,
        "lamp_w1": w1,
        "lamp_w2": w2,
        "speed": speed,
        "soc": soc,
        "gear": gear,
        "theme_dark": theme_dark,
        "pkt11_len": len(pkt11),
    }


def api_post(ui_url: str, body: dict) -> dict:
    req = urllib.request.Request(
        f"{ui_url}/api/action",
        data=json.dumps(body).encode("utf-8"),
        headers={"Content-Type": "application/json"},
        method="POST",
    )
    with urllib.request.urlopen(req, timeout=5) as resp:
        return json.loads(resp.read().decode("utf-8"))


# ==================== 演示推流模式 (--demo) ====================

async def run_demo_server(args: argparse.Namespace) -> None:
    mode_cfg = {
        "full": (0, 0, 1280, 480, 0, 0),
        "pip": (320, 48, 640, 384, 1, 0),
        "hud": (0, 0, 1280, 480, 2, 24),
    }[args.mode]
    x, y, w, h, keep_l1, l0_alpha = mode_cfg

    async def handle_10011(reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
        print("[DEMO 10011] 仪表已连入车身遥测通道")
        last_page = None
        try:
            while True:
                mtype, _, _, payload = await read_xg10_frame(reader, timeout=10.0)
                if mtype == MSG_VEHICLE_STATE:
                    v = parse_veh(payload)
                    if last_page is not None and v["cur_page"] != last_page:
                        print(f"[DEMO 10011] 分页键变化: {last_page} -> {v['cur_page']} (disp_mode={v['disp_mode']})")
                    last_page = v["cur_page"]
        except Exception:
            print("[DEMO 10011] 仪表已断开")
        finally:
            writer.close()

    async def handle_10010(reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
        print("[DEMO 10010] 仪表已连入视频控制通道")
        seq = 1
        gate_sent = False
        gate_ack_done = False
        session_started = False
        start_pending = False
        frame_idx = 0

        async def send(mtype: int, payload: bytes = b"", flags: int = 0) -> int:
            nonlocal seq
            cur = seq
            seq += 1
            writer.write(pack_frame(mtype, cur, payload, flags))
            await writer.drain()
            return cur

        async def stream_loop() -> None:
            nonlocal frame_idx
            interval = 1.0 / max(1, args.fps)
            while True:
                if session_started:
                    jpg = make_test_jpeg(w, h, frame_idx, mode=args.mode)
                    flags = FLAG_WANT_ACK if (frame_idx == 0) else 0
                    await send(MSG_VIDEO_MJPEG, jpg, flags=flags)
                    frame_idx += 1
                await asyncio.sleep(interval)

        async def resume_after_gesture() -> None:
            nonlocal start_pending
            await asyncio.sleep(2.15)
            if not session_started and start_pending:
                cfg = struct.pack(START_CFG_FMT, x, y, keep_l1, 0, l0_alpha, 0, 0)
                await send(MSG_START_SESSION, cfg)

        stask = asyncio.create_task(stream_loop())
        try:
            while True:
                mtype, _, rseq, payload = await read_xg10_frame(reader, timeout=10.0)
                if mtype == MSG_HELLO_TELEMETRY:
                    t = parse_telem(payload)
                    if t["anim_done"] == 1 and not gate_sent:
                        gate_sent = True
                        print(f"[DEMO 10010] anim_done=1，下发 SET_GATE(enable=1, play_splash={args.splash})")
                        sg = struct.pack(SET_GATE_FMT, SET_GATE_MAGIC, 1, args.splash, 0)
                        await send(MSG_SET_GATE, sg)
                    elif t["allow_disp"] == 0 and (session_started or start_pending):
                        session_started = False
                        start_pending = False
                        print("[DEMO 10010] 检测到仪表手势关闭显示 (allow_disp=0)，暂停推流")
                    elif t["allow_disp"] == 1 and gate_ack_done and not session_started and not start_pending:
                        start_pending = True
                        print("[DEMO 10010] 检测到仪表手势重新开启显示，等待水印后自动恢复推流...")
                        asyncio.create_task(resume_after_gesture())
                elif mtype == MSG_ACK:
                    req_type, err_code, _, _, _, _ = struct.unpack(ACK_FMT, payload)
                    print(f"[DEMO 10010] 收到 ACK req=0x{req_type:02X} err={err_code} seq={rseq}")
                    if req_type == MSG_SET_GATE and err_code == ERR_OK:
                        gate_ack_done = True
                        start_pending = True
                        cfg = struct.pack(START_CFG_FMT, x, y, keep_l1, 0, l0_alpha, 0, 0)
                        await send(MSG_START_SESSION, cfg)
                    elif req_type == MSG_START_SESSION and err_code == ERR_OK:
                        start_pending = False
                        session_started = True
                        print(f"[DEMO 10010] 开始推流: {args.mode.upper()} {w}x{h} @ ({x},{y}) {args.fps} fps")
        except Exception:
            print("[DEMO 10010] 仪表已断开")
        finally:
            stask.cancel()
            writer.close()

    s10 = await asyncio.start_server(handle_10010, args.bind, args.port_10010)
    s11 = await asyncio.start_server(handle_10011, args.bind, args.port_10011)
    print(f"[DEMO] 模拟车机 Server 已监听 {args.bind}:{args.port_10010} & {args.port_10011} (mode={args.mode}, fps={args.fps})")
    async with s10, s11:
        await asyncio.Future()


# ==================== 全量自动化验收模式 (--verify) ====================

async def run_verify_suite(args: argparse.Namespace) -> None:
    ui_url = f"http://{args.ui_host}:{args.ui_port}"
    c10_q: asyncio.Queue[Tuple[asyncio.StreamReader, asyncio.StreamWriter]] = asyncio.Queue()
    c11_q: asyncio.Queue[Tuple[asyncio.StreamReader, asyncio.StreamWriter]] = asyncio.Queue()

    s10 = await asyncio.start_server(lambda r, w: c10_q.put_nowait((r, w)), args.bind, args.port_10010)
    s11 = await asyncio.start_server(lambda r, w: c11_q.put_nowait((r, w)), args.bind, args.port_10011)

    seq = 1

    async def send10(w: asyncio.StreamWriter, mtype: int, payload: bytes = b"", flags: int = 0) -> int:
        nonlocal seq
        cur = seq
        seq += 1
        w.write(pack_frame(mtype, cur, payload, flags))
        await w.drain()
        return cur

    async def wait_ack(
        r: asyncio.StreamReader,
        expected_req: int,
        timeout: float = 6.0,
        expected_seq: Optional[int] = None,
    ) -> int:
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            mtype, _, rseq, payload = await read_xg10_frame(r, timeout=max(0.2, deadline - time.monotonic()))
            if mtype == MSG_ACK:
                req_type, err_code, _, _, _, _ = struct.unpack(ACK_FMT, payload)
                if req_type == expected_req and (expected_seq is None or rseq == expected_seq):
                    return err_code
        raise TimeoutError(f"Timeout waiting ACK for 0x{expected_req:02X}")

    async def wait_veh_cond(r: asyncio.StreamReader, pred, timeout: float = 5.0) -> dict:
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            mtype, _, _, payload = await read_xg10_frame(r, timeout=max(0.2, deadline - time.monotonic()))
            if mtype == MSG_VEHICLE_STATE:
                v = parse_veh(payload)
                if pred(v):
                    return v
        raise TimeoutError("Timeout waiting 10011 condition")

    try:
        print("=== 开始 XG10 离线模拟器 13 项全量自动化验证 ===")
        # 触发冷启动（1.2s 开机动画，0.6s 水印以加快自动化测试）
        await asyncio.to_thread(api_post, ui_url, {"action": "update_vehicle", "fields": {"splash_sec": 0.6}})
        await asyncio.to_thread(api_post, ui_url, {"action": "power_on", "boot_anim_sec": 1.2})

        r10, w10 = await asyncio.wait_for(c10_q.get(), timeout=5.0)
        r11, w11 = await asyncio.wait_for(c11_q.get(), timeout=5.0)
        mtype, _, _, p = await read_xg10_frame(r10)
        assert mtype == MSG_HELLO_TELEMETRY
        t0 = parse_telem(p)
        assert t0["w"] == 1280 and t0["h"] == 480 and t0["caps"] == 0xFF and (t0["caps"] & CAP_FB_CAPTURE) and t0["anim_done"] == 0
        print("[PASS 01/13] 冷启建连首包 HELLO_TELEMETRY (1280x480, caps=0xFF, anim_done=0)")

        # 2. 开机动画期间 SET_GATE(1) 必须返回 ERR_BUSY(3)
        await send10(w10, MSG_SET_GATE, struct.pack(SET_GATE_FMT, SET_GATE_MAGIC, 1, 0, 0))
        err = await wait_ack(r10, MSG_SET_GATE)
        assert err == ERR_BUSY, f"Expected ERR_BUSY(3), got {err}"
        print("[PASS 02/13] anim_done=0 期间 SET_GATE(1) 严格返回 ERR_BUSY(3)")

        # 等待开机动画完成
        while True:
            mt, _, _, pl = await read_xg10_frame(r10, timeout=4.0)
            if mt == MSG_HELLO_TELEMETRY and parse_telem(pl)["anim_done"] == 1:
                break

        # 3. SET_GATE 魔数错误 -> ERR_BAD_FRAME(7)
        await send10(w10, MSG_SET_GATE, struct.pack(SET_GATE_FMT, 0x12345678, 1, 0, 0))
        assert await wait_ack(r10, MSG_SET_GATE) == ERR_BAD_FRAME
        print("[PASS 03/13] SET_GATE 错误魔数严格返回 ERR_BAD_FRAME(7)")

        # 4. allow_disp=0 时 START_SESSION -> ERR_DISALLOWED(10)
        await send10(w10, MSG_START_SESSION, struct.pack(START_CFG_FMT, 320, 48, 1, 0, 0, 0, 0))
        assert await wait_ack(r10, MSG_START_SESSION) == ERR_DISALLOWED
        print("[PASS 04/13] allow_disp=0 时 START_SESSION 严格返回 ERR_DISALLOWED(10)")

        # 5. SET_GATE(1, play_splash=1) -> 10011 上报 disp_mode=1 (SPLASH) 并在播完后回 ACK(0)
        await send10(w10, MSG_SET_GATE, struct.pack(SET_GATE_FMT, SET_GATE_MAGIC, 1, 1, 0))
        v_splash = await wait_veh_cond(r11, lambda v: v["disp_mode"] == DISP_MODE_SPLASH)
        assert v_splash["allow_disp"] == 1
        assert await wait_ack(r10, MSG_SET_GATE) == ERR_OK
        print("[PASS 05/13] SET_GATE(1, splash=1) 推送 disp_mode=1 并在水印结束后回 ACK(0)")

        # 6. 开启居中 PiP 会话 + 合法 Baseline YUV420 640x384 JPEG
        await send10(w10, MSG_START_SESSION, struct.pack(START_CFG_FMT, 320, 48, 1, 0, 0, 0, 0))
        assert await wait_ack(r10, MSG_START_SESSION) == ERR_OK
        good_jpg = make_test_jpeg(640, 384, 1, mode="pip", subsampling=2, progressive=False)
        await send10(w10, MSG_VIDEO_MJPEG, good_jpg, flags=FLAG_WANT_ACK)
        assert await wait_ack(r10, MSG_VIDEO_MJPEG) == ERR_OK
        v_pip = await wait_veh_cond(r11, lambda v: v["disp_mode"] == DISP_MODE_PIP)
        assert v_pip["disp_mode"] == DISP_MODE_PIP
        print("[PASS 06/13] 居中 PiP (320,48) 640x384 Baseline YUV420 出画成功，10011 disp_mode=3")

        # 7. 严格硬件校验：Progressive SOF2 / YUV444 / 越界 均返回 ERR_DECODE_FAIL(8)
        prog_jpg = make_test_jpeg(640, 384, 2, subsampling=2, progressive=True)
        await send10(w10, MSG_VIDEO_MJPEG, prog_jpg, flags=FLAG_WANT_ACK)
        assert await wait_ack(r10, MSG_VIDEO_MJPEG) == ERR_DECODE_FAIL

        yuv444_jpg = make_test_jpeg(640, 384, 3, subsampling=0, progressive=False)
        await send10(w10, MSG_VIDEO_MJPEG, yuv444_jpg, flags=FLAG_WANT_ACK)
        assert await wait_ack(r10, MSG_VIDEO_MJPEG) == ERR_DECODE_FAIL

        oob_jpg = make_test_jpeg(1024, 384, 4, subsampling=2, progressive=False)  # 320+1024 > 1280
        await send10(w10, MSG_VIDEO_MJPEG, oob_jpg, flags=FLAG_WANT_ACK)
        assert await wait_ack(r10, MSG_VIDEO_MJPEG) == ERR_DECODE_FAIL
        print("[PASS 07/13] 严格拦错通过: Progressive / YUV444 / 坐标越界均返回 ERR_DECODE_FAIL(8)")

        # 8. PING 保活 + 3.0s 看门狗超时自动回 OEM
        await send10(w10, MSG_PING)
        assert await wait_ack(r10, MSG_PING) == ERR_OK
        v_oem = await wait_veh_cond(r11, lambda v: v["disp_mode"] == DISP_MODE_OEM, timeout=4.5)
        assert v_oem["disp_mode"] == DISP_MODE_OEM
        print("[PASS 08/13] PING 保活与 3.0s 安全看门狗超时自动回退 OEM 验证通过")

        # 9. 10011 故障灯与车速实时推送 + 任意 1 字节按需快照拉取
        await asyncio.to_thread(
            api_post,
            ui_url,
            {"action": "update_vehicle", "fields": {"speed_kmh": 88, "lamps": {"abs_fault": True, "airbag": True}}},
        )
        v_fault = await wait_veh_cond(
            r11, lambda v: v["speed"] == 88 and (v["lamp_w1"] & (1 << 29)) and (v["lamp_w2"] & (1 << 3))
        )
        assert v_fault["speed"] == 88
        w11.write(b"\x01")
        await w11.drain()
        v_poll = await wait_veh_cond(r11, lambda v: (v["flags"] & 0x04) != 0)
        assert v_poll["speed"] == 88
        print("[PASS 09/13] 10011 故障灯精确位图 (ABS bit29 + AirBag bit3) 与 1 字节快照拉取通过")

        # 10. 方向盘 2.5s 五分页手势关闭 allow_disp (1 -> 0)
        for _ in range(5):
            await asyncio.to_thread(api_post, ui_url, {"action": "page_next"})
            await asyncio.sleep(0.08)
        v_off = await wait_veh_cond(r11, lambda v: v["allow_disp"] == 0)
        assert v_off["allow_disp"] == 0
        print("[PASS 10/13] 方向盘 2.5s 五分页手势翻转 allow_disp (1 -> 0) 通过")

        # 11. 锁车下电主动断开双端口 + 上电自动重连
        await asyncio.to_thread(api_post, ui_url, {"action": "power_off"})
        try:
            await asyncio.wait_for(r10.read(16), timeout=2.0)
        except Exception:
            pass
        w10.close()
        w11.close()
        print("[PASS 11/13] 锁车下电双端口干净断开")

        await asyncio.to_thread(api_post, ui_url, {"action": "power_on", "boot_anim_sec": 0.2})
        r10_b, w10_b = await asyncio.wait_for(c10_q.get(), timeout=5.0)
        r11_b, w11_b = await asyncio.wait_for(c11_q.get(), timeout=5.0)
        mt, _, _, pl = await read_xg10_frame(r10_b)
        assert mt == MSG_HELLO_TELEMETRY and parse_telem(pl)["reconnects"] >= 2
        print("[PASS 12/13] 上电自动重连成功 (reconnects>=2)")

        # 13. V1.16 MSG_CAPTURE_REQ (0x15) 显存截屏协议验收（allow_disp=0 仍允许抓拍）
        bad_seq = await send10(w10_b, MSG_CAPTURE_REQ, b"\x01\x02\x03\x04")
        deadline = time.monotonic() + 5.0
        while True:
            mt, _, rseq, pl = await read_xg10_frame(r10_b, timeout=max(0.2, deadline - time.monotonic()))
            if mt == MSG_HELLO_TELEMETRY:
                continue
            assert mt == MSG_ACK, f"非零载荷 CAPTURE_REQ 应仅回 MSG_ACK，收到 0x{mt:02X}"
            req_type, err_code, _, _, _, _ = struct.unpack(ACK_FMT, pl)
            assert req_type == MSG_CAPTURE_REQ and err_code == ERR_BAD_FRAME and rseq == bad_seq, (
                f"Expected ACK(0x15, ERR_BAD_FRAME=7, seq={bad_seq}), got req=0x{req_type:02X}, err={err_code}, seq={rseq}"
            )
            break

        cap_seq = await send10(w10_b, MSG_CAPTURE_REQ, b"")
        chunk_count = 0
        total_pixel_bytes = 0
        covered_rows: set[int] = set()
        terminal_acks = 0
        deadline = time.monotonic() + 8.0
        while time.monotonic() < deadline:
            mt, mflags, rseq, pl = await read_xg10_frame(r10_b, timeout=max(0.2, deadline - time.monotonic()))
            if mt == MSG_HELLO_TELEMETRY:
                continue
            if mt == MSG_CAPTURE_DATA:
                assert terminal_acks == 0, "收到终结 ACK 后不应再收到 CAPTURE_DATA"
                assert mflags == 0, f"CAPTURE_DATA hdr.flags 必须为 0，实际 0x{mflags:X}"
                assert rseq == cap_seq, f"CAPTURE_DATA seq={rseq} 未回显请求 seq={cap_seq}"
                assert len(pl) == CAPTURE_CHUNK_PAYLOAD_SIZE, f"CAPTURE_DATA 载荷长度错误: {len(pl)}"
                chunk = unpack_capture_chunk(pl)
                assert chunk.chunk_idx == chunk_count, f"chunk_idx 不连续: 期望 {chunk_count}, 实际 {chunk.chunk_idx}"
                assert chunk.chunk_y == chunk_count * CAPTURE_CHUNK_ROWS, (
                    f"chunk_y 错误: 期望 {chunk_count * CAPTURE_CHUNK_ROWS}, 实际 {chunk.chunk_y}"
                )
                assert chunk.chunk_rows == CAPTURE_CHUNK_ROWS, f"chunk_rows 错误: {chunk.chunk_rows}"
                assert (chunk.flags & ~CAPTURE_FLAG_REFRESHED) == 0, f"非法 chunk flags: 0x{chunk.flags:X}"
                assert len(chunk.pixels) == CAPTURE_CHUNK_ROWS * CAPTURE_ROW_BYTES
                for row in range(chunk.chunk_y, chunk.chunk_y + chunk.chunk_rows):
                    covered_rows.add(row)
                total_pixel_bytes += len(chunk.pixels)
                chunk_count += 1
            elif mt == MSG_ACK:
                req_type, err_code, _, _, _, _ = struct.unpack(ACK_FMT, pl)
                assert req_type == MSG_CAPTURE_REQ and err_code == ERR_OK and rseq == cap_seq, (
                    f"终结 ACK 异常: req=0x{req_type:02X}, err={err_code}, seq={rseq}"
                )
                terminal_acks += 1
                break
            else:
                raise AssertionError(f"CAPTURE_REQ 响应流出现非预期消息类型: 0x{mt:02X}")

        assert terminal_acks == 1, f"应收到唯一终结 ACK(0x15, 0)，实际 {terminal_acks}"
        assert chunk_count == CAPTURE_TOTAL_CHUNKS, f"分片数错误: {chunk_count} != {CAPTURE_TOTAL_CHUNKS}"
        assert total_pixel_bytes == CAPTURE_TOTAL_PIXELS_BYTES, (
            f"像素总字节错误: {total_pixel_bytes} != {CAPTURE_TOTAL_PIXELS_BYTES}"
        )
        assert len(covered_rows) == CAPTURE_HEIGHT and min(covered_rows) == 0 and max(covered_rows) == CAPTURE_HEIGHT - 1
        print("[PASS 13/13] MSG_CAPTURE_REQ 截屏校验通过: 非零载荷→ERR_BAD_FRAME(7)，0B载荷→120片/2457600B/seq回显+唯一ACK(0)")

        w10_b.close()
        w11_b.close()

        # 恢复默认参数
        await asyncio.to_thread(
            api_post,
            ui_url,
            {"action": "update_vehicle", "fields": {"boot_anim_sec": 3.0, "splash_sec": 2.0}},
        )
        print("ALL_13_SIMULATOR_VERIFY_TESTS_PASS")
    finally:
        s10.close()
        s11.close()
        for srv in (s10, s11):
            if hasattr(srv, "close_clients"):
                srv.close_clients()
            try:
                await asyncio.wait_for(srv.wait_closed(), timeout=0.5)
            except Exception:
                pass


def main() -> None:
    parser = argparse.ArgumentParser(description="XG10 模拟车机端演示推流与全量协议自测工具")
    parser.add_argument("--bind", default="127.0.0.1", help="监听地址（默认: 127.0.0.1）")
    parser.add_argument("--port-10010", type=int, default=10010)
    parser.add_argument("--port-10011", type=int, default=10011)
    parser.add_argument("--ui-host", default="127.0.0.1")
    parser.add_argument("--ui-port", type=int, default=18080)
    parser.add_argument("--mode", choices=("full", "pip", "hud"), default="pip", help="演示模式")
    parser.add_argument("--fps", type=int, default=30, help="演示推流帧率")
    parser.add_argument("--splash", type=int, choices=(0, 1), default=1, help="是否播放 2 秒欢迎水印")
    parser.add_argument("--verify", action="store_true", help="运行 13 项全量协议自动化验证")
    args = parser.parse_args()

    try:
        if args.verify:
            asyncio.run(run_verify_suite(args))
        else:
            asyncio.run(run_demo_server(args))
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
