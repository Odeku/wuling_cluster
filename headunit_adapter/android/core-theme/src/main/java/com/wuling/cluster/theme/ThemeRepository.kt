package com.wuling.cluster.theme

import android.content.Context
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * 资产主题仓库：
 * - 管理内置预设主题 + 用户克隆/编辑主题 + 外部导入的 .wctheme ZIP 资产主题包
 * - 支持替换单个组件的黑/白资产图、修改坐标/样式并保存，以及一键导出 .wctheme.zip
 */
class ThemeRepository(private val context: Context) {

    private val themesRoot: File by lazy {
        File(context.filesDir, "themes").apply { mkdirs() }
    }

    private val prefs by lazy {
        context.getSharedPreferences("cluster_theme_prefs", Context.MODE_PRIVATE)
    }

    fun getActiveThemeId(): String = prefs.getString("active_theme_id", "preset_f510s_oem_clean") ?: "preset_f510s_oem_clean"

    fun setActiveThemeId(id: String) {
        prefs.edit().putString("active_theme_id", id).apply()
    }

    fun listThemes(): List<ThemePackage> {
        val result = mutableListOf<ThemePackage>()
        // 1. 磁盘主题优先（包括导入的 1:1 原厂资产包与用户编辑克隆的主题）
        themesRoot.listFiles()?.filter { it.isDirectory }?.sortedBy { it.name }?.forEach { dir ->
            loadThemeFromDir(dir)?.let { result.add(it) }
        }
        // 2. 内置预设主题（不与磁盘 ID 冲突时补充）
        val existingIds = result.map { it.manifest.id }.toSet()
        for (preset in BuiltInPresets.all()) {
            if (preset.manifest.id !in existingIds) {
                result.add(preset)
            }
        }
        return result
    }

    fun getTheme(id: String): ThemePackage {
        val dir = File(themesRoot, sanitizeId(id))
        if (dir.isDirectory) {
            loadThemeFromDir(dir)?.let { return it }
        }
        return BuiltInPresets.all().firstOrNull { it.manifest.id == id }
            ?: listThemes().first()
    }

    fun loadThemeFromDir(dir: File): ThemePackage? {
        val mf = File(dir, "manifest.json")
        val lf = File(dir, "layout.json")
        if (!mf.isFile || !lf.isFile) return null
        return runCatching {
            val manifest = ThemeManifest.fromJson(JSONObject(mf.readText(Charsets.UTF_8)))
            val widgets = ThemePackage.parseWidgets(JSONObject(lf.readText(Charsets.UTF_8)))
            ThemePackage(manifest, widgets, dir.absolutePath)
        }.getOrNull()
    }

    /** 克隆任意主题（包括内置预设或导入的 1:1 原车主题）为可编辑副本 */
    fun cloneTheme(sourceId: String, newName: String): ThemePackage {
        val src = getTheme(sourceId)
        val newId = "custom_${System.currentTimeMillis()}"
        val dstDir = File(themesRoot, newId).apply { mkdirs() }
        if (src.rootDirPath.isNotEmpty()) {
            val srcDir = File(src.rootDirPath)
            if (srcDir.isDirectory) {
                srcDir.copyRecursively(dstDir, overwrite = true)
            }
        }
        val newManifest = src.manifest.copy(
            id = newId,
            name = newName.ifBlank { "${src.manifest.name} (副本)" },
            builtIn = false,
        )
        val pkg = ThemePackage(newManifest, src.widgets, dstDir.absolutePath)
        saveTheme(pkg)
        return pkg
    }

    fun saveTheme(pkg: ThemePackage): ThemePackage {
        val id = sanitizeId(pkg.manifest.id)
        val dir = if (pkg.rootDirPath.isNotEmpty()) File(pkg.rootDirPath) else File(themesRoot, id)
        dir.mkdirs()
        val finalManifest = pkg.manifest.copy(id = id, builtIn = false)
        File(dir, "manifest.json").writeText(finalManifest.toJson().toString(2), Charsets.UTF_8)
        File(dir, "layout.json").writeText(pkg.toLayoutJson().toString(2), Charsets.UTF_8)
        return pkg.copy(manifest = finalManifest, rootDirPath = dir.absolutePath)
    }

    /** 替换某组件的背景/图标资产文件（复制到主题 assets/custom/ 目录并返回相对路径） */
    fun importAssetIntoTheme(themeId: String, fileName: String, input: InputStream): String {
        val dir = File(themesRoot, sanitizeId(themeId))
        val assetsDir = File(dir, "assets/custom").apply { mkdirs() }
        val cleanName = "${System.currentTimeMillis()}_${fileName.replace(Regex("[^A-Za-z0-9._-]"), "_")}"
        val dst = File(assetsDir, cleanName)
        input.use { src ->
            FileOutputStream(dst).use { out -> src.copyTo(out) }
        }
        return "assets/custom/$cleanName"
    }

    fun deleteTheme(id: String): Boolean {
        val dir = File(themesRoot, sanitizeId(id))
        if (!dir.isDirectory) return false
        val ok = dir.deleteRecursively()
        if (ok && getActiveThemeId() == id) {
            setActiveThemeId("preset_f510s_oem_clean")
        }
        return ok
    }

    /** 导入 .wctheme.zip 资产主题包（带路径穿越安全防护） */
    fun importThemeZip(input: InputStream): ThemePackage {
        val tmpDir = File(context.cacheDir, "wctheme_import_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            ZipInputStream(BufferedInputStream(input)).use { zis ->
                var entry: ZipEntry? = zis.nextEntry
                while (entry != null) {
                    val outFile = File(tmpDir, entry.name)
                    if (!outFile.canonicalPath.startsWith(tmpDir.canonicalPath)) {
                        throw SecurityException("Illegal zip entry: ${entry.name}")
                    }
                    if (entry.isDirectory) {
                        outFile.mkdirs()
                    } else {
                        outFile.parentFile?.mkdirs()
                        FileOutputStream(outFile).use { fos -> zis.copyTo(fos) }
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }
            val parsed = loadThemeFromDir(tmpDir)
                ?: throw IllegalArgumentException("主题包缺少 manifest.json 或 layout.json")
            val targetId = sanitizeId(parsed.manifest.id)
            val targetDir = File(themesRoot, targetId)
            if (targetDir.exists()) targetDir.deleteRecursively()
            tmpDir.copyRecursively(targetDir, overwrite = true)
            return loadThemeFromDir(targetDir)!!
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    /** 导出主题包为 .wctheme.zip，方便分享或备份 */
    fun exportThemeZip(themeId: String, outputFile: File): File {
        val pkg = getTheme(themeId)
        val saved = if (pkg.rootDirPath.isEmpty()) saveTheme(pkg.copy(manifest = pkg.manifest.copy(id = "export_${pkg.manifest.id}"))) else pkg
        val rootDir = File(saved.rootDirPath)
        outputFile.parentFile?.mkdirs()
        ZipOutputStream(BufferedOutputStream(FileOutputStream(outputFile))).use { zos ->
            rootDir.walkTopDown().filter { it.isFile }.forEach { f ->
                val rel = f.relativeTo(rootDir).path.replace('\\', '/')
                zos.putNextEntry(ZipEntry(rel))
                FileInputStream(f).use { fis -> fis.copyTo(zos) }
                zos.closeEntry()
            }
        }
        return outputFile
    }

    private fun sanitizeId(raw: String): String =
        raw.replace(Regex("[^A-Za-z0-9_-]"), "_").ifBlank { "theme_custom" }
}

/** 内置三套纯净开源预设主题（无需外部素材即可开箱运行，均支持克隆与二次编辑） */
object BuiltInPresets {
    fun all(): List<ThemePackage> = listOf(f510sOemClean(), f510sNavWide(), f510sSport())

    fun f510sOemClean(): ThemePackage = ThemePackage(
        manifest = ThemeManifest(
            id = "preset_f510s_oem_clean",
            name = "F510S 原车布局基准（内置）",
            description = "对齐 F510S 黑/白双模式、五分页卡片、42 指示灯与居中 640×384 视频槽位",
            modelId = "F510S",
            builtIn = true,
        ),
        widgets = listOf(
            ThemeWidget("bg", "仪表背景", WidgetType.BACKGROUND, 0, 0, 1280, 480, zIndex = 0, colorDark = "#080D15", colorLight = "#EEF2F7"),
            ThemeWidget("speed_arc", "车速弧形表", WidgetType.ARC_GAUGE, 46, 114, 248, 248, zIndex = 5, binding = "speed_kmh", accentColor = "#2F7CF6"),
            ThemeWidget("speed_val", "车速数字", WidgetType.TEXT, 70, 186, 200, 90, zIndex = 12, binding = "speed_kmh", fontSize = 78f, bold = true, topSafety = true),
            ThemeWidget("speed_unit", "车速单位", WidgetType.TEXT, 110, 276, 120, 28, zIndex = 12, format = "km/h", fontSize = 18f, colorDark = "#8D9DB4", colorLight = "#475569"),
            ThemeWidget("gear", "挡位指示", WidgetType.TEXT, 70, 354, 200, 36, zIndex = 12, binding = "gear_strip", fontSize = 24f, bold = true, accentColor = "#2F7CF6"),

            ThemeWidget("center_page", "中央五分页卡片", WidgetType.PAGE_CARD, 326, 52, 628, 376, zIndex = 8, cornerRadius = 16f),
            ThemeWidget("slot_center", "居中视频合成槽", WidgetType.VIDEO_SLOT, 320, 48, 640, 384, zIndex = 20, slotName = "center", cornerRadius = 14f),

            ThemeWidget("power_arc", "功率双向弧", WidgetType.ARC_GAUGE, 986, 114, 248, 248, zIndex = 5, binding = "power_pct", accentColor = "#18A979"),
            ThemeWidget("power_val", "实时功率%", WidgetType.TEXT, 1006, 192, 208, 64, zIndex = 12, binding = "power_pct", format = "%s%%", fontSize = 52f, bold = true),
            ThemeWidget("power_kw", "实时功率kW", WidgetType.TEXT, 1030, 260, 160, 28, zIndex = 12, binding = "power_kw", format = "%s kW", fontSize = 18f, colorDark = "#8D9DB4", colorLight = "#475569"),
            ThemeWidget("soc_bar", "电量进度条", WidgetType.PROGRESS_BAR, 1018, 324, 184, 14, zIndex = 12, binding = "soc", accentColor = "#18A979"),
            ThemeWidget("soc_txt", "电量与纯电续航", WidgetType.TEXT, 996, 348, 228, 28, zIndex = 12, binding = "soc_range", fontSize = 15f, bold = true),
            ThemeWidget("fuel_txt", "燃油续航", WidgetType.TEXT, 1010, 376, 200, 24, zIndex = 12, binding = "fuel_range", format = "燃油 %s km", fontSize = 13f, colorDark = "#8D9DB4", colorLight = "#64748B"),

            ThemeWidget("clock", "顶部时钟", WidgetType.TEXT, 580, 8, 120, 30, zIndex = 30, binding = "clock", fontSize = 20f, bold = true, topSafety = true),
            ThemeWidget("lamp_turn_l", "左转向灯", WidgetType.LAMP, 22, 8, 36, 30, zIndex = 35, lampKey = "turn_left", blinkMs = 420, topSafety = true),
            ThemeWidget("lamp_turn_r", "右转向灯", WidgetType.LAMP, 1222, 8, 36, 30, zIndex = 35, lampKey = "turn_right", blinkMs = 420, topSafety = true),
            ThemeWidget("lamp_strip", "顶部状态与故障灯栏", WidgetType.LAMP, 74, 10, 1130, 26, zIndex = 34, lampKey = "ALL_STRIP", topSafety = true),

            ThemeWidget("odo_trip", "总里程与小计", WidgetType.TEXT, 26, 444, 360, 28, zIndex = 14, binding = "odo_trip", align = "left", fontSize = 15f, colorDark = "#94A3B8", colorLight = "#475569"),
            ThemeWidget("drive_mode", "动力与驾驶模式", WidgetType.TEXT, 480, 444, 320, 28, zIndex = 14, binding = "powertrain_mode", fontSize = 15f, bold = true, accentColor = "#2F7CF6"),
            ThemeWidget("page_badge", "当前分页", WidgetType.TEXT, 1040, 444, 214, 28, zIndex = 14, binding = "page_label", align = "right", fontSize = 14f, colorDark = "#94A3B8", colorLight = "#475569"),
        ),
    )

    fun f510sNavWide(): ThemePackage = ThemePackage(
        manifest = ThemeManifest(
            id = "preset_f510s_nav_wide",
            name = "全景导航宽屏（840×420 合成槽）",
            description = "将关键行车数据收窄到左右边栏，中央 840×420 超大空间留给外部导航视频",
            modelId = "F510S",
            builtIn = true,
        ),
        widgets = listOf(
            ThemeWidget("bg", "极简背景", WidgetType.BACKGROUND, 0, 0, 1280, 480, zIndex = 0, colorDark = "#070B12", colorLight = "#EDF1F7"),
            ThemeWidget("slot_center", "全景导航宽屏槽", WidgetType.VIDEO_SLOT, 220, 28, 840, 424, zIndex = 20, slotName = "center", cornerRadius = 16f),
            ThemeWidget("center_page", "待命信息卡", WidgetType.PAGE_CARD, 220, 28, 840, 424, zIndex = 8, cornerRadius = 16f),
            ThemeWidget("speed_val", "车速数字", WidgetType.TEXT, 16, 118, 188, 92, zIndex = 15, binding = "speed_kmh", fontSize = 80f, bold = true, topSafety = true),
            ThemeWidget("speed_unit", "车速单位", WidgetType.TEXT, 40, 214, 140, 26, zIndex = 15, format = "km/h", fontSize = 17f, colorDark = "#94A3B8", colorLight = "#475569"),
            ThemeWidget("gear", "挡位", WidgetType.TEXT, 18, 268, 184, 38, zIndex = 15, binding = "gear_strip", fontSize = 22f, bold = true, accentColor = "#2F7CF6"),
            ThemeWidget("odo_trip", "里程", WidgetType.TEXT, 18, 370, 184, 24, zIndex = 15, binding = "odo_short", fontSize = 14f, colorDark = "#94A3B8", colorLight = "#64748B"),

            ThemeWidget("clock", "时钟", WidgetType.TEXT, 1080, 36, 120, 28, zIndex = 30, binding = "clock", align = "left", fontSize = 18f, bold = true, topSafety = true),
            ThemeWidget("power_kw", "实时功率", WidgetType.TEXT, 1076, 116, 190, 44, zIndex = 15, binding = "power_kw", format = "%s kW", fontSize = 34f, bold = true, accentColor = "#2F7CF6"),
            ThemeWidget("soc_bar", "SOC 进度", WidgetType.PROGRESS_BAR, 1084, 180, 174, 12, zIndex = 15, binding = "soc", accentColor = "#18A979"),
            ThemeWidget("soc_txt", "电量与续航", WidgetType.TEXT, 1076, 216, 190, 34, zIndex = 15, binding = "soc_range", fontSize = 16f, bold = true),
            ThemeWidget("fuel_txt", "燃油续航", WidgetType.TEXT, 1076, 258, 190, 24, zIndex = 15, binding = "fuel_range", format = "燃油 %s km", fontSize = 14f, colorDark = "#94A3B8", colorLight = "#64748B"),

            ThemeWidget("lamp_turn_l", "左转向", WidgetType.LAMP, 22, 34, 34, 30, zIndex = 35, lampKey = "turn_left", blinkMs = 420, topSafety = true),
            ThemeWidget("lamp_turn_r", "右转向", WidgetType.LAMP, 1224, 34, 34, 30, zIndex = 35, lampKey = "turn_right", blinkMs = 420, topSafety = true),
            ThemeWidget("lamp_strip", "状态告警栏", WidgetType.LAMP, 224, 4, 832, 22, zIndex = 35, lampKey = "ALL_STRIP", topSafety = true),
        ),
    )

    fun f510sSport(): ThemePackage = ThemePackage(
        manifest = ThemeManifest(
            id = "preset_f510s_sport",
            name = "商务双环运动（460×200 迷你槽）",
            description = "高对比双环表盘，中央上方支持歌词/精简导航卡片合成，下方常驻车况",
            modelId = "F510S",
            builtIn = true,
        ),
        widgets = listOf(
            ThemeWidget("bg", "深曜背景", WidgetType.BACKGROUND, 0, 0, 1280, 480, zIndex = 0, colorDark = "#0D0B10", colorLight = "#F2F4F8"),
            ThemeWidget("speed_arc", "运动速度环", WidgetType.ARC_GAUGE, 46, 92, 316, 316, zIndex = 5, binding = "speed_kmh", accentColor = "#D94848"),
            ThemeWidget("speed_val", "车速数字", WidgetType.TEXT, 104, 186, 200, 90, zIndex = 12, binding = "speed_kmh", fontSize = 82f, bold = true, topSafety = true),
            ThemeWidget("gear", "挡位", WidgetType.TEXT, 154, 316, 100, 42, zIndex = 12, binding = "gear", fontSize = 34f, bold = true, accentColor = "#E67E22"),

            ThemeWidget("slot_center", "中上迷你视频槽", WidgetType.VIDEO_SLOT, 410, 64, 460, 208, zIndex = 20, slotName = "center", cornerRadius = 14f),
            ThemeWidget("center_page", "中央信息卡", WidgetType.PAGE_CARD, 410, 64, 460, 348, zIndex = 8, cornerRadius = 14f),

            ThemeWidget("power_arc", "运动功率环", WidgetType.ARC_GAUGE, 918, 92, 316, 316, zIndex = 5, binding = "power_pct", accentColor = "#E67E22"),
            ThemeWidget("power_val", "实时功率%", WidgetType.TEXT, 976, 188, 200, 72, zIndex = 12, binding = "power_pct", format = "%s%%", fontSize = 60f, bold = true),
            ThemeWidget("soc_txt", "电量与续航", WidgetType.TEXT, 962, 304, 228, 28, zIndex = 12, binding = "soc_range", fontSize = 16f, bold = true),

            ThemeWidget("clock", "时钟", WidgetType.TEXT, 580, 10, 120, 28, zIndex = 30, binding = "clock", fontSize = 20f, bold = true, topSafety = true),
            ThemeWidget("lamp_turn_l", "左转向", WidgetType.LAMP, 22, 10, 36, 28, zIndex = 35, lampKey = "turn_left", blinkMs = 420, topSafety = true),
            ThemeWidget("lamp_turn_r", "右转向", WidgetType.LAMP, 1222, 10, 36, 28, zIndex = 35, lampKey = "turn_right", blinkMs = 420, topSafety = true),
            ThemeWidget("lamp_strip", "指示灯栏", WidgetType.LAMP, 74, 10, 1130, 26, zIndex = 34, lampKey = "ALL_STRIP", topSafety = true),
            ThemeWidget("odo_trip", "总里程", WidgetType.TEXT, 28, 444, 420, 26, zIndex = 14, binding = "odo_trip", align = "left", fontSize = 15f, colorDark = "#94A3B8", colorLight = "#475569"),
        ),
    )
}
