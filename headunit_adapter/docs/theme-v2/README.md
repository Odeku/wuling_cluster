# Wuling Cluster 主题包 V2

车机读取一个 UTF-8 JSON 和二进制资源组成的 ZIP。压缩包根部直接放 manifest.json、layout.json、resources.json，图片放 assets/，TTF 或 OTF 放 fonts/。可附加 preview.png 和 variants/。路径使用正斜杠，相对于包根目录。包里不需要 Android 类名、绝对路径或编辑器状态。

- [清单约束](manifest.schema.json) 规定 ID、版本、目标尺寸与 requiredSignals。schemaVersion 固定为 2，minRuntime 指格式能力等级。内容版本 version 单独管理。
- [场景约束](layout.schema.json) 定义有序的 nodes 数组。parentId 为空表示根级，其余必须引用同一包中的节点 ID。ID 唯一、无环、最多 32 层、1000 个节点。
- [资源约束](resources.schema.json) 定义相对路径、字节数、SHA-256。V2 使用资源路径作为 ID。导出仅携带场景与变体所需文件。摘要用于检查传输完整性。
- [信号字典](signals.json) 给出通用字段 ID、旧键以及 F510S 的灯与分页。车速使用 km/h，功率 kW，里程 km，电量 %，胎压 kPa，胎温 °C。轮位 0、1、2、3 分别为左前、右前、左后、右后。
- [最小示例](example/layout.json) 展示分组、车速、单位、灯带和能量条。示例使用系统字体，无外部资源。

## 在仓库根目录打包示例

```bash
python3 -m zipfile -c /tmp/travel.wctheme.zip headunit_adapter/docs/theme-v2/example/*.json
```

将 ZIP 放入车机应用外部文件夹 import_themes，使用“更换主题 → 导入主题”选择。启动时扫描到的新包也会加入库。内置包、正在使用及上一版受保护，点击编辑将创建副本。激活需要显式确认。导出路径位于同一应用外部目录的 exports 下。

## 坐标和显示规则

- 以设计像素为单位，原点在左上角，X 向右，Y 向下。anchor 按左上至右下排列为 0 到 8。每轴选择起点、中点或终点。子节点绝对位置等于父级原点加局部偏移再加锚点差值。中点差值为父尺寸减子尺寸后除以 2，向零取整。改变父尺寸保留子节点自身尺寸。
- 祖先的隐藏、锁定、置顶及条件作用于子树。隐藏或条件失败的节点不显示。锁定只限制编辑。主题同层按 zIndex 升序绘制，等值按 nodes 数组顺序。编辑器反向选取可见项，槽位辅助线不拦截触摸。
- 开启“车速和告警显示在普通视频上方”时，合成顺序为普通主题层 → 普通视频 → 主题置顶层 → 顶层视频。关闭时，普通视频移到主题置顶层上方。顶层视频始终最后合成。详见[视频通道协议](../../android/README.md#2-开放外部视频合成通道)。
- 每个节点含一个主组件，可选一个 Binding 和一个 Visibility。GROUP 表示未挂绘制组件的节点。TEXT 的 format 用 %s 插入内容、%% 表示百分号。固定文字直接使用 format。precision 为 -1 时沿用信号默认格式。颜色接受 #RRGGBB 和 #AARRGGBB。字号为画布像素。imageFit 有 stretch、fit 和 crop。日夜只提供一张图时共用。
- Visibility.page 为 -1 时常驻，其他取真实页号。condition 支持空字符串、day、night、gear:D、powertrain:EV、on:trunk_open、off:trunk_open、lt:battery.soc:20、gt:vehicle.speed:80 等写法。多个条件可通过父组组合。未开放脚本执行。
- variants 按目标 ID 指向 variants/ 下含 width、height、nodes 的完整布局。选择显式变体后检查比例。同宽高比可映射至实际输出尺寸。缺少必要信号、比例不匹配、存在越界或无常显置顶车速时保留草稿并拒绝应用。不同机型须验证显示和信号，不能仅凭解析成功判断兼容。

## 验证

在 headunit_adapter/android 下运行 `gradle :core-theme:testDebugUnitTest :app:assembleDebug :demo-client:assembleDebug :app:lintDebug`。常规单元测试覆盖节点和文件包逻辑。两个带外部素材的测试分别检测 local_oem_themes/f510s_oem_1to1.wctheme.zip 及环境变量 CLUSTER_TEST_EXPORT 指向的实机导出包。仅在缺少相应文件时跳过。这两项测试使用的样本分别为原车 81 节点包和由它修改后导出的 81 节点、68 资源包。
