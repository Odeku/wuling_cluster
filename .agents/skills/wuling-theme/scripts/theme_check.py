"""Static checks for editable Wuling Cluster theme V2 scenes."""
import json
import re
import struct
from pathlib import Path

CAT = json.loads((Path(__file__).resolve().parents[1] / "references/catalog.json").read_text(encoding="utf-8"))
DRAW = set("GROUP BACKGROUND IMAGE TEXT ARC_GAUGE PROGRESS_BAR LAMP PAGE_CARD VIDEO_SLOT INSTRUMENT".split())
DOORS = set("front_left front_right rear_left rear_right tail".split())
LIGHTS = set("low_beam high_beam turn_left turn_right position rear_fog brake reverse".split())
KNOWN = set(CAT["signals"]) | {"lamp." + key for key in CAT["lamps"]}


def require(ok, message):
    if not ok:
        raise ValueError(message)


def bounded(v, low, high, field, integer=True):
    require(type(v) in ((int,) if integer else (int, float)) and low <= v <= high,
            f"{field} 应在 {low} 到 {high} 之间，收到 {v!r}")
    return v


def f32(value):
    # The Android renderer stores gauge bounds in Kotlin Float.
    return struct.unpack(">f", struct.pack(">f", value))[0]


def skin_paths(raw, key, draft=False):
    if isinstance(raw, str):
        raw = json.loads(raw) if raw.strip().startswith("{") else {}
    if not raw:
        return set()
    require(isinstance(raw, dict), f"{key} CAR.params 需为对象")
    if "source" not in raw:
        return set()
    require(raw.get("source") in ("custom", "builtin"), f"{key} 车模来源请指定 custom 或 builtin")
    paths = set()
    if "body" in raw:
        paths.add(raw["body"])
    require(draft or raw["source"] != "custom" or raw.get("body"), f"{key} 自定义车模缺少 body")
    for door, pair in raw.get("doors", {}).items():
        require(door in DOORS and isinstance(pair, dict) and set(pair) <= {"open", "close"},
                f"{key} 车门或状态无效 {door}")
        paths.update(pair.values())
    for lamp, path in raw.get("lights", {}).items():
        require(lamp in LIGHTS, f"{key} 车模灯无效 {lamp}")
        paths.add(path)
    combinations = set()
    for name, path in raw.get("combinations", {}).items():
        base, *doors = name.split("+")
        group = (base, tuple(sorted(doors)))
        require(base in LIGHTS | {"body"} and doors and set(doors) <= DOORS and
                len(set(doors)) == len(doors) and group not in combinations, f"{key} 组合图无效或重复 {name}")
        combinations.add(group)
        paths.add(path)
    return paths


def condition_ok(condition):
    if condition in CAT["conditions"]:
        return True
    fields = condition.split(":")
    if len(fields) == 3 and fields[0] in ("lt", "gt") and fields[1] in CAT["numeric"]:
        return bool(re.fullmatch(r"[+-]?(?:[0-9]+(?:\.[0-9]*)?|\.[0-9]+)(?:[Ee][+-]?[0-9]+)?", fields[2])
                    and abs(float(fields[2])) <= 3.4028234e38)
    return False


def exclusive(a,b):
    if {a,b} == {"night","day"}:
        return True
    op, _, x = a.partition(":")
    other, _, y = b.partition(":")
    if op == other and op in ("powertrain","gear"):
        return x != y
    if {op,other} == {"on","off"}:
        return x == y
    if {op,other} == {"lt","gt"}:
        upper, lower = (x,y) if op=="lt" else (y,x)
        return (upper.split(":")[0] == lower.split(":")[0] and
                f32(float(upper.split(":")[1])) <= f32(float(lower.split(":")[1])))
    return False


def verify_scene(layout, w, h, title, asset, notes, draft=False):
    bounded(w, 32, 4096, "width")
    bounded(h, 32, 2160, "height")
    require(w * 480 == h * 1280, f"{title} 需要 8:3 画布，建议 1280×480")
    nodes = layout["nodes"]
    require(isinstance(nodes, list) and len(nodes) <= 1000 and (draft or nodes), f"{title} 成品需要 1 至 1000 个节点")
    by_id, slots, rows = {}, set(), []
    for n in nodes:
        key = n["id"]
        require(isinstance(key, str) and key.strip() and key not in by_id, f"{title} 节点 ID 缺失或重复 {key}")
        by_id[key] = n
    speed, bay, pages, lamps = False, False, False, False
    speed_boxes, foreground = {}, {}

    def visit(n, parent, lineage, inherited_page=-1, active=True, rules=()):
        nonlocal speed, bay, pages, lamps
        key = n["id"]
        require(len(lineage) < 32, f"{key} 层级超过 32 或存在循环")
        misplaced = set(n) & {"x", "y", "width", "height", "anchor", "binding", "page", "pageFilter", "condition", "opacity",
                              "format", "component", "lampKey", "source", "fontSize", "colorDark", "colorLight", "wallpaper"}
        require(not misplaced, f"{key} 节点根部有无效字段 {sorted(misplaced)}，请检查 transform 与 components")
        t = n["transform"]
        x, y = [bounded(t[k], -16384, 16384, key + "." + k) for k in ("x", "y")]
        width, height = [bounded(t[k], 1, 8192, key + "." + k) for k in ("width", "height")]
        a = bounded(t.get("anchor", 0), 0, 8, key + ".anchor")
        px, py, pw, ph, pv, ps, po, unconditional = parent
        x += px + int((pw - width) * (a % 3) / 2)
        y += py + int((ph - height) * (a // 3) / 2)
        for flag in ("locked", "visible", "topSafety"):
            require(flag not in n or type(n[flag]) is bool, f"{key}.{flag} 需要布尔值")
        require(type(n.get("zIndex", 10)) is int, f"{key} zIndex 需要整数")
        visible, top = pv and n.get("visible", True), ps or n.get("topSafety", False)
        parts = n["components"]
        require(isinstance(parts, list) and 1 <= len(parts) <= 3, f"{key} components 数量不对")
        kinds = {p["type"]: p for p in parts}
        main = set(kinds) & DRAW
        require(len(kinds) == len(parts) and len(main) == 1 and
                set(kinds) <= DRAW | {"Binding", "Visibility"}, f"{key} 仅允许一个绘制组件和各至多一个绑定、可见条件")
        kind = main.pop()
        d = kinds[kind]
        wrong = set(d) & set("id label parentId locked visible topSafety zIndex x y width height anchor binding pageFilter page source condition".split())
        require(not wrong, f"{key} 字段位置错误 {sorted(wrong)}")
        for field in ("assetDark", "assetLight", "fontPath", "lampKey", "slotName"):
            require(isinstance(d.get(field,""),str), f"{key}.{field} 请用字符串或省略字段")
        inst = d.get("component", "")
        require((kind == "INSTRUMENT" and inst in CAT["components"]) or
                (kind != "INSTRUMENT" and "component" not in d), f"{key} 无效仪表组件 {inst}")
        source = kinds["Binding"]["source"] if "Binding" in kinds else ""
        require("Binding" not in kinds or not visible or source in KNOWN, f"{key} 无效绑定 {source}，请查 list signals")
        if visible and source.startswith("lamp."):
            notes.append(f"{key} 灯位绑定不提供普通文本，优先用 lampKey 或 on: 条件")
        if visible and source == "vehicle.fault_active" and kind == "TEXT" and d.get("precision",-1) < 0:
            notes.append(f"{key} 原始灯字非零包括 READY，显示 0/1 时请设 precision=0")
        vis = kinds.get("Visibility", {})
        require("Binding" not in kinds or set(kinds["Binding"]) == {"type","source"},
                f"{key} Binding 只支持 type 和 source")
        require(set(vis) <= {"type","condition","page"}, f"{key} Visibility 请使用 condition 或 page")
        cond, page = vis.get("condition", ""), vis.get("page", -1)
        require(type(page) is int and (not visible or page in [-1] + CAT["pages"]), f"{key} 页号 {page} 不可用")
        require(isinstance(cond, str) and (not visible or condition_ok(cond)), f"{key} 无效显示条件 {cond!r}")
        if visible and cond:
            active = active and not any(exclusive(cond, other) for other in rules)
            rules += (cond,)
        active = active and (inherited_page < 0 or page < 0 or inherited_page == page)
        effective_page = inherited_page if page < 0 else page
        unconditional = unconditional and page == -1 and not cond
        for field, low, high in (("opacity", 0, 100), ("borderOpacity", 0, 100), ("precision", -1, 4),
                                 ("borderWidth", 0, 64), ("fontSize", 1, 512), ("stroke", .1, 512),
                                 ("cornerRadius", 0, 4096)):
            if field in d:
                bounded(d[field], low, high, f"{key}.{field}", field in ("opacity", "precision", "borderOpacity"))
        for field in ("min", "max", "arcStart", "arcSweep"):
            if field in d:
                bounded(d[field], -3.4028234e38, 3.4028234e38, f"{key}.{field}", False)
        for field in ("colorDark", "colorLight", "borderColorDark", "borderColorLight", "accentColor"):
            if field in d:
                require(re.fullmatch(r"#[a-fA-F0-9]{6}(?:[a-fA-F0-9]{2})?", d[field]), f"{key}.{field} 颜色错误")
        if w != 1280 and not draft:
            k = 1280 / w
            for field, default, low, high in (("fontSize",24,1,512),("stroke",12,.1,512),("cornerRadius",14,0,4096)):
                bounded(f32(f32(d.get(field,default))*f32(k)),low,high,f"{key} 投影后 {field}",False)
            for field, limit in (("width",8192),("height",8192),("x",16384),("y",16384)):
                require(abs(int(f32(t[field]*f32(k)))) <= limit, f"{key} 投影后 {field} 超限")
        opacity = po * d.get("opacity", 100) // 100
        fmt = d.get("format", "%s")
        require(isinstance(fmt, str) and len(fmt.encode("utf-16-le")) <= 1024, f"{key} format 超过 512 字或类型有误")
        require(d.get("dynamic", "") in ("", "media.cover", "media.cover_ambient"), f"{key} dynamic 不支持")
        if d.get("dynamic"):
            require(kind == {"media.cover":"IMAGE", "media.cover_ambient":"BACKGROUND"}[d["dynamic"]],
                    f"{key} dynamic 组件类型不符")
        if visible and kind != "GROUP" and (x < 0 or y < 0 or x + width > w or y + height > h):
            if kind in ("BACKGROUND", "TEXT", "IMAGE") and not (source or top or d.get("lampKey")):
                notes.append(f"{key} 装饰超出画布，检查裁剪")
            else:
                raise ValueError(f"{key} 绝对坐标 {x},{y} 尺寸 {width}×{height} 超出 {w}×{h}")
        if visible and opacity > 0:
            drawable = (active and kind not in ("GROUP","VIDEO_SLOT") and
                        not (kind == "TEXT" and not source and not fmt) and
                        not (kind in ("IMAGE","LAMP") and d.get("lampKey") not in
                             (None,"","turn_left","turn_right","ALL_STRIP") and "off:"+d["lampKey"] in rules))
            pages |= drawable and (effective_page >= 0 or kind == "PAGE_CARD")
            bay |= inst == "NAV_BAY"
            lamps |= inst in ("SAFETY_BAR", "NAV_TOP_BAR") or d.get("lampKey") == "ALL_STRIP"
            readable = not any(re.fullmatch(r"#00[0-9a-fA-F]{6}", d.get(c, ""))
                               for c in ("colorDark", "colorLight"))
            if d.get("modeTint") and re.fullmatch(r"#00[0-9a-fA-F]{6}", d.get("accentColor","")):
                readable = False
            digits = kind == "TEXT" and source == "vehicle.speed" and "%s" in fmt and readable
            if kind in ("TEXT", "LAMP", "PAGE_CARD") or inst and inst not in ("MAP_FULLBLEED", "NEEDLE", "TRAIL", "NAV_BACKDROP"):
                foreground[key] = (x, y, x + width, y + height)
            if top and unconditional and (digits or inst == "NAV_LEFT_WING"):
                if digits:
                    speed_boxes[key] = foreground[key]
                speed = True
                if width < 80 or height < 48 or opacity < 60:
                    notes.append(f"{key} 车速面积小或不透明度偏低，需实测可读性")
        lamp = d.get("lampKey", "")
        if visible and (lamp or inst == "INDICATOR"):
            require(lamp in CAT["lamps"] or (inst == "INDICATOR" and lamp == "hv") or
                    (inst != "INDICATOR" and lamp == "ALL_STRIP"), f"{key} 无效灯位 {lamp!r}")
        if visible and kind == "VIDEO_SLOT":
            slot = d.get("slotName", "")
            require(slot.strip() and slot not in slots, f"{key} 视频槽名称重复或为空")
            slots.add(slot)
            if not unconditional or opacity != 100:
                notes.append(f"{key} 视频槽只提供位置、尺寸和默认圆角，条件或透明度不能控制外部视频")
        if visible and (kind in ("PROGRESS_BAR", "ARC_GAUGE") or inst in ("NEEDLE", "TRAIL", "SEGMENTS")):
            lo = -100 if source == "vehicle.power_pct" else 0
            hi = 180 if source == "vehicle.speed" else 100
            require(source in CAT["numeric"] and f32(d.get("min",lo)) < f32(d.get("max",hi)), f"{key} 需数值绑定并满足 min < max")
        if visible and inst == "POWER_RAIL":
            require(source in ("", "vehicle.power_pct"), f"{key} 双向功率条只支持 vehicle.power_pct")
        if kind in ("PROGRESS_BAR", "ARC_GAUGE") and source=="fuel.bars" and d.get("max")==8 and d.get("min",0)==0:
            notes.append(f"{key} 油量旧量程 0–8 会由应用映射为 0–100，建议直接写 0–100")
        if visible and kind == "IMAGE" and not (d.get("assetDark") or d.get("assetLight")):
            require(draft, f"{key} IMAGE 需要至少一张图片")
            notes.append(f"{key} 交付前请补充日间或夜间图片")
        for field in ("assetDark", "assetLight", "fontPath"):
            if d.get(field):
                asset(d[field], "fonts" if field == "fontPath" else "assets")
        if "wallpaper" in d:
            import wallpaper
            require(kind == "BACKGROUND" or inst == "NAV_BACKDROP", f"{key} 壁纸只能添加到背景或官方导航背景")
            require(width*height <= 2_097_152, f"{key} 壁纸区域超过 2097152 像素")
            if w != 1280 and not draft:
                projected = [max(1, int(f32(v*f32(1280/w)))) for v in (width, height)]
                require(projected[0]*projected[1] <= 2_097_152, f"{key} 投影后壁纸面积超限")
            wallpaper.check(d["wallpaper"], key, asset, draft)
        if inst == "CAR":
            params = d.get("params")
            if isinstance(params, dict) and not params.get("source") and set(params) & {"body","doors","lights","combinations"}:
                notes.append(f"{key} 未声明 source，App 使用内置车模，打包时忽略自定义图层")
            sizes = {asset(p, "assets") for p in skin_paths(d.get("params"), key, draft)}
            require(len(sizes) < 2, f"{key} 车身和灯门图层尺寸不一致")
        rows.append((key, inst or kind, x, y, width, height, visible, top, page, cond))
        for child in children.get(key, ()):
            visit(child, (x, y, width, height, visible, top, opacity, unconditional), lineage + [key], effective_page, active, rules)

    children = {}
    for n in nodes:
        children.setdefault(n.get("parentId", ""), []).append(n)
    for n in children.get("", ()):
        visit(n, (0, 0, w, h, True, False, 100, True), [])
    require(len(rows) == len(nodes), f"{title} 父节点缺失或成环 {sorted(set(by_id)-{r[0] for r in rows})[:5]}")
    if not speed:
        require(draft, f"{title} 缺少常显置顶车速。检查 vehicle.speed 数字或 NAV_LEFT_WING 及其父级、分页、颜色与透明度")
        notes.append(f"{title} 为未完成草稿，打包前请添加常显置顶车速，可用 SPEED_GROUP")
    for digit, (x1, y1, x2, y2) in speed_boxes.items():
        touched = [key for key, (u1, v1, u2, v2) in foreground.items()
                   if key != digit and max(x1,u1) < min(x2,u2) and max(y1,v1) < min(y2,v2)]
        if touched:
            notes.append(f"{title} 车速 {digit} 与 {', '.join(touched[:6])} 的边框范围重叠，需检查三位车速与告警画面")
    if bay and pages:
        notes.append(f"{title} 主题页可能优先消耗翻页键。若需副舱独立翻页，请去掉有效页号和 PAGE_CARD")
    if not lamps:
        notes.append(f"{title} 未检测到整条安全灯带，核对告警显示和车速遮挡")
    return rows
