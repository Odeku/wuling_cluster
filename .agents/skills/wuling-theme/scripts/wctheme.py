#!/usr/bin/env python3
"""Offline Wuling Cluster V2 theme workshop. Run with Python 3.9+."""
import argparse
import copy
import hashlib
import io
import json
from pathlib import Path
import re
import stat
import struct
import sys
import uuid
import zipfile

sys.dont_write_bytecode = True
from theme_check import CAT, KNOWN, require, verify_scene

M = 1024 * 1024
RESERVED = {"nav_fullbleed_hud", "music_fullscreen_stage", "apple_triple_cluster"}
ROOTS = {"manifest.json", "layout.json", "resources.json", "preview.png"}


def encode(obj):
    return (json.dumps(obj, ensure_ascii=False, allow_nan=False, indent=2) + "\n").encode("utf-8")


def unique(pairs):
    obj = {}
    for k, v in pairs:
        require(k not in obj, f"JSON 键重复 {k}")
        obj[k] = v
    return obj


def parse(raw):
    def invalid(v):
        raise ValueError(f"不支持数值 {v}")
    return json.loads(raw.decode("utf-8-sig"), object_pairs_hook=unique, parse_constant=invalid)


def safe(name, directory=False):
    parts = name.split("/")
    require(0 < len(name.encode("utf-16-le")) <= 512 and not re.search(r'[\x00-\x1f<>:"\\|?*]',name)
            and all(p.strip() and not p.endswith((".", " ")) and not
                    re.fullmatch(r"(?i)(con|prn|aux|nul|com[1-9]|lpt[1-9])(?:\..*)?",p) for p in parts),
            f"不支持的文件路径 {name!r}")
    if directory:
        return
    ext = Path(name).suffix.lower()
    require(name in ROOTS or (name.startswith("variants/") and name.endswith(".json")) or
            (name.startswith("assets/") and ext in (".png", ".jpg", ".jpeg", ".webp")) or
            (name.startswith("fonts/") and ext in (".ttf", ".otf")), f"包中无法使用 {name}")
    return (4 if name.endswith(".json") else 16) * M


def read_zip(path):
    data, seen, total = {}, set(), 0
    with zipfile.ZipFile(path) as z:
        require(len(z.infolist()) <= 1024, "ZIP 超出 1024 项")
        for item in z.infolist():
            key = item.filename.rstrip("/")
            require(key.casefold() not in seen and not stat.S_ISLNK(item.external_attr >> 16), f"重复路径或链接 {key}")
            seen.add(key.casefold())
            if item.is_dir():
                safe(key, directory=True)
                require(item.file_size == 0, f"异常目录 {key}")
                continue
            total += item.file_size
            require(item.file_size <= safe(key) and total <= 96*M, f"ZIP 条目超限 {key}")
            require(item.compress_type in (zipfile.ZIP_STORED,zipfile.ZIP_DEFLATED) and not item.flag_bits & 1,
                    f"请使用无密码 ZIP，压缩方式为 deflate 或 store，检查 {key}")
            data[key] = z.read(item)
    return data


def inspect_asset(name, raw):
    if name.startswith("fonts/"):
        require(len(raw) > 12 and raw[:4] in (b"\x00\x01\x00\x00",b"OTTO",b"true"), f"字体格式错误 {name}")
        count = int.from_bytes(raw[4:6],"big")
        require(0 < count <= (len(raw)-12)//16, f"字体表损坏 {name}")
        tags = set()
        for k in range(count):
            tag, _, offset, size = struct.unpack_from(">4sIII",raw,12+k*16)
            require(offset+size <= len(raw), f"字体表越界 {name}")
            tags.add(tag)
        require({b"head",b"maxp",b"cmap",b"hmtx",b"hhea"} <= tags and
                ({b"glyf",b"loca"} <= tags or tags & {b"CFF ",b"CFF2"}), f"字体缺少字形或必要表 {name}")
        return
    try:
        from PIL import Image
    except ImportError:
        raise ValueError("含图片或预览的主题需要 Pillow，纯组件主题可只用标准库")
    with Image.open(io.BytesIO(raw)) as im:
        require(im.format in ({"PNG"} if name=="preview.png" else {"PNG","JPEG","WEBP"})
                and im.width*im.height <= 8388608, f"图片格式或像素数不符 {name}")
        im.load()
        return im.size


def validate(path, preview=None):
    """For a directory, compute a fresh resource index. For an archive, verify its actual index."""
    require(path.is_file() or path.is_dir(), f"主题路径不存在 {path}")
    data = read_zip(path) if path.is_file() else None
    root = path.resolve()
    files, sizes, resources, notes = {}, {}, [], []
    def read(key):
        if key in files:
            return files[key]
        limit = safe(key)
        if data is not None:
            require(key in data, f"ZIP 缺少 {key}")
            raw = data[key]
        else:
            p = (root/key).resolve()
            require(root in p.parents and p.is_file() and p.stat().st_size <= limit, f"找不到或文件超限 {key}")
            raw = p.read_bytes()
        require(len(raw) <= limit and sum(map(len,files.values())) + len(raw) <= 96*M, f"文件超限 {key}")
        files[key] = raw
        return raw
    def asset(key, folder):
        require(key.startswith(folder + "/"), f"{key} 应位于 {folder}/")
        if key not in sizes:
            sizes[key] = inspect_asset(key, read(key))
        return sizes[key]

    manifest = parse(read("manifest.json"))
    ident = manifest["id"]
    require(re.fullmatch(r"[A-Za-z0-9_-]{1,128}",ident) and manifest["name"].strip(), "主题 ID 或名称错误")
    require(manifest["schemaVersion"] == 2 and manifest.get("minRuntime",1) in (1,2), "仅支持 V2，minRuntime 最高 2")
    if ident.startswith("preset_") or ident in RESERVED:
        notes.append("内置 ID 会被应用重命名。新主题建议换用独立 ID")
    needs = manifest.get("requiredSignals",[])
    require(isinstance(needs,list) and len(needs) <= 512 and set(needs) <= KNOWN,
            "requiredSignals 包含未知信号，查 list signals")
    main = parse(read("layout.json"))
    scene = verify_scene(main, manifest["width"], manifest["height"], "主布局", asset, notes)
    variants = manifest.get("variants",{})
    for target, key in variants.items():
        require(key.startswith("variants/") and key.endswith(".json"), f"变体路径错误 {key}")
        if target not in {"MULTI_XG10","F510C","F510S","ICV224_XG10"}:
            notes.append(f"当前车型档案可能无法匹配 {target}")
        variant = parse(read(key))
        verify_scene(variant,variant["width"],variant["height"],target,asset,notes)

    for key in sorted(set(sizes) | set(variants.values())):
        raw = files[key]
        resources.append(dict(id=key,path=key,type=key.split("/")[0],size=len(raw),sha256=hashlib.sha256(raw).hexdigest()))
    require(len(resources)<=1020 and sum(r["size"] for r in resources) < 88*M,"超出应用重新导出的资源限制")
    if data is not None:
        entries = parse(read("resources.json"))["resources"]
        require(isinstance(entries, list) and all(x["id"]==x["path"] and isinstance(x["sha256"],str)
                for x in entries), "资源索引须含一致的 id、path 和有效 sha256 字段")
        expect = {x["path"]:x for x in entries}
        require(len(expect)==len(entries), "索引有重复项")
        for r in resources:
            x = expect.get(r["path"],{})
            require(x.get("id")==r["path"] and r["sha256"]==x.get("sha256") and
                    x.get("size",r["size"])==r["size"], f"索引、大小或 SHA-256 不匹配 {r['path']}")
        if "preview.png" in data:
            inspect_asset("preview.png",read("preview.png"))
        extras = data.keys()-files.keys()
        if extras:
            notes.append(f"{len(extras)} 个文件未被引用，解包保留，重新打包将略过")
            for key in extras:
                if key.startswith(("assets/","fonts/")):
                    inspect_asset(key,data[key])
    else:
        files["resources.json"]=encode({"resources":resources})
        if (path/"project.json").exists():
            notes.append("目录含应用内部 project.json，本工具读取根部 manifest.json 和 layout.json")
        if preview:
            require(preview.stat().st_size<=16*M,"预览超过 16 MiB")
            files["preview.png"]=preview.read_bytes()
            inspect_asset("preview.png",files["preview.png"])
    require(len({k.casefold() for k in files})==len(files) and len(files)<=1024 and
            sum(map(len,files.values()))<=96*M and len(files["resources.json"])<=4*M,
            "包容量过大或路径仅有大小写差异")
    print(f"{manifest['name']} · {ident} · {len(scene)} 节点 · {len(resources)} 资源 · {len(variants)} 变体")
    for note in dict.fromkeys(notes):
        print("提醒",note)
    return files if data is None else data, scene


def instrument(key, box=None):
    n = copy.deepcopy(CAT["components"][key]["node"])
    if box:
        n["transform"] = dict(zip(("x","y","width","height"),box))
    return n


def element(key, label, box, kind, z, top=False, binding="", **style):
    parts = [dict(type=kind, **style)]
    if binding:
        parts.append({"type":"Binding","source":binding})
    return dict(id=key,label=label,transform=dict(zip(("x","y","width","height"),box)),
                components=parts,topSafety=top,zIndex=z)


def starter(mode):
    if mode=="nav":
        return [instrument(k) for k in CAT["official"]]
    def text(key,label,box,fmt,size,source="",accent=False,bold=False):
        return element(key,label,box,"TEXT",16,True,source,format=fmt,fontSize=size,bold=bold,
                       overflow="fit",colorDark="#67DFD0" if accent else "#F3F7FB",
                       colorLight="#126B67" if accent else "#142639")
    bg=element("base","日夜底色",(0,0,1280,480),"BACKGROUND",0,
               colorDark="#080F16",colorLight="#EBF2F6",cornerRadius=0)
    bg["locked"]=True
    digits=text("velocity","数字车速",(18,142,338,154),"%s",146,"vehicle.speed",bold=True)
    unit=text("kmh","车速单位",(100,300,174,31),"km/h",23,accent=True)
    if mode=="basic":
        return [bg,digits,unit,instrument("NAV_TOP_BAR")]
    result=[bg]
    for key,x in (("left",16),("right",912)):
        result.append(element(key+"_card","日夜面板",(x,108,352,356),"BACKGROUND",1,
                              colorDark="#101E29",colorLight="#FAFDFE",cornerRadius=25,
                              borderWidth=1,borderColorDark="#6DCAC6",borderColorLight="#1A817E",borderOpacity=32))
    digits["transform"].update(x=29,y=169,width=233,height=147)
    unit["transform"].update(x=54,y=136,width=182,height=32)
    unit["components"][0].update(format="车速  ·  km/h",fontSize=21)
    result += [digits,unit,instrument("CRUISE",(268,157,84,144)),
               instrument("POWER_RAIL",(40,353,304,60)),
               instrument("NAVIGATION"),instrument("NAV_ODO"),instrument("NAV_RIGHT_WING",(914,110,348,116)),
               instrument("NAV_BAY",(936,230,304,220)),instrument("NAV_TOP_BAR")]
    return result


def new(args):
    p = args.directory
    require(not p.exists(), "请给出尚不存在的工作目录")
    ident = args.id or "custom_" + uuid.uuid4().hex
    require(re.fullmatch(r"[A-Za-z0-9_-]{1,128}",ident) and not ident.startswith("preset_")
            and ident not in RESERVED and args.name.strip(), "请使用有效的独立主题 ID 和名称")
    doc = dict(id=ident,name=args.name,modelId=args.model,width=1280,height=480,schemaVersion=2,
               minRuntime=2,version="1.0.0",author=args.author,requiredSignals=["vehicle.speed"],variants={})
    p.mkdir(parents=True)
    for key,value in [("manifest",doc),("layout",{"nodes":starter(args.base)}),("resources",{"resources":[]})]:
        (p/(key+".json")).write_bytes(encode(value))
    validate(p)


def pack(args):
    require(args.directory.is_dir(),"请指定解包后的主题目录")
    dst = args.output
    require(dst.name.lower().endswith(".wctheme.zip") and not dst.exists(),"输出应是新的 *.wctheme.zip")
    files,_ = validate(args.directory,args.preview)
    buf = io.BytesIO()
    with zipfile.ZipFile(buf,"w") as arc:
        for k,v in sorted(files.items()):
            arc.writestr(zipfile.ZipInfo(k),v,compress_type=zipfile.ZIP_DEFLATED)
    dst.parent.mkdir(parents=True,exist_ok=True)
    with dst.open("xb") as out:
        out.write(buf.getbuffer())
    print(f"已打包 {dst} · {dst.stat().st_size} 字节")


def unpack(args):
    require(args.archive.is_file() and not args.directory.exists(),"需要主题 ZIP 和全新目标目录")
    items=read_zip(args.archive)
    require({"manifest.json","layout.json"} <= items.keys(),"不是根层含清单和布局的主题包")
    require(parse(items["manifest.json"]).get("schemaVersion")==2,"仅支持 V2，请先在应用导出 V2")
    root=args.directory.resolve()
    root.mkdir(parents=True)
    for name,raw in items.items():
        f=root/name
        require(root in f.resolve().parents,"不支持的路径")
        f.parent.mkdir(parents=True,exist_ok=True)
        with f.open("xb") as out:
            out.write(raw)
    print(f"已解包 {len(items)} 项。修改前请检查源包，打包时按引用重建资源索引。")


def main():
    if hasattr(sys.stdout,"reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8")
    cli=argparse.ArgumentParser(description="五菱仪表 V2 主题制作与静态校验")
    cmds=cli.add_subparsers(dest="command",required=True)
    p=cmds.add_parser("new",help="新建可编辑工作目录")
    p.add_argument("directory",type=Path)
    p.add_argument("--name",required=True)
    p.add_argument("--base",choices=("nav","basic","tour"),default="nav")
    p.add_argument("--model",default="MULTI_XG10")
    p.add_argument("--author",default="user")
    p.add_argument("--id")
    p=cmds.add_parser("list",help="查字典，支持中文筛选")
    p.add_argument("kind",choices=("components","signals","numeric","conditions","lamps"))
    p.add_argument("query",nargs="?",default="")
    p=cmds.add_parser("node",help="输出一个可直接放入 nodes 的组件")
    p.add_argument("key",choices=tuple(CAT["components"]))
    p.add_argument("--box",nargs=4,type=int,metavar=("X","Y","W","H"))
    p.add_argument("--id")
    p=cmds.add_parser("check",help="检查 ZIP 或项目目录")
    p.add_argument("path",type=Path)
    p.add_argument("--boxes",action="store_true")
    p=cmds.add_parser("pack",help="收集引用资源并生成 V2 主题包")
    p.add_argument("directory",type=Path)
    p.add_argument("output",type=Path)
    p.add_argument("--preview",type=Path)
    p=cmds.add_parser("unpack",help="取出 V2 主题供修改")
    p.add_argument("archive",type=Path)
    p.add_argument("directory",type=Path)
    args=cli.parse_args()
    if args.command=="list":
        for k in CAT[args.kind]:
            if args.kind=="components":
                c=CAT["components"][k]
                t=c["node"]["transform"]
                info=f"{c['groupLabel']} · {c['label']}  {t['width']}×{t['height']}"
            elif args.kind=="numeric":
                info=CAT["signals"][k]
            elif args.kind=="conditions":
                info=CAT["conditionLabels"].get(k,"")
            else:
                info=CAT[args.kind][k]
            line=f"{k}  {info}"
            if args.query.casefold() in line.casefold():
                print(line)
    elif args.command=="node":
        n=instrument(args.key,args.box)
        if args.id:
            n["id"]=args.id
        print(encode(n).decode("utf-8"),end="")
    elif args.command=="check":
        _,rows=validate(args.path)
        if args.boxes:
            for key,typ,x,y,w,h,visible,top,page,cond in rows:
                print(f"{key}  {typ}  ({x},{y}) {w}×{h}  visible={visible} top={top} page={page} {cond}")
        print("静态检查通过")
    else:
        {"new":new,"pack":pack,"unpack":unpack}[args.command](args)


if __name__=="__main__":
    try:
        main()
    except (ValueError,KeyError,TypeError,AttributeError,IndexError,OverflowError,RuntimeError,OSError,zipfile.BadZipFile) as exc:
        sys.exit(f"处理失败 · {exc}")
