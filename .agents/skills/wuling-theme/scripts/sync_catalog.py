"""Export or verify the editor's registry using compiled Debug classes. No device or signing key needed."""
import argparse
import json
import os
from pathlib import Path
import subprocess
import tempfile

SKILL = Path(__file__).resolve().parents[1]
MAIN = r"""
import java.util.*;
import org.wulingcluster.theme.*;
import org.wulingcluster.protocol.*;
import org.wulingcluster.sdk.*;
import org.json.*;
class ExportThemeCatalog {
    public static void main(String[] args) {
        var s = Signals.INSTANCE;
        var target = TargetRegistry.INSTANCE;
        var ids = new LinkedHashMap<String, String>();
        var signals = new LinkedHashMap<String, String>();
        var entries = new JSONArray();
        s.getNames().forEach((key,label) -> {
            var id = s.wire(key);
            if (!key.equals(s.legacy(id)) || signals.put(id, label) != null)
                throw new IllegalStateException("Ambiguous binding " + key);
            ids.put(key, id);
            entries.put(new JSONObject().put("id",id).put("legacy",key).put("title",label));
        });
        var numbers = s.getNumeric().stream().map(s::wire).toList();
        if (numbers.size()!=new HashSet<>(numbers).size() || !signals.keySet().containsAll(numbers))
            throw new IllegalStateException("Invalid numeric bindings");
        var labels = new LinkedHashMap<>(s.getConditions());
        var lamps = target.lampLabels();
        var allLamps = new LinkedHashMap<>(lamps);
        allLamps.put("hv", ClusterLampLabels.INSTANCE.getNames().get("hv"));
        allLamps.forEach((key,label) -> {
            if (!numbers.contains("lamp."+key)) throw new IllegalArgumentException(key);
            labels.put("on:"+key, "亮 · "+label);
            labels.put("off:"+key, "灭 · "+label);
        });
        var patterns = new ArrayList<String>();
        s.getComparisons().keySet().forEach(k -> patterns.add(k+":<wire>:<number>"));
        s.getPresence().keySet().forEach(k -> patterns.add(k+":<wire>"));
        var widgets = new JSONObject();
        for (var item : ClusterComponent.values()) {
            var node = SceneFormat.INSTANCE.encode(item.create(item.name().toLowerCase(Locale.ROOT),1280,480));
            widgets.put(item.name(), new JSONObject().put("label",item.getLabel()).put("group",item.getGroup().name())
                .put("groupLabel",item.getGroup().getLabel()).put("node",node));
        }
        var pages = target.pages(target.getEntries().get(0));
        var catalog = new JSONObject().put("signals",signals).put("legacyToWire",ids)
            .put("numeric",numbers).put("lamps",lamps).put("components",widgets)
            .put("pages",pages).put("conditions",new JSONArray(labels.keySet()))
            .put("conditionLabels",labels).put("conditionPatterns",patterns);
        var docs = new JSONObject().put("signals",entries).put("numeric",numbers)
            .put("lamps",lamps).put("pages",pages).put("instrumentConditions",InstrumentSignals.INSTANCE.getConditions())
            .put("conditions",labels).put("conditionPatterns",patterns);
        System.out.print(new JSONObject().put("catalog",catalog).put("docs",docs));
    }
}
"""

def export(root):
    classes = [root / m / "build/tmp/kotlin-classes/debug" for m in ("cluster-sdk","core-protocol","core-theme")]
    cache = Path(os.environ.get("GRADLE_USER_HOME", Path.home()/".gradle")) / "caches/modules-2/files-2.1"
    for folder in classes:
        if not folder.is_dir():
            raise SystemExit(f"请先编译 :app:assembleDebug 和 :core-theme:testDebugUnitTest，缺少 {folder}")
    for coord in ("org.jetbrains.kotlin/kotlin-stdlib/1.9.24", "org.json/json/20231013"):
        where = cache / coord
        jar = next(where.glob(f"*/{where.parent.name}-{where.name}.jar"), None)
        if jar is None:
            raise SystemExit(f"请先在项目运行 Gradle 单元测试，缺少 {coord}")
        classes.append(jar)
    with tempfile.TemporaryDirectory() as tmp:
        java = Path(tmp)/"ExportThemeCatalog.java"
        java.write_text(MAIN,encoding="utf-8")
        raw = subprocess.check_output(["java","-Dfile.encoding=UTF-8","-Dstdout.encoding=UTF-8",
                                       "--class-path",os.pathsep.join(map(str,classes)),str(java)])
    return json.loads(raw.decode("utf-8"))

def main():
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("--android-root",type=Path,default=SKILL.parents[2]/"headunit_adapter/android")
    cli.add_argument("--check",action="store_true",help="只对比，不修改文件")
    args = cli.parse_args()
    root = args.android_root.resolve()
    output = export(root)
    catalog = output["catalog"]
    catalog["canvas"] = [1280,480]
    catalog["official"] = ["NAV_BACKDROP","NAV_LEFT_WING","NAVIGATION","NAV_RIGHT_WING","NAV_BAY","NAV_ODO","NAV_TOP_BAR"]
    if not set(catalog["official"]) <= set(catalog["components"]):
        raise SystemExit("官方导航组件已变化，请复核默认位置")
    bad = []
    for path, obj in ((SKILL/"references/catalog.json",catalog), (root.parent/"docs/theme-v2/signals.json",output["docs"])):
        if args.check:
            old = json.loads(path.read_text(encoding="utf-8"))
            mismatches = [k for k in sorted(set(old)|set(obj)) if old.get(k)!=obj.get(k)]
            if mismatches:
                bad.append(f"{path}: {', '.join(mismatches)}")
        else:
            path.write_bytes((json.dumps(obj,indent=2,sort_keys=True,ensure_ascii=False)+"\n").encode("utf-8"))
    if bad:
        raise SystemExit("字典与编译产物不一致\n"+"\n".join(bad))
    print("  ".join(f"{k}={len(catalog[k])}" for k in ("signals","numeric","conditions","lamps","components","conditionPatterns")))
if __name__ == "__main__":
    main()
