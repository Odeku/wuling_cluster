# 五菱星光 S（F510S）仪表双端口固件构建工程（`V1.15`）

本目录包含五菱星光 S（F510S）液晶仪表的官方未改版 V1.05 原厂底包、纯 RX 扩展固件源码、风格 A 黑/白主题水印图、一键打包脚本、Unicorn 离线回归脚本以及已实车验收的 `V1.15` 成品刷机包。

## 目录结构

```text
f510s_starlight_s/
├── orig_base/                  # 官方未修改 F510S V1.05 原厂底包（instrument.zip + 配置文件）
├── prebuilt/
│   └── F510S_vid10010_v115.zip # 实车验收定版 V1.15 升级包
├── src/
│   ├── vid10010.c              # TCP 10010 视频流 + TCP 10011 车身遥测 + 风格 A 水印 + 三缓冲挖孔修复
│   ├── vid10010.ld             # 链接脚本
│   └── crc_mpeg2.c             # UPDF CRC-32/MPEG-2 校验计算器源码
├── assets/splash_previews/     # 1280×480 风格 A 黑/白双主题欢迎水印源图
├── build_vid10010.py           # 一键编译、校验字节不变性并生成刷机包
└── test_unicorn_v3.py          # 13 项 Unicorn ARM 离线仿真回归测试
```

## 核心特性（`V1.15`）

- 严格基于官方未改版 F510S V1.05 底包构建，Bootloader、`mcuapp.bin`、`BANI`、`ROMA` 及原厂 `10001–10003` 端口保持 0 字节改动；
- 新增 **`TCP 10010`**（全屏 / 局部画中画 / 暗底抠图 HUD、`30 fps` 硬解、3 秒看门狗、2.5 秒方向盘五分页手势 + 1 秒冷却、黑/白双主题 2 秒欢迎水印、`MSG_SET_GATE` 持久化恢复）与 **`TCP 10011`**（变化 ≤ 50 ms 推送 184 B 车身实时数据、30+ 故障指示灯、分页号与精确 `disp_mode`）；
- 完整协议规范见：[XG10_PROTOCOL.md](../../headunit_adapter/docs/XG10_PROTOCOL.md)。

## 本地构建与仿真验证

需安装 `gcc`、`arm-linux-gnueabihf-gcc`（ARMv7 交叉工具链）及 Python 3（运行仿真回归需 `unicorn`）：

```bash
cd vehicles/f510s_starlight_s

# 1. 编译并打包 build/F510S_vid10010_v115.zip
python3 build_vid10010.py

# 2. 运行 13 项 Unicorn ARM 离线回归测试
python3 test_unicorn_v3.py
```
