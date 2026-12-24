# 五菱星光 S（F510S）仪表双端口固件构建工程（`V1.16`）

本目录包含五菱星光 S（F510S）液晶仪表的官方未改版 V1.05 原厂底包、纯 RX 扩展固件源码、风格 A 黑/白主题水印图、一键打包脚本、Unicorn 离线回归脚本以及升级包构建配置（`V1.16` 源码基于已实车验收的 `V1.15` 扩展）。

## 目录结构

```text
f510s_starlight_s/
├── orig_base/                  # 官方未修改 F510S V1.05 原厂底包（instrument.zip + 配置文件）
├── prebuilt/
│   ├── F510S_vid10010_v115.zip # 实车验收定版 V1.15 升级包
│   └── F510S_vid10010_v116.zip # 实车验收定版 V1.16 升级包（含 L1 显存截屏）
├── src/
│   ├── vid10010.c              # TCP 10010 视频流与 L1 抓拍 + TCP 10011 车身遥测 + 风格 A 水印 + 三缓冲挖孔修复
│   ├── vid10010.ld             # 12 KiB RX 链接脚本（0x20289000..0x2028BFFF）
│   └── crc_mpeg2.c             # UPDF CRC-32/MPEG-2 校验计算器源码
├── assets/
│   ├── splash_previews/        # 1280×480 风格 A 黑/白双主题欢迎水印源图
│   └── capture_previews/       # 实车 V1.16 L1 显存抓拍与 PiP 挖孔合成效果图
├── build_vid10010.py           # 一键编译、校验字节不变性并生成刷机包（兼容 GNU GCC 与 Android NDK Clang/LLD）
└── test_unicorn_v3.py          # 16 项 Unicorn ARM 离线仿真回归测试
```

## 核心特性（`V1.16`）

- 严格基于官方未改版 F510S V1.05 底包构建，Bootloader、`mcuapp.bin`、`BANI`、`ROMA`、`NEW_FW_SIZE (0x29B000)` 及原厂 `10001–10003` 端口保持 0 字节改动；
- 布局升级为 **12 KiB 纯 RX**（`0x20289000..0x2028BFFF`）、4 KiB `G_CUTOUT` RW 区（`0x2028C000`）与 56 KiB RO 水印区（`0x2028D000..0x2029AFFF`）；
- 新增 **`TCP 10010`** Layer-1 按需显存截屏（`CAP_FB_CAPTURE = 0x80`，能力位图 `0xFF`）：收到 `MSG_CAPTURE_REQ (0x15, 0B)` 后分 **120 片** `MSG_CAPTURE_DATA (0x82)`（每片 4 行 = `8 + 20,480 B`）回传最近推送的 L1 显存（非原子尽力快照，`CAPTURE_FLAG_REFRESHED` 标记抓拍期间撕裂），完成后回唯一终结 `MSG_ACK (0x15, err=0)`；含 `FR_SO_SNDTIMEO=100ms` 与 2.5 s 有界发送超时、严格三缓冲校验及不延长 3 s 看门狗保护；
- 完整保留 `V1.15` 全部能力（全屏 / PiP / 暗底抠图 HUD、`30 fps` 硬解、3 s 看门狗、2.5 s 五分页手势 + 1 s 冷却、黑/白双主题 2 s 欢迎水印、`MSG_SET_GATE`、`TCP 10011` 184 B 车身遥测）；
- 完整协议规范见：[XG10_PROTOCOL.md](../../headunit_adapter/docs/XG10_PROTOCOL.md)。

## 本地构建与仿真验证

需安装 `arm-linux-gnueabihf-gcc` + `gcc`（或 Android NDK `clang`/`ld.lld`/`llvm-objcopy`/`llvm-objdump`，缺失 `gcc` 时自动启用纯 Python CRC-32/MPEG-2）及 Python 3（运行仿真回归需 `unicorn`）：

```bash
cd vehicles/f510s_starlight_s

# 1. 编译并打包 build/F510S_vid10010_v116.zip
python3 build_vid10010.py

# 2. 运行 16 项 Unicorn ARM 离线回归测试
python3 test_unicorn_v3.py
```
