#!/usr/bin/env python3
"""
Build F510S (五菱星光 S) V1.15 dual-port (TCP 10010 video + TCP 10011 vehicle telemetry) upgrade package.
Strictly based on the official unmodified F510S V1.05 firmware package in orig_base/.
"""
import hashlib
import os
import struct
import subprocess
import zipfile
from pathlib import Path

PROJ = Path(__file__).resolve().parent
ORIG_BASE_DIR = PROJ / "orig_base"
BUILD_DIR = PROJ / "build"

BASE_VA = 0x20000000
FW_FILE_OFF = 0x00040000
HOOK1_VA = 0x2006BFB0
HOOK1_ORIG_INSN = 0xEB00841A  # bl 0x2008D020
HOOK2_VA = 0x200C0350
HOOK2_ORIG_INSN = 0xEBFE8BFD  # bl 0x2006334C (fb_push_ready)
HOOK3_VA = 0x201924C4
HOOK3_ORIG_INSN = 0xEBFFFB0A  # bl 0x201910F4 (update_subpages)
PATCH_VA = 0x20289000
SPLASH_VA = 0x2028C000
SPLASH_MAGIC = 0x484C5053  # "SPLH"
SPLASH_DURATION_MS = 2000
SPLASH_DARK_JPG = PROJ / "assets" / "splash_previews" / "splash_styleA_dark.jpg"
SPLASH_LIGHT_JPG = PROJ / "assets" / "splash_previews" / "splash_styleA_light.jpg"
NEW_FW_SIZE = 0x0029B000  # RX code 0x20289000..0x2028AFFF + RW ctrl 0x2028B000 + Style A dark/light JPEGs @ 0x2028C000..0x2029AFFF

ORIG_UPDATE_BIN_MD5 = "975d8d1caebc6515217837f820991339"
ORIG_MCUAPP_BIN_MD5 = "830d2f32a6117b6ed973e0bd685e71ae"


def ensure_crc_helper() -> Path:
    helper = BUILD_DIR / "_crc_mpeg2"
    if not helper.exists():
        src = PROJ / "src" / "crc_mpeg2.c"
        subprocess.check_call(["gcc", "-O2", str(src), "-o", str(helper)])
    return helper


def fast_crc32_mpeg2(buf: bytearray) -> int:
    helper = ensure_crc_helper()
    tmp = BUILD_DIR / "_crc_tmp_v3.bin"
    tmp.write_bytes(buf)
    try:
        out = subprocess.check_output([str(helper), str(tmp)], text=True).strip()
    finally:
        if tmp.exists():
            tmp.unlink()
    return int(out, 16)


def md5_bytes(data: bytes) -> str:
    return hashlib.md5(data).hexdigest()


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for ch in iter(lambda: f.read(1 << 20), b""):
            h.update(ch)
    return h.hexdigest()


def encode_arm_bl(src_va: int, dst_va: int) -> int:
    delta = dst_va - (src_va + 8)
    assert delta % 4 == 0
    imm24 = (delta >> 2) & 0x00FFFFFF
    return 0xEB000000 | imm24


def load_orig_binaries() -> tuple[bytes, bytes]:
    inst_zip = ORIG_BASE_DIR / "instrument.zip"
    assert inst_zip.is_file(), f"Missing official base archive: {inst_zip}"
    with zipfile.ZipFile(inst_zip, "r") as zf:
        orig_upd = zf.read("update.bin")
        orig_mcu = zf.read("mcuapp.bin")
    assert md5_bytes(orig_upd) == ORIG_UPDATE_BIN_MD5, "Official update.bin MD5 mismatch!"
    assert md5_bytes(orig_mcu) == ORIG_MCUAPP_BIN_MD5, "Official mcuapp.bin MD5 mismatch!"
    return orig_upd, orig_mcu


def compile_patch() -> tuple[bytes, int, int]:
    BUILD_DIR.mkdir(parents=True, exist_ok=True)
    c_src = PROJ / "src" / "vid10010.c"
    ld_src = PROJ / "src" / "vid10010.ld"
    obj = BUILD_DIR / "vid10010.o"
    elf = BUILD_DIR / "vid10010.elf"
    raw = BUILD_DIR / "vid10010.bin"

    subprocess.check_call([
        "arm-linux-gnueabihf-gcc",
        "-marm", "-march=armv7-a", "-msoft-float",
        "-Os", "-Wall", "-Wextra", "-Werror",
        "-ffreestanding", "-fno-builtin", "-fno-pic", "-fno-pie",
        "-fno-stack-protector", "-fno-asynchronous-unwind-tables",
        "-c", str(c_src), "-o", str(obj),
    ])
    subprocess.check_call([
        "arm-linux-gnueabihf-gcc",
        "-marm", "-march=armv7-a", "-msoft-float",
        "-static", "-nostdlib", "-Wl,--build-id=none", "-T", str(ld_src),
        str(obj), "-o", str(elf),
    ])

    sec = subprocess.check_output(["arm-linux-gnueabihf-objdump", "-h", str(elf)], text=True)
    for bad_sec in (".interp", ".dynamic", ".got", ".rel.", ".data", ".bss"):
        assert bad_sec not in sec, f"Unexpected section {bad_sec} in ELF:\n{sec}"
    nm = subprocess.check_output(["arm-linux-gnueabihf-objdump", "-t", str(elf)], text=True)
    assert "*UND*" not in nm, f"Undefined symbols in ELF:\n{nm}"
    entry_line = [ln for ln in nm.splitlines() if " hook_ncmlog_init" in ln]
    assert entry_line and entry_line[0].startswith(f"{PATCH_VA:08x}"), f"Bad entry VA: {entry_line}"
    fb_hook_line = [ln for ln in nm.splitlines() if " hook_fb_push_ready" in ln]
    assert fb_hook_line, f"Missing hook_fb_push_ready in ELF:\n{nm}"
    hook2_dst_va = int(fb_hook_line[0].split()[0], 16)
    assert PATCH_VA < hook2_dst_va < 0x2028B000
    sp_hook_line = [ln for ln in nm.splitlines() if " hook_subpage_update" in ln]
    assert sp_hook_line, f"Missing hook_subpage_update in ELF:\n{nm}"
    hook3_dst_va = int(sp_hook_line[0].split()[0], 16)
    assert PATCH_VA < hook3_dst_va < 0x2028B000

    subprocess.check_call(["arm-linux-gnueabihf-objcopy", "-O", "binary", str(elf), str(raw)])
    code = raw.read_bytes()
    assert 0 < len(code) <= 0x2000, f"Patch code size exceeds 8 KB RX region: {len(code)}"
    print(f"[OK] Compiled pure-RX vid10010.bin: {len(code)} bytes @ 0x{PATCH_VA:08X} (fb_hook=0x{hook2_dst_va:08X}, subpage_hook=0x{hook3_dst_va:08X})")
    return code, hook2_dst_va, hook3_dst_va


def make_upgrade_zip(out_zip: Path, target_version: str, mcuapp_bytes: bytes, update_bytes: bytes):
    orig_cfg = (ORIG_BASE_DIR / "update_config.txt").read_bytes()
    assert b'"targetVersion": "V1.05"' in orig_cfg
    assert b"\r\n" in orig_cfg
    new_cfg = orig_cfg.replace(b'"targetVersion": "V1.05"', f'"targetVersion": "{target_version}"'.encode("ascii"))
    orig_ver = (ORIG_BASE_DIR / "instrument_versions.txt").read_bytes()

    inst_zip_path = BUILD_DIR / f"_inst_v3_{target_version}.zip"
    with zipfile.ZipFile(inst_zip_path, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=6) as zf:
        zf.writestr("mcuapp.bin", mcuapp_bytes)
        zf.writestr("update.bin", update_bytes)
    inst_bytes = inst_zip_path.read_bytes()
    inst_md5 = md5_bytes(inst_bytes).upper().encode("ascii")

    with zipfile.ZipFile(out_zip, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=6) as zf:
        dir_info = zipfile.ZipInfo("update/")
        dir_info.external_attr = (0o40755 << 16) | 0x10
        zf.writestr(dir_info, b"")
        zf.writestr("update/instrument.zip", inst_bytes, compress_type=zipfile.ZIP_DEFLATED)
        zf.writestr("update/instrument_versions.txt", orig_ver, compress_type=zipfile.ZIP_STORED)
        zf.writestr("update/md5.txt", inst_md5, compress_type=zipfile.ZIP_STORED)
        zf.writestr("update/update_config.txt", new_cfg, compress_type=zipfile.ZIP_DEFLATED)

    print(f"[PKG] {out_zip.name}")
    print(f"      size={out_zip.stat().st_size} B  sha256={sha256_file(out_zip)}")
    print(f"      instrument.zip md5={inst_md5.decode()}  update.bin md5={md5_bytes(update_bytes)}")


def main():
    BUILD_DIR.mkdir(parents=True, exist_ok=True)
    orig_upd, orig_mcu = load_orig_binaries()

    chk_orig = bytearray(orig_upd)
    orig_crc = struct.unpack_from("<I", chk_orig, 0x0C)[0]
    struct.pack_into("<I", chk_orig, 0x0C, 0)
    assert fast_crc32_mpeg2(chk_orig) == orig_crc
    print(f"[OK] Verified official orig update.bin CRC=0x{orig_crc:08X}")

    patch_code, hook2_dst_va, hook3_dst_va = compile_patch()

    patched = bytearray(orig_upd)
    hook1_off = FW_FILE_OFF + (HOOK1_VA - BASE_VA)
    cur_insn = struct.unpack_from("<I", patched, hook1_off)[0]
    assert cur_insn == HOOK1_ORIG_INSN
    new_insn = encode_arm_bl(HOOK1_VA, PATCH_VA)
    struct.pack_into("<I", patched, hook1_off, new_insn)
    print(f"[OK] Patched Hook1 @0x{HOOK1_VA:08X}: 0x{cur_insn:08X} -> 0x{new_insn:08X} (bl 0x{PATCH_VA:08X})")

    hook2_off = FW_FILE_OFF + (HOOK2_VA - BASE_VA)
    cur_insn2 = struct.unpack_from("<I", patched, hook2_off)[0]
    assert cur_insn2 == HOOK2_ORIG_INSN, f"Bad Hook2 orig insn: 0x{cur_insn2:08X}"
    new_insn2 = encode_arm_bl(HOOK2_VA, hook2_dst_va)
    struct.pack_into("<I", patched, hook2_off, new_insn2)
    print(f"[OK] Patched Hook2 @0x{HOOK2_VA:08X}: 0x{cur_insn2:08X} -> 0x{new_insn2:08X} (bl 0x{hook2_dst_va:08X})")

    hook3_off = FW_FILE_OFF + (HOOK3_VA - BASE_VA)
    cur_insn3 = struct.unpack_from("<I", patched, hook3_off)[0]
    assert cur_insn3 == HOOK3_ORIG_INSN, f"Bad Hook3 orig insn: 0x{cur_insn3:08X}"
    new_insn3 = encode_arm_bl(HOOK3_VA, hook3_dst_va)
    struct.pack_into("<I", patched, hook3_off, new_insn3)
    print(f"[OK] Patched Hook3 @0x{HOOK3_VA:08X}: 0x{cur_insn3:08X} -> 0x{new_insn3:08X} (bl 0x{hook3_dst_va:08X})")

    cave_start = FW_FILE_OFF + (PATCH_VA - BASE_VA)
    cave_end = FW_FILE_OFF + NEW_FW_SIZE
    assert all(b in (0x00, 0xFF) for b in patched[cave_start:cave_end]), "Target cave not empty!"
    patched[cave_start:cave_end] = b"\x00" * (cave_end - cave_start)
    patched[cave_start : cave_start + len(patch_code)] = patch_code

    dark_jpg = SPLASH_DARK_JPG.read_bytes()
    light_jpg = SPLASH_LIGHT_JPG.read_bytes()
    assert dark_jpg[:2] == b"\xFF\xD8" and light_jpg[:2] == b"\xFF\xD8"
    dark_va = SPLASH_VA + 0x40
    light_va = (dark_va + len(dark_jpg) + 0x3F) & ~0x3F
    splash_end_va = light_va + len(light_jpg)
    assert splash_end_va <= BASE_VA + NEW_FW_SIZE, f"Splash overflows NEW_FW_SIZE: 0x{splash_end_va:08X}"
    splash_hdr = struct.pack("<6I", SPLASH_MAGIC, dark_va, len(dark_jpg), light_va, len(light_jpg), SPLASH_DURATION_MS)
    sh_off = FW_FILE_OFF + (SPLASH_VA - BASE_VA)
    d_off = FW_FILE_OFF + (dark_va - BASE_VA)
    l_off = FW_FILE_OFF + (light_va - BASE_VA)
    patched[sh_off : sh_off + len(splash_hdr)] = splash_hdr
    patched[d_off : d_off + len(dark_jpg)] = dark_jpg
    patched[l_off : l_off + len(light_jpg)] = light_jpg
    print(f"[OK] Embedded Style A splash @0x{SPLASH_VA:08X}: dark={len(dark_jpg)}B @0x{dark_va:08X}, light={len(light_jpg)}B @0x{light_va:08X}, dur={SPLASH_DURATION_MS}ms")

    assert struct.unpack_from("<I", patched, 0x20)[0] == 0x00288099
    struct.pack_into("<I", patched, 0x20, NEW_FW_SIZE)

    struct.pack_into("<I", patched, 0x0C, 0)
    new_crc = fast_crc32_mpeg2(patched)
    struct.pack_into("<I", patched, 0x0C, new_crc)
    print(f"[OK] Recomputed UPDF CRC: 0x{orig_crc:08X} -> 0x{new_crc:08X}")

    # Strict byte-level invariance checks
    assert len(patched) == len(orig_upd)
    assert patched[0x000000:0x00000C] == orig_upd[0x000000:0x00000C]
    assert patched[0x000010:0x000020] == orig_upd[0x000010:0x000020]
    assert patched[0x000024:0x040000] == orig_upd[0x000024:0x040000], "Bootloader / UPDF table modified!"
    assert patched[0x040000:hook1_off] == orig_upd[0x040000:hook1_off]
    assert patched[hook1_off + 4 : hook2_off] == orig_upd[hook1_off + 4 : hook2_off]
    assert patched[hook2_off + 4 : hook3_off] == orig_upd[hook2_off + 4 : hook3_off]
    assert patched[hook3_off + 4 : cave_start] == orig_upd[hook3_off + 4 : cave_start]
    assert patched[cave_end:0x3C0000] == orig_upd[cave_end:0x3C0000]
    assert patched[0x3C0000:] == orig_upd[0x3C0000:], "BANI/ROMA must be 100% untouched!"

    patched_bin_path = BUILD_DIR / "update_vid10010_v115.bin"
    patched_bin_path.write_bytes(patched)

    out_zip = BUILD_DIR / "F510S_vid10010_v115.zip"
    make_upgrade_zip(out_zip, "V1.15", orig_mcu, bytes(patched))
    print("[ALL PASS] V1.15 triple-FB cutout fix + splash + MSG_SET_GATE + dual-port built cleanly.")


if __name__ == "__main__":
    main()
