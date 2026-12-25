# 第三方静态音乐 / 导航卡接入指南

本文面向第三方 Android 应用开发者：你的应用已经有音乐信息（歌名、歌手、播放状态、歌词等）或导航信息（转向、距离、路名等），希望把它们画成一张低刷新率的静态卡片，显示在五菱仪表基座（`org.wulingcluster.hub`）的外部图层上。

配套的最小可运行示例在 [`demo-static-card`](../demo-static-card)。它不依赖 Compose，也不包含任何商业地图或音乐 SDK，只演示图层生命周期、750 ms 心跳和 Canvas 绘制；同一份内容还会按 Surface 的实际尺寸在宽屏、标准、迷你三种布局间自动重排。

> 对应上游 `main` 的 `fa7affa`：`cluster-sdk` 的 `IClusterVideoService` / `ClusterHubClient` 与 `core-renderer` 的 `ExternalVideoManager`。实现细节以后以源码为准。

## 1. 先明确边界

能做的：

- 你的应用自己获取音乐/导航数据，自己决定布局，把卡片画到 SDK 返回的标准 Android `Surface` 上。
- 基座把这一路像素与仪表主题合成。支持圆角、透明度、位置、尺寸和 `zIndex`。
- 适合低频内容：一首歌的信息在播放/暂停、切歌时才变；导航卡在指令或距离变化时才变；歌词可以在当前行变化时变。没有变化时继续送同一画面的心跳即可。

不能做的：

- 基座不提供音乐元数据、封面、歌词、转向、距离、路名等信号。`connectData()` 订阅的是车况，不是媒体或导航。这些数据必须由你的应用通过自己的 SDK、蓝牙、网络或本地存储获得。
- Surface 是像素合成，不是原生控件/文本注入；基座不会替你排版、做进度条或解析歌词。
- 不要用外部图层遮挡或替代原车安全信息（挡位、车速、故障灯、告警弹窗等）。示例里的坐标和假数据只用于开发预览；进入实车或发布主题前，应按实际屏幕、主题和驾驶场景选择不干扰阅读的位置，必要时应由基座提供/主题预留槽位。行驶中不要要求驾驶员操作示例按钮。

## 2. 接入前准备

1. 车机已安装并运行基座 `org.wulingcluster.hub`。
2. 应用的 `AndroidManifest.xml` 声明包可见性（Android 11+）：

   ```xml
   <queries>
       <package android:name="org.wulingcluster.hub" />
   </queries>
   ```

3. 应用依赖本仓库的 `cluster-sdk`（示例模块用 `implementation(project(":cluster-sdk"))`；独立仓库可引用同一 SDK 的构建产物/AAR）。
4. 如果基座启用了接入白名单，需要先在基座侧允许你的包名；否则 `openVideoLayer()` 会返回 `null`。这是正常的拒绝路径，不是重试就能绕过的错误。

## 3. 生命周期总览

```text
bindService(ACTION_VIDEO_SERVICE)
        │
        ▼
onConnected ──► 启动绘制线程
        │              │
        │              ├─ openVideoLayer(LayerSpec) ──► Surface
        │              ├─ lockCanvas ─► 画卡片 ─► unlockCanvasAndPost
        │              ├─ 每 750 ms 重复绘制/提交（即使像素没变）
        │              └─ 无内容/失败/退出时 closeVideoLayer
        ▼
onDisconnected ──► 丢弃旧 Surface 引用；重连后重新 open + 重画
```

推荐直接用 `ClusterHubClient.connectVideo(listener)` 绑定视频服务，用 `openVideoLayer()` / `closeVideoLayer()` 管理图层；`clientPackage` 会由 SDK 自动填入。

## 4. 最小实现：`demo-static-card`

模块路径：[`demo-static-card`](../demo-static-card)，入口 [`StaticCardActivity.kt`](../demo-static-card/src/main/java/org/wulingcluster/demo/staticcard/StaticCardActivity.kt)。

```bash
# 在 headunit_adapter/android 目录
gradle :demo-static-card:assembleDebug

# 产物（按实际构建目录）安装到测试车机或台架
adb install -r demo-static-card/build/outputs/apk/debug/demo-static-card-debug.apk
```

打开后是“静态音乐 / 导航卡 · 外部图层示例”：

- 下一条示例：只改应用内的假数据（音乐、导航、播放状态）。画面在下一拍心跳更新，不需要重新申请图层。
- 清空卡片：停止绘制并关闭图层，释放 Surface。
- 恢复显示：重新绑定状态就绪后重新申请图层，显示当前示例。

### 4.1 图层标识、主题槽位与后备尺寸

```kotlin
val layerSpec = LayerSpec(
    layerId = "org.wulingcluster.demo.staticcard.music_nav",
    title = "静态音乐导航卡",
    x = 320, y = 48, width = 640, height = 384,
    zIndex = 20, alpha = 0.97f, cornerRadius = 0f,
    slotName = "center",
)
```

- `layerId` 应当稳定且带你的包名前缀，避免和其他应用冲突。重复用同一个 `layerId` 打开会替换旧图层。`ClusterHubClient` 用死亡令牌清理进程退出的图层；仍建议正常退出时显式关闭。
- 示例填 `slotName = "center"`：当活动主题有同名 `VideoSlot` 时，基座用槽位的位置、宽高和圆角覆盖后备矩形；`cornerRadius = 0f` 表示沿用槽位圆角。没有命中槽位或主题时，`x/y/width/height` 作为后备合成矩形，尺寸仍会限制在屏幕内。后备值不是实车安全位置推荐；若主题不存在同名槽位，要另外确认可见性。
- 仓库内置主题已经提供多种 `center` 槽位，所以同一份示例可以适配不同的仪表布局：

  | 内置布局 | 主题里请求的槽位 | 界面上的尺寸标注 | 示例采用的阅读顺序 |
  | --- | --- | --- | --- |
  | 居中默认布局 | 640×384 | 640×384 | 上下分区：音乐在上、导航在下 |
  | 全景导航宽屏 | 840×424 | 840×420 | 左右双栏：音乐在左、导航在右 |
  | 双环运动迷你 | 460×208 | 460×200 | 紧凑单列：音乐在上、导航压成一行 |

  这些数字来自公开主题定义，说明“同一个槽位名”并不保证永远是一种尺寸；应用不应按主题名称写死宽高。
- `Canvas.width / height` 才是当前帧的真实像素尺寸，可能因基座归一化、主题版本或主题切换而与主题标注相差几像素。示例每帧读取真实画布再选布局，状态栏会显示 `实际宽×高 · 布局名`，便于真机核对。
- 改宽度/高度时请注意：`updateVideoLayer(spec)` 可以更新位置、层级、透明度、可见性等，但当前实现不会重建 `ImageReader` 的像素缓冲；只改 `width/height` 会改变合成目标/裁剪缩放，不等于重新分配缓冲。需要改变绘制分辨率/卡片大小时，稳妥做法是 `closeVideoLayer(layerId)` 后用新尺寸重新 `openVideoLayer()`。示例打开后不调用 `updateVideoLayer()`；如果切换主题导致实际槽位尺寸变化，应关闭旧层后重新打开，而不是把一种画布拉伸到另一种尺寸。

### 4.2 适配其他窗口尺寸的思路

示例只有一份内容快照 `CardSnapshot`，但在绘制前多了两步：读真实尺寸、选择排版。布局计算集中在 [`StaticCardLayout.kt`](../demo-static-card/src/main/java/org/wulingcluster/demo/staticcard/StaticCardLayout.kt)，不依赖 Android 类，可以直接用 JVM 单元测试验证。

1. 按真实画布选形态：`StaticCardLayout.fromSurface(width, height)` 只接收 `Canvas` 的宽高。示例的规则是：宽度至少 760 px 且宽高比至少 1.75 时用 `WIDE`；否则宽度小于 560 px 或高度小于 260 px 时用 `COMPACT`；其余用 `STANDARD`。这些阈值只是示例的排版选择，不是基座协议限制，其他应用完全可以采用不同的断点。
2. 用一条基准尺度统一缩放：每种形态各有参考尺寸，`unit = min(实际宽 / 参考宽, 实际高 / 参考高)`。边距、间距、字号和徽章大小都乘以 `unit`；多出的宽或高则留给面板伸展，因此 840×420 与 840×424 都能正常显示，不会裁掉底部。
3. 同一内容换阅读顺序：
   - `WIDE`（参考 840×420）：外边距 24、栏间距 24；左侧音乐面板占可用宽度的约 38%，右侧是导航面板。音乐信息在左栏垂直居中，转向徽章与距离/路名在右栏并排居中。
   - `STANDARD`（参考 640×384）：外边距 22、上下间距 16；上方音乐面板占内容高度的约 44%，下方留给导航。适合接近 5:3 的居中窗口，避免把长条内容压扁。
   - `COMPACT`（参考 460×200）：左右边距 16，上方音乐区从顶部留白到约 108 px 处，中间细线分隔，下方导航区占满剩余高度。保留状态、歌名、歌手、转向徽章、距离和路名，但把导航压进同一行；460×208 多出的高度给导航区。
4. 让文本自己证明放得下：每档形态定义相对字号（例如宽屏标题约 27×unit、距离约 40×unit；迷你标题约 25×unit、距离约 27×unit），所有标题、歌手、徽章动作和路名都先 `measureText`，超宽再用省略号。迷你布局还给距离设最大宽度，避免长距离文案把路名挤没。新增文案或切换真实数据源后，应在目标尺寸逐条检查。
5. 溢出与未知尺寸有兜底：布局输入会夹到至少 1 px，并使音乐区与导航区不重叠。真正绘制前仍检查 `Canvas` 是否为正尺寸；任何异常尺寸都不应让绘制线程崩溃。单元测试覆盖三种公开尺寸、常见边界以及 1×1、2000×100 等非预期输入。

要贡献新的窗口尺寸，优先做三件事：把实际尺寸加入布局测试；确认它能归入现有形态或新增一种有明确阅读顺序的形态；在目标主题上确认文字没有被裁切、卡片没有遮挡安全信息。不要仅把某一档的截图整体拉伸到另一档。

### 4.3 三秒规则：静态内容也要续帧

当前基座在打开图层时以及每次收到新帧时记录时间；超过 3000 ms 没有新帧会释放图层。`alpha = 0` 或 `visible = false` 只是不合成，不会暂停超时计时。

所以“静态”指的是内容低频变化，不是“画一次就结束”：

- 没有新内容时也按固定节拍重新绘制并 `unlockCanvasAndPost()`，哪怕像素完全一样。
- 示例取 750 ms，给调度抖动和合成留出余量；不要卡着 3000 ms 边缘刷新。
- 超时释放后的旧 Surface 不能继续用。再次需要显示时重新申请并画第一帧。
- 应用退到后台、进程被冻结或 CPU 被暂停时心跳可能停掉，图层随后过期，这是预期行为；回到前台后按“重新申请 + 首帧”处理即可。

### 4.4 无内容、出错与重连

- 清空/隐藏卡片：停止心跳并 `closeVideoLayer(layerId)`。不要持续发送透明帧占着图层。恢复内容时重新打开。若只是短暂不合成但保留内容，可用 `updateVideoLayer(spec.copy(visible = false))`，但要注意它仍会因没有新帧而过期，所以并不省掉生命周期管理。
- `openVideoLayer()` 返回 `null`：可能是基座未连接、无权限或白名单拒绝。示例等待约 1 秒再试，不做忙等；持续失败时把原因暴露给应用日志。
- 锁画布/提交异常或 `Surface` 失效：丢弃该 Surface，关闭旧图层，退避后重新申请。不要无限快速重开。
- 服务断开：`ClusterHubClient` 会把服务引用置空，此时旧 Surface 不可再用。示例把状态标为断开并停止提交；`onConnected` 再次到来后由绘制线程重新申请。

### 4.5 线程与退出

- 所有 `lockCanvas` / 绘制 / `unlockCanvasAndPost` 放在专用绘制线程，不在主线程做，也不要在里面做网络或阻塞式数据读取。
- 数据变化可以通过线程安全快照交给绘制线程（示例用 `AtomicReference<CardContent>`），绘制线程每拍取最新值；不要在两个线程同时操作同一个 `Canvas`。
- 清空或销毁时停止线程、关闭图层并断开服务。示例在 `onDestroy()` 中设置退出标记、`interrupt()` 绘制线程、`join()` 后调用 `disconnectAll()`。避免 Activity 销毁后线程仍持有窗口/视图。

## 5. 画一张清楚、克制的卡片

- Surface 由基座按 RGBA 兼容的 `ImageReader` 提供，示例直接 `lockCanvas(null)`，用普通 `Canvas` 画深色背景、圆角面板和高对比文字。外层圆角由主题槽位或 `LayerSpec.cornerRadius` 裁剪；宽屏与标准布局内部还给面板留了圆角边距。
- 目标屏幕典型为 1280×480，但卡片窗口可能只有 460×200、640×384 或 840×420 左右。文字不要照搬手机字号，也不要把 460 px 宽卡片当成长条截图压缩：示例三档标题约 25–31 px（乘视图缩放单位）、距离约 27–40 px，正文约 15–24 px，并且标题、歌手、徽章动作与路名都用 `measureText` 做省略，避免溢出。
- 深色背景上使用高对比文字；强调色只用于播放状态或转向，不要五颜六色。
- 你的真实数据映射可以是：
  - 音乐：歌曲名、歌手·专辑、播放/暂停；有逐行歌词时只显示当前行，行变化时更新快照。暂停时保留卡片但把状态改为“已暂停”，心跳仍继续。
  - 导航：当前动作（左转/右转/直行/掉头/驶出匝道等，图标可用本地矢量或 Canvas 路径画）、距离、下一条路名。无导航时不要显示过期的“300 米”，应清空或隐藏图层。
- 示例中的 `夜空中最亮的星`、`示例歌手`、`300 米`、`示例路名` 都是纯文本占位；不包含真实地图数据、音频、封面或商标素材。
- 不要做高频动画或闪烁。静态卡的意义是信息一眼可读，同时只占很少的合成刷新。

## 6. 代码走读（最小骨架）

示例的核心流程（省略 UI，只保留生命周期）：

```kotlin
private val hub by lazy { ClusterHubClient(this) }
@Volatile private var connected = false
private var worker: Thread? = null

private val listener = object : ClusterHubClient.VideoListener {
    override fun onConnected(service: IClusterVideoService) {
        connected = true
        ensureWorker()
    }
    override fun onDisconnected() {
        connected = false // 旧 Surface 不再使用；重连后重新 open
    }
}
// onCreate(): content.set(第一个快照); hub.connectVideo(listener)

private fun renderLoop() {
    var surface: Surface? = null
    try {
        while (running) {
            val snapshot = content.get()
            if (!connected || snapshot == null) {
                if (surface != null) { hub.closeVideoLayer(LAYER_ID); surface = null }
                Thread.sleep(IDLE_MS)
                continue
            }
            if (surface == null || !surface.isValid) {
                surface = hub.openVideoLayer(LAYER_SPEC) ?: run {
                    Thread.sleep(RETRY_MS); continue
                }
            }
            val sf = surface
            try {
                val frame = sf.lockCanvas(null) ?: error("Surface 已失效")
                try {
                    drawCard(frame, snapshot)  // 你的绘制
                } finally {
                    sf.unlockCanvasAndPost(frame) // 出错也要归还画布
                }
            } catch (_: Exception) {
                runCatching { hub.closeVideoLayer(LAYER_ID) }
                surface = null
                Thread.sleep(RETRY_MS)
                continue
            }
            Thread.sleep(HEARTBEAT_MS)        // 示例 750 ms：无变化也重画/提交
        }
    } catch (_: InterruptedException) {
        // 正常退出
    } finally {
        runCatching { hub.closeVideoLayer(LAYER_ID) }
    }
}
```

实际示例包含退避、`onDestroy()` 清理、断开状态判断、文字省略和错误状态提示，请直接读 [`StaticCardActivity.kt`](../demo-static-card/src/main/java/org/wulingcluster/demo/staticcard/StaticCardActivity.kt)，不要只复制上面删节过的骨架。

## 7. 接入自检清单

- [ ] Manifest 有 `<queries>` 包可见性声明，应用已依赖 `cluster-sdk`。
- [ ] 基座已运行；若开启白名单，本应用包名已允许。
- [ ] 使用了带包名前缀的稳定 `layerId`；位置、尺寸、`zIndex` 在真实主题/屏幕核对过，未遮挡安全信息。
- [ ] 无论内容是否变化，都在明显小于 3 秒的节拍内提交新帧（示例 750 ms）。
- [ ] 只有清空/销毁时才停止心跳并关闭图层；恢复时重新申请并送出首帧。
- [ ] `openVideoLayer()` 返回 `null`、Surface 失效、基座断开重连、切后台再回来均有明确处理。
- [ ] 绘制只在工作线程；退出时线程能停、服务能解绑、图层能关闭。
- [ ] 已在目标主题、实际屏幕和车辆/台架环境验证：圆角/字号可读、无溢出、不干扰告警与驾驶信息，长时间静置后卡片仍按心跳保持显示。

## 8. 常见问题

Q：我只在歌曲切换时调用一次绘制，为什么几秒后卡片消失了？
A：超过 3 秒没有新帧会被回收。切歌时更新内容，同时保持 750 ms 左右的心跳重绘。

Q：可以只调用一次 `updateVideoLayer()` 改尺寸，让内容变清晰吗？
A：当前实现不会重建像素缓冲。改变绘制分辨率请关闭后重新打开；仅调整合成位置可继续用更新接口。

Q：暂停播放或没有导航时，把 `visible` 设成 `false` 就可以了？
A：隐藏不会暂停超时。如果暂时不显示，推荐关闭图层并停止心跳；有内容再重新打开。无导航时也不要保留过期导航数据。

Q：能不能读取基座里的歌词和导航信号？
A：不能。基座没有这类数据通道；请在你自己的应用内取得数据并自行绘制。数据订阅通道只提供车况等基座已有信号，详见 [Android README](../README.md)。
