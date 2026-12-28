"""Read a Theme Studio car artwork ZIP without touching the project directory."""
import stat
import uuid
import zipfile

from theme_check import DOORS, LIGHTS, require


# InstrumentSignals.body order, also used by CarSkin.canonicalKey.
_DOOR_ORDER = ("front_left", "front_right", "rear_left", "rear_right", "tail")
_MIB = 1024 * 1024


def _layer(key):
    """Return the canonical filename stem and the corresponding CAR.params path."""
    if key == "body":
        return key, ("body",)
    if key in LIGHTS:
        return key, ("lights", key)
    door, _, state = key.rpartition("_")
    if door in DOORS and state in ("open", "close"):
        return key, ("doors", door, state)
    base, *opened = key.split("+")
    require((base == "body" or base in LIGHTS) and opened and
            set(opened) <= DOORS and len(set(opened)) == len(opened),
            f"无法识别车模图层 {key}")
    slot = "+".join([base] + [d for d in _DOOR_ORDER if d in opened])
    return slot, ("combinations", slot)


def read_skin(path, inspect_asset):
    """Return (CAR.params, {relative_asset_path: bytes}) after validating every layer."""
    folder = f"assets/car/{uuid.uuid4()}"
    params, files, seen = {"source": "custom"}, {}, set()
    canvas = None
    with zipfile.ZipFile(path) as archive:
        items = archive.infolist()
        require(len(items) <= 512, "车模 ZIP 超过 512 项")
        require(sum(item.file_size for item in items) <= 88 * _MIB, "车模 ZIP 解压后超过 88 MiB")
        for item in items:
            name = item.filename.rstrip("/")
            require(item.orig_filename == item.filename and
                    len(name.encode("utf-16-le")) <= 512 and "\\" not in name and ":" not in name and
                    all(p.strip() and p not in (".", "..") for p in name.split("/")) and
                    not stat.S_ISLNK(item.external_attr >> 16), f"车模 ZIP 路径无效或含链接 {name!r}")
            require(item.compress_type in (zipfile.ZIP_STORED, zipfile.ZIP_DEFLATED) and
                    not item.flag_bits & 1, f"车模 ZIP 需使用无密码的 store 或 deflate 压缩方式 {name}")
            if item.is_dir():
                require(item.file_size == 0, f"车模 ZIP 目录无效 {name}")
                continue
            filename = name.rsplit("/", 1)[-1].lower()
            if name.startswith("__MACOSX/") or filename.startswith("."):
                continue
            stem, _, ext = filename.rpartition(".")
            require(ext in ("png", "jpg", "jpeg", "webp"), f"车模 ZIP 只支持图片 {name}")
            require(item.file_size <= 16 * _MIB, f"车模图层超过 16 MiB {name}")
            slot, keys = _layer(stem)
            require(slot not in seen, f"车模图层重复 {slot}")
            seen.add(slot)
            target = f"{folder}/{slot}.{ext}"
            raw = archive.read(item)
            try:
                size = inspect_asset(target, raw)
            except OSError as exc:
                raise ValueError(f"无法读取车模图片 {name}，请检查图片格式和内容") from exc
            if canvas is None:
                canvas = size
            require(size == canvas, f"车模图层 {name} 的画布为 {size}，应为 {canvas}")
            files[target] = raw
            node = params
            for key in keys[:-1]:
                node = node.setdefault(key, {})
            node[keys[-1]] = target
    require("body" in params, "车模 ZIP 缺少车身底图 body.png")
    return params, files
