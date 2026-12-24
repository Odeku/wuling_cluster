# 五菱液晶仪表车机聚合基座（Android · `WulingClusterHub`）

面向五菱系列车型的车机 Android 端仪表聚合基座与开放平台（默认适配 Android 9 / API 28，`arm64-v8a` / `armeabi-v7a`，`1920×1080` 横屏简约商务界面）。

## V2 主题工作室

首页只保留主题预览、投屏与模式选择。诊断和应用接入位于“设置”。在“更换主题”中可以从空白或副本开始，点击名称可改名。使用“＋ 新建”建立节点。长按树节点拖动可调整层序，拖入分组可改变父级。画布上长按可选重叠对象。点击左下角比例恢复 1∶1，双指缩放与平移。属性数值支持直接输入和步进调整。

“模拟车况”只作用于编辑预览。草稿自动保存在应用私有目录，“应用”才切换仪表。使用中的主题和上一版本会以副本打开。“我的主题”支持回退。查看[主题包格式、信号字典与示例](../docs/theme-v2/README.md)。

缺少系统文件选择器时可以直接在内置素材库选择。各车机的实际路径以素材库显示为准，Android 外部应用目录下的约定为

- `import_themes/` 存放 .wctheme.zip
- `import_assets/images/` 存放 PNG、WebP 或 JPEG
- `import_assets/fonts/` 存放 TTF 或 OTF
- `exports/` 存放导出的可编辑单文件主题

## 模块结构

```text
headunit_adapter/android/
├── cluster-sdk/       # 对外开放 SDK：AIDL 数据/视频接口、归一化车况模型与第三方接入封装
├── core-protocol/     # 多车型适配层：XG10 v1 编解码、VehicleAdapter、F510sAdapter、本地 WS(10021) & TCP(10020)
├── core-theme/        # 资产主题引擎：.wctheme 声明式组件树、主题仓库、克隆编辑与 ZIP 导入导出
├── core-renderer/     # 合成与编码引擎：NDK C++ 零拷贝 RGBA→NV21、多外部视频层合成、30fps Baseline YUV420 JPEG
├── app/               # 聚合基座主应用（前台常驻服务 + 简约商务 Compose 管理界面 + 可视化主题编辑器）
└── demo-client/       # 独立第三方示例 APK（演示 AIDL 订阅车况 + 零拷贝 Surface 注入外部视频层）
```

## 开放接口速览

### 1. 开放车况数据通道（只读）
- **Android AIDL（推荐）**：绑定 `org.wulingcluster.hub` 的 Action `org.wulingcluster.action.DATA_SERVICE`（`IClusterDataService`），支持按主题位图（`DRIVING` / `LAMPS` / `TPMS` / `CLUSTER_EVENTS`）与限频（1–20 Hz）订阅，亦可调用 `getLatestStateJson()` 同步取快照。
- **低频广播**：`org.wulingcluster.broadcast.PAGE_KEY`（方向盘分页键）、`THEME_CHANGED`（黑/白主题）、`FAULT_ALERT`（故障位图变更）。
- **跨语言本地接口**：
  - WebSocket 实时推送：`ws://127.0.0.1:10021/telemetry`（UTF-8 JSON）
  - HTTP 快照：`GET http://127.0.0.1:10021/state`

### 2. 开放外部视频合成通道
- **Android 同机零拷贝（推荐）**：绑定 `org.wulingcluster.action.VIDEO_SERVICE`（`IClusterVideoService`），传入 `LayerSpec(layerId, x, y, width, height, zIndex, alpha, cornerRadius, slotName)` 获取标准 Android `Surface`；通过 `Presentation` / `VirtualDisplay` / `MediaCodec` / `Canvas` 绘制即可与仪表主题基底实时合成，并支持运行中调用 `updateVideoLayer()` 动态改坐标、尺寸与透明度。
- **跨语言 TCP 注入（`:10020`）**：发送帧 `[u32 BE magic=0x57435631][u32 BE metaLen][u32 BE jpegLen][UTF-8 JSON meta][JPEG]` 即可作为外部图层实时合成。

### 3. `.wctheme` 资产主题包格式
- 标准 ZIP 包或目录，包含 `manifest.json`、`layout.json`（声明 `BACKGROUND / IMAGE / TEXT / ARC_GAUGE / PROGRESS_BAR / LAMP / PAGE_CARD / VIDEO_SLOT` 坐标、黑/白双资产路径、字体、绑定字段与安全置顶开关）及 `assets/`、`fonts/`。
- App 支持直接导入 `.wctheme.zip`、克隆任意预设主题、在画布上拖拽调位置、替换背景/图标图片并导出分享。

## 编译与联调

```bash
# 编译基座 APK 与独立 Demo APK
gradle :app:assembleDebug :demo-client:assembleDebug :core-theme:testDebugUnitTest :app:lintDebug

# 配合离线模拟器 cluster_simulator 联调真机/台架车机
adb -s "$SERIAL" forward --no-rebind tcp:10010 tcp:10010
adb -s "$SERIAL" forward --no-rebind tcp:10011 tcp:10011
```
