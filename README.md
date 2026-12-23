# Wuling Cluster（五菱液晶仪表工程）

五菱系列车型液晶仪表配套与车机 Android 端双端口（`TCP 10010` 视频流控制 / `TCP 10011` 车身与状态遥测）适配总工程。

## 目录结构

```text
wuling_cluster/
├── vehicles/                      # 车型目录（按车型细分）
│   └── f510s_starlight_s/         # 星光 S（F510S）
└── headunit_adapter/              # 仪表盘车机端适配目录（Android App / SDK / 调试工具）
    ├── docs/
    │   └── XG10_PROTOCOL.md       # 双端口开放通信协议与车身信号/故障灯位表规范
    ├── native_tools/              # 车机端命令行测试工具
    └── android/                   # Android 车机端投屏与车身状态适配工程
```

## 文档入口

- 仪表双端口开放通信协议规范：[XG10_PROTOCOL.md](headunit_adapter/docs/XG10_PROTOCOL.md)
