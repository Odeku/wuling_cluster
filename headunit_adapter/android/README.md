# 五菱液晶仪表车机聚合基座（Android · `WulingClusterHub`）

面向五菱系列车型的车机 Android 端仪表聚合基座与开放平台（默认适配 Android 9 / API 28，`arm64-v8a` / `armeabi-v7a`，`1920×1080` 横屏简约商务界面）。

## V2 主题工作室

首页只保留主题预览、投屏与模式选择。诊断和应用接入位于“设置”。在“更换主题”中可以从空白或副本开始，点击名称可改名。使用“＋ 新建”建立节点。长按树节点拖动可调整层序，拖入分组可改变父级。画布上长按可选重叠对象。点击左下角比例恢复 1∶1，双指缩放与平移。属性数值支持直接输入和步进调整。

“模拟车况”只作用于编辑预览。草稿自动保存在应用私有目录，“应用”才切换仪表。使用中的主题和上一版本会以副本打开。“我的主题”支持回退。查看[主题包格式、信号字典与示例](../docs/theme-v2/README.md)。

视频槽默认不画辅助框。在节点树中选中视频槽可查看并调整该槽位，切换到普通节点后辅助框消失。底部“槽位辅助线”可临时显示当前页所有可见槽位，离开工作室后重置。它与“模拟车况”里的“模拟视频”分开控制，不影响外部应用定位、投屏或导出。

### 编辑未点亮的灯

画布默认“淡显灯位”。点淡色图标，或在节点树选“只看灯”并按名称、信号键搜索。选中的灯临时常亮，闪烁暂停。点属性栏“放大定位”居中查看，拖中心移动，拖角缩放，也可以直接改 X、Y、宽和高。“适应”恢复全景。灯带是一个整体节点，独立灯位可用单个指示灯组件。

点工具栏“淡显灯位”可切换至“全部常亮”或“跟随模拟”。辅助显示仅在编辑画布生效，预览、导出和实际投屏始终使用原绑定。当前页以外的条件灯可从节点树选中临时查看。手动隐藏、上级隐藏、零不透明度或锁定仍会生效。

缺少系统文件选择器时可以直接在内置素材库选择。各车机的实际路径以素材库显示为准，Android 外部应用目录下的约定为

- `import_themes/` 存放 .wctheme.zip
- `import_assets/images/` 存放 PNG、WebP 或 JPEG
- `import_assets/fonts/` 存放 TTF 或 OTF
- `exports/` 存放导出的可编辑单文件主题

## 按需渲染与性能诊断

“设置 → 连接诊断”显示进程 CPU、车况到达频率、绘制、发送和首页预览帧率，以及保活、GC 和帧均耗时。100% CPU 表示占满一个逻辑核。统计约每秒更新一次，峰值取进程内最近 60 个采样窗口。采样只保留汇总数值，停止进程后清空。

- 目标帧率是动态画面的上限。首页可见时按需刷新镜像，最高约 10 fps。离开首页后停做镜像，后台无投屏时暂停绘制和编码，继续接收车况、维护订阅和回收过期图层。
- 主题按当前页、条件、灯位和绑定信号判断是否需要重画。主题替换后更新素材索引，昼夜或页面变化会重建静态底图。转向灯和车速插值有独立的唤醒时间，外部视频跟随新帧更新。
- 静态投屏时发送帧率可以为 0。合成线程在首帧确认且车况、视频源和当前会话都有效时，约每秒发送一次 PING。恢复会话时重新发送完整 JPEG。若接收端阻塞写入达 1 秒，关闭旧连接等待重连。
- 比较 CPU 时固定同一主题、分页、昼夜模式、帧率上限和 JPEG 质量。分别测试首页和后台、静止和动态车况、外部图层启停。应同时检查转向灯、告警、切页与失效回退，避免把丢帧或断流误判为性能提升。

### 局部绘制

应用主题时预先解析显示条件，建立从信号到节点的索引，包含父级的显示条件。车速、功率等数字变化时同时恢复旧文字和新文字占用的像素，再依照原有层序重画重叠节点。局部区域按 YUV 色度采样边界对齐。首页预览通过 TextureView 的缓冲队列显示，离开首页释放预览 Surface。

画面变化跨越半屏、局部区域超过 8 处、切换昼夜或分页、节点显隐变化及外部图层参与合成时可回到整帧绘制。NV21 缓存只在上一帧已转换且输出窗口一致时增量更新。发给仪表的每张 JPEG 仍是独立完整帧，现有主题包和仪表协议无需升级。

### 视频与订阅

- TCP 的局部开窗可以直接使用输入 JPEG。只支持单个可见图层、完全不透明、无圆角、窗口坐标为偶数、宽高为 16 的倍数、画面与窗口同尺寸且在屏内。输入还要满足单扫描 Baseline JPEG 4:2:0 和 384 KiB 限制，并通过帧头检查。TCP 图层默认带圆角，需要显式给出 `"cornerRadius": 0` 才能直通。直通时 JPEG 质量由输入端决定。
- 尺寸不匹配、透明、圆角、叠加、HUD 或编码格式不符合直通条件时，基座会在本地解码合成。仪表拒绝直通帧后，该图层改用本地编码，直到释放并重建。相同 JPEG 和图层参数只刷新存活时间。停止发送 3 秒后仍会清理图层，发送长度为 0 的帧可立即撤窗。
- AIDL Surface 只保留待绘制的最新一帧。WebSocket 与 AIDL 订阅者各自按序异步接收，连续待发快照可合并，分页和连接事件保持顺序。积压的有序事件达到队列上限时断开该慢客户端。AIDL 的 topicMask 决定哪些变化触发推送，仍传递完整 JSON。订阅全部主题时保留约每秒一次的静态快照，依赖新车况到达。

## 失效回退与恢复

- 10011 关闭后立即停止视频会话。静默或重复旧时间戳达到 1.8 秒同样失效。用仪表毫秒计数的前进判断新报文，允许 32 位计数自然回绕。只有收到新车况且显示权限仍开启，才会重新建立会话。
- 切换模式或开窗位置、尺寸时等待旧会话停止回执，再开启新会话。仪表端的 3 秒看门狗继续生效。
- 外部图层超过 3 秒没有新帧就释放。画中画或 HUD 失去最后一路可见画面时，保留所选模式并恢复原车显示。静态内容的生产者也要定期刷新，超时释放的 Surface 需要重新申请。
- 更新后的 SDK 使用 openOwnedVideoLayer 传入 Binder 生命周期令牌，生产进程退出会释放对应图层。原 openVideoLayer 接口继续保留，旧客户端可使用超时清理。
- 上述保护已在 Android 台架和软件模拟器上测试。请单独验证实际固件、车辆信号更新间隔和供电行为。

## 模块结构

```text
headunit_adapter/android/
├── cluster-sdk/       # 对外开放 SDK：AIDL 数据/视频接口、归一化车况模型与第三方接入封装
├── core-protocol/     # 多车型适配层：XG10 v1 编解码、VehicleAdapter、F510sAdapter、本地 WS(10021) & TCP(10020)
├── core-theme/        # 资产主题引擎：.wctheme 声明式组件树、主题仓库、克隆编辑与 ZIP 导入导出
├── core-renderer/     # 合成与编码引擎：NDK C++ 零拷贝 RGBA→NV21、多外部视频层合成、按需输出最高 30fps 的 Baseline YUV420 JPEG
├── app/               # 聚合基座主应用（前台常驻服务 + 简约商务 Compose 管理界面 + 可视化主题编辑器）
├── demo-client/       # 独立第三方示例 APK（演示 AIDL 订阅车况 + Surface 注入外部视频层）
└── demo-static-card/  # 第三方静态音乐/导航卡最小示例（宽屏/标准/迷你的响应式布局、低频 Canvas、心跳、清空与重连；见 docs/static-card-integration.md）
```

## 开放接口速览

### 1. 开放车况数据通道（只读）
- **Android AIDL（推荐）**：绑定 `org.wulingcluster.hub` 的 Action `org.wulingcluster.action.DATA_SERVICE`（`IClusterDataService`），支持按主题位图（`DRIVING` / `LAMPS` / `TPMS` / `CLUSTER_EVENTS`）与限频（1–20 Hz）订阅，亦可调用 `getLatestStateJson()` 同步取快照。
- **低频广播**：`org.wulingcluster.broadcast.PAGE_KEY`（方向盘分页键）、`THEME_CHANGED`（黑/白主题）、`FAULT_ALERT`（故障位图变更）。
- **跨语言本地接口**：
  - WebSocket 实时推送：`ws://127.0.0.1:10021/telemetry`（UTF-8 JSON）
  - HTTP 快照：`GET http://127.0.0.1:10021/state`

### 2. 开放外部视频合成通道
- **Android 同机 Surface（推荐）**：绑定 `org.wulingcluster.action.VIDEO_SERVICE`（`IClusterVideoService`），传入 `LayerSpec(layerId, x, y, width, height, zIndex, alpha, cornerRadius, slotName)` 获取标准 Android `Surface`；通过 `Presentation` / `VirtualDisplay` / `MediaCodec` / `Canvas` 绘制即可与仪表主题基底实时合成，并支持运行中调用 `updateVideoLayer()` 动态改坐标、尺寸与透明度。
- **跨语言 TCP 注入（`:10020`）**：发送帧 `[u32 BE magic=0x57435631][u32 BE metaLen][u32 BE jpegLen][UTF-8 JSON meta][JPEG]` 即可作为外部图层实时合成。

只做音乐/导航静态卡片？请先读 [第三方静态音乐 / 导航卡接入指南](docs/static-card-integration.md)：基座不提供音乐或导航信号，第三方需要自行取得数据并绘制；静态内容也必须小于 3 秒续帧。配套的最小实现见 [`demo-static-card`](demo-static-card)，它会根据 Surface 实际尺寸在宽屏双栏、标准上下与迷你紧凑三种布局间重排，可直接作为接入其他窗口尺寸的起点。

### 3. `.wctheme` 资产主题包格式
- 标准 ZIP 包或目录，包含 `manifest.json`、`layout.json`（声明 `BACKGROUND / IMAGE / TEXT / ARC_GAUGE / PROGRESS_BAR / LAMP / PAGE_CARD / VIDEO_SLOT` 坐标、黑/白双资产路径、字体、绑定字段与安全置顶开关）及 `assets/`、`fonts/`。
- App 支持直接导入 `.wctheme.zip`、克隆任意预设主题、在画布上拖拽调位置、替换背景/图标图片并导出分享。

## 编译与联调

```bash
# 编译基座 APK 与独立 Demo APK
gradle :app:assembleDebug :demo-client:assembleDebug :demo-static-card:assembleDebug :core-theme:testDebugUnitTest :core-protocol:testDebugUnitTest :core-renderer:testDebugUnitTest :app:lintDebug

# 配合离线模拟器 cluster_simulator 联调真机/台架车机
adb -s "$SERIAL" forward --no-rebind tcp:10010 tcp:10010
adb -s "$SERIAL" forward --no-rebind tcp:10011 tcp:10011
```

## 可选 JPEG 编码对照

普通构建默认使用 Android 系统编码器，可直接离线构建。以下只用于在 Linux 开发机上比较 ARM 设备的编码开销。在本目录运行，需安装 Android SDK CMake 3.22.1 和 NDK，设置 `ANDROID_HOME`。脚本下载并校验固定版本的 libjpeg-turbo 3.1.3 源码，交叉编译到本地 `build/jpeg-comparison`。

```bash
tools/prepare-jpeg.sh
gradle -PclusterTurboDir="$PWD/build/jpeg-comparison" -PclusterJpeg=yuv :app:assembleDebug
gradle -PclusterTurboDir="$PWD/build/jpeg-comparison" -PclusterJpeg=rgba :app:assembleDebug
gradle :app:assembleDebug
```

每次对比前保存相应 APK。固定车况、时间、主题和质量，分别统计进程 CPU 与接收帧数，并解码比对颜色及旧数字清除效果。`yuv` 复用局部转换后的 NV21。`rgba` 从 RGBA 直接编码，色彩范围与现有仪表路径有差异，仅供对照。两个实验构建都包含第三方许可说明文件。This software is based in part on the work of the Independent JPEG Group.
