"""XG10 仪表离线仿真状态机：严格还原开机动画、五分页手势、2 秒水印、3 秒看门狗与车身信号。"""

from __future__ import annotations

import asyncio
import collections
import math
import time
from dataclasses import dataclass
from typing import Awaitable, Callable, Deque, Dict, List, Optional, Tuple

from core.protocol_xg10 import (
    CAPS_FULL_V1,
    CAPTURE_CHUNK_PIXELS_BYTES,
    CAPTURE_CHUNK_ROWS,
    CAPTURE_HEIGHT,
    CAPTURE_ROW_BYTES,
    CAPTURE_TOTAL_CHUNKS,
    CAPTURE_TOTAL_PIXELS_BYTES,
    CAPTURE_WIDTH,
    DISP_MODE_FULL,
    DISP_MODE_HUD,
    DISP_MODE_NAMES,
    DISP_MODE_OEM,
    DISP_MODE_PIP,
    DISP_MODE_SPLASH,
    ERR_BAD_FRAME,
    ERR_BUSY,
    ERR_DISALLOWED,
    ERR_NAMES,
    ERR_NO_SESSION,
    ERR_OK,
    ERR_UNSUPPORTED,
    FLAG_WANT_ACK,
    MSG_ACK,
    MSG_CAPTURE_DATA,
    MSG_CAPTURE_REQ,
    MSG_PING,
    MSG_SET_GATE,
    MSG_START_SESSION,
    MSG_STOP_SESSION,
    MSG_VIDEO_MJPEG,
    SET_GATE_MAGIC,
    StartSessionConfig,
    encode_active_mode,
    inspect_jpeg,
    pack_ack,
    pack_capture_chunk,
    pack_telemetry,
    pack_vehicle_state,
    unpack_set_gate,
    unpack_start_cfg,
)
from profiles.f510s import F510SVehicleModel


@dataclass
class VideoFramePacket:
    seq: int
    jpeg: bytes
    x: int
    y: int
    w: int
    h: int
    keep_layer1: int
    l1_alpha: int
    l0_alpha: int
    subsampling: str
    ts: float


class ClusterStateMachine:
    """单车仪表核心状态机（线程/协程安全，运行在 asyncio 事件循环中）。"""

    GESTURE_WINDOW_SEC = 2.5
    GESTURE_COOLDOWN_SEC = 1.0
    WATCHDOG_SEC = 3.0

    def __init__(
        self,
        vehicle: F510SVehicleModel,
        target_host: str = "127.0.0.1",
        port_10010: int = 10010,
        port_10011: int = 10011,
        boot_anim_sec: float = 3.0,
        splash_sec: float = 2.0,
        strict_hw: bool = True,
    ) -> None:
        self.vehicle = vehicle
        self.target_host = target_host
        self.port_10010 = port_10010
        self.port_10011 = port_10011
        self.boot_anim_sec = max(0.0, float(boot_anim_sec))
        self.splash_sec = max(0.1, float(splash_sec))
        self.strict_hw = bool(strict_hw)

        # Simulated cluster memory / buffer metrics (synthetic non-hardware placeholders)
        self.free_heap = 3_735_552
        self.min_ever_heap = 3_670_016
        self.alloc_count = 128
        self.free_count = 124
        self.vbuf0_addr = 0x00010000
        self.vbuf1_addr = 0x00020000
        self.vbuf0_state = 0
        self.vbuf1_state = 0
        self._vbuf_toggle = 0

        # Lifecycle & boot state
        self.powered_on = True
        self.boot_monotonic = time.monotonic()
        self.anim_done = 1 if self.boot_anim_sec <= 0 else 0
        self.reconnects = 0

        # Video & gate state
        self.allow_disp = 0
        self.disp_mode = DISP_MODE_OEM
        self.session_active = False
        self.video_showing = False
        self.session_cfg = StartSessionConfig()
        self.last_frame_ts = 0.0
        self.decoded_frames = 0
        self.err_frames = 0
        self.last_frame_info: Dict[str, object] = {
            "w": 0,
            "h": 0,
            "size": 0,
            "subsampling": "-",
            "fps": 0.0,
        }
        self._fps_timestamps: Deque[float] = collections.deque(maxlen=60)
        self._latest_frame: Optional[VideoFramePacket] = None

        # Gesture tracking (2.5s sliding window + 1.0s cooldown)
        self._page_events: Deque[Tuple[float, int]] = collections.deque()
        self._gesture_cooldown_until = 0.0

        # Splash management
        self._splash_epoch = 0
        self._splash_until = 0.0
        self._splash_task: Optional[asyncio.Task] = None

        # Connection status (updated by DualPortClient)
        self.conn_10010 = False
        self.conn_10011 = False
        self.net_drop_requested = False

        # Auto-drive demo mode
        self.auto_drive = False
        self._auto_drive_phase = 0.0

        # 10011 state change tracking
        self.veh_seq_changes = 0

        # Event / log hooks
        self._logs: Deque[dict] = collections.deque(maxlen=200)
        self._state_dirty_10010 = asyncio.Event()
        self._state_dirty_10011 = asyncio.Event()
        self._ui_listeners: List[Callable[[dict], Awaitable[None]]] = []
        self._frame_listeners: List[Callable[[VideoFramePacket], Awaitable[None]]] = []
        self._power_change_callbacks: List[Callable[[bool], Awaitable[None]]] = []

        self.add_log(
            "info",
            f"模拟器已初始化: {self.vehicle.model_name} ({self.vehicle.screen_w}x{self.vehicle.screen_h}), "
            f"目标车机 {self.target_host}:{self.port_10010}/{self.port_10011}",
        )

    @property
    def uptime_ms(self) -> int:
        if not self.powered_on:
            return 0
        return int((time.monotonic() - self.boot_monotonic) * 1000) & 0xFFFFFFFF

    @property
    def active_mode_byte(self) -> int:
        if self.video_showing:
            vstate = 2
        elif self.session_active:
            vstate = 1
        else:
            vstate = 0
        return encode_active_mode(vstate, self.vehicle.cur_page, self.allow_disp)

    def register_ui_listener(self, cb: Callable[[dict], Awaitable[None]]) -> None:
        self._ui_listeners.append(cb)

    def unregister_ui_listener(self, cb: Callable[[dict], Awaitable[None]]) -> None:
        if cb in self._ui_listeners:
            self._ui_listeners.remove(cb)

    def register_frame_listener(self, cb: Callable[[VideoFramePacket], Awaitable[None]]) -> None:
        self._frame_listeners.append(cb)

    def unregister_frame_listener(self, cb: Callable[[VideoFramePacket], Awaitable[None]]) -> None:
        if cb in self._frame_listeners:
            self._frame_listeners.remove(cb)

    def register_power_callback(self, cb: Callable[[bool], Awaitable[None]]) -> None:
        self._power_change_callbacks.append(cb)

    def add_log(self, level: str, message: str) -> dict:
        entry = {
            "ts": time.strftime("%H:%M:%S"),
            "uptime_ms": self.uptime_ms,
            "level": level,
            "msg": message,
        }
        self._logs.append(entry)
        self._schedule_ui_push({"type": "log", "entry": entry})
        return entry

    def _schedule_ui_push(self, payload: dict) -> None:
        if not self._ui_listeners:
            return
        try:
            loop = asyncio.get_running_loop()
        except RuntimeError:
            return
        for cb in list(self._ui_listeners):
            loop.create_task(self._safe_call(cb, payload))

    def _schedule_frame_push(self, frame: VideoFramePacket) -> None:
        if not self._frame_listeners:
            return
        try:
            loop = asyncio.get_running_loop()
        except RuntimeError:
            return
        for cb in list(self._frame_listeners):
            loop.create_task(self._safe_call(cb, frame))

    @staticmethod
    async def _safe_call(cb: Callable, arg) -> None:
        try:
            await cb(arg)
        except Exception:
            pass

    def notify_state_changed(self, push_10010: bool = True, push_10011: bool = True) -> None:
        if push_10010:
            self._state_dirty_10010.set()
        if push_10011:
            self._state_dirty_10011.set()
        self._schedule_ui_push({"type": "state", "state": self.snapshot_dict()})

    def build_telemetry_payload(self) -> bytes:
        return pack_telemetry(
            screen_w=self.vehicle.screen_w,
            screen_h=self.vehicle.screen_h,
            caps=CAPS_FULL_V1,
            free_heap=self.free_heap,
            min_ever_heap=self.min_ever_heap,
            alloc_count=self.alloc_count,
            free_count=self.free_count,
            uptime_ms=self.uptime_ms,
            vbuf0_addr=self.vbuf0_addr,
            vbuf0_state=self.vbuf0_state,
            vbuf1_addr=self.vbuf1_addr,
            vbuf1_state=self.vbuf1_state,
            reconnects=self.reconnects,
            decoded_frames=self.decoded_frames,
            anim_done=self.anim_done,
            active_mode=self.active_mode_byte,
            err_frames=self.err_frames,
        )

    def build_vehicle_payload(self, flags: int, bump_changes: bool = False) -> bytes:
        if bump_changes:
            self.veh_seq_changes = (self.veh_seq_changes + 1) & 0xFFFFFFFF
        return pack_vehicle_state(
            uptime_ms=self.uptime_ms,
            seq_changes=self.veh_seq_changes,
            allow_disp=self.allow_disp,
            cur_page=self.vehicle.cur_page,
            disp_mode=self.disp_mode,
            flags=flags,
            pkt10=self.vehicle.build_pkt10(),
            pkt11=self.vehicle.build_pkt11(),
        )

    def _compute_fps(self) -> float:
        now = time.monotonic()
        while self._fps_timestamps and (now - self._fps_timestamps[0]) > 1.5:
            self._fps_timestamps.popleft()
        if len(self._fps_timestamps) < 2:
            return 0.0
        span = self._fps_timestamps[-1] - self._fps_timestamps[0]
        if span <= 0.001:
            return 0.0
        return round((len(self._fps_timestamps) - 1) / span, 1)

    def snapshot_dict(self) -> dict:
        now = time.monotonic()
        boot_progress = 1.0
        if self.powered_on and self.anim_done == 0 and self.boot_anim_sec > 0:
            boot_progress = min(1.0, max(0.0, (now - self.boot_monotonic) / self.boot_anim_sec))
        elif not self.powered_on:
            boot_progress = 0.0

        splash_remain = max(0.0, self._splash_until - now) if self.disp_mode == DISP_MODE_SPLASH else 0.0
        self.last_frame_info["fps"] = self._compute_fps()

        return {
            "powered_on": self.powered_on,
            "anim_done": self.anim_done,
            "boot_anim_sec": self.boot_anim_sec,
            "boot_progress": round(boot_progress, 3),
            "splash_sec": self.splash_sec,
            "splash_remain": round(splash_remain, 2),
            "strict_hw": self.strict_hw,
            "auto_drive": self.auto_drive,
            "uptime_ms": self.uptime_ms,
            "target_host": self.target_host,
            "port_10010": self.port_10010,
            "port_10011": self.port_10011,
            "conn_10010": self.conn_10010,
            "conn_10011": self.conn_10011,
            "reconnects": self.reconnects,
            "caps": f"0x{CAPS_FULL_V1:08X}",
            "allow_disp": self.allow_disp,
            "disp_mode": self.disp_mode,
            "disp_mode_name": DISP_MODE_NAMES.get(self.disp_mode, "UNKNOWN"),
            "session_active": self.session_active,
            "video_showing": self.video_showing,
            "session_cfg": {
                "x": self.session_cfg.x,
                "y": self.session_cfg.y,
                "keep_layer1": self.session_cfg.keep_layer1,
                "l1_alpha": self.session_cfg.l1_alpha,
                "l0_alpha": self.session_cfg.l0_alpha,
            },
            "decoded_frames": self.decoded_frames,
            "err_frames": self.err_frames,
            "last_frame": dict(self.last_frame_info),
            "gesture_window_unique": len({p for t, p in self._page_events if now - t <= self.GESTURE_WINDOW_SEC}),
            "vehicle": self.vehicle.to_dict(),
        }

    def recent_logs(self) -> List[dict]:
        return list(self._logs)

    def _stop_video_internal(self, reason: str = "") -> None:
        was_active = self.session_active or self.video_showing or self.disp_mode in (
            DISP_MODE_FULL,
            DISP_MODE_PIP,
            DISP_MODE_HUD,
        )
        self.session_active = False
        self.video_showing = False
        self.vbuf0_state = 0
        self.vbuf1_state = 0
        self._fps_timestamps.clear()
        if self.disp_mode in (DISP_MODE_FULL, DISP_MODE_PIP, DISP_MODE_HUD):
            self.disp_mode = DISP_MODE_OEM
        if was_active and reason:
            self.add_log("info", reason)

    def _cancel_splash(self) -> None:
        self._splash_epoch += 1
        self._splash_until = 0.0
        if self._splash_task and not self._splash_task.done():
            self._splash_task.cancel()
        self._splash_task = None
        if self.disp_mode == DISP_MODE_SPLASH:
            self.disp_mode = DISP_MODE_OEM

    async def _run_splash_blocking(self, reason: str) -> bool:
        """播放 2.0 秒全屏欢迎水印；正常播完返回 True，被中断返回 False。"""
        self._cancel_splash()
        epoch = self._splash_epoch
        self.disp_mode = DISP_MODE_SPLASH
        self._splash_until = time.monotonic() + self.splash_sec
        theme_label = "黑底夜间" if self.vehicle.theme_dark else "白底白天"
        self.add_log("ok", f"开始播放 {self.splash_sec:.1f}s 欢迎水印 ({theme_label}) [{reason}]")
        self.notify_state_changed(push_10010=True, push_10011=True)

        try:
            await asyncio.sleep(self.splash_sec)
        except asyncio.CancelledError:
            return False

        if epoch != self._splash_epoch or not self.powered_on or self.allow_disp == 0:
            return False

        self._splash_until = 0.0
        if self.disp_mode == DISP_MODE_SPLASH:
            self.disp_mode = DISP_MODE_OEM
        self.add_log("ok", "欢迎水印播放完成，已就绪等待视频流")
        self.notify_state_changed(push_10010=True, push_10011=True)
        return True

    def _start_background_splash(self, reason: str) -> None:
        self._cancel_splash()
        loop = asyncio.get_running_loop()
        self._splash_task = loop.create_task(self._run_splash_blocking(reason))

    # ==================== 外部/UI 交互动作 ====================

    async def power_on(self, boot_anim_sec: Optional[float] = None) -> None:
        if boot_anim_sec is not None:
            self.boot_anim_sec = max(0.0, float(boot_anim_sec))
        self._cancel_splash()
        self._stop_video_internal()
        self.powered_on = True
        self.boot_monotonic = time.monotonic()
        self.anim_done = 1 if self.boot_anim_sec <= 0 else 0
        self.allow_disp = 0
        self.disp_mode = DISP_MODE_OEM
        self._page_events.clear()
        self._gesture_cooldown_until = 0.0
        self.add_log(
            "ok",
            f"仪表上电冷启动 (开机动画 {self.boot_anim_sec:.1f}s, anim_done={self.anim_done})",
        )
        for cb in list(self._power_change_callbacks):
            await self._safe_call(cb, True)
        self.notify_state_changed(push_10010=True, push_10011=True)

    async def power_off(self) -> None:
        self._cancel_splash()
        self._stop_video_internal()
        self.powered_on = False
        self.anim_done = 0
        self.allow_disp = 0
        self.disp_mode = DISP_MODE_OEM
        self._page_events.clear()
        self.add_log("warn", "仪表锁车下电：主动断开 10010 / 10011 连接")
        for cb in list(self._power_change_callbacks):
            await self._safe_call(cb, False)
        self.notify_state_changed(push_10010=False, push_10011=False)

    async def set_target(self, host: str, port_10010: int, port_10011: int) -> None:
        self.target_host = (host or "127.0.0.1").strip()
        self.port_10010 = int(port_10010)
        self.port_10011 = int(port_10011)
        self.add_log("info", f"切换目标车机地址为 {self.target_host}:{self.port_10010}/{self.port_10011}")
        self.net_drop_requested = True
        self.notify_state_changed(push_10010=False, push_10011=False)

    async def simulate_network_glitch(self) -> None:
        self.add_log("warn", "模拟瞬时断网/USB 抖动：主动重置 10010 & 10011 连接")
        self.net_drop_requested = True
        self.notify_state_changed(push_10010=False, push_10011=False)

    def press_page(self, direction: int = 1) -> None:
        if not self.powered_on:
            self.add_log("warn", "仪表已下电，忽略方向盘分页按键")
            return
        cycle = self.vehicle.page_cycle
        try:
            idx = cycle.index(self.vehicle.cur_page)
        except ValueError:
            idx = 0
        step = 1 if direction >= 0 else -1
        new_page = cycle[(idx + step) % len(cycle)]
        self.vehicle.cur_page = new_page
        self.vehicle.rolling_switch = 1

        now = time.monotonic()
        self._page_events.append((now, new_page))
        while self._page_events and (now - self._page_events[0][0]) > self.GESTURE_WINDOW_SEC:
            self._page_events.popleft()

        unique_pages = {p for _, p in self._page_events}
        dir_txt = "下翻" if step > 0 else "上翻"
        self.add_log("info", f"方向盘分页键 ({dir_txt}) → page={new_page} (2.5s窗内已集齐 {len(unique_pages)}/{len(cycle)} 页)")

        if len(unique_pages) >= len(cycle) and now >= self._gesture_cooldown_until:
            if self.anim_done == 0:
                self.add_log("warn", "开机动画尚未完成，暂不触发五分页手势开关")
            else:
                self._page_events.clear()
                self._gesture_cooldown_until = now + self.GESTURE_COOLDOWN_SEC
                if self.allow_disp == 0:
                    self.allow_disp = 1
                    self.add_log("ok", "触发 2.5s 五分页手势 → allow_disp = 1 (允许显示，进入 1.0s 冷却)")
                    self._start_background_splash("方向盘五分页手势")
                else:
                    self.allow_disp = 0
                    self._cancel_splash()
                    self._stop_video_internal("触发 2.5s 五分页手势 → allow_disp = 0，已恢复原厂仪表")
                    self.add_log("ok", "触发 2.5s 五分页手势 → allow_disp = 0 (关闭显示，进入 1.0s 冷却)")

        self.notify_state_changed(push_10010=True, push_10011=True)

    async def trigger_gesture_burst(self) -> None:
        if not self.powered_on:
            self.add_log("warn", "仪表已下电，无法执行五连按手势")
            return
        self.add_log("info", "执行快捷五连按方向盘分页手势...")
        for _ in range(len(self.vehicle.page_cycle)):
            self.press_page(1)
            await asyncio.sleep(0.12)

    def update_vehicle_fields(self, data: dict) -> None:
        v = self.vehicle
        if "powertrain" in data:
            v.powertrain = 1 if int(data["powertrain"]) else 0
        if "theme_dark" in data:
            v.theme_dark = 1 if int(data["theme_dark"]) else 0
        if "gear" in data and str(data["gear"]).upper() in ("P", "R", "N", "D"):
            v.gear = str(data["gear"]).upper()
            v.lamps["epb_work"] = v.gear == "P"
        if "drive_mode" in data and str(data["drive_mode"]).upper() in ("E", "N", "S"):
            v.drive_mode = str(data["drive_mode"]).upper()
        if "speed_kmh" in data:
            v.speed_kmh = max(0, min(220, int(data["speed_kmh"])))
        if "power_kw" in data:
            v.power_kw = max(-150, min(250, int(data["power_kw"])))
        if "power_pct" in data:
            v.power_pct = max(-100, min(100, int(data["power_pct"])))
        if "soc" in data:
            v.soc = max(0, min(100, int(data["soc"])))
        if "ev_range_km" in data:
            v.ev_range_km = max(0, min(999, int(data["ev_range_km"])))
        if "fuel_range_km" in data:
            v.fuel_range_km = max(0, min(1500, int(data["fuel_range_km"])))
        if "fuel_bars" in data:
            v.fuel_bars = max(0, min(100, int(data["fuel_bars"])))
        if "odo_km" in data:
            v.odo_km = max(0, int(data["odo_km"]))
        if "trip_km" in data:
            v.trip_km = max(0.0, float(data["trip_km"]))
        if "fault_popup_id" in data:
            v.fault_popup_id = max(0, min(255, int(data["fault_popup_id"])))
        if "adas_popup_id" in data:
            v.adas_popup_id = max(0, min(255, int(data["adas_popup_id"])))
        if "tire_kpa" in data and isinstance(data["tire_kpa"], list) and len(data["tire_kpa"]) == 4:
            v.tire_kpa = [max(0, min(350, int(x))) for x in data["tire_kpa"]]
        if "tire_temp_c" in data and isinstance(data["tire_temp_c"], list) and len(data["tire_temp_c"]) == 4:
            v.tire_temp_c = [max(-40, min(120, int(x))) for x in data["tire_temp_c"]]
        if "tire_alert" in data and isinstance(data["tire_alert"], list) and len(data["tire_alert"]) == 4:
            v.tire_alert = [max(0, min(7, int(x))) for x in data["tire_alert"]]
        if "lamps" in data and isinstance(data["lamps"], dict):
            for k, val in data["lamps"].items():
                v.lamps[k] = bool(val)
        if "car_body" in data:
            v.update_body(data["car_body"])
        if "boot_anim_sec" in data:
            self.boot_anim_sec = max(0.0, min(15.0, float(data["boot_anim_sec"])))
        if "splash_sec" in data:
            self.splash_sec = max(0.2, min(10.0, float(data["splash_sec"])))
        if "strict_hw" in data:
            self.strict_hw = bool(data["strict_hw"])
        if "auto_drive" in data:
            self.auto_drive = bool(data["auto_drive"])

        self.notify_state_changed(push_10010=False, push_10011=True)

    def apply_preset(self, preset: str) -> None:
        v = self.vehicle
        if preset == "parked":
            self.auto_drive = False
            v.gear = "P"
            v.speed_kmh = 0
            v.power_kw = 0
            v.power_pct = 0
            v.lamps["epb_work"] = True
            v.lamps["hv_ready"] = True
            v.lamps["turn_left"] = False
            v.lamps["turn_right"] = False
            self.add_log("info", "切换场景预设: P 挡驻车")
        elif preset == "city":
            self.auto_drive = False
            v.gear = "D"
            v.drive_mode = "N"
            v.speed_kmh = 58
            v.power_kw = 18
            v.power_pct = 24
            v.lamps["epb_work"] = False
            v.lamps["hv_ready"] = True
            self.add_log("info", "切换场景预设: 城市巡航 58 km/h")
        elif preset == "highway":
            self.auto_drive = False
            v.gear = "D"
            v.drive_mode = "S"
            v.speed_kmh = 112
            v.power_kw = 46
            v.power_pct = 55
            v.lamps["epb_work"] = False
            v.lamps["hv_ready"] = True
            self.add_log("info", "切换场景预设: 高速巡航 112 km/h")
        elif preset == "fault_demo":
            v.lamps["tire_pressure"] = True
            v.lamps["seat_belt"] = True
            v.lamps["door_open"] = True
            v.lamps["abs_fault"] = True
            v.tire_kpa[0] = 175
            v.tire_alert[0] = 1
            v.fault_popup_id = 12
            self.add_log("warn", "切换场景预设: 模拟多故障告警 (左前胎压低/ABS/车门/安全带)")
        elif preset == "clear_faults":
            for k in list(v.lamps.keys()):
                if k not in ("hv_ready", "epb_work"):
                    v.lamps[k] = False
            v.tire_kpa = [242, 241, 238, 240]
            v.tire_alert = [0, 0, 0, 0]
            v.fault_popup_id = 0
            v.adas_popup_id = 0
            self.add_log("ok", "已清除全部故障告警灯")
        self.notify_state_changed(push_10010=False, push_10011=True)

    # ==================== 10010 协议指令处理 ====================

    def _render_simulated_layer1_bgra(self) -> bytes:
        """生成确定性的 1280x480 模拟 Layer-1 BGRA 显存帧（体现主题、分页及挖孔 alpha=0）。"""
        dark = bool(self.vehicle.theme_dark)
        row_bytes = CAPTURE_ROW_BYTES
        buf = bytearray(CAPTURE_TOTAL_PIXELS_BYTES)

        if self.anim_done == 0:
            bg_px = bytes((0x12, 0x0B, 0x07, 0xFF)) if dark else bytes((0xF7, 0xF2, 0xED, 0xFF))
            buf[:] = bg_px * (CAPTURE_WIDTH * CAPTURE_HEIGHT)
            bar_bg = bytes((0x3B, 0x29, 0x1E, 0xFF)) if dark else bytes((0xE1, 0xD5, 0xCB, 0xFF))
            bar_fg = bytes((0xF8, 0xBD, 0x38, 0xFF))
            progress = 0.0
            if self.boot_anim_sec > 0:
                progress = min(1.0, max(0.0, (time.monotonic() - self.boot_monotonic) / self.boot_anim_sec))
            fill_w = int(round(420 * progress))
            bar_bg_row = bar_bg * 420
            bar_fg_row = bar_fg * fill_w if fill_w > 0 else b""
            for y in range(276, 282):
                base = y * row_bytes + 430 * 4
                buf[base : base + len(bar_bg_row)] = bar_bg_row
                if bar_fg_row:
                    buf[base : base + len(bar_fg_row)] = bar_fg_row
        elif self.disp_mode == DISP_MODE_SPLASH:
            bg_px = bytes((0x11, 0x0D, 0x08, 0xFF)) if dark else bytes((0xFA, 0xF6, 0xF3, 0xFF))
            line_px = bytes((0xEE, 0xFF, 0xCC, 0xFF))
            buf[:] = bg_px * (CAPTURE_WIDTH * CAPTURE_HEIGHT)
            line_row = line_px * 640
            for y in (178, 179, 302, 303):
                base = y * row_bytes + 320 * 4
                buf[base : base + len(line_row)] = line_row
        else:
            bg_px = bytes((0x26, 0x17, 0x0D, 0xFF)) if dark else bytes((0xF7, 0xF2, 0xEE, 0xFF))
            top_px = bytes((0x12, 0x0A, 0x06, 0xFF)) if dark else bytes((0xFF, 0xFF, 0xFF, 0xFF))
            bot_px = bytes((0x14, 0x0C, 0x07, 0xFF)) if dark else bytes((0xF0, 0xE8, 0xE2, 0xFF))
            card_px = bytes((0x2B, 0x1C, 0x12, 0xFF)) if dark else bytes((0xFF, 0xFF, 0xFF, 0xFF))
            buf[:] = bg_px * (CAPTURE_WIDTH * CAPTURE_HEIGHT)
            buf[0 : 44 * row_bytes] = top_px * (CAPTURE_WIDTH * 44)
            buf[434 * row_bytes : CAPTURE_HEIGHT * row_bytes] = bot_px * (CAPTURE_WIDTH * (CAPTURE_HEIGHT - 434))
            card_row = card_px * 608
            for y in range(62, 418):
                base = y * row_bytes + 336 * 4
                buf[base : base + len(card_row)] = card_row

            page = int(self.vehicle.cur_page)
            page_palette = {
                0: bytes((0xF8, 0xBD, 0x38, 0xFF)),
                1: bytes((0x81, 0xB9, 0x10, 0xFF)),
                2: bytes((0x0B, 0x9E, 0xF5, 0xFF)),
                4: bytes((0xF6, 0x5C, 0x8B, 0xFF)),
                5: bytes((0xEE, 0xFF, 0xCC, 0xFF)),
            }
            accent_px = page_palette.get(
                page,
                bytes(((0x40 + page * 37) & 0xFF, (0x80 + page * 53) & 0xFF, (0xB0 + page * 29) & 0xFF, 0xFF)),
            )
            accent_row = accent_px * 608
            for y in range(62, 70):
                base = y * row_bytes + 336 * 4
                buf[base : base + len(accent_row)] = accent_row
            px0 = max(0, min(CAPTURE_WIDTH - 28, 28 + (page & 0x0F) * 40))
            ind_row = accent_px * 28
            for y in range(446, 466):
                base = y * row_bytes + px0 * 4
                buf[base : base + len(ind_row)] = ind_row

        if self.video_showing and self.disp_mode in (DISP_MODE_FULL, DISP_MODE_PIP, DISP_MODE_HUD):
            if self.disp_mode == DISP_MODE_FULL:
                buf[:] = bytes(CAPTURE_TOTAL_PIXELS_BYTES)
            else:
                x0 = max(0, min(CAPTURE_WIDTH, int(self.session_cfg.x)))
                y0 = max(0, min(CAPTURE_HEIGHT, int(self.session_cfg.y)))
                if self._latest_frame is not None and self._latest_frame.w > 0 and self._latest_frame.h > 0:
                    fw, fh = int(self._latest_frame.w), int(self._latest_frame.h)
                else:
                    fw = int(self.last_frame_info.get("w") or 640)
                    fh = int(self.last_frame_info.get("h") or 384)
                x1 = max(x0, min(CAPTURE_WIDTH, x0 + fw))
                y1 = max(y0, min(CAPTURE_HEIGHT, y0 + fh))
                if (
                    self.disp_mode == DISP_MODE_HUD
                    and x0 == 0
                    and y0 == 0
                    and x1 == CAPTURE_WIDTH
                    and y1 == CAPTURE_HEIGHT
                ):
                    # 全屏 HUD 保留上下状态栏原厂像素，仅在主视区挖孔 alpha=0
                    y0, y1 = 44, 434
                zero_row = bytes((x1 - x0) * 4)
                if zero_row:
                    for y in range(y0, y1):
                        base = y * row_bytes + x0 * 4
                        buf[base : base + len(zero_row)] = zero_row

        return bytes(buf)

    def build_capture_frames(self, seq: int, payload: bytes) -> List[Tuple[int, bytes]]:
        """处理 MSG_CAPTURE_REQ (0x15)，返回待按序回传的 (msg_type, payload) 帧列表（不刷新看门狗）。"""
        if not self.powered_on:
            return []
        if len(payload) != 0:
            self.add_log("warn", f"CAPTURE_REQ seq={seq} 载荷非空 ({len(payload)} B) → ERR_BAD_FRAME(7)")
            return [(MSG_ACK, pack_ack(MSG_CAPTURE_REQ, ERR_BAD_FRAME, self.free_heap, self.min_ever_heap, self.uptime_ms))]

        fb = self._render_simulated_layer1_bgra()
        frames: List[Tuple[int, bytes]] = []
        for chunk_idx in range(CAPTURE_TOTAL_CHUNKS):
            chunk_y = chunk_idx * CAPTURE_CHUNK_ROWS
            offset = chunk_idx * CAPTURE_CHUNK_PIXELS_BYTES
            pixels = fb[offset : offset + CAPTURE_CHUNK_PIXELS_BYTES]
            chunk_payload = pack_capture_chunk(chunk_idx, chunk_y, CAPTURE_CHUNK_ROWS, 0, pixels)
            frames.append((MSG_CAPTURE_DATA, chunk_payload))
        frames.append((MSG_ACK, pack_ack(MSG_CAPTURE_REQ, ERR_OK, self.free_heap, self.min_ever_heap, self.uptime_ms)))
        theme_label = "dark" if self.vehicle.theme_dark else "light"
        self.add_log(
            "info",
            f"CAPTURE_REQ seq={seq} 已生成 {CAPTURE_TOTAL_CHUNKS} 片 Layer-1 BGRA "
            f"({CAPTURE_TOTAL_PIXELS_BYTES} B, theme={theme_label}, page={self.vehicle.cur_page}, "
            f"mode={DISP_MODE_NAMES.get(self.disp_mode, 'UNKNOWN')})",
        )
        return frames

    async def handle_10010_message(
        self, msg_type: int, flags: int, seq: int, payload: bytes
    ) -> Optional[bytes]:
        """处理来自车机的 10010 单帧应答消息，返回需要回复的 ACK 载荷（None 表示无需回 ACK）；MSG_CAPTURE_REQ 走 build_capture_frames。"""
        if not self.powered_on:
            return None

        if msg_type == MSG_SET_GATE:
            sg = unpack_set_gate(payload)
            if sg is None or sg.magic != SET_GATE_MAGIC or sg.enable not in (0, 1) or sg.play_splash not in (0, 1):
                self.add_log("error", f"SET_GATE 参数/魔数非法 (len={len(payload)}) → ERR_BAD_FRAME(7)")
                return pack_ack(msg_type, ERR_BAD_FRAME, self.free_heap, self.min_ever_heap, self.uptime_ms)

            if sg.enable == 1 and self.anim_done == 0:
                self.add_log("warn", "SET_GATE(enable=1) 被拒绝: 开机动画尚未结束 → ERR_BUSY(3)")
                return pack_ack(msg_type, ERR_BUSY, self.free_heap, self.min_ever_heap, self.uptime_ms)

            if sg.enable == 0:
                self.allow_disp = 0
                self._cancel_splash()
                self._stop_video_internal("收到 SET_GATE(enable=0)，关闭显示并恢复原厂仪表")
                self.notify_state_changed(push_10010=True, push_10011=True)
                return pack_ack(msg_type, ERR_OK, self.free_heap, self.min_ever_heap, self.uptime_ms)

            # enable == 1
            self.allow_disp = 1
            self.add_log("ok", f"收到 SET_GATE(enable=1, play_splash={sg.play_splash})")
            self.notify_state_changed(push_10010=True, push_10011=True)
            if sg.play_splash == 1:
                await self._run_splash_blocking("SET_GATE 车机指令")
            return pack_ack(msg_type, ERR_OK, self.free_heap, self.min_ever_heap, self.uptime_ms)

        if msg_type == MSG_START_SESSION:
            if self.anim_done == 0:
                self.add_log("warn", "START_SESSION 被拒绝: 开机动画未结束 → ERR_BUSY(3)")
                return pack_ack(msg_type, ERR_BUSY, self.free_heap, self.min_ever_heap, self.uptime_ms)
            if self.allow_disp == 0:
                self.add_log("warn", "START_SESSION 被拒绝: allow_disp=0 → ERR_DISALLOWED(10)")
                return pack_ack(msg_type, ERR_DISALLOWED, self.free_heap, self.min_ever_heap, self.uptime_ms)
            cfg = unpack_start_cfg(payload)
            if cfg is None or cfg.x >= self.vehicle.screen_w or cfg.y >= self.vehicle.screen_h or cfg.keep_layer1 not in (0, 1, 2):
                self.add_log("error", f"START_SESSION 配置非法 (len={len(payload)}) → ERR_BAD_FRAME(7)")
                return pack_ack(msg_type, ERR_BAD_FRAME, self.free_heap, self.min_ever_heap, self.uptime_ms)

            if cfg.keep_layer1 == 2 and cfg.l0_alpha == 0:
                cfg.l0_alpha = 24
            self._cancel_splash()
            self.session_cfg = cfg
            self.session_active = True
            self.video_showing = False
            self.last_frame_ts = time.monotonic()
            mode_txt = {0: "全屏独占", 1: "矩形画中画", 2: f"暗底抠图HUD(thr={cfg.l0_alpha})"}[cfg.keep_layer1]
            self.add_log("ok", f"START_SESSION 成功: ({cfg.x},{cfg.y}) {mode_txt}")
            self.notify_state_changed(push_10010=True, push_10011=True)
            return pack_ack(msg_type, ERR_OK, self.free_heap, self.min_ever_heap, self.uptime_ms)

        if msg_type == MSG_STOP_SESSION:
            self._stop_video_internal("收到 STOP_SESSION，已停止显示并恢复原厂仪表")
            self.notify_state_changed(push_10010=True, push_10011=True)
            return pack_ack(msg_type, ERR_OK, self.free_heap, self.min_ever_heap, self.uptime_ms)

        if msg_type == MSG_PING:
            if self.session_active:
                self.last_frame_ts = time.monotonic()
            return pack_ack(msg_type, ERR_OK, self.free_heap, self.min_ever_heap, self.uptime_ms)

        if msg_type == MSG_VIDEO_MJPEG:
            if self.anim_done == 0:
                self.err_frames = (self.err_frames + 1) & 0xFFFF
                return pack_ack(msg_type, ERR_BUSY, self.free_heap, self.min_ever_heap, self.uptime_ms)
            if self.allow_disp == 0:
                self.err_frames = (self.err_frames + 1) & 0xFFFF
                self.add_log("warn", f"VIDEO_MJPEG seq={seq} 被拒: allow_disp=0 → ERR_DISALLOWED(10)")
                return pack_ack(msg_type, ERR_DISALLOWED, self.free_heap, self.min_ever_heap, self.uptime_ms)
            if not self.session_active:
                self.err_frames = (self.err_frames + 1) & 0xFFFF
                self.add_log("warn", f"VIDEO_MJPEG seq={seq} 被拒: 未开启会话 → ERR_NO_SESSION(4)")
                return pack_ack(msg_type, ERR_NO_SESSION, self.free_heap, self.min_ever_heap, self.uptime_ms)

            info = inspect_jpeg(
                payload,
                x=self.session_cfg.x,
                y=self.session_cfg.y,
                screen_w=self.vehicle.screen_w,
                screen_h=self.vehicle.screen_h,
                strict_hw=self.strict_hw,
            )
            if not info.valid:
                self.err_frames = (self.err_frames + 1) & 0xFFFF
                self.add_log(
                    "error",
                    f"VIDEO_MJPEG seq={seq} 校验失败 → {ERR_NAMES.get(info.err_code, info.err_code)}({info.err_code}): {info.error}",
                )
                self.notify_state_changed(push_10010=False, push_10011=False)
                return pack_ack(msg_type, info.err_code, self.free_heap, self.min_ever_heap, self.uptime_ms)

            if info.warning and (self.decoded_frames == 0 or (self.decoded_frames % 60) == 0):
                self.add_log("warn", f"JPEG 对齐提醒: {info.warning}")

            now = time.monotonic()
            was_showing = self.video_showing
            prev_mode = self.disp_mode
            self.last_frame_ts = now
            self.decoded_frames = (self.decoded_frames + 1) & 0xFFFFFFFF
            self.video_showing = True
            self._vbuf_toggle ^= 1
            self.vbuf0_state = 2 if self._vbuf_toggle == 0 else 0
            self.vbuf1_state = 2 if self._vbuf_toggle == 1 else 0
            self.disp_mode = {
                0: DISP_MODE_FULL,
                1: DISP_MODE_PIP,
                2: DISP_MODE_HUD,
            }[self.session_cfg.keep_layer1]

            self._fps_timestamps.append(now)
            self.last_frame_info = {
                "w": info.width,
                "h": info.height,
                "size": info.size,
                "subsampling": info.subsampling,
                "fps": self._compute_fps(),
            }

            pkt = VideoFramePacket(
                seq=seq,
                jpeg=payload,
                x=self.session_cfg.x,
                y=self.session_cfg.y,
                w=info.width,
                h=info.height,
                keep_layer1=self.session_cfg.keep_layer1,
                l1_alpha=self.session_cfg.l1_alpha,
                l0_alpha=self.session_cfg.l0_alpha,
                subsampling=info.subsampling,
                ts=now,
            )
            self._latest_frame = pkt
            self._schedule_frame_push(pkt)

            if not was_showing or prev_mode != self.disp_mode:
                self.add_log(
                    "ok",
                    f"首帧出画: {info.width}x{info.height} @ ({self.session_cfg.x},{self.session_cfg.y}), "
                    f"{info.subsampling}, {info.size / 1024:.1f} KB, disp_mode={DISP_MODE_NAMES[self.disp_mode]}",
                )
                self.notify_state_changed(push_10010=True, push_10011=True)

            if flags & FLAG_WANT_ACK:
                return pack_ack(msg_type, ERR_OK, self.free_heap, self.min_ever_heap, self.uptime_ms)
            return None

        self.add_log("warn", f"收到不支持的 10010 消息类型: 0x{msg_type:02X}")
        return pack_ack(msg_type, ERR_UNSUPPORTED, self.free_heap, self.min_ever_heap, self.uptime_ms)

    # ==================== 后台周期任务 ====================

    async def run_housekeeping(self, stop_event: asyncio.Event) -> None:
        last_tire_mux = time.monotonic()
        last_ui_tick = time.monotonic()
        last_auto_tick = time.monotonic()

        while not stop_event.is_set():
            now = time.monotonic()

            # 1. Boot animation completion check
            if self.powered_on and self.anim_done == 0:
                if (now - self.boot_monotonic) >= self.boot_anim_sec:
                    self.anim_done = 1
                    self.add_log("ok", "开机动画完成 (anim_done=1)，已允许接收 SET_GATE / START_SESSION")
                    self.notify_state_changed(push_10010=True, push_10011=True)

            # 2. 3.0s video watchdog
            if self.powered_on and self.session_active and self.last_frame_ts > 0:
                if (now - self.last_frame_ts) >= self.WATCHDOG_SEC:
                    self._stop_video_internal("3.0s 看门狗超时：未收到新视频帧或 PING，自动恢复原厂仪表")
                    self.notify_state_changed(push_10010=True, push_10011=True)

            # 3. 0.5s 胎温四轮轮询 (pkt10[+0x4E] / +0x4F)
            if self.powered_on and (now - last_tire_mux) >= 0.5:
                last_tire_mux = now
                self.vehicle.tire_mux_idx = (self.vehicle.tire_mux_idx + 1) & 0x03
                self.vehicle.rolling_switch = 0

            # 4. 可选动态模拟驾驶
            if self.powered_on and self.auto_drive and (now - last_auto_tick) >= 0.15:
                dt = now - last_auto_tick
                last_auto_tick = now
                self._auto_drive_phase += dt * 0.45
                v = self.vehicle
                v.gear = "D"
                v.lamps["epb_work"] = False
                v.lamps["hv_ready"] = True
                spd = 52.0 + 42.0 * math.sin(self._auto_drive_phase)
                accel = 42.0 * 0.45 * math.cos(self._auto_drive_phase)
                v.speed_kmh = max(0, int(round(spd)))
                pwr_pct = int(round(max(-45.0, min(85.0, accel * 3.0 + spd * 0.25))))
                v.power_pct = pwr_pct
                v.power_kw = int(round(pwr_pct * 1.1))
                v.lamps["power_recycle"] = pwr_pct < -3
                v.trip_km += (v.speed_kmh / 3600.0) * dt
                if int(v.trip_km * 10) % 100 == 0 and v.speed_kmh > 0:
                    v.odo_km += 0
                self._state_dirty_10011.set()

            # 5. 定期刷新前端状态（开机进度、FPS、时钟、倒计时）
            if (now - last_ui_tick) >= 0.25:
                last_ui_tick = now
                self._schedule_ui_push({"type": "state", "state": self.snapshot_dict()})

            await asyncio.sleep(0.05)
