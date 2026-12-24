"""XG10 v1 通用协议编解码与严格 JPEG 硬件约束校验模块。"""

from __future__ import annotations

import struct
from dataclasses import dataclass
from typing import Optional, Tuple

XG10_MAGIC = 0x30314758  # "XG10" little-endian
XG10_VERSION = 1

# Port 10010 & 10011 message types
MSG_HELLO_TELEMETRY = 0x01
MSG_VEHICLE_STATE = 0x02
MSG_START_SESSION = 0x10
MSG_STOP_SESSION = 0x11
MSG_PING = 0x12
MSG_SET_GATE = 0x14
MSG_CAPTURE_REQ = 0x15
MSG_VIDEO_MJPEG = 0x21
MSG_ACK = 0x81
MSG_CAPTURE_DATA = 0x82

FLAG_WANT_ACK = 0x0004
SET_GATE_MAGIC = 0x00CCFFEE

# Error codes (ACK)
ERR_OK = 0
ERR_UNSUPPORTED = 2
ERR_BUSY = 3
ERR_NO_SESSION = 4
ERR_NO_MEM = 5
ERR_DEC_INIT = 6
ERR_BAD_FRAME = 7
ERR_DECODE_FAIL = 8
ERR_VBUF_BUSY = 9
ERR_DISALLOWED = 10

# Display modes (10011 disp_mode)
DISP_MODE_OEM = 0
DISP_MODE_SPLASH = 1
DISP_MODE_FULL = 2
DISP_MODE_PIP = 3
DISP_MODE_HUD = 4

# Capabilities bitmask (bit 0..7 = 0xFF)
CAP_FB_CAPTURE = 0x00000080
CAPS_FULL_V1 = 0x000000FF

# Layer-1 framebuffer capture constants (V1.16)
CAPTURE_WIDTH = 1280
CAPTURE_HEIGHT = 480
CAPTURE_CHUNK_ROWS = 4
CAPTURE_TOTAL_CHUNKS = 120
CAPTURE_BYTES_PER_PIXEL = 4
CAPTURE_ROW_BYTES = CAPTURE_WIDTH * CAPTURE_BYTES_PER_PIXEL  # 5120 bytes
CAPTURE_CHUNK_PIXELS_BYTES = CAPTURE_CHUNK_ROWS * CAPTURE_ROW_BYTES  # 20480 bytes
CAPTURE_CHUNK_HDR_FMT = "<HHHH"
CAPTURE_CHUNK_HDR_SIZE = struct.calcsize(CAPTURE_CHUNK_HDR_FMT)  # 8 bytes
CAPTURE_CHUNK_PAYLOAD_SIZE = CAPTURE_CHUNK_HDR_SIZE + CAPTURE_CHUNK_PIXELS_BYTES  # 20488 bytes
CAPTURE_TOTAL_PIXELS_BYTES = CAPTURE_WIDTH * CAPTURE_HEIGHT * CAPTURE_BYTES_PER_PIXEL  # 2457600 bytes
CAPTURE_FLAG_REFRESHED = 0x0001

MAX_JPEG_BYTES = 393216  # 384 KB
MIN_JPEG_BYTES = 16

HDR_FMT = "<IBBHIII"
HDR_SIZE = struct.calcsize(HDR_FMT)  # 20 bytes

TELEM_FMT = "<HHIIIIIIIIIIIIBBH"
TELEM_SIZE = struct.calcsize(TELEM_FMT)  # 56 bytes

SET_GATE_FMT = "<IBBH"
SET_GATE_SIZE = struct.calcsize(SET_GATE_FMT)  # 8 bytes

START_CFG_FMT = "<HHBBBBI"
START_CFG_SIZE = struct.calcsize(START_CFG_FMT)  # 12 bytes

ACK_FMT = "<BBHIII"
ACK_SIZE = struct.calcsize(ACK_FMT)  # 16 bytes

VEH_HDR_FMT = "<IIBBBBHH"
VEH_HDR_SIZE = struct.calcsize(VEH_HDR_FMT)  # 16 bytes
VEH_TOTAL_SIZE = VEH_HDR_SIZE + 112 + 56  # 184 bytes

MSG_NAMES = {
    MSG_HELLO_TELEMETRY: "HELLO_TELEMETRY",
    MSG_VEHICLE_STATE: "VEHICLE_STATE",
    MSG_START_SESSION: "START_SESSION",
    MSG_STOP_SESSION: "STOP_SESSION",
    MSG_PING: "PING",
    MSG_SET_GATE: "SET_GATE",
    MSG_CAPTURE_REQ: "CAPTURE_REQ",
    MSG_VIDEO_MJPEG: "VIDEO_MJPEG",
    MSG_ACK: "ACK",
    MSG_CAPTURE_DATA: "CAPTURE_DATA",
}

ERR_NAMES = {
    ERR_OK: "ERR_OK",
    ERR_UNSUPPORTED: "ERR_UNSUPPORTED",
    ERR_BUSY: "ERR_BUSY",
    ERR_NO_SESSION: "ERR_NO_SESSION",
    ERR_NO_MEM: "ERR_NO_MEM",
    ERR_DEC_INIT: "ERR_DEC_INIT",
    ERR_BAD_FRAME: "ERR_BAD_FRAME",
    ERR_DECODE_FAIL: "ERR_DECODE_FAIL",
    ERR_VBUF_BUSY: "ERR_VBUF_BUSY",
    ERR_DISALLOWED: "ERR_DISALLOWED",
}

DISP_MODE_NAMES = {
    DISP_MODE_OEM: "OEM",
    DISP_MODE_SPLASH: "SPLASH",
    DISP_MODE_FULL: "FULL",
    DISP_MODE_PIP: "PIP",
    DISP_MODE_HUD: "HUD",
}


@dataclass
class FrameHeader:
    magic: int
    version: int
    msg_type: int
    flags: int
    seq: int
    payload_len: int
    crc32: int = 0


@dataclass
class StartSessionConfig:
    x: int = 0
    y: int = 0
    keep_layer1: int = 0
    l1_alpha: int = 0
    l0_alpha: int = 0
    flags: int = 0
    blend_reg: int = 0


@dataclass
class SetGatePayload:
    magic: int
    enable: int
    play_splash: int
    reserved: int = 0


@dataclass
class JpegInfo:
    valid: bool
    err_code: int = ERR_OK
    error: str = ""
    warning: str = ""
    width: int = 0
    height: int = 0
    sof_marker: int = 0
    subsampling: str = ""
    size: int = 0


@dataclass
class CaptureChunk:
    chunk_idx: int
    chunk_y: int
    chunk_rows: int
    flags: int
    pixels: bytes


def pack_frame(msg_type: int, seq: int, payload: bytes = b"", flags: int = 0) -> bytes:
    hdr = struct.pack(
        HDR_FMT,
        XG10_MAGIC,
        XG10_VERSION,
        msg_type & 0xFF,
        flags & 0xFFFF,
        seq & 0xFFFFFFFF,
        len(payload) & 0xFFFFFFFF,
        0,
    )
    return hdr + payload


def unpack_header(raw: bytes) -> FrameHeader:
    if len(raw) != HDR_SIZE:
        raise ValueError(f"Invalid header size: {len(raw)}")
    magic, version, msg_type, flags, seq, payload_len, crc32 = struct.unpack(HDR_FMT, raw)
    return FrameHeader(magic, version, msg_type, flags, seq, payload_len, crc32)


def pack_ack(req_type: int, err_code: int, free_heap: int, min_ever_heap: int, uptime_ms: int) -> bytes:
    return struct.pack(
        ACK_FMT,
        req_type & 0xFF,
        err_code & 0xFF,
        0,
        free_heap & 0xFFFFFFFF,
        min_ever_heap & 0xFFFFFFFF,
        uptime_ms & 0xFFFFFFFF,
    )


def pack_telemetry(
    screen_w: int,
    screen_h: int,
    caps: int,
    free_heap: int,
    min_ever_heap: int,
    alloc_count: int,
    free_count: int,
    uptime_ms: int,
    vbuf0_addr: int,
    vbuf0_state: int,
    vbuf1_addr: int,
    vbuf1_state: int,
    reconnects: int,
    decoded_frames: int,
    anim_done: int,
    active_mode: int,
    err_frames: int,
) -> bytes:
    return struct.pack(
        TELEM_FMT,
        screen_w & 0xFFFF,
        screen_h & 0xFFFF,
        caps & 0xFFFFFFFF,
        free_heap & 0xFFFFFFFF,
        min_ever_heap & 0xFFFFFFFF,
        alloc_count & 0xFFFFFFFF,
        free_count & 0xFFFFFFFF,
        uptime_ms & 0xFFFFFFFF,
        vbuf0_addr & 0xFFFFFFFF,
        vbuf0_state & 0xFFFFFFFF,
        vbuf1_addr & 0xFFFFFFFF,
        vbuf1_state & 0xFFFFFFFF,
        reconnects & 0xFFFFFFFF,
        decoded_frames & 0xFFFFFFFF,
        anim_done & 0xFF,
        active_mode & 0xFF,
        err_frames & 0xFFFF,
    )


def pack_vehicle_state(
    uptime_ms: int,
    seq_changes: int,
    allow_disp: int,
    cur_page: int,
    disp_mode: int,
    flags: int,
    pkt10: bytes,
    pkt11: bytes,
) -> bytes:
    if len(pkt10) != 112 or len(pkt11) != 56:
        raise ValueError(f"Expected pkt10=112B & pkt11=56B, got {len(pkt10)}B & {len(pkt11)}B")
    hdr = struct.pack(
        VEH_HDR_FMT,
        uptime_ms & 0xFFFFFFFF,
        seq_changes & 0xFFFFFFFF,
        allow_disp & 0xFF,
        cur_page & 0xFF,
        disp_mode & 0xFF,
        flags & 0xFF,
        112,
        56,
    )
    return hdr + pkt10 + pkt11


def unpack_start_cfg(payload: bytes) -> Optional[StartSessionConfig]:
    if len(payload) == 0:
        return StartSessionConfig()
    if len(payload) != START_CFG_SIZE:
        return None
    x, y, keep_layer1, l1_alpha, l0_alpha, flags, blend_reg = struct.unpack(START_CFG_FMT, payload)
    return StartSessionConfig(x, y, keep_layer1, l1_alpha, l0_alpha, flags, blend_reg)


def unpack_set_gate(payload: bytes) -> Optional[SetGatePayload]:
    if len(payload) != SET_GATE_SIZE:
        return None
    magic, enable, play_splash, reserved = struct.unpack(SET_GATE_FMT, payload)
    return SetGatePayload(magic, enable, play_splash, reserved)


def pack_capture_chunk(
    chunk_idx: int,
    chunk_y: int,
    chunk_rows: int,
    flags: int,
    pixels: bytes,
) -> bytes:
    """打包单帧 MSG_CAPTURE_DATA (0x82) 载荷：8 B 小端头 + BGRA 行切片像素。"""
    if not (0 <= chunk_idx <= 0xFFFF and 0 <= chunk_y <= 0xFFFF and 0 < chunk_rows <= CAPTURE_HEIGHT and 0 <= flags <= 0xFFFF):
        raise ValueError(
            f"Invalid capture chunk header: idx={chunk_idx}, y={chunk_y}, rows={chunk_rows}, flags=0x{flags:X}"
        )
    expected_len = chunk_rows * CAPTURE_ROW_BYTES
    if len(pixels) != expected_len:
        raise ValueError(f"Expected {expected_len} pixel bytes for {chunk_rows} rows, got {len(pixels)}")
    hdr = struct.pack(CAPTURE_CHUNK_HDR_FMT, chunk_idx, chunk_y, chunk_rows, flags)
    return hdr + pixels


def unpack_capture_chunk(payload: bytes) -> CaptureChunk:
    """解包单帧 MSG_CAPTURE_DATA (0x82) 载荷并校验像素长度。"""
    if len(payload) < CAPTURE_CHUNK_HDR_SIZE:
        raise ValueError(f"Capture chunk payload too short: {len(payload)}")
    chunk_idx, chunk_y, chunk_rows, flags = struct.unpack_from(CAPTURE_CHUNK_HDR_FMT, payload, 0)
    pixels = payload[CAPTURE_CHUNK_HDR_SIZE:]
    expected_len = chunk_rows * CAPTURE_ROW_BYTES
    if chunk_rows == 0 or len(pixels) != expected_len:
        raise ValueError(
            f"Invalid capture chunk pixel length: rows={chunk_rows}, expected={expected_len}, actual={len(pixels)}"
        )
    return CaptureChunk(
        chunk_idx=chunk_idx,
        chunk_y=chunk_y,
        chunk_rows=chunk_rows,
        flags=flags,
        pixels=pixels,
    )


def encode_active_mode(video_state: int, cur_page: int, allow_disp: int) -> int:
    return (
        (video_state & 0x03)
        | ((cur_page & 0x0F) << 3)
        | ((1 if allow_disp else 0) << 7)
    )


def _describe_subsampling(comp_factors: list[Tuple[int, int]]) -> str:
    if len(comp_factors) == 1:
        return "Grayscale (4:0:0)"
    if len(comp_factors) != 3:
        return f"{len(comp_factors)}-comp"
    (h1, v1), (h2, v2), (h3, v3) = comp_factors
    if (h1, v1) == (2, 2) and (h2, v2) == (1, 1) and (h3, v3) == (1, 1):
        return "YUV420 (4:2:0)"
    if (h1, v1) == (2, 1) and (h2, v2) == (1, 1) and (h3, v3) == (1, 1):
        return "YUV422 (4:2:2)"
    if (h1, v1) == (1, 1) and (h2, v2) == (1, 1) and (h3, v3) == (1, 1):
        return "YUV444 (4:4:4)"
    if (h1, v1) == (1, 2) and (h2, v2) == (1, 1) and (h3, v3) == (1, 1):
        return "YUV440 (4:4:0)"
    return f"custom({h1}x{v1},{h2}x{v2},{h3}x{v3})"


def inspect_jpeg(
    data: bytes,
    x: int,
    y: int,
    screen_w: int,
    screen_h: int,
    strict_hw: bool = True,
) -> JpegInfo:
    """严格解析 JPEG 头，校验 Baseline SOF0、YUV420 (4:2:0)、体积与窗口边界。"""
    n = len(data)
    if n < MIN_JPEG_BYTES or n > MAX_JPEG_BYTES:
        return JpegInfo(
            valid=False,
            err_code=ERR_BAD_FRAME,
            error=f"JPEG 帧大小越界: {n} B (允许 {MIN_JPEG_BYTES}..{MAX_JPEG_BYTES} B)",
            size=n,
        )
    if data[0] != 0xFF or data[1] != 0xD8:
        return JpegInfo(
            valid=False,
            err_code=ERR_BAD_FRAME,
            error="缺少 JPEG SOI 头 (FF D8)",
            size=n,
        )

    pos = 2
    sof_marker = 0
    width = 0
    height = 0
    precision = 0
    comp_factors: list[Tuple[int, int]] = []

    # SOF markers: C0=Baseline, C1=Extended, C2=Progressive, C3=Lossless, C5..C7, C9..CB, CD..CF
    SOF_MARKERS = {0xC0, 0xC1, 0xC2, 0xC3, 0xC5, 0xC6, 0xC7, 0xC9, 0xCA, 0xCB, 0xCD, 0xCE, 0xCF}

    while pos + 1 < n:
        if data[pos] != 0xFF:
            pos += 1
            continue
        while pos < n and data[pos] == 0xFF:
            pos += 1
        if pos >= n:
            break
        marker = data[pos]
        pos += 1

        if marker == 0x00 or marker == 0x01 or (0xD0 <= marker <= 0xD7):
            continue
        if marker == 0xD9:  # EOI
            break
        if marker == 0xDA:  # SOS (entropy-coded scan starts)
            break

        if pos + 2 > n:
            return JpegInfo(
                valid=False,
                err_code=ERR_BAD_FRAME,
                error="JPEG 段长度截断",
                size=n,
            )
        seg_len = (data[pos] << 8) | data[pos + 1]
        if seg_len < 2 or pos + seg_len > n:
            return JpegInfo(
                valid=False,
                err_code=ERR_BAD_FRAME,
                error=f"JPEG 段 (0xFF{marker:02X}) 长度非法: {seg_len}",
                size=n,
            )

        if marker in SOF_MARKERS:
            sof_marker = marker
            if seg_len < 8:
                return JpegInfo(
                    valid=False,
                    err_code=ERR_BAD_FRAME,
                    error="SOF 段长度不足",
                    size=n,
                )
            precision = data[pos + 2]
            height = (data[pos + 3] << 8) | data[pos + 4]
            width = (data[pos + 5] << 8) | data[pos + 6]
            num_comp = data[pos + 7]
            if seg_len < 8 + num_comp * 3:
                return JpegInfo(
                    valid=False,
                    err_code=ERR_BAD_FRAME,
                    error="SOF 色彩分量信息截断",
                    size=n,
                )
            comp_factors = []
            for i in range(num_comp):
                hv = data[pos + 8 + i * 3 + 1]
                comp_factors.append(((hv >> 4) & 0x0F, hv & 0x0F))
            break

        pos += seg_len

    if sof_marker == 0 or width == 0 or height == 0:
        return JpegInfo(
            valid=False,
            err_code=ERR_BAD_FRAME,
            error="未找到有效 JPEG SOF 图像头",
            size=n,
        )

    subsampling = _describe_subsampling(comp_factors)
    warnings: list[str] = []

    if sof_marker != 0xC0:
        msg = f"非 Baseline JPEG (SOF=0xFF{sof_marker:02X})，实车硬件解码器仅支持 Baseline SOF0"
        if strict_hw:
            return JpegInfo(
                valid=False,
                err_code=ERR_DECODE_FAIL,
                error=msg,
                width=width,
                height=height,
                sof_marker=sof_marker,
                subsampling=subsampling,
                size=n,
            )
        warnings.append(msg)

    if precision != 8:
        msg = f"非 8-bit 精度 JPEG ({precision}-bit)"
        if strict_hw:
            return JpegInfo(
                valid=False,
                err_code=ERR_DECODE_FAIL,
                error=msg,
                width=width,
                height=height,
                sof_marker=sof_marker,
                subsampling=subsampling,
                size=n,
            )
        warnings.append(msg)

    if subsampling != "YUV420 (4:2:0)":
        msg = f"非 YUV420 采样 ({subsampling})，实车硬件解码器仅支持 4:2:0"
        if strict_hw:
            return JpegInfo(
                valid=False,
                err_code=ERR_DECODE_FAIL,
                error=msg,
                width=width,
                height=height,
                sof_marker=sof_marker,
                subsampling=subsampling,
                size=n,
            )
        warnings.append(msg)

    if x + width > screen_w or y + height > screen_h:
        return JpegInfo(
            valid=False,
            err_code=ERR_DECODE_FAIL,
            error=f"窗口越界: ({x},{y}) + {width}x{height} 超出 {screen_w}x{screen_h}",
            width=width,
            height=height,
            sof_marker=sof_marker,
            subsampling=subsampling,
            size=n,
        )

    if (width % 16) != 0 or (height % 16) != 0:
        warnings.append(f"分辨率 {width}x{height} 非 16 像素对齐，建议调整为 16 的倍数")
    if (x % 2) != 0 or (y % 2) != 0:
        warnings.append(f"坐标 ({x},{y}) 非偶数对齐，建议设为偶数")

    return JpegInfo(
        valid=True,
        err_code=ERR_OK,
        warning="; ".join(warnings),
        width=width,
        height=height,
        sof_marker=sof_marker,
        subsampling=subsampling,
        size=n,
    )
