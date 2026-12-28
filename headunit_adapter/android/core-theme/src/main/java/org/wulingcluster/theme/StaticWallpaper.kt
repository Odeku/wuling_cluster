package org.wulingcluster.theme

import android.graphics.Bitmap
import android.graphics.Canvas
import java.io.File
import java.util.UUID
import org.wulingcluster.sdk.StandardVehicleState

/**
 * Runtime 2 has only two asset slots. Freeze day/night (or the default) into PNGs with
 * the editor's renderer. Vehicle-specific overrides stay in the editable source only.
 * A private staging directory also keeps variant layouts and user files untouched.
 */
internal fun ThemePackage.staticWallpaperCopy(staging: File): ThemePackage {
    var remaining = 88L * 1024 * 1024
    fun count(file: File) {
        remaining -= file.length()
        require(remaining > 0) { "静态壁纸包素材总量须小于 88 MiB" }
    }

    fun freeze(widget: ThemeWidget, dark: Boolean): String {
        val wallpaper = checkNotNull(widget.wallpaper)
        val light = if (dark) "night" else "day"
        val rule = wallpaper.rules.firstOrNull { it.whenKey == light || it.whenKey == "default" }
        val local = widget.copy(
            x = 0, y = 0, anchor = 0, parentId = "", visible = true, opacity = 100, borderWidth = 0f,
            topSafety = false, condition = "", pageFilter = -1, dynamic = "",
            wallpaper = rule?.let { wallpaper.copy(rules = listOf(it)) },
        )
        val isolated = ThemePackage(ThemeManifest("flatten", "壁纸"), listOf(local), rootDirPath)
        val path = "assets/static/${UUID.randomUUID()}.png"
        val file = staging.child(path)
        file.parentFile?.mkdirs()
        val renderer = ThemeCanvasRenderer()
        val bitmap = Bitmap.createBitmap(widget.width, widget.height, Bitmap.Config.ARGB_8888)
        try {
            renderer.render(Canvas(bitmap), isolated, StandardVehicleState(themeDark = dark), frozen = true)
            file.outputStream().buffered().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally {
            renderer.clearCache()
            bitmap.recycle()
        }
        count(file)
        return path
    }

    fun flatten(layout: ThemePackage): ThemePackage {
        val nodes = layout.widgets.map { w ->
            if (w.wallpaper == null) w else w.copy(
                type = WidgetType.BACKGROUND, component = null, wallpaper = null, dynamic = "",
                imageFit = "stretch", assetDark = freeze(w, true), assetLight = freeze(w, false),
            )
        }
        val converted = layout.copy(
            manifest = layout.manifest.copy(schemaVersion = 2, minRuntime = 2),
            widgets = nodes, rootDirPath = staging.absolutePath,
        )
        for (path in converted.assets()) {
            val dest = staging.child(path)
            if (!dest.exists()) {
                val source = File(rootDirPath).child(path)
                count(source)
                source.copyTo(dest)
            }
        }
        return converted
    }

    val result = flatten(this)
    for ((model, path) in manifest.variants) {
        val layout = flatten(variant(model))
        val file = staging.child(path)
        file.parentFile?.mkdirs()
        file.writeText(layout.toLayoutJson().put("width", layout.manifest.width)
            .put("height", layout.manifest.height).toString())
        count(file)
    }
    return result
}
