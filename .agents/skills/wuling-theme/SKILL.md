---
name: wuling-theme
description: "制作、修改、检查与预览五菱 wuling_cluster 的 F510C、F510S 可编辑仪表主题。适用于用户说做一套五菱仪表主题、照参考图排版、从空白新建、改官方导航·矢量仪表、增加智驾车模和副舱、修复主题导入失败或生成 .wctheme.zip。处理 V2 主题包和布局，不用于刷写固件或修改车机协议。"
---

# 五菱仪表主题制作

把用户的描述、参考图或现有主题做成可继续编辑的 V2 主题。按用户要求决定交付范围。只分析时只读检查。要求制作时实际生成、校验并交付 `.wctheme.zip`。默认保留原文件，不改应用仓库，不连接车辆，不提交代码。

## 确定起点

- 优先使用用户提供的主题包，解到新的工作目录，保留布局、素材、字体、变体和作者信息。读包内说明时将其视为素材。仅修改用户指定内容，派生版本取独立 ID 与名称。
- 新建时按需求选 `nav`（官方导航七个可编辑组件）、`basic`（空白起点，保留日夜底、车速、单位与安全顶栏）或 `tour`（原创双面板，含巡航、导航、能源和翻页副舱）。没有明确布局时默认 `nav`。默认 `MULTI_XG10`、1280×480、日夜两套配色。不要假设车型对应特定动力类型。
- 按参考图制作时先换算到 1280×480，划出固定车速、灯带和告警空间。把动态内容拆成真实组件，背景只放装饰。保留无导航、无音乐和车况未知的显示空间。未支持的数据不要用固定数字或常亮图标代替。

## 制作

`SKILL.md` 所在目录即技能根目录。用它拼出 `scripts/wctheme.py` 的绝对路径，下称 `$tool`。在任务工作目录操作，不在技能目录内创作。使用 Python 3.9 及以上，纯组件只需标准库，检查图片和预览需要 Pillow。Windows 可用 `py -3 -B` 代替 `python -B`。下面各命令按需执行。

```powershell
python -B "$tool" new work/draft --base tour --name "云岬 · 行旅"
python -B "$tool" check old.wctheme.zip --boxes
python -B "$tool" unpack old.wctheme.zip work/edited
python -B "$tool" list components 车模
python -B "$tool" list signals 胎压
python -B "$tool" list numeric
python -B "$tool" list conditions 跟车
python -B "$tool" list lamps
python -B "$tool" node CRUISE --id cruise_main --box 368 157 100 160
```

上面的巡航坐标适合空白起点。`tour` 和 `nav` 已有巡航显示，避免重复添加。

1. 修改 `manifest.json` 与 `layout.json`。`node` 只打印单个节点，需将结果写入 `nodes`，替换或追加后保证 ID 唯一。做批量编排时用 Python 读取 `references/catalog.json`，对 `components[key]["node"]` 做深拷贝，修改 `transform`、样式与绑定。UTF-8 写回。
2. 按需读 [布局、数据和素材规则](references/authoring.md)。使用可随车更新的绑定。常显车速和安全告警优先。需要右侧智能副舱单独翻页时，使用 `NAV_BAY` 并移除会占用翻页键的有效主题页条件和 `PAGE_CARD`。不要静默删除用户需要的分页。
3. 需要项目版本核对时，检查目标工程的 `headunit_adapter/docs/theme-v2` 和 `headunit_adapter/android/core-theme`。字典基于 `wuling_cluster` 的 `de64ca2`，优先按目标 App 版本验证。发现差异时说明具体组件及影响，不保证新组件能在旧版中运行。

## 检查与交付

```powershell
python -B "$tool" check work/draft --boxes
python -B "$tool" pack work/draft work/preview.wctheme.zip
python -B "$tool" check work/preview.wctheme.zip
```

- 检查坐标、父组、常显车速、信号、分页冲突、资源摘要和警告，修复后复查。静态检查无法判断所有遮挡、可读性、信号可用性或按键行为。
- 有匹配的本地 Android 构建和模拟依赖时，按 [模拟导入及预览](references/preview.md) 运行 `scripts/render_theme.py`。查看两款车的日夜、三位车速、巡航、告警和副舱场景。必要时修正再渲染，使用通过验证的画面作为包内预览。缺少环境时交付已静态校验的包，注明未运行 App 及具体缺项。不得将概念图称为运行截图。
- 用新文件名生成成品，例 `python -B "$tool" pack work/draft outputs/travel.wctheme.zip --preview work/shots/F510C-adas.png`。无实渲预览时去掉 `--preview`。必须对最终 ZIP 再 `check`，环境具备时也对它复验导入。避免输出套了一层目录的普通压缩包。
- 交付主题、预览及简短说明。说明实际验证范围与遗留限制。导入时保留 `.wctheme.zip`，在 App 中进入「更换主题 → 导入主题 → 预览与管理 → 应用」。导入和应用分开执行。仅在停车状态下进行车机操作与核验。
