# 五菱液晶仪表车机聚合基座（Android · `WulingClusterHub`）

面向五菱系列车型的车机 Android 端仪表聚合基座与开放平台（默认适配 Android 9 / API 28，`arm64-v8a` / `armeabi-v7a`，`1920×1080` 横屏简约商务界面）。

## F510S 内置主题与核心能力

- **4 套新增 F510S 内置主题**：
  - `AURORA WING · 流光翼境 (L3.1)`（`preset_f510s_l31_aurora_wing`）：2×2 昼夜光学色板、三态 45 灯安全顶栏，以及实时地图 / 音乐 / TPMS 舞台智能仲裁。
  - `全屏导航 · 沉浸飞屏`（`preset_f510s_fullscreen_amap`）：1280×480 全幅高德地图飞屏与四区羽化，失帧时平滑回退至原生舞台。
  - `官方导航 · 矢量仪表`（`preset_f510s_amap_nav_vector`）：基于高德 9.5 官方协议的中央 520×314 自绘巡航 / 导航 / 车道态势矢量示意图，零飞屏依赖。
  - `F510S 全图标精密预览（bmw-m）`（`preset_f510s_all_icons_preview`）：45 盏安全灯全览与深黑三栏座舱预览。
- **F510S 安全接管与 45 灯顶栏**：上述内置主题自带 45 灯不可遮挡安全顶栏及完整性校验；传统预设与 V2 自定义主题默认不强制覆盖安全顶栏，支持在设置中按需开启。
- **高德 9.5 1002 飞屏（默认关闭）**：需在界面手动开启，且依赖车机本机 `127.0.0.1:5557` ADB 通道；未开启或无飞屏通道时，可直接使用零飞屏依赖的“官方导航 · 矢量仪表”主题。
- **可选同签名音乐桥接**：支持绑定同签名外部宿主提供的曲目、进度与歌词桥接服务；未安装或未授权对应宿主时自动静默待机，不影响仪表核心显示。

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
- 主题按当前页、条件、灯位和绑定信号判断是否需要重画。主题替换后更新素材索引，昼夜或页面变化会选择对应的静态底图。转向灯和车速插值有独立的唤醒时间，外部视频跟随新帧更新。
- 静态投屏时发送帧率可以为 0。合成线程在首帧确认且车况、视频源和当前会话都有效时，约每秒发送一次 PING。恢复会话时重新发送完整 JPEG。若接收端阻塞写入达 1 秒，关闭旧连接等待重连。
- 比较 CPU 时固定同一主题、分页、昼夜模式、帧率上限和 JPEG 质量。分别测试首页和后台、静止和动态车况、外部图层启停。应同时检查转向灯、告警、切页与失效回退，避免把丢帧或断流误判为性能提升。

### 主题烘焙与性能检查

在主题库的“预览与管理”中选择“性能检查”，或在编辑器预览按钮旁打开检查。结果使用所选分页、昼夜模式和模拟车况，熄灭的灯仍能响应真实信号。检查显示节点数量、并入底图的静态组件、独立绘制项、固定底弧、遮挡与条件冲突。图片内存按当前可见节点引用的去重图片和采样尺寸估算，不代表进程 PSS。高频、事件、置顶三个统计可以重叠。

首次导入、手动保存草稿、应用和启动时会为当前车型准备绘制方案。草稿不完整时可继续编辑，应用前仍需校验。自动保存仅写入文档。每个目标车型先选择对应布局并换算坐标，再展平父子节点、继承显示条件。原始节点、视频槽和素材始终保留在工程及导出包内。

- 永久隐藏、完全透明、相互矛盾的父子条件、空静态文本及确定完全在屏外的绘制项可以从运行时跳过。普通静态装饰允许裁剪，动态数据、车速、告警和视频槽仍受位置校验约束。未裁剪的旧版文本使用保守边界。
- 灯位、条件图片和有绑定的组件独立更新。只有越过所有较低动态节点都不会重叠的普通静态装饰才可并入底图。完全遮挡剔除只使用能够证明不透明且覆盖全部像素的静态层。置顶层和外部视频保持原顺序。
- 信号索引先定位可能变化的节点。局部重画按 8 × 6 网格取候选集合，再检查实际像素边界，按原绘制顺序去重。临时熄灭的告警继续监听信号，隐藏时用原来占用的区域恢复背景。
- 应用私有缓存目录 `cache/theme-bakes` 保存分层方案和无损静态底图。方案最多 64 份、合计 2 MiB，底图最多 16 份、合计 8 MiB。底图按页和昼夜区分，只在 P 挡零车速时尝试读写，后台一次最多写一份。行驶中切页直接重建当前底图，无需等待磁盘缓存。缓存不记录实时车况或外部视频。
- 缓存键包含编译器版本、目标车型、系统版本和语言、实际渲染分辨率、布局和素材内容。缓存缺失或校验失败时重新生成，存储不可用时仍可渲染。变更编译规则或静态绘制结果时同步更新 `BakeCache.VERSION`。

### 局部绘制

应用主题时预先解析显示条件，建立从信号到节点的索引，包含父级的显示条件。车速、功率等数字变化时同时恢复旧文字和新文字占用的像素，再依照原有层序重画重叠节点。局部区域按 YUV 色度采样边界对齐。首页预览通过 TextureView 的缓冲队列显示，离开首页释放预览 Surface。

- 节点和父分组隐藏时，按旧位置擦除文字、图片或灯位。进度条覆盖移动端和受影响的圆角，跨低电量阈值时更新整段填充。弧形表覆盖新旧彩色弧线、端帽和经过的极值，固定底弧可在层序允许时缓存。分页卡片只更新有变化的行、胎压格或告警条。
- 每个相交组件每帧最多绘制一次。相交组件按完整轮廓绘制，避免裁剪改变抗锯齿。半透明组件仍按整组混合。视频移动、隐藏或退出时，先恢复旧位置，再按原顺序合成重叠图层和置顶告警。
- 变化区域合并后超过半屏、局部区域超过 8 处、切换昼夜或分页时回到整帧绘制。仅当上一帧已转换且输出窗口一致时才增量更新 NV21。现有主题包和仪表协议无需升级。

### 合成内存与回收

- 后台全屏主题保留一份完整的 NV21 画面。上一帧已转换且窗口相同时，直接在主画布重画相交组件，只读取变化区域。区域外的 RGBA 可能包含越界绘制，恢复首页预览前会完整重画。前台预览需要完整 RGBA，遇到跨区轮廓时才分配临时画布，离开预览后释放。切换输出窗口、转换失败或跳过转换后，若没有完整画面可用就重新绘制。
- 画布和编码器按需创建。纯 JPEG 直通且无预览时无需画布，预览单独运行时无需编码器。连续 5 秒没有投屏和预览时，合成线程释放画布、主题缓存与原生编码器。投屏中的静态驻车仍保留完整画面和正常的保活逻辑。
- 显示主题时，图片按所有页面和昼夜模式下最大的使用尺寸选择采样率。仅对至少 512 × 512 像素面积且双轴均有至少四倍余量的图片降采样，保留至少两倍目标尺寸。主题包和编辑器仍使用原始素材。
- 已合成到底图且无需单独绘制的大图片首次可释放，再次需要的图片驻留在有容量上限的缓存中。昼夜切换清除另一套独有图片。收到系统内存压力通知后在合成线程清理可重建资源，保留投屏所需的当前像素。编辑器退出时清除缓存引用。

### 分段 JPEG

F510S 在 1280×480 全屏主题模式下可以复用已编码的静态图像区域。每段宽 320、高 16 像素，对应 JPEG 4:2:0 的 20 个 MCU（最小编码单元）。新帧只批量压缩发生变化的分段，再和缓存按顺序拼成一张完整的 Baseline JPEG。每帧均可独立解码，无需接收端保存上帧。重启标记会略微增加传输量。

- RGBA 转换时直接比较新旧亮度和色度，标记发生变化的分段并原位更新 NV21。分段编码复用这些标记，省去另一份历史画面和整段比较。若量化后的 JPEG 仍完全一致，且同一会话、同一质量已有成功发送的基准帧，则跳过重复发送。跳过发送不会推迟保活期限。首帧、重连、换窗、质量变化和发送失败后仍需发真实画面。
- 诊断页中的“重编”显示最近一秒实际重编段数与候选段数。“跳过重复”统计省下的整帧发送。首次建缓存时全部 120 段均计入。1280×480 下，NV21 缓冲约 0.88 MiB，常驻增量编码工作区最多约 0.44 MiB。首次建缓存和重新建缓存时额外临时申请约 0.88 MiB，用完即释放。这些数字不含画布、JPEG 数据或系统分配器开销。
- 仪表没有专门声明分段解码能力。连接后仅在有新车况、原始挡位为 P 且速度为 0 时，用实际画面的完整 JPEG 试发并要求回执。只有当前会话中序号匹配的成功回执才能启用。行驶中首次连接先沿用常规编码。
- 试发时断线、拒绝或约 800 ms 内未收到匹配回执，将在当前驱动实例停用分段功能。重新建立正常会话后恢复常规推送。试发不会改变用户的投屏开关。诊断页可查看试发状态、局部绘制和分段缓存复用次数。
- 变化量超过 60 个分段、全屏视频、非全屏主题模式或无法安全复用时，走常规编码或重新生成完整缓存。改变质量、窗口、主题或跳过中间帧时，下一次复用之前必须重新建立缓存。保留 384 KiB 帧上限和现有失效回退。
- 通过 `-PclusterJpeg=android` 可构建只使用系统编码的版本，用于对照或排除兼容性问题。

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
- **跨语言本地接口（默认关闭，需手动开启）**：
  - 安全默认收紧：TCP `:10020` 与 WS/HTTP `:10021` 开放服务默认关闭，需在“设置”中手动开启本机调试端口，且仅监听 `127.0.0.1` 回环地址。
  - WebSocket 实时推送：`ws://127.0.0.1:10021/telemetry`（UTF-8 JSON）
  - HTTP 快照：`GET http://127.0.0.1:10021/state`

### 2. 开放外部视频合成通道
- **Android 同机 Surface（推荐）**：绑定 `org.wulingcluster.action.VIDEO_SERVICE`（`IClusterVideoService`），传入 `LayerSpec(layerId, x, y, width, height, zIndex, alpha, cornerRadius, slotName)` 获取标准 Android `Surface`；通过 `Presentation` / `VirtualDisplay` / `MediaCodec` / `Canvas` 绘制即可与仪表主题基底实时合成，并支持运行中调用 `updateVideoLayer()` 动态改坐标、尺寸与透明度。
- **跨语言 TCP 注入（`127.0.0.1:10020`，需手动开启本机调试端口）**：发送帧 `[u32 BE magic=0x57435631][u32 BE metaLen][u32 BE jpegLen][UTF-8 JSON meta][JPEG]` 即可作为外部图层实时合成。

只做外部音乐/导航静态卡片？请先读 [第三方静态音乐 / 导航卡接入指南](docs/static-card-integration.md)：除上述 F510S 内置的高德 9.5 官方协议矢量导航与可选同签名音乐桥接外，面向第三方开放的静态卡片通道本身不代为下发音乐或导航数据源，第三方仍需自行取得数据并绘制，且静态内容必须小于 3 秒续帧。配套的最小实现见 [`demo-static-card`](demo-static-card)，它会根据 Surface 实际尺寸在宽屏双栏、标准上下与迷你紧凑三种布局间重排，可直接作为接入其他窗口尺寸的起点。

### 3. `.wctheme` 资产主题包格式
- 标准 ZIP 包或目录，包含 `manifest.json`、`layout.json`（声明 `BACKGROUND / IMAGE / TEXT / ARC_GAUGE / PROGRESS_BAR / LAMP / PAGE_CARD / VIDEO_SLOT` 坐标、黑/白双资产路径、字体、绑定字段与安全置顶开关）及 `assets/`、`fonts/`。
- App 支持直接导入 `.wctheme.zip`、克隆任意预设主题、在画布上拖拽调位置、替换背景/图标图片并导出分享。

## 编译与联调

```bash
# 编译基座 APK 与独立 Demo APK
gradle :app:assembleDebug :demo-client:assembleDebug :demo-static-card:assembleDebug :core-theme:testDebugUnitTest :core-protocol:testDebugUnitTest :core-renderer:testDebugUnitTest :app:lintDebug

# 在指定 Android 测试设备上逐像素比较局部更新和完整绘制
gradle :core-theme:assembleDebugAndroidTest :core-renderer:assembleDebugAndroidTest
adb -s "$SERIAL" install -r -t core-theme/build/outputs/apk/androidTest/debug/core-theme-debug-androidTest.apk
adb -s "$SERIAL" shell am instrument -w org.wulingcluster.theme.test/androidx.test.runner.AndroidJUnitRunner
adb -s "$SERIAL" install -r -t core-renderer/build/outputs/apk/androidTest/debug/core-renderer-debug-androidTest.apk
adb -s "$SERIAL" shell am instrument -w org.wulingcluster.renderer.test/androidx.test.runner.AndroidJUnitRunner

# 配合离线模拟器 cluster_simulator 联调真机/台架车机
adb -s "$SERIAL" forward --no-rebind tcp:10010 tcp:10010
adb -s "$SERIAL" forward --no-rebind tcp:10011 tcp:10011
```

### 可选构建参数（NDK 与外部签名）

- **NDK 版本覆盖**：`app` 与 `core-renderer` 默认使用 NDK `26.1.10909125`。若本机安装了更高版本 NDK，可通过 Gradle 参数 `-Pcluster.ndkVersion=<version>`，或在 `local.properties` / `app/local.properties` 中写入 `cluster.ndkVersion=<version>` 覆盖。
- **外部正式签名**：
  - Gradle 属性：`-Pcluster.signingPropsFile=<path>`（也可写入 `local.properties` / `app/local.properties`）、`-Pcluster.requireExternalSigning=true`（兼容旧名 `-Pcluster.requireLauncherSigning=true`）、`-Pcluster.signDebugWithLauncher=true`。
  - 环境变量：`WULING_CLUSTER_REQUIRE_EXTERNAL_SIGNING=true`，以及 `WULING_CLUSTER_SIGN_STORE_FILE`、`WULING_CLUSTER_SIGN_STORE_PASSWORD`、`WULING_CLUSTER_SIGN_KEY_ALIAS`、`WULING_CLUSTER_SIGN_KEY_PASSWORD`。
  - 未配置外部签名时，Release 默认回退到本机 debug 签名；设置强制开关后若缺项或 keystore 不可读将立即中断构建。

## 分段编码与性能构建

在本目录运行。普通离线构建在已准备完整 ARM 编码库时自动使用分段编码，缺少库时使用 Android 系统编码。x86_64 模拟器继续使用系统编码。Gradle 配置阶段输出所选的 `Cluster JPEG encoder`。为确保测量的确启用了新编码器，性能测试显式指定 `-PclusterJpeg=restart`。此时若库未就绪，Gradle 将提示如何准备。

Linux 开发机需安装 Android SDK CMake 3.22.1 和 NDK，设置 `ANDROID_HOME`。准备脚本首次下载并校验固定版本的 libjpeg-turbo 3.1.3，再交叉编译到 `build/jpeg-comparison`。清除该目录后重新准备。主机回归测试还需系统 CMake 和 C++17 编译器。

```bash
tools/prepare-jpeg.sh
tools/test-restart.sh
gradle -PclusterJpeg=restart :app:assembleDebug :app:assembleBenchmark
```

`app/build/outputs/apk/benchmark/app-benchmark.apk` 基于 Release，开启 R8 代码优化并保留 SDK、AIDL 和 JNI 入口。该包与 Debug 同应用 ID，使用本机调试签名，仅供同一测试设备覆盖安装。生产分发需使用正式签名。对比时固定主题、分页、时间、车况轨迹和 JPEG 质量，先在相同构建类型下比较 CPU 和实际接收帧率，再单独观察 R8 的影响。用解码后的像素校验图片，带重启标记的文件与常规 JPEG 的二进制内容会不同。

### 其他可选编码器

```bash
gradle -PclusterJpeg=android :app:assembleDebug
gradle -PclusterJpeg=yuv :app:assembleDebug
gradle -PclusterJpeg=rgba :app:assembleDebug
```

可用 `-PclusterTurboDir="/path/to/prepared-directory"` 指定已准备的库目录。每次对比前保存相应 APK。`yuv` 复用局部转换后的 NV21 并重新压缩整张图片。`rgba` 从 RGBA 直接编码，色彩范围与现有仪表路径有差异，仅供对照。使用 libjpeg-turbo 的构建包含第三方许可说明文件。This software is based in part on the work of the Independent JPEG Group.
