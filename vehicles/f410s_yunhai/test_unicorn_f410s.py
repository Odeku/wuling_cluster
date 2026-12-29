#!/usr/bin/env python3
"""
Strict Unicorn ARM32 regression suite for F410S V1.10 (HV10410S) (vid10010.bin).
Enforces UC_PROT_READ | UC_PROT_EXEC on 0x20000000..0x20292FFF (0 writes allowed),
RW only on 4 KB G_CUTOUT (0x20293000..0x20293FFF), and RO on splash region (0x20294000..0x202A1FFF).
Tests 16 end-to-end scenarios including Layer-1 on-demand framebuffer capture.
"""
import struct
import sys
from unicorn import Uc, UC_ARCH_ARM, UC_MODE_ARM, UC_HOOK_CODE, UC_PROT_READ, UC_PROT_WRITE, UC_PROT_EXEC
from unicorn.arm_const import (
    UC_ARM_REG_R0, UC_ARM_REG_R1, UC_ARM_REG_R2, UC_ARM_REG_R3,
    UC_ARM_REG_R4, UC_ARM_REG_R5, UC_ARM_REG_R6, UC_ARM_REG_R7,
    UC_ARM_REG_R8, UC_ARM_REG_R9, UC_ARM_REG_R10, UC_ARM_REG_R11,
    UC_ARM_REG_SP, UC_ARM_REG_LR, UC_ARM_REG_PC,
)

import os
UPD_BIN = os.path.join(os.path.dirname(os.path.abspath(__file__)), "build", "update_vid10010_v110.bin")
BASE_VA = 0x20000000
FW_OFF = 0x40000
FW_SIZE = 0x002A2000
HOOK1_VA = 0x2006BFD0
HOOK2_VA = 0x200C0618
HOOK3_VA = 0x201927E4
PATCH_VA = 0x20290000
RX_SIZE = 0x00003000
CTRL_VA = PATCH_VA + RX_SIZE          # 0x20293000
SPLASH_VA = CTRL_VA + 0x00001000      # 0x20294000
CTRL_RESTORE_CNT = CTRL_VA + 0x18
CTRL_ALLOW_DISP = CTRL_VA + 0x1C
CTRL_SPLASH_REQ = CTRL_VA + 0x50
CTRL_VIDEO_STATE = CTRL_VA + 0x54
CTRL_LAST_FB = CTRL_VA + 0x58
CTRL_FB_PUSH_SEQ = CTRL_VA + 0x5C

RAM_BASE = 0x22000000
RAM_SIZE = 0x01800000  # 24 MB covers FreeRTOS globals, vbuf0/vbuf1, heap, stack, and 3x2.46MB AWTK FBs
FB0_ADDR = 0x23000000
FB_BYTES = 1280 * 480 * 4
STACK_TOP = 0x22F00000
HEAP_START = 0x22400000

XG10_MAGIC = 0x30314758
MSG_TELEM = 0x01
MSG_VEH   = 0x02
MSG_START = 0x10
MSG_STOP = 0x11
MSG_PING = 0x12
MSG_SET_GATE = 0x14
MSG_CAPTURE_REQ = 0x15
MSG_MJPEG = 0x21
MSG_ACK = 0x81
MSG_CAPTURE_DATA = 0x82
FLAG_WANT_ACK = 0x0004
CAP_FB_CAPTURE = 0x00000080
CAPTURE_CHUNK_ROWS = 4
CAPTURE_TOTAL_CHUNKS = 120
CAPTURE_CHUNK_BYTES = CAPTURE_CHUNK_ROWS * 1280 * 4
CAPTURE_FLAG_REFRESHED = 0x0001


def pack_pkt(msg_type: int, seq: int, payload: bytes = b"", flags: int = 0) -> bytes:
    return struct.pack("<IBBHIII", XG10_MAGIC, 1, msg_type, flags, seq, len(payload), 0) + payload


def parse_pkts(buf: bytes):
    out = []
    pos = 0
    while pos + 20 <= len(buf):
        magic, ver, mtype, flags, seq, plen, crc = struct.unpack_from("<IBBHIII", buf, pos)
        assert magic == XG10_MAGIC and ver == 1, f"Bad TX header at {pos}: {buf[pos:pos+20].hex()}"
        assert pos + 20 + plen <= len(buf)
        out.append((mtype, flags, seq, buf[pos + 20 : pos + 20 + plen]))
        pos += 20 + plen
    assert pos == len(buf), f"Trailing TX bytes: {len(buf) - pos}"
    return out


class SimEnv:
    def __init__(self, upd_bytes: bytes):
        self.mu = Uc(UC_ARCH_ARM, UC_MODE_ARM)
        # Strict RX on FW code [0x20000000..0x20292FFF], RW ONLY on 4 KB shared ctrl [0x20293000..0x20293FFF],
        # and Strict RO on embedded splash JPEGs [0x20294000..0x202A1FFF]
        rx_len = CTRL_VA - BASE_VA
        splash_off = SPLASH_VA - BASE_VA
        self.mu.mem_map(BASE_VA, rx_len, UC_PROT_READ | UC_PROT_EXEC)
        self.mu.mem_map(CTRL_VA, 0x00001000, UC_PROT_READ | UC_PROT_WRITE)
        self.mu.mem_map(SPLASH_VA, FW_SIZE - splash_off, UC_PROT_READ)
        self.mu.mem_write(BASE_VA, upd_bytes[FW_OFF : FW_OFF + rx_len])
        self.mu.mem_write(CTRL_VA, upd_bytes[FW_OFF + rx_len : FW_OFF + splash_off])
        self.mu.mem_write(SPLASH_VA, upd_bytes[FW_OFF + splash_off : FW_OFF + FW_SIZE])
        # RW RAM (FreeRTOS globals, vbuf0/vbuf1, malloc heap, stack, AWTK FB0/FB1)
        self.mu.mem_map(RAM_BASE, RAM_SIZE, UC_PROT_READ | UC_PROT_WRITE)
        # LCD MMIO 0x71000000 (4 KB) with original blending reg 0x7100008C = 0x00001000
        self.mu.mem_map(0x71000000, 0x1000, UC_PROT_READ | UC_PROT_WRITE)
        self.mu.mem_write(0x7100008C, struct.pack("<I", 0x00001000))
        self.fb_push_calls = []
        self.subpage_calls = []

        # Initialize live-matching RAM globals
        self.free_heap = 4171904
        self.min_heap = 3718336
        self.vbuf0_addr = 0x22181080
        self.vbuf1_addr = 0x222AD0C0
        self.mu.mem_write(0x2207EA28, struct.pack("<III", self.min_heap, 2200, 1980))
        self.mu.mem_write(0x22080108, b"\x01")  # anim_done = 1
        self.mu.mem_write(0x2207E874, struct.pack("<IIII", self.vbuf0_addr, 0, self.vbuf1_addr, 0))

        self.ticks = 10000
        self.tick_step = 10
        self.heap_ptr = HEAP_START
        self.allocs = {}
        self.freed_blocks = []
        self.mfc_handles = set()
        self.vbuf_locked = 0
        self.lcd_layer_en = {0: 0, 1: 1}
        self.lcd_events = []
        self.dcache_events = []
        self.mfc_calls = []
        self.mfc_force_fail = False
        self.mfc_force_fmt = 0x20001
        self.mfc_out_w = 1280
        self.mfc_out_h = 480
        self.task_entry = None
        self.ncmlog_called = False
        self.rx_queue = bytearray()
        self.rx_script = []  # list of actions triggered on select()
        self.tx_buf = bytearray()
        self.sock_closed = 0
        self.sockopts = []
        self.send_calls = 0
        self.send_stall_after = None
        self.send_max_chunk = None
        self.on_send = None
        self.stop_on_delay = False
        self.delay_calls = []
        self.hook_stubs()

    def vbuf_states(self):
        _, s0, _, s1 = struct.unpack("<IIII", bytes(self.mu.mem_read(0x2207E874, 16)))
        return s0, s1

    def set_vbuf_states(self, s0: int, s1: int):
        self.mu.mem_write(0x2207E874, struct.pack("<IIII", self.vbuf0_addr, s0, self.vbuf1_addr, s1))

    def hook_stubs(self):
        stubs = {
            0x2008D2E8: self._ncmlog_init,
            0x200516C0: self._pvPortMalloc,
            0x20051898: self._vPortFree,
            0x20051A88: self._xPortGetFreeHeapSize,
            0x20051D98: self._xTaskCreate,
            0x200521B8: self._vTaskDelay,
            0x200526AC: self._xTaskGetTickCount,
            0x2008CE50: self._ncm_cfg_sock,
            0x2008CEBC: self._ncm_connect_host,
            0x200B4E94: self._fr_socket,
            0x200B4FC0: self._fr_create_set,
            0x200B501C: self._fr_delete_set,
            0x200B5038: self._fr_fd_set,
            0x200B50A0: self._fr_fd_clr,
            0x200B5108: self._fr_fd_isset,
            0x200B515C: self._fr_select,
            0x200B579C: self._fr_close,
            0x200B59A0: self._fr_setsockopt,
            0x200B63BC: self._fr_recv,
            0x200B66C8: self._fr_send,
            0x20083B58: self._dcache_clean,
            0x200C658C: self._mfc_jpegdec,
            0x200C678C: self._mfc_init,
            0x200C6894: self._mfc_uninit,
            0x200633BC: self._lcd_sync,
            0x200634E0: self._lcd_size,
            0x2006355C: self._lcd_fmt,
            0x200635EC: self._lcd_enable,
            0x2006365C: self._lcd_coeff_en,
            0x200636CC: self._lcd_pos,
            0x20063754: self._lcd_yaddr,
            0x200637A8: self._lcd_uaddr,
            0x200637FC: self._lcd_vaddr,
            0x20063850: self._lcd_mult_coef,
            0x20063948: self._lcd_yuv420,
            0x20063A20: self._lcd_vsync,
            0x20071818: self._vbuf_lock,
            0x20071830: self._vbuf_unlock,
            0x20071844: self._vbuf_get_free,
            0x200718C4: self._vbuf_set_display,
            0x20071958: self._vbuf_release,
            0x20063C14: self._fb_get_base,
            0x2006334C: self._fb_push_ready,
            0x20191414: self._orig_subpage,
        }
        self._stubs = stubs

        def on_code(uc, addr, size, ud):
            fn = stubs.get(addr)
            if fn is not None:
                ret = fn(uc)
                if ret is not None:
                    uc.reg_write(UC_ARM_REG_R0, ret & 0xFFFFFFFF)
                uc.reg_write(UC_ARM_REG_PC, uc.reg_read(UC_ARM_REG_LR))

        for addr in stubs:
            self.mu.hook_add(UC_HOOK_CODE, on_code, begin=addr, end=addr)

    def _ncmlog_init(self, uc):
        self.ncmlog_called = True
        return 0

    def _pvPortMalloc(self, uc):
        sz = uc.reg_read(UC_ARM_REG_R0)
        ptr = self.heap_ptr
        self.heap_ptr = (self.heap_ptr + sz + 15) & ~15
        self.allocs[ptr] = sz
        self.free_heap -= sz
        return ptr

    def _vPortFree(self, uc):
        ptr = uc.reg_read(UC_ARM_REG_R0)
        assert ptr in self.allocs, f"Invalid/double vPortFree(0x{ptr:08X})"
        sz = self.allocs.pop(ptr)
        self.freed_blocks.append((ptr, ptr + sz))
        self.free_heap += sz
        return 0

    def _xPortGetFreeHeapSize(self, uc):
        return self.free_heap

    def _xTaskCreate(self, uc):
        entry = uc.reg_read(UC_ARM_REG_R0)
        name_ptr = uc.reg_read(UC_ARM_REG_R1)
        stack_w = uc.reg_read(UC_ARM_REG_R2)
        name = bytes(uc.mem_read(name_ptr, 16)).split(b"\x00")[0].decode()
        if not hasattr(self, "tasks"):
            self.tasks = []
        self.tasks.append((entry, name, stack_w))
        if self.task_entry is None:
            self.task_entry = (entry, name, stack_w)
        return 1

    def _vTaskDelay(self, uc):
        d = uc.reg_read(UC_ARM_REG_R0)
        self.delay_calls.append(d)
        self.ticks += d
        # Only stop simulation on the reconnect backoff delay (1000-2000ms), not startup stagger before connect or 40ms drain!
        if self.stop_on_delay and d >= 1000 and getattr(self, "connected", False):
            uc.emu_stop()
        return 0

    def _xTaskGetTickCount(self, uc):
        return self.ticks

    def _ncm_cfg_sock(self, uc):
        return 0

    def _ncm_connect_host(self, uc):
        port = uc.reg_read(UC_ARM_REG_R1)
        exp = getattr(self, "expected_port", 10010)
        assert port == exp, f"Wrong port {port} (expected {exp})"
        self.connected = True
        return 0

    def _fr_socket(self, uc):
        return 0x22010000

    def _fr_create_set(self, uc):
        return 0x22020000

    def _fr_delete_set(self, uc):
        return 0

    def _fr_fd_set(self, uc):
        return 0

    def _fr_fd_clr(self, uc):
        return 0

    def _fr_fd_isset(self, uc):
        return self._last_ev_bits

    def _fr_select(self, uc):
        self.ticks += self.tick_step
        if len(self.rx_queue) > 0:
            self._last_ev_bits = 0x01  # FR_EV_READ
            return 1
        while self.rx_script:
            act = self.rx_script[0]
            if act[0] == "push":
                self.rx_script.pop(0)
                self.rx_queue.extend(act[1])
                break
            elif act[0] == "tick":
                self.rx_script.pop(0)
                self.ticks += act[1]
                continue
            elif act[0] == "set_vbuf":
                self.rx_script.pop(0)
                self.set_vbuf_states(act[1], act[2])
                continue
            elif act[0] == "mfc_dim":
                self.rx_script.pop(0)
                self.mfc_out_w, self.mfc_out_h = act[1], act[2]
                continue
            elif act[0] == "set_allow":
                self.rx_script.pop(0)
                self.mu.mem_write(CTRL_ALLOW_DISP, struct.pack("<I", act[1]))
                continue
            elif act[0] == "mem_write":
                self.rx_script.pop(0)
                self.mu.mem_write(act[1], act[2])
                continue
            elif act[0] == "mfc_fail":
                self.rx_script.pop(0)
                self.mfc_force_fail = act[1]
                continue
            elif act[0] == "disconnect":
                self.rx_script.pop(0)
                self._last_ev_bits = 0x04  # FR_EV_EXCEPT
                return 1
            elif act[0] == "check":
                self.rx_script.pop(0)
                act[1](self)
                continue
            elif act[0] == "idle":
                if act[1] > 1:
                    self.rx_script[0] = ("idle", act[1] - 1)
                else:
                    self.rx_script.pop(0)
                self._last_ev_bits = 0
                return 0
        if len(self.rx_queue) > 0:
            self._last_ev_bits = 0x01  # FR_EV_READ
            return 1
        self._last_ev_bits = 0
        return 0

    def _fr_close(self, uc):
        self.sock_closed += 1
        return 0

    def _fr_setsockopt(self, uc):
        sock = uc.reg_read(UC_ARM_REG_R0)
        level = uc.reg_read(UC_ARM_REG_R1)
        opt = uc.reg_read(UC_ARM_REG_R2)
        val_ptr = uc.reg_read(UC_ARM_REG_R3)
        val_len = struct.unpack("<I", bytes(uc.mem_read(uc.reg_read(UC_ARM_REG_SP), 4)))[0]
        val = struct.unpack("<I", bytes(uc.mem_read(val_ptr, 4)))[0] if val_len == 4 else None
        self.sockopts.append((sock, level, opt, val))
        return 0

    def _fr_recv(self, uc):
        dst = uc.reg_read(UC_ARM_REG_R1)
        ask = uc.reg_read(UC_ARM_REG_R2)
        if len(self.rx_queue) == 0:
            return -1
        take = min(ask, len(self.rx_queue))
        # Verify dst write range [dst, dst + take) does NOT overlap any freed heap block (UAF guard)
        for f_start, f_end in self.freed_blocks:
            if dst < f_end and (dst + take) > f_start:
                raise AssertionError(
                    f"UAF in fr_recv: write [0x{dst:08X}, 0x{dst + take:08X}) overlaps freed block [0x{f_start:08X}, 0x{f_end:08X})"
                )
        chunk = bytes(self.rx_queue[:take])
        del self.rx_queue[:take]
        uc.mem_write(dst, chunk)
        return take

    def _fr_send(self, uc):
        src = uc.reg_read(UC_ARM_REG_R1)
        n = uc.reg_read(UC_ARM_REG_R2)
        raw = bytes(uc.mem_read(src, n))
        if self.on_send is not None:
            res = self.on_send(self, raw)
            if res is not None:
                if res > 0:
                    self.tx_buf.extend(raw[:res])
                return res & 0xFFFFFFFF
        if self.send_stall_after is not None and self.send_calls >= self.send_stall_after:
            self.ticks += 100
            return 0
        self.send_calls += 1
        take = min(n, self.send_max_chunk) if self.send_max_chunk else n
        self.tx_buf.extend(raw[:take])
        return take

    def _dcache_clean(self, uc):
        s = uc.reg_read(UC_ARM_REG_R0)
        e = uc.reg_read(UC_ARM_REG_R1)
        assert s % 64 == 0, f"JPEG buffer not 64B aligned: 0x{s:08X}"
        assert e > s
        self.dcache_events.append((s, e))
        return 0

    def _mfc_init(self, uc):
        fmt = uc.reg_read(UC_ARM_REG_R0)
        assert fmt == 0x6E
        h = 0x22030000 + len(self.mfc_handles) * 16
        self.mfc_handles.add(h)
        return h

    def _mfc_uninit(self, uc):
        h = uc.reg_read(UC_ARM_REG_R0)
        assert h in self.mfc_handles
        self.mfc_handles.remove(h)
        return 0

    def _mfc_jpegdec(self, uc):
        hp = uc.reg_read(UC_ARM_REG_R0)
        mfc_h, jpg_a, jpg_sz, y_in = struct.unpack("<IIII", bytes(uc.mem_read(hp, 16)))
        assert mfc_h in self.mfc_handles
        assert jpg_a % 64 == 0
        assert y_in in (self.vbuf0_addr, self.vbuf1_addr)
        # Verify dcache_clean was just called on [jpg_a, jpg_a + jpg_sz]
        assert self.dcache_events and self.dcache_events[-1] == (jpg_a, jpg_a + jpg_sz)
        self.mfc_calls.append((jpg_a, jpg_sz, y_in))
        if self.mfc_force_fail:
            return -1
        # Simulate Hantro G1 filling output fields (exact offsets verified from 0x200C6404..0x200C64A0)
        y_out = y_in + 0x10000000
        uv_out = y_out + self.mfc_out_w * self.mfc_out_h
        uc.mem_write(hp + 0x0C, struct.pack("<III", y_out, uv_out, 0))
        uc.mem_write(hp + 0x1C, struct.pack("<HHHHI", self.mfc_out_w, self.mfc_out_h, self.mfc_out_w, self.mfc_out_h, self.mfc_force_fmt))
        return 0

    def _lcd_sync(self, uc):
        self.lcd_events.append(("sync", uc.reg_read(UC_ARM_REG_R0)))
        return 0

    def _lcd_size(self, uc):
        self.lcd_events.append(("size", uc.reg_read(UC_ARM_REG_R0), uc.reg_read(UC_ARM_REG_R1), uc.reg_read(UC_ARM_REG_R2)))
        return 0

    def _lcd_fmt(self, uc):
        self.lcd_events.append(("fmt", uc.reg_read(UC_ARM_REG_R0), uc.reg_read(UC_ARM_REG_R1)))
        return 0

    def _lcd_enable(self, uc):
        l = uc.reg_read(UC_ARM_REG_R0)
        e = uc.reg_read(UC_ARM_REG_R1)
        self.lcd_layer_en[l] = e
        self.lcd_events.append(("en", l, e))
        return 0

    def _lcd_coeff_en(self, uc):
        self.lcd_events.append(("coeff_en", uc.reg_read(UC_ARM_REG_R0), uc.reg_read(UC_ARM_REG_R1)))
        return 0

    def _lcd_mult_coef(self, uc):
        self.lcd_events.append(("mult_coef", uc.reg_read(UC_ARM_REG_R0), uc.reg_read(UC_ARM_REG_R1)))
        return 0

    def _lcd_pos(self, uc):
        self.lcd_events.append(("pos", uc.reg_read(UC_ARM_REG_R0), uc.reg_read(UC_ARM_REG_R1), uc.reg_read(UC_ARM_REG_R2)))
        return 0

    def _lcd_yaddr(self, uc):
        self.lcd_events.append(("yaddr", uc.reg_read(UC_ARM_REG_R0), uc.reg_read(UC_ARM_REG_R1)))
        return 0

    def _lcd_uaddr(self, uc):
        self.lcd_events.append(("uaddr", uc.reg_read(UC_ARM_REG_R0), uc.reg_read(UC_ARM_REG_R1)))
        return 0

    def _lcd_vaddr(self, uc):
        self.lcd_events.append(("vaddr", uc.reg_read(UC_ARM_REG_R0), uc.reg_read(UC_ARM_REG_R1)))
        return 0

    def _lcd_yuv420(self, uc):
        self.lcd_events.append(("yuv420", uc.reg_read(UC_ARM_REG_R0), uc.reg_read(UC_ARM_REG_R1)))
        return 0

    def _lcd_vsync(self, uc):
        self.lcd_events.append(("vsync",))
        return 0

    def _vbuf_lock(self, uc):
        self.vbuf_locked += 1
        return 1

    def _vbuf_unlock(self, uc):
        assert self.vbuf_locked > 0, "Unbalanced vbuf_unlock"
        self.vbuf_locked -= 1
        return 0

    def _vbuf_get_free(self, uc):
        s0, s1 = self.vbuf_states()
        if s0 == 0:
            self.set_vbuf_states(1, s1)
            return self.vbuf0_addr
        if s1 == 0:
            self.set_vbuf_states(s0, 1)
            return self.vbuf1_addr
        raise AssertionError("video_buf_get_free called when BOTH buffers busy (would trigger configASSERT)!")

    def _vbuf_set_display(self, uc):
        addr = uc.reg_read(UC_ARM_REG_R0)
        s0, s1 = self.vbuf_states()
        if addr == self.vbuf0_addr:
            if s1 == 2:
                s1 = 0
            s0 = 2
        elif addr == self.vbuf1_addr:
            if s0 == 2:
                s0 = 0
            s1 = 2
        else:
            raise AssertionError(f"Bad vbuf_set_display addr: 0x{addr:08X}")
        self.set_vbuf_states(s0, s1)
        return 0

    def _vbuf_release(self, uc):
        addr = uc.reg_read(UC_ARM_REG_R0)
        s0, s1 = self.vbuf_states()
        if addr == self.vbuf0_addr:
            s0 = 0
        elif addr == self.vbuf1_addr:
            s1 = 0
        else:
            raise AssertionError(f"Bad vbuf_release addr: 0x{addr:08X}")
        self.set_vbuf_states(s0, s1)
        return 0

    def _fb_get_base(self, uc):
        return FB0_ADDR

    def _fb_push_ready(self, uc):
        self.fb_push_calls.append(uc.reg_read(UC_ARM_REG_R0))
        return 0

    def _orig_subpage(self, uc):
        self.subpage_calls.append((
            uc.reg_read(UC_ARM_REG_R0),
            uc.reg_read(UC_ARM_REG_R1),
            uc.reg_read(UC_ARM_REG_R2),
        ))
        return 0


def run_task_scenario(upd, script, allow_init=1):
    env = SimEnv(upd)
    env.mu.reg_write(UC_ARM_REG_SP, STACK_TOP)
    env.mu.reg_write(UC_ARM_REG_LR, 0x2006BFD4)
    env.mu.emu_start(HOOK1_VA, 0x2006BFD4)
    assert env.task_entry is not None
    # Verify boot default allow_disp is ALWAYS 0!
    assert struct.unpack("<I", bytes(env.mu.mem_read(CTRL_ALLOW_DISP, 4)))[0] == 0
    if allow_init:
        env.mu.mem_write(CTRL_ALLOW_DISP, struct.pack("<I", allow_init))
    entry_va = env.task_entry[0]

    env.rx_script = list(script)
    env.stop_on_delay = True
    env.mu.reg_write(UC_ARM_REG_SP, STACK_TOP - 0x4000)
    env.mu.reg_write(UC_ARM_REG_R0, 0)
    env.mu.emu_start(entry_va, 0, count=50_000_000)
    return env


def main():
    upd = open(UPD_BIN, "rb").read()

    # Test 1: Caller context at 0x2006BFD0 preserves callee-saved regs + calls ncmlog_init + spawns vid10010
    env = SimEnv(upd)
    env.mu.reg_write(UC_ARM_REG_SP, STACK_TOP)
    for r, v in [(UC_ARM_REG_R4, 0x11111111), (UC_ARM_REG_R5, 0x22222222),
                 (UC_ARM_REG_R6, 0x33333333), (UC_ARM_REG_R7, 0x44444444),
                 (UC_ARM_REG_R8, 0x55555555), (UC_ARM_REG_R9, 0x66666666),
                 (UC_ARM_REG_R10, 0x77777777), (UC_ARM_REG_R11, 0x88888888)]:
        env.mu.reg_write(r, v)
    env.mu.emu_start(HOOK1_VA, HOOK1_VA + 4)
    assert env.ncmlog_called
    assert env.mu.reg_read(UC_ARM_REG_R0) == 0
    assert env.task_entry[1] == "vid10010" and env.task_entry[2] == 4096
    assert len(env.tasks) == 2 and env.tasks[1][1] == "veh10011" and env.tasks[1][2] == 1024
    assert env.mu.reg_read(UC_ARM_REG_R4) == 0x11111111 and env.mu.reg_read(UC_ARM_REG_R11) == 0x88888888
    print("[PASS 1/11] Hook1 caller context, return value, pure-RX & dual-task creation (vid10010 + veh10011)")

    # Test 2: Full happy-path MJPEG streaming + ping-pong + anti-black-screen + STOP restore
    fake_jpg1 = b"\xFF\xD8\xFF\xE0" + b"\x11" * 4096 + b"\xFF\xD9"
    fake_jpg2 = b"\xFF\xD8\xFF\xE0" + b"\x22" * 2048 + b"\xFF\xD9"
    env = run_task_scenario(upd, [
        ("push", pack_pkt(MSG_START, 1)),
        ("push", pack_pkt(MSG_MJPEG, 2, fake_jpg1, flags=FLAG_WANT_ACK)),
        ("push", pack_pkt(MSG_MJPEG, 3, fake_jpg2, flags=0)),  # fast path, no ACK
        ("push", pack_pkt(MSG_PING, 4)),
        ("push", pack_pkt(MSG_STOP, 5)),
        ("disconnect",),
    ])
    pkts = parse_pkts(bytes(env.tx_buf))
    # Expect: HELLO, ACK(START,0), ACK(MJPEG seq=2, 0), ACK(PING,0), ACK(STOP,0)
    assert [p[0] for p in pkts] == [MSG_TELEM, MSG_ACK, MSG_ACK, MSG_ACK, MSG_ACK], [p[0] for p in pkts]
    assert pkts[1][3][:2] == bytes([MSG_START, 0])
    assert pkts[2][3][:2] == bytes([MSG_MJPEG, 0]) and pkts[2][2] == 2
    assert pkts[3][3][:2] == bytes([MSG_PING, 0])
    assert pkts[4][3][:2] == bytes([MSG_STOP, 0])
    # Verify ping-pong vbuf0 then vbuf1
    assert len(env.mfc_calls) == 2
    assert env.mfc_calls[0][2] == env.vbuf0_addr and env.mfc_calls[1][2] == env.vbuf1_addr
    # Verify LCD enable(0,1)+enable(1,0) called ONCE, then STOP restored enable(0,0)+enable(1,1)
    en_seq = [e for e in env.lcd_events if e[0] == "en"]
    assert en_seq == [("en", 0, 1), ("en", 1, 0), ("en", 0, 0), ("en", 1, 1)], en_seq
    assert env.lcd_layer_en == {0: 0, 1: 1}
    assert env.vbuf_states() == (0, 0) and env.vbuf_locked == 0
    assert len(env.allocs) == 0 and len(env.mfc_handles) == 0
    print("[PASS 2/6] Full MJPEG lifecycle (ping-pong vbuf0/vbuf1, LCD layer 0/1 toggle, 0 leaks)")

    # Test 3: Bad JPEG SOI + MFC decode fail + Both vbuf busy guard (no configASSERT!)
    env = run_task_scenario(upd, [
        ("push", pack_pkt(MSG_START, 10)),
        ("push", pack_pkt(MSG_MJPEG, 11, b"\x00\x00" + b"\xAA" * 64, flags=FLAG_WANT_ACK)),
        ("mfc_fail", True),
        ("push", pack_pkt(MSG_MJPEG, 12, fake_jpg1, flags=FLAG_WANT_ACK)),
        ("mfc_fail", False),
        ("set_vbuf", 1, 2),  # both slots busy!
        ("push", pack_pkt(MSG_MJPEG, 13, fake_jpg1, flags=FLAG_WANT_ACK)),
        ("set_vbuf", 0, 0),
        ("push", pack_pkt(MSG_STOP, 14)),
        ("disconnect",),
    ])
    pkts = parse_pkts(bytes(env.tx_buf))
    errs = [(p[2], p[3][0], p[3][1]) for p in pkts if p[0] == MSG_ACK]
    assert errs == [
        (10, MSG_START, 0),
        (11, MSG_MJPEG, 7),  # ERR_BAD_FRAME
        (12, MSG_MJPEG, 8),  # ERR_DECODE_FAIL
        (13, MSG_MJPEG, 9),  # ERR_VBUF_BUSY (caught BEFORE video_buf_get_free!)
        (14, MSG_STOP, 0),
    ], errs
    assert env.lcd_layer_en == {0: 0, 1: 1}  # NEVER turned on layer 0 on failed frames!
    assert env.vbuf_locked == 0 and len(env.allocs) == 0 and len(env.mfc_handles) == 0
    print("[PASS 3/6] Bad SOI, MFC error, and dual-vbuf-busy assert guard (layer 0 never flashed)")

    # Test 4: 3-second Watchdog auto-restores original cluster layer 1 without STOP_SESSION
    env = run_task_scenario(upd, [
        ("push", pack_pkt(MSG_START, 20)),
        ("push", pack_pkt(MSG_MJPEG, 21, fake_jpg1)),
        ("tick", 3100),  # advance > 3.0s without frame/PING
        ("idle", 2),     # trigger service_timers
        ("disconnect",),
    ])
    en_seq = [e for e in env.lcd_events if e[0] == "en"]
    assert en_seq == [("en", 0, 1), ("en", 1, 0), ("en", 0, 0), ("en", 1, 1)], en_seq
    assert env.lcd_layer_en == {0: 0, 1: 1}
    assert env.vbuf_states() == (0, 0) and len(env.allocs) == 0 and len(env.mfc_handles) == 0
    print("[PASS 4/6] 3-second watchdog auto-restores original cluster & frees all resources")

    # Test 5: Sudden TCP disconnect mid-stream immediately restores original cluster layer 1
    env = run_task_scenario(upd, [
        ("push", pack_pkt(MSG_START, 30)),
        ("push", pack_pkt(MSG_MJPEG, 31, fake_jpg1)),
        ("disconnect",),
    ])
    en_seq = [e for e in env.lcd_events if e[0] == "en"]
    assert en_seq == [("en", 0, 1), ("en", 1, 0), ("en", 0, 0), ("en", 1, 1)], en_seq
    assert env.lcd_layer_en == {0: 0, 1: 1}
    assert env.vbuf_states() == (0, 0) and len(env.allocs) == 0 and len(env.mfc_handles) == 0
    print("[PASS 5/6] Sudden TCP disconnect auto-restores layer 1 & zero leaks")

    # Test 6: Mid-frame stall watchdog aborts cleanly (no UAF on freed jpg_buf!)
    partial_hdr = struct.pack("<IBBHIII", XG10_MAGIC, 1, MSG_MJPEG, 0, 40, 10000, 0)
    env = run_task_scenario(upd, [
        ("push", pack_pkt(MSG_START, 39)),
        ("push", partial_hdr + b"\xFF\xD8" + b"\x55" * 100),
        ("tick", 3100),
        ("idle", 1),
    ])
    assert env.lcd_layer_en == {0: 0, 1: 1}
    assert env.vbuf_states() == (0, 0) and len(env.allocs) == 0 and len(env.mfc_handles) == 0
    assert env.sock_closed == 1
    print("[PASS 6/7] Mid-frame stall watchdog aborts cleanly with zero UAF & clean reconnect")

    # Test 7: PiP partial window (320, 48, 640x384), keep_layer1=1, 0x7100008C override & restore, OOB guard
    pip_cfg = struct.pack("<HHBBBBI", 320, 48, 1, 0, 0, 1, 0x00000000)
    env = run_task_scenario(upd, [
        ("mfc_dim", 640, 384),
        ("push", pack_pkt(MSG_START, 50, pip_cfg)),
        ("push", pack_pkt(MSG_MJPEG, 51, fake_jpg1, flags=FLAG_WANT_ACK)),
        ("mfc_dim", 1280, 480),  # 320 + 1280 > 1280 -> MUST be rejected cleanly!
        ("push", pack_pkt(MSG_MJPEG, 52, fake_jpg1, flags=FLAG_WANT_ACK)),
        ("push", pack_pkt(MSG_STOP, 53)),
        ("disconnect",),
    ])
    pkts = parse_pkts(bytes(env.tx_buf))
    errs = [(p[2], p[3][0], p[3][1]) for p in pkts if p[0] == MSG_ACK]
    assert errs == [
        (50, MSG_START, 0),
        (51, MSG_MJPEG, 0),
        (52, MSG_MJPEG, 8),  # ERR_DECODE_FAIL (OOB window blocked!)
        (53, MSG_STOP, 0),
    ], errs
    assert ("pos", 0, 320, 48) in env.lcd_events
    assert ("size", 0, 640, 384) in env.lcd_events
    en_seq = [e for e in env.lcd_events if e[0] == "en"]
    assert en_seq == [("en", 0, 1), ("en", 1, 1), ("en", 0, 0), ("en", 1, 1)], en_seq
    # Verify 0x7100008C was cleanly restored to original 0x00001000!
    final_blend = struct.unpack("<I", bytes(env.mu.mem_read(0x7100008C, 4)))[0]
    assert final_blend == 0x00001000, f"Blend reg not restored: 0x{final_blend:08X}"
    assert env.vbuf_states() == (0, 0) and len(env.allocs) == 0 and len(env.mfc_handles) == 0
    print("[PASS 7/8] PiP window (320,48,640x384), keep_layer1=1, 0x7100008C restore, OOB guard")

    # Test 8: Hook2 (0x200C0618 fb_push_ready) rect cutout preserves RGB + clears alpha inside rect,
    # leaves outside untouched, and luma-key clears dark pixels while keeping bright OEM pixels!
    env = SimEnv(upd)
    # Seed FB0 with opaque OEM pixels: outside=(0xFF112233), inside_dark=(0xFF05080A), inside_white=(0xFFEEEEEE)
    fb_node = 0x22040000
    env.mu.mem_write(fb_node + 8, struct.pack("<I", FB0_ADDR))
    # Set 3 probe pixels on FB0: (10,10)=outside, (400,100)=inside dark, (401,100)=inside white
    p_out = FB0_ADDR + (10 * 1280 + 10) * 4
    p_in1 = FB0_ADDR + (100 * 1280 + 400) * 4
    p_in2 = FB0_ADDR + (100 * 1280 + 401) * 4
    env.mu.mem_write(p_out, struct.pack("<I", 0xFF112233))
    env.mu.mem_write(p_in1, struct.pack("<I", 0xFF05080A))
    env.mu.mem_write(p_in2, struct.pack("<I", 0xFFEEEEEE))
    # 8a) Cutout mode=1 rect (320,48,640x384)
    env.mu.mem_write(CTRL_VA, struct.pack("<IIIIII", 1, 320, 48, 640, 384, 24))
    env.mu.reg_write(UC_ARM_REG_SP, STACK_TOP)
    env.mu.reg_write(UC_ARM_REG_R0, fb_node)
    env.mu.emu_start(HOOK2_VA, HOOK2_VA + 4, count=5_000_000)
    assert env.fb_push_calls == [fb_node]
    assert struct.unpack("<I", bytes(env.mu.mem_read(p_out, 4)))[0] == 0xFF112233  # outside untouched!
    assert struct.unpack("<I", bytes(env.mu.mem_read(p_in1, 4)))[0] == 0x0005080A  # alpha cleared, RGB kept!
    assert struct.unpack("<I", bytes(env.mu.mem_read(p_in2, 4)))[0] == 0x00EEEEEE  # alpha cleared, RGB kept!

    # 8b) Cutout mode=2 luma-key thresh=24
    env.mu.mem_write(p_out, struct.pack("<I", 0xFF112233))  # B=0x33 >= 24 -> stays opaque!
    env.mu.mem_write(p_in1, struct.pack("<I", 0xFF05080A))  # R=5,G=8,B=10 < 24 -> alpha cleared!
    env.mu.mem_write(p_in2, struct.pack("<I", 0xFFEEEEEE))  # white >= 24 -> stays opaque!
    env.mu.mem_write(CTRL_VA, struct.pack("<IIIIII", 2, 0, 0, 1280, 480, 24))
    env.mu.reg_write(UC_ARM_REG_SP, STACK_TOP)
    env.mu.reg_write(UC_ARM_REG_R0, fb_node)
    env.mu.emu_start(HOOK2_VA, HOOK2_VA + 4, count=20_000_000)
    assert env.fb_push_calls == [fb_node, fb_node]
    assert struct.unpack("<I", bytes(env.mu.mem_read(p_out, 4)))[0] == 0xFF112233
    assert struct.unpack("<I", bytes(env.mu.mem_read(p_in1, 4)))[0] == 0x0005080A
    assert struct.unpack("<I", bytes(env.mu.mem_read(p_in2, 4)))[0] == 0xFFEEEEEE
    print("[PASS 8/9] Hook2 (0x200C0618) rect cutout & full-screen luma-key HUD + RGB preservation")

    # Test 9: V1.10 race-free restore_cnt + luma-key thresh=140 (>64) accepted
    # 9a) Verify luma-key thresh=140 accepted and stop arms restore_cnt=4 + runs 40ms drain + restores both FBs
    lk_cfg = struct.pack("<HHBBBBI", 0, 0, 2, 0, 140, 0, 0)
    env = run_task_scenario(upd, [
        ("push", pack_pkt(MSG_START, 60, lk_cfg)),
        ("push", pack_pkt(MSG_MJPEG, 61, fake_jpg1, flags=FLAG_WANT_ACK)),
        ("push", pack_pkt(MSG_STOP, 62)),
        ("disconnect",),
    ])
    pkts = parse_pkts(bytes(env.tx_buf))
    errs = [(p[2], p[3][0], p[3][1]) for p in pkts if p[0] == MSG_ACK]
    assert errs == [(60, MSG_START, 0), (61, MSG_MJPEG, 0), (62, MSG_STOP, 0)], errs
    assert 40 in env.delay_calls, f"Missing 40ms stop drain delay: {env.delay_calls}"
    # Verify restore_cnt was armed to 4, and simulate an in-flight AWTK flush with alpha=0 pixel
    rcnt = struct.unpack("<I", bytes(env.mu.mem_read(CTRL_RESTORE_CNT, 4)))[0]
    assert rcnt == 4, f"Expected restore_cnt=4, got {rcnt}"
    fb_node = 0x22040000
    env.mu.mem_write(fb_node + 8, struct.pack("<I", FB0_ADDR))
    p_stale = FB0_ADDR + (50 * 1280 + 50) * 4
    env.mu.mem_write(p_stale, struct.pack("<I", 0x00123456))
    env.mu.reg_write(UC_ARM_REG_SP, STACK_TOP)
    env.mu.reg_write(UC_ARM_REG_R0, fb_node)
    env.mu.emu_start(HOOK2_VA, HOOK2_VA + 4, count=20_000_000)
    assert struct.unpack("<I", bytes(env.mu.mem_read(p_stale, 4)))[0] == 0xFF123456
    assert struct.unpack("<I", bytes(env.mu.mem_read(CTRL_RESTORE_CNT, 4)))[0] == 3
    print("[PASS 9/10] V1.10 luma-key thresh=140 (>64) + race-free restore_cnt in-flight alpha recovery")

    # Test 10: Steering-wheel 5-page 2-second burst toggle (Hook3 @ 0x201927E4) + live display gate
    # 10a) Boot default allow_disp=0 rejects START_SESSION with ERR_DISALLOWED(10)
    env = run_task_scenario(upd, [
        ("push", pack_pkt(MSG_START, 70)),
        ("disconnect",),
    ], allow_init=0)
    pkts = parse_pkts(bytes(env.tx_buf))
    assert [p[3][:2] for p in pkts if p[0] == MSG_ACK] == [bytes([MSG_START, 10])]

    # 10b) Hook3 gesture state machine: slow (>2s) ignored, 2-page bounce ignored, 5-page <=2s toggles 0->1->0
    env = SimEnv(upd)
    env.mu.reg_write(UC_ARM_REG_SP, STACK_TOP)
    env.mu.emu_start(HOOK1_VA, HOOK1_VA + 4)
    prev_st, cur_st, wid = 0x22050000, 0x22050100, 0x22050200

    def trigger_page(pg, dt_ms):
        env.ticks += dt_ms
        env.mu.mem_write(cur_st + 0x40, struct.pack("<I", (pg & 0xF) << 1))
        env.mu.reg_write(UC_ARM_REG_SP, STACK_TOP)
        env.mu.reg_write(UC_ARM_REG_R0, prev_st)
        env.mu.reg_write(UC_ARM_REG_R1, cur_st)
        env.mu.reg_write(UC_ARM_REG_R2, wid)
        env.mu.emu_start(HOOK3_VA, HOOK3_VA + 4)
        return struct.unpack("<I", bytes(env.mu.mem_read(CTRL_ALLOW_DISP, 4)))[0]

    assert trigger_page(0, 100) == 0  # init page 0
    # Slow presses (650ms each -> 4*650 = 2600ms > 2500ms) across real car sequence 0->1->2->4->5->0 must NOT toggle
    for p in (1, 2, 4, 5, 0):
        assert trigger_page(p, 650) == 0
    # Wait >2.5s so prior slow presses expire, then fast 2-page bounce (0->1->0->1->0->1, 200ms) must NOT toggle (unique < 4)
    assert trigger_page(1, 3000) == 0
    for p in (0, 1, 0, 1, 0):
        assert trigger_page(p, 200) == 0
    # Sliding window: 1.5s gap then 5 fast presses (350ms each -> total 1400ms <= 2500ms) MUST toggle!
    assert trigger_page(1, 1500) == 0  # press 1 of burst
    assert trigger_page(2, 350) == 0   # press 2
    assert trigger_page(4, 350) == 0   # press 3
    assert trigger_page(5, 350) == 0   # press 4
    assert trigger_page(0, 350) == 1   # press 5 -> TOGGLED ON!
    # Verify original 0x20191414 was forwarded with exact args every time
    assert env.subpage_calls[-1] == (prev_st, cur_st, wid)
    # 1.0s post-toggle cooldown: extra 6th press at +200ms must be ignored, then after >1s a full 5-press burst toggles OFF
    assert trigger_page(1, 200) == 1   # ignored by 1s cooldown!
    assert trigger_page(2, 900) == 1   # now outside 1s cooldown -> press 1 of OFF burst
    assert trigger_page(4, 300) == 1   # press 2
    assert trigger_page(5, 300) == 1   # press 3
    assert trigger_page(0, 300) == 1   # press 4
    assert trigger_page(1, 300) == 0   # press 5 -> TOGGLED OFF!

    # 10c) Live cutoff: streaming active -> allow_disp flips 1->0 -> immediately restores OEM cluster!
    env = run_task_scenario(upd, [
        ("push", pack_pkt(MSG_START, 80)),
        ("push", pack_pkt(MSG_MJPEG, 81, fake_jpg1)),
        ("set_allow", 0),
        ("idle", 2),
        ("disconnect",),
    ], allow_init=1)
    assert env.lcd_layer_en == {0: 0, 1: 1}
    assert env.vbuf_states() == (0, 0) and len(env.allocs) == 0 and len(env.mfc_handles) == 0
    print("[PASS 10/11] Sliding 2.5s 5-page gate (0->1->2->4->5->0, >2.5s reject, 1s cooldown, live cutoff)")

    # Test 11: Isolated read-only veh10011 task on TCP 10011 (168B OEM vehicle snapshot)
    env = SimEnv(upd)
    env.mu.reg_write(UC_ARM_REG_SP, STACK_TOP)
    env.mu.reg_write(UC_ARM_REG_LR, 0x2006BFD4)
    env.mu.emu_start(HOOK1_VA, 0x2006BFD4)
    veh_entry = env.tasks[1][0]
    # Populate OEM RAM structs 0x2207DF78 (112B) and 0x2207E4AC (56B)
    p10 = bytearray(112)
    struct.pack_into("<I", p10, 0x14, 12345)   # ODO = 12345 km
    struct.pack_into("<I", p10, 0x18, 456)     # Trip = 45.6 km
    struct.pack_into("<H", p10, 0x1C, 88)      # Speed = 88 km/h
    p10[0x2A] = 76                             # SOC = 76%
    p10[0x3C] = ord("D")                       # Gear = 'D'
    p11 = bytearray(56)
    p11[4], p11[8], p11[9] = 1, 22, 30         # Clock 22:30
    env.mu.mem_write(0x2207DF78, bytes(p10))
    env.mu.mem_write(0x2207E4AC, bytes(p11))

    p10_spd95 = bytearray(p10)
    struct.pack_into("<H", p10_spd95, 0x1C, 95)

    env.expected_port = 10011
    env.tick_step = 50
    env.rx_script = [
        ("idle", 3),                                   # 150ms static -> must NOT spam
        ("mem_write", 0x2207DF78, bytes(p10_spd95)),   # speed 88 -> 95 -> MUST push flags=0x01
        ("idle", 2),
        ("tick", 1000),                                # >1000ms idle -> MUST push heartbeat flags=0x04
        ("idle", 1),
        ("disconnect",),
    ]
    env.stop_on_delay = True
    env.mu.reg_write(UC_ARM_REG_SP, STACK_TOP - 0x8000)
    env.mu.reg_write(UC_ARM_REG_R0, 0)
    env.mu.emu_start(veh_entry, 0, count=20_000_000)
    vpkts = parse_pkts(bytes(env.tx_buf))
    assert len(vpkts) == 3, f"Expected 3 vehicle packets (init + delta + heartbeat), got {len(vpkts)}"
    assert all(p[0] == MSG_VEH and len(p[3]) == 184 for p in vpkts)
    # Verify initial snapshot (flags=0x07, speed=88, gear='D', soc=76, time=22:30)
    fl0, l10, l11 = struct.unpack_from("<BHH", vpkts[0][3], 11)
    assert (fl0, l10, l11) == (0x07, 112, 56)
    assert vpkts[0][3][16:128] == bytes(p10)
    assert vpkts[0][3][128:184] == bytes(p11)
    # Verify delta snapshot (flags=0x01, seq_changes=1, speed=95)
    chg1, fl1 = struct.unpack_from("<IxxxB", vpkts[1][3], 4)
    assert chg1 == 1 and fl1 == 0x01
    assert struct.unpack_from("<H", vpkts[1][3], 16 + 0x1C)[0] == 95
    # Verify heartbeat (flags=0x04, seq_changes=1)
    chg2, fl2 = struct.unpack_from("<IxxxB", vpkts[2][3], 4)
    assert chg2 == 1 and fl2 == 0x04
    # Verify 0 heap allocations and clean socket close
    assert len(env.allocs) == 0 and env.sock_closed == 1
    print("[PASS 11/12] Isolated TCP 10011 veh10011 task (184B snapshot, delta push, 1s heartbeat, 0 heap)")

    # Test 12: V1.13 embedded Style A 2.0s splash (auto Dark/Light via pkt10[+0x68]) + exact disp_mode enum
    sh_magic, dark_va, dark_len, light_va, light_len, dur_ms = struct.unpack_from("<6I", upd, FW_OFF + (SPLASH_VA - BASE_VA))
    assert sh_magic == 0x484C5053 and dur_ms == 2000 and dark_va % 64 == 0 and light_va % 64 == 0
    for theme_val, exp_va, exp_len, label in [(1, dark_va, dark_len, "DARK"), (0, light_va, light_len, "LIGHT")]:
        env = SimEnv(upd)
        env.mu.reg_write(UC_ARM_REG_SP, STACK_TOP)
        env.mu.reg_write(UC_ARM_REG_LR, 0x2006BFD4)
        env.mu.emu_start(HOOK1_VA, 0x2006BFD4)
        # Set OEM theme byte at pkt10[+0x68]
        env.mu.mem_write(0x2207DF78 + 0x68, bytes([theme_val]))
        # Simulate 0->1 gate transition setting allow_disp=1 and splash_req=1 (+0x50)
        env.rx_script = [
            ("mem_write", CTRL_ALLOW_DISP, struct.pack("<I", 1)),  # allow_disp = 1
            ("mem_write", CTRL_SPLASH_REQ, struct.pack("<I", 1)),  # splash_req = 1
            ("idle", 2),
            ("push", pack_pkt(MSG_START, 90, struct.pack("<HHBBBBI", 320, 48, 1, 0, 0, 0, 0))),
            ("mfc_dim", 640, 384),
            ("push", pack_pkt(MSG_MJPEG, 91, fake_jpg1, flags=FLAG_WANT_ACK)),
            ("disconnect",),
        ]
        env.stop_on_delay = True
        env.mu.reg_write(UC_ARM_REG_SP, STACK_TOP - 0x4000)
        env.mu.reg_write(UC_ARM_REG_R0, 0)
        env.mu.emu_start(env.task_entry[0], 0, count=60_000_000)
        # First MFC decode MUST be the matching embedded theme JPEG from strict RO DDR!
        assert len(env.mfc_calls) == 2, f"{label}: expected splash+video decodes, got {env.mfc_calls}"
        assert env.mfc_calls[0][0] == exp_va and env.mfc_calls[0][1] == exp_len, f"{label}: wrong splash {env.mfc_calls[0]}"
        # Splash held for 40 * 50ms = 2000ms
        assert env.delay_calls.count(50) == 40, f"{label}: expected 40x50ms=2000ms splash, got {env.delay_calls.count(50)}"
        # Clean restore on disconnect: layer 1 on, vbufs free, 0 heap/MFC leaks, video_state back to 0
        assert env.lcd_layer_en == {0: 0, 1: 1}
        assert env.vbuf_states() == (0, 0) and len(env.allocs) == 0 and len(env.mfc_handles) == 0
        assert struct.unpack("<I", bytes(env.mu.mem_read(CTRL_VIDEO_STATE, 4)))[0] == 0
    print("[PASS 12/13] V1.13 Style A 2.0s splash (auto DARK/LIGHT via pkt10[+0x68], strict RO, 0 leaks)")

    # Test 13: V1.14 MSG_SET_GATE (0x14) host persistence control (magic guard, anim_done guard, play_splash=0/1)
    # 13a) Bad magic -> err=7; anim_done=0 -> err=3; anim_done=1 + play_splash=0 -> err=0 (no splash); disable -> err=0
    env = run_task_scenario(upd, [
        ("push", pack_pkt(MSG_SET_GATE, 100, struct.pack("<IBBH", 0xDEADBEEF, 1, 0, 0))),  # bad magic -> 7
        ("mem_write", 0x22080108, b"\x00"),                                                # anim_done = 0
        ("push", pack_pkt(MSG_SET_GATE, 101, struct.pack("<IBBH", 0x00CCFFEE, 1, 1, 0))),  # busy -> 3
        ("mem_write", 0x22080108, b"\x01"),                                                # anim_done = 1
        ("push", pack_pkt(MSG_SET_GATE, 102, struct.pack("<IBBH", 0x00CCFFEE, 1, 0, 0))),  # direct enable -> 0
        ("push", pack_pkt(MSG_START, 103)),
        ("push", pack_pkt(MSG_MJPEG, 104, fake_jpg1, flags=FLAG_WANT_ACK)),
        ("push", pack_pkt(MSG_SET_GATE, 105, struct.pack("<IBBH", 0x00CCFFEE, 0, 0, 0))),  # disable + stop -> 0
        ("disconnect",),
    ], allow_init=0)
    acks = [(p[2], p[3][0], p[3][1]) for p in parse_pkts(bytes(env.tx_buf)) if p[0] == MSG_ACK]
    assert acks == [
        (100, MSG_SET_GATE, 7),
        (101, MSG_SET_GATE, 3),
        (102, MSG_SET_GATE, 0),
        (103, MSG_START, 0),
        (104, MSG_MJPEG, 0),
        (105, MSG_SET_GATE, 0),
    ], acks
    assert len(env.mfc_calls) == 1  # only the video frame, NO splash when play_splash=0
    assert struct.unpack("<I", bytes(env.mu.mem_read(CTRL_ALLOW_DISP, 4)))[0] == 0
    assert env.lcd_layer_en == {0: 0, 1: 1} and env.vbuf_states() == (0, 0) and len(env.allocs) == 0

    # 13b) Host restore with play_splash=1 -> plays 2.0s dark splash first, then ACK err=0, then streams video
    env = SimEnv(upd)
    env.mu.reg_write(UC_ARM_REG_SP, STACK_TOP)
    env.mu.reg_write(UC_ARM_REG_LR, 0x2006BFD4)
    env.mu.emu_start(HOOK1_VA, 0x2006BFD4)
    env.mu.mem_write(0x2207DF78 + 0x68, b"\x01")  # DARK theme
    env.rx_script = [
        ("push", pack_pkt(MSG_SET_GATE, 110, struct.pack("<IBBH", 0x00CCFFEE, 1, 1, 0))),
        ("push", pack_pkt(MSG_START, 111)),
        ("push", pack_pkt(MSG_MJPEG, 112, fake_jpg1, flags=FLAG_WANT_ACK)),
        ("disconnect",),
    ]
    env.stop_on_delay = True
    env.mu.reg_write(UC_ARM_REG_SP, STACK_TOP - 0x4000)
    env.mu.reg_write(UC_ARM_REG_R0, 0)
    env.mu.emu_start(env.task_entry[0], 0, count=60_000_000)
    acks2 = [(p[2], p[3][0], p[3][1]) for p in parse_pkts(bytes(env.tx_buf)) if p[0] == MSG_ACK]
    assert acks2 == [(110, MSG_SET_GATE, 0), (111, MSG_START, 0), (112, MSG_MJPEG, 0)], acks2
    assert len(env.mfc_calls) == 2 and env.mfc_calls[0] == (dark_va, dark_len, env.vbuf0_addr)
    assert env.delay_calls.count(50) == 40
    assert env.lcd_layer_en == {0: 0, 1: 1} and env.vbuf_states() == (0, 0) and len(env.allocs) == 0
    # Verify triple-buffer fb2 (FB0_ADDR + 2*FB_BYTES) cutout & restore too!
    env = SimEnv(upd)
    env.mu.reg_write(UC_ARM_REG_SP, STACK_TOP)
    env.mu.reg_write(UC_ARM_REG_LR, 0x2006BFD4)
    env.mu.emu_start(HOOK1_VA, 0x2006BFD4)
    env.mu.mem_write(CTRL_ALLOW_DISP, struct.pack("<I", 1))
    p_fb2 = FB0_ADDR + 2 * FB_BYTES + (60 * 1280 + 340) * 4
    env.mu.mem_write(p_fb2, struct.pack("<I", 0xFF223344))
    env.rx_script = [
        ("push", pack_pkt(MSG_START, 120, struct.pack("<HHBBBBI", 320, 48, 1, 0, 0, 0, 0))),
        ("mfc_dim", 640, 384),
        ("push", pack_pkt(MSG_MJPEG, 121, fake_jpg1, flags=FLAG_WANT_ACK)),
        ("disconnect",),
    ]
    env.stop_on_delay = True
    env.mu.reg_write(UC_ARM_REG_SP, STACK_TOP - 0x4000)
    env.mu.reg_write(UC_ARM_REG_R0, 0)
    env.mu.emu_start(env.task_entry[0], 0, count=60_000_000)
    # On disconnect, restore_alpha_both_fbs must have restored fb2 alpha back to 0xFF while preserving RGB!
    assert struct.unpack("<I", bytes(env.mu.mem_read(p_fb2, 4)))[0] == 0xFF223344
    # Confirm dcache_clean covered fb2 region during cutout AND restore (>= 2 clean calls in [FB0+2*FB_BYTES, FB0+3*FB_BYTES])
    fb2_cleans = [e for e in env.dcache_events if FB0_ADDR + 2 * FB_BYTES <= e[0] < FB0_ADDR + 3 * FB_BYTES]
    assert len(fb2_cleans) >= 2, f"Expected fb2 cutout+restore dcache_clean, got {fb2_cleans}"
    print("[PASS 13/16] V1.15 MSG_SET_GATE + triple-buffer fb0/fb1/fb2 cutout & restore verified")

    def init_env_with_hook1():
        e = SimEnv(upd)
        e.mu.reg_write(UC_ARM_REG_SP, STACK_TOP)
        e.mu.reg_write(UC_ARM_REG_LR, 0x2006BFD4)
        e.mu.emu_start(HOOK1_VA, 0x2006BFD4)
        return e

    def push_fb_via_hook2(e, fb_addr, fb_node=0x22040000):
        e.mu.mem_write(fb_node + 8, struct.pack("<I", fb_addr))
        e.mu.reg_write(UC_ARM_REG_SP, STACK_TOP)
        e.mu.reg_write(UC_ARM_REG_R0, fb_node)
        e.mu.emu_start(HOOK2_VA, HOOK2_VA + 4, count=5_000_000)

    def run_vid_task(e, script, count=80_000_000):
        e.rx_script = list(script)
        e.stop_on_delay = True
        e.mu.reg_write(UC_ARM_REG_SP, STACK_TOP - 0x4000)
        e.mu.reg_write(UC_ARM_REG_R0, 0)
        e.mu.emu_start(e.task_entry[0], 0, count=count)

    # Test 14: Normal L1 capture under allow_disp=0 via Hook2 push into fb1 (with partial send chunking)
    env = init_env_with_hook1()
    assert struct.unpack("<II", bytes(env.mu.mem_read(CTRL_LAST_FB, 8))) == (0, 0)
    fb1 = FB0_ADDR + FB_BYTES
    probes = [
        ((0, 0), 0xFF112233),
        ((1279, 3), 0x80AABBCC),
        ((640, 240), 0x00445566),
        ((0, 476), 0xFFDEADB0),
        ((1279, 479), 0xFFCAFE01),
    ]
    for (px, py), val in probes:
        env.mu.mem_write(fb1 + (py * 1280 + px) * 4, struct.pack("<I", val))
    push_fb_via_hook2(env, fb1)
    assert struct.unpack("<II", bytes(env.mu.mem_read(CTRL_LAST_FB, 8))) == (fb1, 1)
    env.send_max_chunk = 8192  # also verify send_all_bounded short-write loop
    run_vid_task(env, [
        ("push", pack_pkt(MSG_CAPTURE_REQ, 140)),
        ("disconnect",),
    ])
    assert (0x22010000, 0, 0, 100) in env.sockopts, f"Missing FR_SO_RCVTIMEO=100: {env.sockopts}"
    assert (0x22010000, 0, 1, 100) in env.sockopts, f"Missing FR_SO_SNDTIMEO=100: {env.sockopts}"
    pkts = parse_pkts(bytes(env.tx_buf))
    assert pkts[0][0] == MSG_TELEM
    telem_caps = struct.unpack_from("<I", pkts[0][3], 4)[0]
    assert telem_caps == 0x000000FF, f"Expected caps=0xFF, got 0x{telem_caps:08X}"
    data_pkts = [p for p in pkts if p[0] == MSG_CAPTURE_DATA]
    ack_pkts = [p for p in pkts if p[0] == MSG_ACK]
    assert len(data_pkts) == CAPTURE_TOTAL_CHUNKS, f"Expected 120 chunks, got {len(data_pkts)}"
    assert len(ack_pkts) == 1 and ack_pkts[0][2] == 140 and ack_pkts[0][3][:2] == bytes([MSG_CAPTURE_REQ, 0]), ack_pkts
    assembled = bytearray()
    for idx, (mtype, hflags, seq, body) in enumerate(data_pkts):
        assert mtype == MSG_CAPTURE_DATA and hflags == 0 and seq == 140
        assert len(body) == 8 + CAPTURE_CHUNK_BYTES
        c_idx, c_y, c_rows, c_flags = struct.unpack_from("<HHHH", body, 0)
        assert (c_idx, c_y, c_rows, c_flags) == (idx, idx * CAPTURE_CHUNK_ROWS, CAPTURE_CHUNK_ROWS, 0)
        assembled.extend(body[8:])
    assert bytes(assembled) == bytes(env.mu.mem_read(fb1, FB_BYTES))
    for (px, py), val in probes:
        off = (py * 1280 + px) * 4
        assert struct.unpack_from("<I", assembled, off)[0] == val
    assert env.delay_calls.count(1) == 29, f"Expected 29 yield ticks (every 4 chunks), got {env.delay_calls.count(1)}"
    assert len(env.allocs) == 0 and len(env.mfc_handles) == 0 and env.vbuf_states() == (0, 0)
    print("[PASS 14/16] V1.16 L1 capture under allow_disp=0 (120 chunks, exact pixels, caps=0xFF, SNDTIMEO=100, 0 leaks)")

    # Test 15: Capture parameter/pool validation + CAPTURE_FLAG_REFRESHED on concurrent fb_push_seq bump
    env = init_env_with_hook1()
    push_fb_via_hook2(env, 0x23000100)  # invalid non-pool address must be ignored
    assert struct.unpack("<II", bytes(env.mu.mem_read(CTRL_LAST_FB, 8))) == (0, 0)
    run_vid_task(env, [
        ("push", pack_pkt(MSG_CAPTURE_REQ, 150, b"\x01\x02\x03\x04")),          # non-zero payload -> ERR_BAD_FRAME (7)
        ("push", pack_pkt(MSG_CAPTURE_REQ, 151)),                               # last_fb=0 -> ERR_BUSY (3)
        ("mem_write", CTRL_LAST_FB, struct.pack("<I", 0x23000100)),
        ("push", pack_pkt(MSG_CAPTURE_REQ, 152)),                               # misaligned/non-pool -> ERR_BUSY (3)
        ("mem_write", CTRL_LAST_FB, struct.pack("<I", 0x24000000)),
        ("push", pack_pkt(MSG_CAPTURE_REQ, 153)),                               # out of range -> ERR_BUSY (3)
        ("mem_write", CTRL_LAST_FB, struct.pack("<I", FB0_ADDR + 3 * FB_BYTES)),
        ("push", pack_pkt(MSG_CAPTURE_REQ, 154)),                               # 4th slot -> ERR_BUSY (3)
        ("disconnect",),
    ])
    pkts15a = parse_pkts(bytes(env.tx_buf))
    assert not any(p[0] == MSG_CAPTURE_DATA for p in pkts15a)
    errs15a = [(p[2], p[3][0], p[3][1]) for p in pkts15a if p[0] == MSG_ACK]
    assert errs15a == [
        (150, MSG_CAPTURE_REQ, 7),
        (151, MSG_CAPTURE_REQ, 3),
        (152, MSG_CAPTURE_REQ, 3),
        (153, MSG_CAPTURE_REQ, 3),
        (154, MSG_CAPTURE_REQ, 3),
    ], errs15a

    env = init_env_with_hook1()
    push_fb_via_hook2(env, FB0_ADDR)
    assert struct.unpack("<II", bytes(env.mu.mem_read(CTRL_LAST_FB, 8))) == (FB0_ADDR, 1)
    bumped = [False]
    def on_send_refresh(e, data):
        if not bumped[0] and len(data) == 28 and data[:4] == b"XG10" and data[5] == MSG_CAPTURE_DATA:
            idx = struct.unpack_from("<H", data, 20)[0]
            if idx == 50:
                bumped[0] = True
                e.mu.mem_write(CTRL_FB_PUSH_SEQ, struct.pack("<I", 2))
        return None
    env.on_send = on_send_refresh
    run_vid_task(env, [
        ("push", pack_pkt(MSG_CAPTURE_REQ, 155)),
        ("disconnect",),
    ])
    pkts15b = parse_pkts(bytes(env.tx_buf))
    d15b = [p for p in pkts15b if p[0] == MSG_CAPTURE_DATA]
    a15b = [p for p in pkts15b if p[0] == MSG_ACK]
    assert len(d15b) == CAPTURE_TOTAL_CHUNKS and len(a15b) == 1 and a15b[0][3][:2] == bytes([MSG_CAPTURE_REQ, 0])
    for idx, p in enumerate(d15b):
        fl = struct.unpack_from("<H", p[3], 6)[0]
        exp_fl = 0 if idx <= 50 else CAPTURE_FLAG_REFRESHED
        assert fl == exp_fl, f"Chunk {idx}: expected flags=0x{exp_fl:X}, got 0x{fl:X}"
    assert len(env.allocs) == 0 and len(env.mfc_handles) == 0
    print("[PASS 15/16] V1.16 capture validation (ERR_BAD_FRAME/ERR_BUSY, pool guard, CAPTURE_FLAG_REFRESHED)")

    # Test 16: Bounded timeout, mid-capture allow_disp=0 immediate stop, and non-extending watchdog
    # 16a) Half-frame send stall > 2500ms aborts cleanly, no fake ACK, disconnects & restores OEM
    env = init_env_with_hook1()
    push_fb_via_hook2(env, FB0_ADDR)
    env.mu.mem_write(CTRL_ALLOW_DISP, struct.pack("<I", 1))
    cap_off = [None]
    stall_state = [0]
    stall_ms = [0]
    def on_send_stall(e, data):
        if len(data) == 28 and data[:4] == b"XG10" and data[5] == MSG_CAPTURE_DATA:
            idx = struct.unpack_from("<H", data, 20)[0]
            if idx == 0 and cap_off[0] is None:
                cap_off[0] = len(e.tx_buf)
            if idx == 5:
                stall_state[0] = 1
            return None
        if stall_state[0] == 1 and len(data) == CAPTURE_CHUNK_BYTES:
            stall_state[0] = 2
            return 512  # partial frame write
        if stall_state[0] == 2:
            e.ticks += 100
            stall_ms[0] += 100
            return 0
        return None
    env.on_send = on_send_stall
    run_vid_task(env, [
        ("push", pack_pkt(MSG_START, 160)),
        ("push", pack_pkt(MSG_MJPEG, 161, fake_jpg1)),
        ("push", pack_pkt(MSG_CAPTURE_REQ, 162)),
    ])
    assert env.sock_closed == 1
    assert 2400 <= stall_ms[0] <= 2700, f"Unexpected stall timeout duration: {stall_ms[0]}ms"
    assert cap_off[0] is not None
    assert len(env.tx_buf) == cap_off[0] + 5 * (20 + 8 + CAPTURE_CHUNK_BYTES) + 28 + 512
    assert env.lcd_layer_en == {0: 0, 1: 1}
    assert env.vbuf_states() == (0, 0) and len(env.allocs) == 0 and len(env.mfc_handles) == 0

    # 16b) Mid-capture allow_disp=0 stops video session immediately between chunks
    env = init_env_with_hook1()
    push_fb_via_hook2(env, FB0_ADDR)
    env.mu.mem_write(CTRL_ALLOW_DISP, struct.pack("<I", 1))
    restore_at_chunk = [None]
    def on_send_cutoff(e, data):
        if len(data) == 28 and data[:4] == b"XG10" and data[5] == MSG_CAPTURE_DATA:
            idx = struct.unpack_from("<H", data, 20)[0]
            if idx == 10:
                e.mu.mem_write(CTRL_ALLOW_DISP, struct.pack("<I", 0))
            elif idx > 10 and e.lcd_layer_en == {0: 0, 1: 1} and restore_at_chunk[0] is None:
                restore_at_chunk[0] = idx
        return None
    env.on_send = on_send_cutoff
    run_vid_task(env, [
        ("push", pack_pkt(MSG_START, 163)),
        ("push", pack_pkt(MSG_MJPEG, 164, fake_jpg1)),
        ("push", pack_pkt(MSG_CAPTURE_REQ, 165)),
        ("disconnect",),
    ])
    assert restore_at_chunk[0] is not None and restore_at_chunk[0] <= 11, f"Late restore at chunk {restore_at_chunk[0]}"
    pkts16b = parse_pkts(bytes(env.tx_buf))
    assert len([p for p in pkts16b if p[0] == MSG_CAPTURE_DATA]) == CAPTURE_TOTAL_CHUNKS
    assert [p[3][:2] for p in pkts16b if p[0] == MSG_ACK and p[2] == 165] == [bytes([MSG_CAPTURE_REQ, 0])]
    assert env.lcd_layer_en == {0: 0, 1: 1}
    assert env.vbuf_states() == (0, 0) and len(env.allocs) == 0 and len(env.mfc_handles) == 0

    # 16c) Capture does NOT extend the 3s video watchdog (both after full capture and mid-capture crossing)
    env = init_env_with_hook1()
    push_fb_via_hook2(env, FB0_ADDR)
    env.mu.mem_write(CTRL_ALLOW_DISP, struct.pack("<I", 1))
    pre_disc_state = []
    run_vid_task(env, [
        ("push", pack_pkt(MSG_START, 166)),
        ("push", pack_pkt(MSG_MJPEG, 167, fake_jpg1)),
        ("tick", 2000),
        ("push", pack_pkt(MSG_CAPTURE_REQ, 168)),
        ("tick", 1100),  # 3100ms since last MJPEG; MUST fire watchdog if capture did not touch activity
        ("idle", 2),
        ("check", lambda e: pre_disc_state.append((dict(e.lcd_layer_en), e.vbuf_states(), len(e.allocs), len(e.mfc_handles)))),
        ("disconnect",),
    ])
    assert pre_disc_state == [({0: 0, 1: 1}, (0, 0), 0, 0)], f"Watchdog did not restore before disconnect: {pre_disc_state}"
    pkts16c = parse_pkts(bytes(env.tx_buf))
    assert len([p for p in pkts16c if p[0] == MSG_CAPTURE_DATA]) == CAPTURE_TOTAL_CHUNKS
    assert env.lcd_layer_en == {0: 0, 1: 1}
    assert env.vbuf_states() == (0, 0) and len(env.allocs) == 0 and len(env.mfc_handles) == 0

    env = init_env_with_hook1()
    push_fb_via_hook2(env, FB0_ADDR)
    env.mu.mem_write(CTRL_ALLOW_DISP, struct.pack("<I", 1))
    wd_at_chunk = [None]
    def on_send_wd_mid(e, data):
        if len(data) == 28 and data[:4] == b"XG10" and data[5] == MSG_CAPTURE_DATA:
            idx = struct.unpack_from("<H", data, 20)[0]
            if idx == 10:
                e.ticks += 1100
            elif idx > 10 and e.lcd_layer_en == {0: 0, 1: 1} and wd_at_chunk[0] is None:
                wd_at_chunk[0] = idx
        return None
    env.on_send = on_send_wd_mid
    run_vid_task(env, [
        ("push", pack_pkt(MSG_START, 169)),
        ("push", pack_pkt(MSG_MJPEG, 170, fake_jpg1)),
        ("tick", 2000),
        ("push", pack_pkt(MSG_CAPTURE_REQ, 171)),
        ("disconnect",),
    ])
    assert wd_at_chunk[0] is not None and wd_at_chunk[0] <= 11, f"Late watchdog restore at chunk {wd_at_chunk[0]}"
    assert env.lcd_layer_en == {0: 0, 1: 1}
    assert env.vbuf_states() == (0, 0) and len(env.allocs) == 0 and len(env.mfc_handles) == 0

    # 16d) Full MSG_VIDEO_MJPEG header arrives at ~2950ms, first payload byte stalls past 3000ms -> abort cleanly, 0 UAF
    env = init_env_with_hook1()
    env.mu.mem_write(CTRL_ALLOW_DISP, struct.pack("<I", 1))
    hdr_only = struct.pack("<IBBHIII", XG10_MAGIC, 1, MSG_MJPEG, 0, 174, 1024, 0)
    run_vid_task(env, [
        ("push", pack_pkt(MSG_START, 172)),
        ("push", pack_pkt(MSG_MJPEG, 173, fake_jpg1)),
        ("tick", 2950),
        ("push", hdr_only),
        ("idle", 12),  # wait >100ms for first payload byte -> crosses 3000ms watchdog
        ("push", b"\xFF\xD8" + b"\x44" * 1022),  # MUST NOT be written into freed jpg_buf
    ])
    assert env.sock_closed == 1
    assert len(env.freed_blocks) == 1
    assert any(act[0] == "push" for act in env.rx_script), "Expected abort before late payload arrived"
    assert env.lcd_layer_en == {0: 0, 1: 1}
    assert env.vbuf_states() == (0, 0) and len(env.allocs) == 0 and len(env.mfc_handles) == 0
    print("[PASS 16/16] V1.16 bounded 2.5s stall abort, mid-capture allow_disp=0 stop, non-extending watchdog & header->payload UAF guard")
    print("\nF410S_VID10010_V110_L1CAPTURE_UNICORN_16_OF_16_ALL_PASS")


if __name__ == "__main__":
    main()
