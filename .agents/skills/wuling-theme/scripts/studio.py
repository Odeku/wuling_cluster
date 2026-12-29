"""Theme Studio component palette and node editing. Keep project I/O in wctheme.py."""
import copy
import json
from pathlib import Path

from theme_check import CAT, condition_ok, require

STUDIO = json.loads((Path(__file__).resolve().parents[1] / "references/studio.json").read_text("utf-8"))
SINGLE = {**STUDIO["basic"], **CAT["components"]}
PALETTE = {**STUDIO["basic"], **STUDIO["presets"], **CAT["components"]}
META = {"visible", "locked", "topSafety", "zIndex", "label", "parentId"}
FLAGS = {"visible", "locked", "topSafety", "bold", "modeTint", "reverse"}
NUMBERS = set("zIndex anchor opacity fontSize precision blinkMs cornerRadius min max arcStart arcSweep "
              "stroke borderWidth borderOpacity".split())
STRINGS = set("label parentId format fontPath align overflow colorDark colorLight accentColor lampKey "
              "assetDark assetLight imageFit slotName dynamic visual borderColorDark borderColorLight".split())
OPTIONS = {"align": ("left","center","right"), "overflow": ("fit","clip","legacy"),
           "imageFit": ("fit","crop","stretch")}


CATEGORIES = sorted({source.split(".", 1)[0] for source in CAT["signals"]})
CATEGORY_LABELS = {"vehicle": "车辆与仪表", "battery": "电池", "fuel": "燃油", "media": "音乐与歌词",
                   "nav": "导航与巡航", "system": "系统", "app": "应用", "lamp": "指示灯"}
PATTERNS = {"has": "有值", "missing": "无值", "lt": "数值小于", "le": "数值小于等于",
            "gt": "数值大于", "ge": "数值大于等于", "eq": "数值等于", "ne": "数值不等于"}


def list_items(kind, query, category=None):
    require(not category or kind in ("signals", "numeric"), "只有 signals、numeric 支持 --category")
    if kind == "categories":
        for key in CATEGORIES:
            count = sum(k.startswith(key + ".") for k in CAT["signals"])
            numbers = sum(k.startswith(key + ".") for k in CAT["numeric"])
            line = f"{key}  {CATEGORY_LABELS.get(key, key)}  {count} 项，其中 {numbers} 项数值"
            if query in line.casefold():
                yield line
        return
    menus = {"components": PALETTE, "basic": STUDIO["basic"], "instruments": CAT["components"],
             "presets": STUDIO["presets"]}
    if kind in menus:
        for key, item in menus[kind].items():
            root = item["node"] if "node" in item else item["nodes"][0]
            t = root["transform"]
            line = f"{key}  {item['groupLabel']} · {item['label']}  {t['width']}×{t['height']}"
            if query in (line + " " + STUDIO["aliases"].get(key, "")).casefold():
                yield line
        return
    if kind == "conditions":
        items = [(k or "always", CAT["conditionLabels"].get(k,"") or "始终显示") for k in CAT["conditions"]]
        items += [(k, PATTERNS.get(k.partition(":")[0], "")) for k in CAT["conditionPatterns"]]
    elif kind == "numeric":
        items = [(k,CAT["signals"][k]) for k in CAT["numeric"]]
    elif kind == "lamps":
        items = list(CAT["lamps"].items())
        if "hv" not in CAT["lamps"]:
            items.append(("hv", "HV 高压上电，单灯显示用 INDICATOR"))
        items.append(("ALL_STRIP", "整条灯带，用于 LAMP"))
    else:
        items = CAT[kind].items()
    for k, text in items:
        if category and not k.startswith(category + "."):
            continue
        line = f"{k}  {text}"
        if query in line.casefold():
            yield line


def options(parser):
    parser.add_argument("--box", nargs=4, type=int, metavar=("X","Y","W","H"))
    parser.add_argument("--parent", help="父节点 ID，用 - 返回根级")
    parser.add_argument("--bind", help="V2 数据源，用 - 恢复固定文字")
    parser.add_argument("--condition", help="显示条件，用 always 清除")
    parser.add_argument("--page", type=int, choices=[-1] + CAT["pages"])
    parser.add_argument("--set", action="append", default=[], metavar="属性=值",
                        help="可重复。如 --set fontSize=32 --set bold=true --set colorDark=#FAFAFA")


def drawing(n):
    return next(c for c in n["components"] if c["type"] not in ("Binding","Visibility"))


def sub(n, t):
    return next((c for c in n["components"] if c["type"] == t), {})


def set_field(n, opt):
    field, eq, value = opt.partition("=")
    require(eq and field, f"属性应写成 字段=值，收到 {opt}")
    d = drawing(n)
    if field.startswith("params."):
        raw = d.setdefault("params", {})
        if isinstance(raw, str):
            raw = d["params"] = json.loads(raw or "{}")
        parts = field.split(".")[1:]
        require(all(parts), f"参数路径无效 {field}")
        for part in parts[:-1]:
            require(isinstance(raw,dict), f"{field} 父项不是对象")
            raw = raw.setdefault(part,{})
        require(isinstance(raw,dict), f"{field} 父项不是对象")
        try:
            raw[parts[-1]] = json.loads(value)
        except ValueError:
            raw[parts[-1]] = value
        return
    if field in FLAGS:
        require(value in ("true","false"), f"{field} 需要 true 或 false")
        value = value == "true"
    elif field in NUMBERS:
        value = json.loads(value)
        require(type(value) in (int,float), f"{field} 需要数字")
    elif field == "params":
        value = json.loads(value)
        require(isinstance(value,dict), "params 需要 JSON 对象")
    else:
        require(field in STRINGS, f"未知属性 {field}，位置和信号请用 --box、--bind、--condition 或 --page")
        require(field not in OPTIONS or value in OPTIONS[field], f"{field} 选项无效 {value}")
    target = n if field in META else n["transform"] if field == "anchor" else d
    target[field] = value


def configure(n, args):
    if args.parent is not None:
        n["parentId"] = "" if args.parent == "-" else args.parent
    if args.box:
        require(min(args.box[2:]) >= 1, "节点宽高应为正整数")
        n["transform"].update(zip(("x","y","width","height"), args.box))
    d = drawing(n)
    if args.bind is not None:
        source = args.bind
        require(source == "-" or source in CAT["signals"], f"无效绑定 {source}，请查 list signals")
        kind = d.get("component", d["type"])
        if kind == "TEXT":
            if source == "vehicle.speed":
                n["topSafety"] = True
            if source != sub(n,"Binding").get("source"):
                d["format"] = "文字" if source == "-" else "%s"
                if source not in CAT["numeric"]:
                    d.pop("precision", None)
        elif kind == "POWER_RAIL":
            require(source == "vehicle.power_pct", "POWER_RAIL 绑定 vehicle.power_pct")
        else:
            require(kind in ("PROGRESS_BAR","ARC_GAUGE","NEEDLE","TRAIL","SEGMENTS"),
                    f"{kind} 无手动数据源，组件会自行读取状态")
            require(source in CAT["numeric"], f"{kind} 需要数值源")
            if source == "fuel.bars" and source != sub(n,"Binding").get("source"):
                d.update(min=0,max=100)
            elif args.command != "edit" or args.replace:
                d.update(min=-100 if source=="vehicle.power_pct" else 0,
                         max=180 if source=="vehicle.speed" else 100)
            elif source != sub(n,"Binding").get("source"):
                old_source = sub(n,"Binding").get("source")
                d.setdefault("min", -100 if old_source=="vehicle.power_pct" else 0)
                d.setdefault("max", 180 if old_source=="vehicle.speed" else 100)
        n["components"] = [c for c in n["components"] if c["type"] != "Binding"]
        if source != "-":
            n["components"].append(dict(type="Binding",source=source))
    if args.page is not None or args.condition is not None:
        vis = sub(n,"Visibility")
        page = args.page if args.page is not None else vis.get("page",-1)
        cond = args.condition if args.condition is not None else vis.get("condition","")
        if cond == "always":
            cond = ""
        require(condition_ok(cond), f"无效显示条件 {cond!r}")
        n["components"] = [c for c in n["components"] if c["type"] != "Visibility"]
        if page >= 0 or cond:
            n["components"].append(dict(type="Visibility",page=page,condition=cond))
    for opt in args.set:
        set_field(n, opt)


def create(args, existing=()):
    item = PALETTE[args.key]
    preset = "nodes" in item
    nodes = copy.deepcopy(item["nodes"] if preset else [item["node"]])
    root = nodes[0]
    if preset:
        require(args.parent in (None,"-") and args.bind is None, "车速组预设只能在根级新建，数据源在子节点上")
    elif args.parent and args.parent != "-":
        root["transform"].update(x=0,y=0)
    used = {n["id"] for n in existing}
    stem = args.id or root["id"]
    suffixes = ["","_value","_unit"] if preset else [""]
    ident, i = stem, 2
    while any(ident+s in used for s in suffixes):
        require(args.id is None, f"ID 或其子节点已存在 {ident}")
        ident = f"{stem}_{i}"
        i += 1
    for n, suffix in zip(nodes, suffixes):
        n["id"] = ident + suffix
        if suffix:
            n["parentId"] = ident
            if args.box:
                w, h = args.box[2:]
                require(h >= 2, "车速组至少需要两行高度")
                t = n["transform"]
                split = max(1,min(h-1,round(108*h/150)))
                t.update(width=w,y=0 if suffix=="_value" else split,
                         height=split if suffix=="_value" else min(h-split,max(1,round(40*h/150))))
                drawing(n)["fontSize"] = max(1,min(512,round(drawing(n)["fontSize"]*min(w/200,h/150))))
    configure(root,args)
    if preset:
        require(not root.get("parentId"), "车速组预设只能在根级新建")
    return nodes


def change(layout, args):
    nodes = layout["nodes"]
    if args.command == "add":
        added = create(args, nodes)
        nodes.extend(added)
        return [n["id"] for n in added]
    n = next((x for x in nodes if x["id"] == args.id), None)
    require(n is not None, f"找不到节点 {args.id}")
    if args.replace:
        fresh = copy.deepcopy(SINGLE[args.replace]["node"])
        before = drawing(n)
        if "opacity" in before:
            drawing(fresh)["opacity"] = before["opacity"]
        if sub(n,"Visibility"):
            fresh["components"].append(sub(n,"Visibility"))
        n.setdefault("locked", before["type"] == "BACKGROUND")
        previous = SINGLE.get(before.get("component",before["type"]), {})
        if n.get("label") == previous.get("label"):
            n["label"] = fresh["label"]
        n["topSafety"] = n.get("topSafety",False) or fresh.get("topSafety",False)
        n["components"] = fresh["components"]
    configure(n,args)
    return [n["id"]]
